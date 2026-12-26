package com.example.musicapp.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.example.musicapp.audio.director.HrtfConditioningConfig
import com.example.musicapp.audio.director.PerceptualConfig
import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.director.SpatialRenderMode
import com.example.musicapp.audio.director.StageScore
import com.example.musicapp.audio.hrtf.BinauralStreamAdapter
import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.audio.stems.WavStemStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Live signal path telemetry reported by [CinematicAudioProcessor]. */
data class AudioSignalInfo(
    val sampleRateHz: Int = 48000,
    val bitsPerSample: Int = 32,
    val isFloat: Boolean = true,
    val channels: Int = 2,
    val stemModeActive: Boolean = false,
    val internalLatencyMs: Float = 0f,
    val routeLatencyNote: String = ""
) {
    val label: String
        get() {
            val depth = if (isFloat) "32-bit Float" else "$bitsPerSample-bit"
            val khz = if (sampleRateHz % 1000 == 0) "${sampleRateHz / 1000} kHz" else String.format("%.1f kHz", sampleRateHz / 1000f)
            return if (stemModeActive) "$depth • $khz • 6-Stem HRTF" else "$depth • $khz"
        }
}

/** Attached cached-stem playback state for a track. */
data class ActiveStemSession(
    val trackId: String,
    val reader: WavStemStreamReader,
    val score: StageScore,
    val crossfadeAtMs: Long
)

/**
 * Runs both [CinematicDsp] (live stereo mastering / fallback) AND M2/M3 [BinauralStreamAdapter]
 * (real separated neural stems + HRTF convolution) inside ExoPlayer's audio pipeline.
 *
 * When stems for the playing track are cached (or finish separating mid-track), streams sample-
 * aligned stems via [WavStemStreamReader], equal-power crossfades from the stereo mix at the next
 * section boundary, and preserves sample-exact sync across seek, pause, skip, and gapless playback.
 */
