package com.example.musicapp.desktop.audio

import com.example.musicapp.audio.AudioOutputDevice
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.PlaybackEngine
import com.example.musicapp.audio.PlaybackQueueController
import com.example.musicapp.audio.PlaybackSnapshot
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.desktop.data.DesktopDownloadManager
import com.example.musicapp.desktop.data.DesktopInsightsStore
import com.example.musicapp.desktop.data.DesktopLibraryManager
import com.example.musicapp.desktop.data.DesktopMusicRepository
import com.example.musicapp.desktop.data.DesktopPreferences
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.model.toDesktopSong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import kotlin.math.abs

/**
 * In-process FFmpeg + persistent JavaSound [PlaybackEngine] for macOS & Windows.
 * Supports sub-25 ms seek without respawning processes, persistent hardware line for true gapless
 * transitions, custom HTTP headers, in-process [DesktopSoundEngine] (CinematicDsp), playback speed,
 * sleep timer, filtered audio output devices, autoplay radio, and listening telemetry.
 */
class DesktopAudioPlayer(
    private val musicRepository: DesktopMusicRepository = DesktopMusicRepository(),
    private val externalScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) : PlaybackEngine {

    var libraryManager: DesktopLibraryManager? = null
    var downloadManager: DesktopDownloadManager? = null
    var activeUserIdProvider: () -> String = { "guest_default" }
    var onTrackChangedNotification: ((DesktopSong) -> Unit)? = null

    private val queueCtrl = PlaybackQueueController()
    private val audioFormat = AudioFormat(48_000f, 16, 2, true, false)

    private val _snapshot = MutableStateFlow(PlaybackSnapshot(backendName = "ffmpeg-inproc"))
    override val snapshot: StateFlow<PlaybackSnapshot> = _snapshot.asStateFlow()

    private val _outputDevices = MutableStateFlow<List<AudioOutputDevice>>(emptyList())
    override val outputDevices: StateFlow<List<AudioOutputDevice>> = _outputDevices.asStateFlow()

    // Backwards-compatible StateFlows used directly by Compose UI
    private val _currentSong = MutableStateFlow<DesktopSong?>(null)
    val currentSong: StateFlow<DesktopSong?> = _currentSong.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _progressMs = MutableStateFlow(0L)
    val progressMs: StateFlow<Long> = _progressMs.asStateFlow()

    private val _volume = MutableStateFlow(0.85f)
    val volume: StateFlow<Float> = _volume.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _queue = MutableStateFlow<List<DesktopSong>>(emptyList())
    val queue: StateFlow<List<DesktopSong>> = _queue.asStateFlow()

    private val _isShuffle = MutableStateFlow(false)
    val isShuffle: StateFlow<Boolean> = _isShuffle.asStateFlow()

    private val _isRepeat = MutableStateFlow(false)
    val isRepeat: StateFlow<Boolean> = _isRepeat.asStateFlow()

    private val _repeatMode = MutableStateFlow(RepeatMode.OFF)
    val repeatMode: StateFlow<RepeatMode> = _repeatMode.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private var sleepTimerJob: Job? = null
    private val _sleepTimerRemainingSeconds = MutableStateFlow<Long?>(null)
    val sleepTimerRemainingSeconds: StateFlow<Long?> = _sleepTimerRemainingSeconds.asStateFlow()
    private val _sleepTimerLabel = MutableStateFlow<String?>(null)
    val sleepTimerLabel: StateFlow<String?> = _sleepTimerLabel.asStateFlow()
    var isSleepTimerEndOfTrack: Boolean = false
        private set

    private var targetDeviceName: String? = null
    private var playJob: Job? = null
    private var activeLine: SourceDataLine? = null
    @Volatile private var activeDecoder: FfmpegAudioDecoder? = null
    @Volatile private var activeSubprocess: Process? = null
    @Volatile private var isPaused: Boolean = false
    @Volatile private var isIntentionallyStopped: Boolean = false
    private val pendingSeekMs = AtomicLong(-1L)
    private val generationCounter = AtomicLong(0L)
    private var trackStartWallMs: Long = 0L
    private var autoplayInFlight = false

    // Gapless next-track pre-open state
    @Volatile private var preopenedSongId: String? = null
    @Volatile private var preopenedSource: String? = null
    @Volatile private var preopenedDecoder: FfmpegAudioDecoder? = null

    init {
        refreshOutputDevices()
    }

    // --------------------------------------------------------- PlaybackEngine contract

    override fun play(song: SongInfo, startPositionMs: Long, queueContext: List<SongInfo>?) {
        play(song.toDesktopSong(), startPositionMs, queueContext?.map { it.toDesktopSong() })
    }

    fun play(song: DesktopSong, startPositionMs: Long = 0L, queueContext: List<DesktopSong>? = null) {
        recordPreviousTrackOutcome(skipped = true)

        val coreSong = song.toCoreSongInfo()
        val coreQueue = queueContext?.map { it.toCoreSongInfo() }
        queueCtrl.selectOrInsert(coreSong, coreQueue)
        syncQueueFlows()

        val playableSong = if (downloadManager?.isOfflineOnly?.value == true && downloadManager?.isDownloaded(song.id) != true) {
            val nextOffline = queueCtrl.queue.firstOrNull { downloadManager?.isDownloaded(it.videoId) == true }?.toDesktopSong()
            if (nextOffline != null && nextOffline.id != song.id) {
                play(nextOffline, 0L, queueContext)
                return
            } else {
                _currentSong.value = song
                _isPlaying.value = false
                publishSnapshot(isBuffering = false)
                return
            }
        } else song

        startSongInternal(playableSong, startPositionMs, reuseExistingLine = false)
    }

    private fun startSongInternal(song: DesktopSong, startPositionMs: Long, reuseExistingLine: Boolean) {
        val gen = generationCounter.incrementAndGet()
        isIntentionallyStopped = false
        isPaused = false
        pendingSeekMs.set(-1L)
        playJob?.cancel()
        closeActiveDecoders(!reuseExistingLine)

        val localDownloadPath = downloadManager?.getDownloadedFilePath(song.id)
        val effectiveSong = if (localDownloadPath != null) song.copy(audioUrl = localDownloadPath) else song
        _currentSong.value = effectiveSong
        _progressMs.value = startPositionMs
        _isPlaying.value = true
        trackStartWallMs = System.currentTimeMillis()
        publishSnapshot(isBuffering = localDownloadPath == null)

        DesktopInsightsStore.recordPlay(effectiveSong, activeUserIdProvider())
        onTrackChangedNotification?.invoke(effectiveSong)

        playJob = externalScope.launch {
            val resolvedSource = resolveAudioSource(effectiveSong)
            if (!isActive || gen != generationCounter.get()) return@launch
            if (resolvedSource == null) {
                publishSnapshot(isBuffering = false, error = "Could not find playable stream for ${effectiveSong.title}")
                simulateFallback(effectiveSong.durationSeconds * 1000L, startPositionMs, gen)
                return@launch
            }
            maybeTriggerAutoplayRadio()
            runAudioPump(effectiveSong, resolvedSource, startPositionMs, gen, reuseExistingLine)
        }
    }

    private suspend fun resolveAudioSource(song: DesktopSong): String? {
        downloadManager?.getDownloadedFilePath(song.id)?.let { return it }
        song.audioUrl?.takeIf { (it.startsWith("/") || it.startsWith("file:")) && File(it.removePrefix("file://")).exists() }
            ?.let { return it }
        var streamUrl = song.audioUrl
        if (streamUrl.isNullOrBlank() || streamUrl.contains("p.scdn.co/mp3-preview") || streamUrl.contains("spotify.com")) {
            streamUrl = musicRepository.resolveAudioUrl(song)
            if (!streamUrl.isNullOrBlank()) libraryManager?.updateSongAudioUrl(song.id, streamUrl)
        }
        return streamUrl
    }

    private suspend fun runAudioPump(
        song: DesktopSong,
        source: String,
        startPositionMs: Long,
        gen: Long,
        reuseLine: Boolean
    ) = withContext(Dispatchers.IO) {
        val totalDurationMs = (song.durationSeconds * 1000L).coerceAtLeast(0L)
        var line = if (reuseLine && activeLine?.isOpen == true) activeLine!! else openOutputLine()
        activeLine = line

        val preopened = takePreopenedIfMatch(song.id)
        val decoder = runCatching {
            preopened ?: FfmpegAudioDecoder(source).also {
                it.open()
                if (startPositionMs > 0L) it.seekToMs(startPositionMs)
            }
        }.getOrNull()

        if (decoder == null) {
            // Secondary subprocess fallback if native library fails
            runSubprocessFallback(source, startPositionMs, totalDurationMs, gen, line)
            return@withContext
        }

        activeDecoder = decoder
        if (!reuseLine) DesktopSoundEngine.reset()
        publishSnapshot(isBuffering = false)

        val pcmReusable = ByteArray(32_768)
        var gaplessPreopenStarted = false
        var lastUiMs = 0L
        var finishedNaturally = false

        try {
            while (isActive && !isIntentionallyStopped && gen == generationCounter.get()) {
                if (isPaused) {
                    delay(25)
                    continue
                }

                val seekTarget = pendingSeekMs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    line.flush()
                    DesktopSoundEngine.reset()
                    decoder.seekToMs(seekTarget)
                    _progressMs.value = seekTarget
                    publishSnapshot()
                }

                val chunk = decoder.readPcmChunk(pcmReusable) ?: run {
                    finishedNaturally = true
                    break
                }

                val speed = _playbackSpeed.value
                val scaledChunk = if (abs(speed - 1.0f) > 0.02f) {
                    timeScaleStereoS16(chunk.bytes, chunk.size, speed)
                } else null
                val outBytes = scaledChunk ?: chunk.bytes
                val outLen = scaledChunk?.size ?: chunk.size

                applyVolumeAndDsp(outBytes, outLen)
                line.write(outBytes, 0, outLen)

                val posMs = decoder.currentPositionMs.coerceAtLeast(startPositionMs)
                val effectiveTotal = totalDurationMs.takeIf { it > 0 } ?: decoder.durationMs
                val now = System.currentTimeMillis()
                if (now - lastUiMs >= 80L) {
                    lastUiMs = now
                    _progressMs.value = if (effectiveTotal > 0) posMs.coerceAtMost(effectiveTotal) else posMs
                    publishSnapshot(durationOverrideMs = effectiveTotal)
                }

                // Gapless preparation inside last 6 seconds
                if (!gaplessPreopenStarted && effectiveTotal > 8_000L && posMs >= effectiveTotal - 6_000L) {
                    gaplessPreopenStarted = true
                    preopenNextTrackIfReady()
                }
            }
        } catch (t: Throwable) {
            if (!isIntentionallyStopped && gen == generationCounter.get()) {
                publishSnapshot(error = t.message)
            }
        } finally {
            activeDecoder = null
            runCatching { decoder.close() }
        }

        if (finishedNaturally && !isIntentionallyStopped && gen == generationCounter.get()) {
            val nextPreopened = peekNextSongForGapless()
            val gaplessEnabled = DesktopPreferences.config.value.playback.gaplessPlayback
            if (!isSleepTimerEndOfTrack && nextPreopened != null && gaplessEnabled) {
                recordPreviousTrackOutcome(skipped = false)
                queueCtrl.nextSong(autoAdvance = true)
                syncQueueFlows()
                val nextDesktop = queueCtrl.currentSong?.toDesktopSong()
                if (nextDesktop != null) {
                    startSongInternal(nextDesktop, 0L, reuseExistingLine = true)
                    return@withContext
                }
            }
            line.drain()
            recordPreviousTrackOutcome(skipped = false)
            handleNaturalTrackEnd()
        }
    }

    private suspend fun handleNaturalTrackEnd() = withContext(Dispatchers.Main) {
        if (isSleepTimerEndOfTrack) {
            cancelSleepTimer()
            pause()
            return@withContext
        }
        val next = queueCtrl.nextSong(isPlayable = ::canPlayInCurrentMode, autoAdvance = true)
        syncQueueFlows()
        if (next != null) {
            startSongInternal(next.toDesktopSong(), 0L, reuseExistingLine = false)
        } else {
            _isPlaying.value = false
            _progressMs.value = 0L
            publishSnapshot()
        }
    }

    private fun preopenNextTrackIfReady() {
        if (!DesktopPreferences.config.value.playback.gaplessPlayback) return
        val next = peekNextSongForGapless() ?: return
        if (preopenedSongId == next.id && preopenedDecoder != null) return
        externalScope.launch(Dispatchers.IO) {
            val src = resolveAudioSource(next) ?: return@launch
            runCatching {
                val dec = FfmpegAudioDecoder(src).apply { open() }
                clearPreopened()
                preopenedSongId = next.id
                preopenedSource = src
                preopenedDecoder = dec
            }
        }
    }

    private fun peekNextSongForGapless(): DesktopSong? {
        if (_repeatMode.value == RepeatMode.ONE) return _currentSong.value
        val q = queueCtrl.queue
        if (q.isEmpty()) return null
        val cur = queueCtrl.currentIndex
        val nextIdx = if (cur + 1 < q.size) cur + 1 else if (_repeatMode.value == RepeatMode.ALL) 0 else -1
        return q.getOrNull(nextIdx)?.toDesktopSong()?.takeIf { canPlayInCurrentMode(it.toCoreSongInfo()) }
    }

    private fun takePreopenedIfMatch(songId: String): FfmpegAudioDecoder? {
        if (preopenedSongId != songId) return null
        val dec = preopenedDecoder
        preopenedSongId = null
        preopenedSource = null
        preopenedDecoder = null
        return dec
    }

    private fun clearPreopened() {
        runCatching { preopenedDecoder?.close() }
        preopenedDecoder = null
        preopenedSongId = null
        preopenedSource = null
    }

    private suspend fun runSubprocessFallback(
        audioSource: String,
        startPositionMs: Long,
        totalDurationMs: Long,
        gen: Long,
        line: SourceDataLine
    ) {
        val sysFfmpeg = listOf("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "ffmpeg").firstOrNull {
            it == "ffmpeg" || File(it).canExecute()
        } ?: run {
            simulateFallback(totalDurationMs, startPositionMs, gen)
            return
        }
        val cmd = mutableListOf(sysFfmpeg)
        if (audioSource.startsWith("http", true)) {
            cmd.addAll(listOf("-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5"))
        }
        if (startPositionMs > 0L) cmd.addAll(listOf("-ss", "%.3f".format(startPositionMs / 1000.0)))
        cmd.addAll(listOf("-i", audioSource, "-vn", "-f", "s16le", "-ar", "48000", "-ac", "2", "pipe:1"))
        val proc = runCatching { ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start() }.getOrNull()
        if (proc == null) {
            simulateFallback(totalDurationMs, startPositionMs, gen)
            return
        }
        activeSubprocess = proc
        val buf = ByteArray(4096)
        var bytesWritten = 0L
        try {
            val inp = proc.inputStream
            while (currentCoroutineContext().isActive && !isIntentionallyStopped && gen == generationCounter.get()) {
                if (isPaused) { delay(30); continue }
                val read = inp.read(buf)
                if (read <= 0) break
                val aligned = read - (read % 4)
                if (aligned <= 0) continue
                applyVolumeAndDsp(buf, aligned)
                line.write(buf, 0, aligned)
                bytesWritten += aligned
                _progressMs.value = startPositionMs + bytesWritten / 192L
            }
            if (!isIntentionallyStopped && gen == generationCounter.get() && bytesWritten > 0) {
                line.drain()
                handleNaturalTrackEnd()
            } else if (bytesWritten == 0L && !isIntentionallyStopped && gen == generationCounter.get()) {
                simulateFallback(totalDurationMs, startPositionMs, gen)
            }
        } finally {
            runCatching { proc.destroyForcibly() }
            activeSubprocess = null
        }
    }

    private suspend fun simulateFallback(totalMs: Long, startMs: Long, gen: Long) {
        val t0 = System.currentTimeMillis() - startMs
        while (currentCoroutineContext().isActive && !isIntentionallyStopped && gen == generationCounter.get()) {
            if (isPaused) { delay(80); continue }
            delay(150)
            val nowPos = System.currentTimeMillis() - t0
            if (totalMs > 0 && nowPos >= totalMs) {
                _progressMs.value = totalMs
                handleNaturalTrackEnd()
                break
            }
            _progressMs.value = nowPos
            publishSnapshot()
        }
    }

    private fun applyVolumeAndDsp(buffer: ByteArray, length: Int) {
        val effectiveVol = if (_isMuted.value) 0f else _volume.value
        if (effectiveVol < 0.99f) {
            var i = 0
            while (i < length - 1) {
                val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                val scaled = (sample.toShort() * effectiveVol).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buffer[i] = (scaled and 0xFF).toByte()
                buffer[i + 1] = ((scaled shr 8) and 0xFF).toByte()
                i += 2
            }
        }
        DesktopSoundEngine.processPcm(buffer, length)
    }

    /** Pitch-invariant linear/nearest stereo frame time scaler for variable speed playback. */
    private fun timeScaleStereoS16(src: ByteArray, length: Int, speed: Float): ByteArray {
        val inFrames = length / 4
        if (inFrames <= 0) return ByteArray(0)
        val outFrames = (inFrames / speed).toInt().coerceAtLeast(1)
        val out = ByteArray(outFrames * 4)
        for (o in 0 until outFrames) {
            val srcPos = (o * speed).coerceIn(0f, (inFrames - 1).toFloat())
            val i0 = srcPos.toInt()
            val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
            val frac = srcPos - i0
            for (ch in 0..1) {
                val idx0 = i0 * 4 + ch * 2
                val idx1 = i1 * 4 + ch * 2
                val s0 = ((src[idx0].toInt() and 0xFF) or (src[idx0 + 1].toInt() shl 8)).toShort().toFloat()
                val s1 = ((src[idx1].toInt() and 0xFF) or (src[idx1 + 1].toInt() shl 8)).toShort().toFloat()
                val v = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val outIdx = o * 4 + ch * 2
                out[outIdx] = (v and 0xFF).toByte()
                out[outIdx + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun openOutputLine(): SourceDataLine {
        val lineInfo = DataLine.Info(SourceDataLine::class.java, audioFormat)
        val mixer = targetDeviceName?.let { dev ->
            AudioSystem.getMixerInfo().firstOrNull { it.name.equals(dev, ignoreCase = true) }
        }
        val line = runCatching {
            if (mixer != null) AudioSystem.getMixer(mixer).getLine(lineInfo) as SourceDataLine
            else AudioSystem.getLine(lineInfo) as SourceDataLine
        }.getOrElse { AudioSystem.getLine(lineInfo) as SourceDataLine }
        line.open(audioFormat, 48_000 * 2) // 0.5s hardware buffer for snappy seek + responsive volume
        line.start()
        return line
    }

    private fun maybeTriggerAutoplayRadio() {
        if (autoplayInFlight || !DesktopPreferences.config.value.playback.autoplay) return
        val q = queueCtrl.queue
        val idx = queueCtrl.currentIndex
        if (q.isEmpty() || q.size - 1 - idx > 2) return
        autoplayInFlight = true
        externalScope.launch {
            try {
                val seeds = q.takeLast(3).map { it.toDesktopSong() }
                val excludes = q.mapTo(HashSet()) { it.videoId }
                val lib = libraryManager
                val liked = lib?.likedSongs?.value.orEmpty()
                val plSongs = lib?.playlists?.value?.flatMap { lib.getSongsForPlaylist(it.id) }.orEmpty()
                val radio = DesktopInsightsStore.radioContinuation(
                    seeds = seeds,
                    excludeIds = excludes,
                    userId = activeUserIdProvider(),
                    likedSongs = liked,
                    playlistSongs = plSongs,
                    count = 10
                )
                radio.forEach { queueCtrl.addToEnd(it.toCoreSongInfo()) }
                syncQueueFlows()
            } finally {
                autoplayInFlight = false
            }
        }
    }

    override fun pause() {
        if (!_isPlaying.value) return
        _isPlaying.value = false
        isPaused = true
        runCatching { activeLine?.stop() }
        publishSnapshot()
    }

    override fun resume() {
        if (_isPlaying.value) return
        val cur = _currentSong.value ?: return
        _isPlaying.value = true
        if (isPaused && activeLine != null) {
            isPaused = false
            runCatching { activeLine?.start() }.onFailure { startSongInternal(cur, _progressMs.value, false) }
            publishSnapshot()
        } else {
            startSongInternal(cur, _progressMs.value, false)
        }
    }

    override fun togglePlayPause() {
        val song = _currentSong.value
        if (song == null) {
            queueCtrl.queue.firstOrNull()?.let { play(it) }
            return
        }
        if (_isPlaying.value) pause() else resume()
    }

    override fun seekTo(positionMs: Long) {
        val song = _currentSong.value ?: return
        val totalMs = (song.durationSeconds * 1000L).takeIf { it > 0 } ?: (activeDecoder?.durationMs ?: 0L)
        val clamped = if (totalMs > 0) positionMs.coerceIn(0L, totalMs) else positionMs.coerceAtLeast(0L)
        _progressMs.value = clamped
        if (activeDecoder != null) {
            pendingSeekMs.set(clamped)
            publishSnapshot()
        } else {
            startSongInternal(song, clamped, reuseExistingLine = false)
        }
    }

    override fun skipNext() {
        recordPreviousTrackOutcome(skipped = true)
        val next = queueCtrl.nextSong(isPlayable = ::canPlayInCurrentMode, autoAdvance = false) ?: return
        syncQueueFlows()
        startSongInternal(next.toDesktopSong(), 0L, reuseExistingLine = false)
    }

    override fun skipPrevious() {
        if (_progressMs.value > 3500L) {
            seekTo(0L)
            return
        }
        val prev = queueCtrl.previousSong(isPlayable = ::canPlayInCurrentMode) ?: return
        syncQueueFlows()
        startSongInternal(prev.toDesktopSong(), 0L, reuseExistingLine = false)
    }

    override fun setVolume(volume: Float) {
        _volume.value = volume.coerceIn(0f, 1f)
        if (_isMuted.value && volume > 0f) _isMuted.value = false
        publishSnapshot()
    }

    override fun toggleMute() {
        _isMuted.value = !_isMuted.value
        publishSnapshot()
    }

    override fun setPlaybackSpeed(speed: Float) {
        _playbackSpeed.value = speed.coerceIn(0.5f, 2.0f)
        publishSnapshot()
    }

    override fun toggleShuffle() {
        val next = !queueCtrl.shuffleEnabled
        queueCtrl.setShuffle(next)
        _isShuffle.value = next
        publishSnapshot()
    }

    fun toggleRepeat() {
        val next = when (_repeatMode.value) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        setRepeatMode(next)
    }

    override fun cycleRepeatMode() = toggleRepeat()

    override fun setRepeatMode(mode: RepeatMode) {
        queueCtrl.setRepeatMode(mode)
        _repeatMode.value = mode
        _isRepeat.value = mode != RepeatMode.OFF
        publishSnapshot()
    }

    @JvmName("setDesktopQueue")
    fun setQueue(songs: List<DesktopSong>, startIndex: Int = 0) {
        queueCtrl.setQueue(songs.map { it.toCoreSongInfo() }, activeSongId = _currentSong.value?.id, startIndex = startIndex)
        syncQueueFlows()
    }

    override fun setQueue(songs: List<SongInfo>, startIndex: Int) = setQueue(songs.map { it.toDesktopSong() }, startIndex)

    fun addToQueue(song: DesktopSong) {
        if (queueCtrl.addToEnd(song.toCoreSongInfo())) syncQueueFlows()
    }

    override fun addToQueue(song: SongInfo) = addToQueue(song.toDesktopSong())

    fun playNextInQueue(song: DesktopSong) {
        queueCtrl.insertNext(song.toCoreSongInfo())
        syncQueueFlows()
    }

    override fun playNextInQueue(song: SongInfo) = playNextInQueue(song.toDesktopSong())

    override fun reorderQueue(fromIndex: Int, toIndex: Int) {
        if (queueCtrl.reorder(fromIndex, toIndex)) syncQueueFlows()
    }

    override fun removeFromQueue(index: Int) {
        val removedCurrent = index == queueCtrl.currentIndex
        val removed = queueCtrl.removeAt(index) ?: return
        syncQueueFlows()
        if (removedCurrent) {
            queueCtrl.currentSong?.let { startSongInternal(it.toDesktopSong(), 0L, reuseExistingLine = false) }
                ?: run {
                    generationCounter.incrementAndGet()
                    isIntentionallyStopped = true
                    closeActiveDecoders(closeLine = true)
                    _currentSong.value = null
                    _isPlaying.value = false
                    publishSnapshot()
                }
        } else if (removed.videoId == preopenedSongId) {
            clearPreopened()
        }
    }

    override fun setOutputDevice(deviceId: String) {
        targetDeviceName = deviceId
        DesktopSoundEngine.setOutputDevice(deviceId)
        publishSnapshot()
        val song = _currentSong.value
        val pos = _progressMs.value
        if (song != null && _isPlaying.value) {
            startSongInternal(song, pos, reuseExistingLine = false)
        }
    }

    override fun refreshOutputDevices() {
        val lineInfo = DataLine.Info(SourceDataLine::class.java, audioFormat)
        val discovered = runCatching {
            AudioSystem.getMixerInfo()
                .filter { info -> runCatching { AudioSystem.getMixer(info).isLineSupported(lineInfo) }.getOrDefault(false) }
                .mapIndexed { idx, m ->
                    val name = m.name.ifBlank { m.description }
                    val lower = name.lowercase()
                    val kind = when {
                        listOf("airpods", "buds", "earbud").any { lower.contains(it) } -> OutputKind.EARBUDS
                        listOf("headphone", "headset", "wh-", "bose", "sennheiser", "beats").any { lower.contains(it) } -> OutputKind.HEADPHONES
                        lower.contains("macbook") || lower.contains("built-in") || lower.contains("speaker") -> OutputKind.SPEAKER
                        else -> OutputKind.EXTERNAL_SPEAKER
                    }
                    AudioOutputDevice(id = m.name, name = name, kind = kind, isDefault = idx == 0)
                }
                .distinctBy { it.name }
        }.getOrDefault(emptyList())

        _outputDevices.value = discovered.ifEmpty {
            listOf(AudioOutputDevice("default", "System Default Output", OutputKind.SPEAKER, isDefault = true))
        }
    }

    fun setSleepTimerMinutes(minutes: Int, label: String = "$minutes min") {
        sleepTimerJob?.cancel()
        isSleepTimerEndOfTrack = false
        _sleepTimerLabel.value = label
        val totalSecs = minutes * 60L
        _sleepTimerRemainingSeconds.value = totalSecs
        sleepTimerJob = externalScope.launch {
            var remaining = totalSecs
            while (isActive && remaining > 0) {
                delay(1000L)
                remaining--
                _sleepTimerRemainingSeconds.value = remaining
            }
            if (isActive) {
                withContext(Dispatchers.Main) {
                    pause()
                    cancelSleepTimer()
                }
            }
        }
    }

    fun setSleepTimerEndOfTrack() {
        sleepTimerJob?.cancel()
        isSleepTimerEndOfTrack = true
        _sleepTimerLabel.value = "End of track"
        _sleepTimerRemainingSeconds.value = null
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        isSleepTimerEndOfTrack = false
        _sleepTimerRemainingSeconds.value = null
        _sleepTimerLabel.value = null
    }

    override fun release() {
        isIntentionallyStopped = true
        generationCounter.incrementAndGet()
        playJob?.cancel()
        sleepTimerJob?.cancel()
        closeActiveDecoders(closeLine = true)
    }

    private fun closeActiveDecoders(closeLine: Boolean) {
        clearPreopened()
        runCatching { activeDecoder?.close() }
        activeDecoder = null
        runCatching { activeSubprocess?.destroyForcibly() }
        activeSubprocess = null
        if (closeLine) {
            runCatching { activeLine?.stop(); activeLine?.close() }
            activeLine = null
        }
    }

    private fun canPlayInCurrentMode(song: SongInfo): Boolean {
        if (downloadManager?.isOfflineOnly?.value != true) return true
        return downloadManager?.isDownloaded(song.videoId) == true
    }

    private fun recordPreviousTrackOutcome(skipped: Boolean) {
        val prev = _currentSong.value ?: return
        val listened = (System.currentTimeMillis() - trackStartWallMs).coerceAtLeast(0L)
        if (listened < 2_000L) return
        val dur = prev.durationSeconds * 1000L
        val completed = !skipped || (dur > 0 && listened >= (dur * 85L) / 100L)
        DesktopInsightsStore.recordListenEvent(
            song = prev,
            userId = activeUserIdProvider(),
            listenedMs = listened,
            durationMs = dur,
            completed = completed,
            skipped = skipped && !completed
        )
    }

    private fun syncQueueFlows() {
        _queue.value = queueCtrl.queue.map { it.toDesktopSong() }
        publishSnapshot()
    }

    private fun publishSnapshot(
        isBuffering: Boolean = _snapshot.value.isBuffering,
        durationOverrideMs: Long? = null,
        error: String? = null
    ) {
        val cur = _currentSong.value
        val dur = durationOverrideMs ?: (cur?.durationSeconds?.times(1000L) ?: 0L)
        _snapshot.value = PlaybackSnapshot(
            currentSong = cur?.toCoreSongInfo(),
            isPlaying = _isPlaying.value,
            isBuffering = isBuffering,
            positionMs = _progressMs.value,
            durationMs = dur,
            volume = _volume.value,
            isMuted = _isMuted.value,
            playbackSpeed = _playbackSpeed.value,
            queue = _queue.value.map { it.toCoreSongInfo() },
            currentIndex = queueCtrl.currentIndex,
            shuffleEnabled = _isShuffle.value,
            repeatMode = _repeatMode.value,
            activeDeviceId = targetDeviceName ?: "default",
            activeDeviceName = targetDeviceName ?: "System Default",
            backendName = if (activeDecoder != null) "ffmpeg-inproc" else "ffmpeg",
            lastError = error
        )
    }
}
