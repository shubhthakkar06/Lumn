package com.example.musicapp.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.media3.common.util.UnstableApi
import com.example.musicapp.audio.director.HrtfConditioningConfig
import com.example.musicapp.audio.director.StageDirector
import com.example.musicapp.audio.director.StageScore
import com.example.musicapp.audio.director.StemAnalyzer
import com.example.musicapp.audio.stems.WavStemIo
import com.example.musicapp.audio.stems.WavStemStreamReader
import com.example.musicapp.data.stems.SeparationJobStatus
import com.example.musicapp.data.stems.StemDiskCache
import com.example.musicapp.data.stems.StemSeparationScheduler
import com.example.musicapp.data.storage.AtomicFiles
import com.example.musicapp.ui.util.AudioDeviceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Owns the sound settings and feeds them, tuned to the current output, to the player's
 * [CinematicAudioProcessor]. Settings persist across restarts.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class SoundEngine private constructor(private val context: Context) {
    data class Output(val kind: OutputKind, val name: String)

    private val prefs = context.getSharedPreferences("sound_engine", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val prettyJson = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var activeTrackId: String = ""
    @Volatile private var activeTitle: String = ""
    @Volatile private var activeArtist: String = ""
    @Volatile private var activePositionMs: Long = 0L
    @Volatile private var activeScore: StageScore? = null
    @Volatile private var loadedStemTrackId: String = ""
    private var stemLoadJob: Job? = null

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<SoundSettings> = _settings.asStateFlow()

    private val _output = MutableStateFlow(detectOutput())
    val output: StateFlow<Output> = _output.asStateFlow()

    private val _signalInfo = MutableStateFlow(AudioSignalInfo())
    val signalInfo: StateFlow<AudioSignalInfo> = _signalInfo.asStateFlow()

    private val _spatialStage = MutableStateFlow(SpatialStageSnapshot())
    val spatialStage: StateFlow<SpatialStageSnapshot> = _spatialStage.asStateFlow()

    /** Processor of the live player; replaced when the playback service restarts. */
    @Volatile
    private var processor: CinematicAudioProcessor? = null

    init {
        // The device picker knows the real media route (including a device the user pinned).
        AudioDeviceManager.getInstance(context).onRouteChanged = { refreshOutput() }
        // Listen for background HT-Demucs jobs completing while a track is actively streaming stereo.
        ioScope.launch {
            StemSeparationScheduler.statuses.collect { map ->
                val tid = activeTrackId
                if (tid.isNotEmpty() && tid != loadedStemTrackId && map[tid] is SeparationJobStatus.Ready) {
                    scheduleLoadStemsForTrack(tid, activeTitle, activeArtist, activePositionMs, midTrack = true)
                }
            }
        }
    }

    fun newProcessor(): CinematicAudioProcessor = CinematicAudioProcessor(
        onFormatChanged = { info -> _signalInfo.value = info },
        onSpatialTelemetry = { snap -> _spatialStage.value = snap }
    ).also {
        processor = it
        push()
    }

    fun selectMode(mode: SoundMode) {
        val adaptive = _settings.value.adaptive
        update(if (mode == SoundMode.CUSTOM) _settings.value.copy(mode = SoundMode.CUSTOM) else SoundSettings.preset(mode).copy(adaptive = adaptive && mode != SoundMode.STUDIO))
    }

    /** Applies a slider change; any manual tweak turns the mode into Custom. */
    fun tweak(change: (SoundSettings) -> SoundSettings) {
        update(change(_settings.value).copy(mode = SoundMode.CUSTOM))
    }

    fun update(settings: SoundSettings) {
        _settings.value = settings
        prefs.edit().putString(KEY, json.encodeToString(SoundSettings.serializer(), settings)).apply()
        push()
    }

    fun refreshOutput() {
        _output.value = detectOutput()
        push()
    }

    fun onTrackChanged(
        trackKey: String,
        trackId: String = "",
        title: String = "",
        artist: String = "",
        initialPosMs: Long = 0L
    ) {
        val idChanged = trackId != activeTrackId
        activeTrackId = trackId
        activeTitle = title
        activeArtist = artist
        activePositionMs = initialPosMs
        if (idChanged) {
            activeScore = null
            loadedStemTrackId = ""
        }
        processor?.setTrackKey(trackKey, trackId, initialPosMs)
        if (trackId.isNotEmpty()) {
            if (loadedStemTrackId != trackId) {
                scheduleLoadStemsForTrack(trackId, title, artist, initialPosMs, midTrack = false)
            }
        } else {
            processor?.detachStemSession()
        }
    }

    fun updatePlaybackPosition(posMs: Long) {
        if (posMs >= 0L) activePositionMs = posMs
    }

    fun onPlaybackSeek(trackId: String, newPosMs: Long) {
        if (trackId.isNotEmpty() && trackId == activeTrackId) {
            activePositionMs = newPosMs
            processor?.onSeek(trackId, newPosMs)
        }
    }

    fun logCurrentStageFeedback(
        rating: String,
        songId: String,
        songTitle: String,
        posMs: Long
    ): StageFeedbackEntry {
        val st = _settings.value
        val score = activeScore?.takeIf { it.trackId == songId } ?: run {
            val cache = StemDiskCache.getInstance(context)
            cache.findForTrack(songId)?.let { m ->
                val f = cache.stageScoreFile(m.cacheKey)
                if (f.exists()) runCatching { json.decodeFromString<StageScore>(f.readText()) }.getOrNull() else null
            }
        }
        val activeKeyframes = score?.let { sc ->
            sc.stemRoles.mapNotNull { role -> sc.sampleStem(role, posMs)?.let { role.key to it } }.toMap()
        }.orEmpty()
        val sectionLabel = score?.sections?.lastOrNull { it.startMs <= posMs }?.label
            ?: _spatialStage.value.stageMood.takeIf { it.isNotBlank() }
            ?: "Stereo"
        val effBypass = !st.experimentalStageBetaEnabled || st.spatialMode == com.example.musicapp.audio.director.SpatialMode.OFF
        return StageFeedbackLogger.append(
            context = context,
            songId = songId,
            songTitle = songTitle,
            trackPositionMs = posMs,
            sectionLabel = sectionLabel,
            rating = rating,
            bypass = effBypass,
            spatialMode = st.spatialMode,
            hrtfPackId = st.hrtfPackId,
            intensity = st.spatialIntensity,
            comfortCap = st.comfortCap,
            itdClampEnabled = st.itdClampEnabled,
            highFreqPhaseAlignEnabled = st.highFreqPhaseAlignEnabled,
            activeKeyframes = activeKeyframes
        ).first()
    }

    private fun scheduleLoadStemsForTrack(
        trackId: String,
        title: String,
        artist: String,
        posMs: Long,
        midTrack: Boolean
    ) {
        stemLoadJob?.cancel()
        stemLoadJob = ioScope.launch {
            val cache = StemDiskCache.getInstance(context)
            val manifest = cache.findForTrack(trackId) ?: return@launch
            val files = manifest.stemRoles.associateWith { role -> cache.stemFile(manifest.cacheKey, role) }
            if (files.values.any { !it.exists() }) return@launch

            val scoreFile = cache.stageScoreFile(manifest.cacheKey)
            val existingScore = runCatching {
                if (scoreFile.exists()) json.decodeFromString<StageScore>(scoreFile.readText()) else null
            }.getOrNull()

            val score = existingScore ?: runCatching {
                val analysis = StemAnalyzer.analyzeStreaming(
                    stemFiles = files,
                    sampleRate = manifest.sampleRate,
                    rawResidualRmsRatio = manifest.rawResidualRmsRatio
                )
                val built = StageDirector.compose(
                    trackId = trackId,
                    title = title.ifBlank { trackId },
                    artist = artist,
                    modelVersion = manifest.modelVersion,
                    analysis = analysis,
                    hrtfPackId = _settings.value.hrtfPackId
                )
                AtomicFiles.writeText(scoreFile, prettyJson.encodeToString(built))
                built
            }.getOrNull() ?: return@launch

            if (activeTrackId != trackId || loadedStemTrackId == trackId) return@launch
            activeScore = score
            val targetSr = _signalInfo.value.sampleRateHz.coerceAtLeast(44_100)
            val reader = runCatching { WavStemStreamReader(files, targetSr) }.getOrNull() ?: return@launch
            val boundaryMs = if (!midTrack) {
                posMs
            } else {
                // Crossfade from live stereo mix to neural stems cleanly at the next section boundary
                score.sections.firstOrNull { it.startMs > posMs + 300L }?.startMs ?: (posMs + 400L)
            }
            loadedStemTrackId = trackId
            processor?.attachStemSession(trackId, reader, score, boundaryMs)
        }
    }

    private fun push() {
        val st = _settings.value
        val out = _output.value
        processor?.setParams(st.effective(out.kind))
        val btNote = when (out.kind) {
            OutputKind.EARBUDS, OutputKind.HEADPHONES, OutputKind.EXTERNAL_SPEAKER, OutputKind.CAR ->
                if (out.name.contains("Bluetooth", ignoreCase = true) || out.kind == OutputKind.EARBUDS || out.kind == OutputKind.CAR) {
                    "BT A2DP synced in AudioSink + 5.8 ms FFT"
                } else "Wired/direct + 5.8 ms FFT"
            OutputKind.SPEAKER -> "Device speaker + 5.8 ms FFT"
        }
        val effMode = if (st.experimentalStageBetaEnabled) st.spatialMode else com.example.musicapp.audio.director.SpatialMode.OFF
        processor?.setSpatialConfig(
            mode = effMode,
            intensity = st.spatialIntensity,
            comfort = st.comfortCap,
            packId = st.hrtfPackId,
            conditioning = HrtfConditioningConfig(
                itdClampEnabled = st.itdClampEnabled,
                highFreqPhaseAlignEnabled = st.highFreqPhaseAlignEnabled
            ),
            routeLatencyNote = btNote,
            renderMode = st.spatialRenderMode
        )
    }

    private fun load(): SoundSettings {
        val stored = prefs.getString(KEY, null)
            ?.let { runCatching { json.decodeFromString(SoundSettings.serializer(), it) }.getOrNull() }
        if (stored != null) return stored
        val base = SoundSettings.preset(SoundMode.LOSSLESS_MASTER)
        return if (com.example.musicapp.BuildConfig.BUNDLED_MODEL) {
            base.copy(
                experimentalStageBetaEnabled = true,
                spatialMode = com.example.musicapp.audio.director.SpatialMode.FULL,
                spatialIntensity = 1.0f,
                comfortCap = true,
                hrtfPackId = com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider.PACK_MIT_KEMAR
            )
        } else {
            base
        }
    }

    private fun detectOutput(): Output {
        val active = AudioDeviceManager.getInstance(context).getActiveDevice()
        val name = active.name
        val lower = name.lowercase()
        val kind = when (active.type) {
            com.example.musicapp.ui.util.AudioDeviceType.CAR -> OutputKind.CAR
            com.example.musicapp.ui.util.AudioDeviceType.PHONE_SPEAKER -> {
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                if (outputs.any { it.type in EXTERNAL_TYPES }) OutputKind.EXTERNAL_SPEAKER else OutputKind.SPEAKER
            }
            com.example.musicapp.ui.util.AudioDeviceType.BLUETOOTH -> when {
                listOf("car", "auto", "sync", "uconnect", "mylink", "hands-free", "carplay").any { lower.contains(it) } -> OutputKind.CAR
                listOf("buds", "airpod", "earbud", "tws", "freebuds", "nothing ear", "ear (", "liberty", "elite").any { lower.contains(it) } -> OutputKind.EARBUDS
                listOf("speaker", "soundbar", "boom", "flip", "charge", "soundlink", "home", "echo", "nest").any { lower.contains(it) } -> OutputKind.EXTERNAL_SPEAKER
                else -> OutputKind.HEADPHONES
            }
            else -> OutputKind.HEADPHONES
        }
        return Output(kind, name)
    }

    companion object {
        private const val KEY = "settings"
        private val EXTERNAL_TYPES = setOf(
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE
        )

        @Volatile
        private var instance: SoundEngine? = null

        fun get(context: Context): SoundEngine = instance ?: synchronized(this) {
            instance ?: SoundEngine(context.applicationContext).also { instance = it }
        }
    }
}