@UnstableApi
class CinematicAudioProcessor(
    private val onFormatChanged: ((AudioSignalInfo) -> Unit)? = null,
    private val onSpatialTelemetry: ((SpatialStageSnapshot) -> Unit)? = null
) : BaseAudioProcessor() {
    private var dsp: CinematicDsp? = null
    private var binaural: BinauralStreamAdapter? = null
    private var inChannels = 2
    private var encoding = C.ENCODING_PCM_16BIT
    private var sampleRate = 48000
    private var scratch = FloatArray(0)
    private val stemChunkMap = LinkedHashMap<StemRole, FloatArray>()

    @Volatile private var params: DspParams = DspParams.BYPASS
    @Volatile private var spatialMode: SpatialMode = SpatialMode.OFF
    @Volatile private var spatialRenderMode: SpatialRenderMode = SpatialRenderMode.MIX_PRESERVING_DELTA
    @Volatile private var spatialIntensity: Float = 1.0f
    @Volatile private var comfortCap: Boolean = true
    @Volatile private var hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR
    @Volatile private var hrtfConditioning: HrtfConditioningConfig = HrtfConditioningConfig.DEFAULT
    @Volatile private var latencyNote: String = ""

    @Volatile private var currentTrackKey: String = ""
    @Volatile private var currentTrackId: String = ""
    @Volatile private var streamSamplePos: Long = 0L
    @Volatile private var lastTelemetryTimeNs: Long = 0L
    @Volatile private var loggedCrossfadeTrackId: String = ""

    private val sessionLock = Any()
    @Volatile private var activeSession: ActiveStemSession? = null

    fun setParams(p: DspParams) {
        params = p
        dsp?.setParams(p)
    }

    fun setSpatialConfig(
        mode: SpatialMode,
        intensity: Float,
        comfort: Boolean,
        packId: String,
        conditioning: HrtfConditioningConfig,
        routeLatencyNote: String,
        renderMode: SpatialRenderMode = spatialRenderMode
    ) {
        spatialMode = mode
        spatialRenderMode = renderMode
        spatialIntensity = intensity
        comfortCap = comfort
        hrtfPackId = packId
        hrtfConditioning = conditioning
        latencyNote = routeLatencyNote
        binaural?.renderer?.let { r ->
            r.mode = mode
            r.renderMode = renderMode
            r.intensity = intensity
            r.comfortCap = comfort
            r.updateHrtfConfig(packId, conditioning)
        }
    }

    fun setTrackKey(trackKey: String, trackId: String = "", initialPosMs: Long = 0L) {
        val idChanged = trackId != currentTrackId
        if (trackKey != currentTrackKey || idChanged) {
            currentTrackKey = trackKey
            currentTrackId = trackId
            streamSamplePos = (initialPosMs * sampleRate) / 1000L
            dsp?.setTrackSeed(trackKey)
            if (idChanged) {
                detachStemSession()
            }
        }
    }

    fun onSeek(trackId: String, newPosMs: Long) {
        if (trackId.isNotEmpty() && trackId == currentTrackId) {
            streamSamplePos = (newPosMs * sampleRate) / 1000L
            binaural?.reset(clearCrossfade = false)
        }
    }

    fun attachStemSession(trackId: String, reader: WavStemStreamReader, score: StageScore, boundaryMs: Long) {
        if (trackId != currentTrackId) {
            runCatching { reader.close() }
            return
        }
        val old: ActiveStemSession?
        synchronized(sessionLock) {
            old = activeSession
            activeSession = ActiveStemSession(trackId, reader, score, boundaryMs)
            loggedCrossfadeTrackId = ""
            binaural?.scheduleStemActivation(enable = true, boundaryMs = boundaryMs)
        }
        android.util.Log.i("RivaraAudioXfade", "Attached 6-stem session for track=$trackId crossfadeBoundaryMs=$boundaryMs")
        if (old != null && old.reader !== reader) {
            runCatching { old.reader.close() }
        }
    }

    fun detachStemSession() {
        val old: ActiveStemSession?
        synchronized(sessionLock) {
            old = activeSession
            activeSession = null
            binaural?.reset(clearCrossfade = true)
        }
        if (old != null) {
            runCatching { old.reader.close() }
        }
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val bytes = bytesPerSample(inputAudioFormat.encoding) ?: return AudioProcessor.AudioFormat.NOT_SET
        if (inputAudioFormat.channelCount !in 1..2) return AudioProcessor.AudioFormat.NOT_SET
        inChannels = inputAudioFormat.channelCount
        encoding = inputAudioFormat.encoding
        sampleRate = inputAudioFormat.sampleRate

        val engine = dsp?.takeIf { it.sampleRate == sampleRate }
            ?: CinematicDsp(sampleRate, onSpatialTelemetry).also {
                if (currentTrackKey.isNotEmpty()) it.setTrackSeed(currentTrackKey)
            }
        engine.setParams(params)
        dsp = engine

        val bin = if (spatialMode != SpatialMode.OFF) {
            (binaural?.takeIf { it.sampleRate == sampleRate }
                ?: BinauralStreamAdapter(sampleRate, BundledResourceHrtfProvider, hrtfPackId)).also { b ->
                b.renderer.mode = spatialMode
                b.renderer.renderMode = spatialRenderMode
                b.renderer.intensity = spatialIntensity
                b.renderer.comfortCap = comfortCap
                b.renderer.updateHrtfConfig(hrtfPackId, hrtfConditioning)
            }
        } else {
            null
        }
        binaural = bin

        val blockLatencyMs = if (bin != null) {
            (com.example.musicapp.audio.hrtf.StageBinauralRenderer.BLOCK * 1000f) / sampleRate
        } else {
            0f
        }
        onFormatChanged?.invoke(
            AudioSignalInfo(
                sampleRateHz = sampleRate,
                bitsPerSample = bytes * 8,
                isFloat = encoding == C.ENCODING_PCM_FLOAT,
                channels = inChannels,
                stemModeActive = activeSession != null && params.enabled && spatialMode != SpatialMode.OFF,
                internalLatencyMs = blockLatencyMs,
                routeLatencyNote = latencyNote
            )
        )
        return AudioProcessor.AudioFormat(sampleRate, 2, encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val engine = dsp ?: return
        val bytesPerSample = bytesPerSample(encoding) ?: return
        val frames = inputBuffer.remaining() / (bytesPerSample * inChannels)
        if (frames == 0) return
        if (scratch.size < frames * 2) scratch = FloatArray(frames * 2)
        val src = inputBuffer.order(ByteOrder.nativeOrder())
        var i = 0
        for (f in 0 until frames) {
            val l = readSample(src, encoding)
            val r = if (inChannels == 2) readSample(src, encoding) else l
            scratch[i] = l
            scratch[i + 1] = r
            i += 2
        }

        val session = activeSession
        val bin = binaural
        val stemEnabled = session != null && bin != null &&
            params.enabled && spatialMode != SpatialMode.OFF && session.trackId == currentTrackId

        if (stemEnabled && session != null && bin != null) {
            // 1. Spatial stage FIRST on raw x_orig + aligned stems (mix-preserving delta or full stem)
            session.reader.readAlignedBlock(streamSamplePos, frames, stemChunkMap)
            bin.scheduleStemActivation(enable = true, boundaryMs = session.crossfadeAtMs)
            val tel = bin.processChunk(
                dryStereoIn = scratch,
                stemsIn = stemChunkMap,
                frames = frames,
                score = session.score,
                startSamplePos = streamSamplePos,
                bypass = false
            )
            // 2. Mastering / "Lossless Master" chain (CinematicDsp) AFTER the spatial stage
            engine.process(scratch, frames, externalSpatialActive = tel.usingStems)
            if (tel.usingStems && loggedCrossfadeTrackId != currentTrackId) {
                loggedCrossfadeTrackId = currentTrackId
                val curMs = (streamSamplePos * 1000L) / sampleRate.coerceAtLeast(1)
                android.util.Log.i(
                    "RivaraAudioXfade",
                    "Crossfade to 3D active for track=$currentTrackId at=${curMs}ms section=${tel.activeSectionLabel}"
                )
            }
            val nowNs = System.nanoTime()
            if (nowNs - lastTelemetryTimeNs >= 125_000_000L) {
                lastTelemetryTimeNs = nowNs
                val roleStates = tel.keyframes.map { (role, kf) ->
                    val roleId = when (role) {
                        StemRole.VOCALS -> "vocal"
                        StemRole.DRUMS -> "drums"
                        StemRole.BASS -> "bass"
                        StemRole.PIANO, StemRole.GUITAR -> "instA"
                        StemRole.OTHER -> "instB"
                    }
                    StemSpatialState(
                        id = roleId,
                        label = role.displayName,
                        azimuthDeg = kf.azimuthDeg,
                        elevationDeg = kf.elevationDeg,
                        distance = kf.distance,
                        energy = if (kf.active) 0.72f else 0.1f,
                        intensityGain = Math.pow(10.0, kf.gainTrimDb / 20.0).toFloat()
                    )
                }
                onSpatialTelemetry?.invoke(
                    SpatialStageSnapshot(
                        active = true,
                        peakIntensity = (tel.crossfadeProgress * if (tel.movingCount > 0) 0.9f else 0.55f),
                        stageMood = tel.activeSectionLabel.ifBlank { if (tel.usingStems) "6-Stem Stage" else "Stereo -> Stems queued" },
                        stems = if (roleStates.isNotEmpty()) roleStates else SpatialStageSnapshot.DEFAULT_STEMS,
                        usingCachedStems = tel.usingStems,
                        movingStemCount = tel.movingCount,
                        movingBudgetMax = PerceptualConfig.MAX_SIMULTANEOUS_MOVERS,
                        crossfadeProgress = tel.crossfadeProgress,
                        confidence = tel.confidence,
                        lowConfidenceReason = tel.lowConfidenceReason,
                        latencyReport = latencyNote.ifBlank { "${String.format("%.1f", (com.example.musicapp.audio.hrtf.StageBinauralRenderer.BLOCK * 1000f) / sampleRate)} ms FFT block · ${String.format("%.2f", tel.averageBlockCpuMs)} ms/blk" }
                    )
                )
            }
        } else {
            if (bin != null && activeSession == null) {
                bin.scheduleStemActivation(enable = false, boundaryMs = -1L)
            }
            engine.process(scratch, frames)
        }

        streamSamplePos += frames
        val out = replaceOutputBuffer(frames * 2 * bytesPerSample)
        for (s in 0 until frames * 2) {
            writeSample(out, encoding, scratch[s])
        }
        out.flip()
    }

    private fun bytesPerSample(enc: Int): Int? = when (enc) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> null
    }

    private fun readSample(buffer: ByteBuffer, enc: Int): Float = when (enc) {
        C.ENCODING_PCM_FLOAT -> buffer.float
        C.ENCODING_PCM_32BIT -> buffer.int / 2147483648f
        C.ENCODING_PCM_24BIT -> {
            val b0 = buffer.get().toInt() and 0xFF
            val b1 = buffer.get().toInt() and 0xFF
            val b2 = buffer.get().toInt()
            val sample24 = (b2 shl 16) or (b1 shl 8) or b0
            sample24 / 8388608f
        }
        else -> buffer.short / 32768f
    }

    private fun writeSample(out: ByteBuffer, enc: Int, sample: Float) {
        when (enc) {
            C.ENCODING_PCM_FLOAT -> out.putFloat(sample)
            C.ENCODING_PCM_32BIT -> out.putInt((sample.coerceIn(-1f, 1f) * 2147483647.0).toInt())
            C.ENCODING_PCM_24BIT -> {
                val v = (sample.coerceIn(-1f, 1f) * 8388607f).toInt()
                out.put((v and 0xFF).toByte())
                out.put(((v shr 8) and 0xFF).toByte())
                out.put(((v shr 16) and 0xFF).toByte())
            }
            else -> out.putShort((sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
    }

    override fun onFlush() {
        dsp?.reset()
        binaural?.reset(clearCrossfade = false)
    }

    override fun onReset() {
        dsp = null
        binaural = null
        detachStemSession()
        scratch = FloatArray(0)
        stemChunkMap.clear()
    }
}
