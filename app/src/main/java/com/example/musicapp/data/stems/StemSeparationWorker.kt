package com.example.musicapp.data.stems

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.musicapp.audio.director.StageDirector
import com.example.musicapp.audio.director.StemAnalyzer
import com.example.musicapp.audio.stems.OverlapAddSeparator
import com.example.musicapp.audio.stems.SeparationConfig
import com.example.musicapp.audio.stems.StemCacheManifest
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.history.PlayHistoryManager
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed interface SeparationJobStatus {
    object Idle : SeparationJobStatus
    data class Queued(val trackId: String, val title: String) : SeparationJobStatus
    data class DownloadingModel(val trackId: String, val progress: Float) : SeparationJobStatus
    data class Separating(val trackId: String, val completedSegments: Int, val totalSegments: Int) : SeparationJobStatus
    data class Ready(val trackId: String, val manifest: StemCacheManifest) : SeparationJobStatus
    data class Unsupported(val trackId: String, val reason: String) : SeparationJobStatus
    data class Failed(val trackId: String, val reason: String) : SeparationJobStatus
}

object StemSeparationScheduler {
    private const val SERIAL_WORK_NAME = "rivara_auto_stem_serial"

    private val _statuses = MutableStateFlow<Map<String, SeparationJobStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, SeparationJobStatus>> = _statuses.asStateFlow()

    @Volatile private var betaEnabled: Boolean = false
    @Volatile private var currentSong: SongInfo? = null
    @Volatile private var upcomingQueue: List<SongInfo> = emptyList()
    @Volatile internal var activeJobTrackId: String? = null

    internal fun publish(trackId: String, status: SeparationJobStatus) {
        _statuses.update { it + (trackId to status) }
    }

    fun clearAllStatuses() {
        activeJobTrackId = null
        _statuses.value = emptyMap()
    }

    fun resolveLocalAudioUri(context: Context, trackId: String, candidateUrl: String? = null): Uri? {
        if (trackId.isBlank()) return null
        MusicDownloadManager.getInstance(context).getDownloadedFile(trackId)?.let { f ->
            return Uri.fromFile(f)
        }
        val raw = candidateUrl?.trim().orEmpty()
        if (raw.startsWith("file://")) {
            val f = File(Uri.parse(raw).path.orEmpty())
            if (f.exists() && f.length() > 0L) return Uri.parse(raw)
        }
        if (raw.startsWith("content://")) {
            return Uri.parse(raw)
        }
        return null
    }

    @Synchronized
    fun updatePlaybackContext(
        context: Context,
        betaActive: Boolean,
        playing: SongInfo?,
        queue: List<SongInfo>
    ) {
        val appContext = context.applicationContext
        betaEnabled = betaActive
        currentSong = playing
        upcomingQueue = queue
        if (!betaActive) {
            cancelAutoQueue(appContext)
            return
        }
        scheduleNextLocked(appContext)
    }

    @Synchronized
    fun nudgeResume(context: Context) {
        if (!betaEnabled) return
        scheduleNextLocked(context.applicationContext)
    }

    @Synchronized
    fun scheduleNext(context: Context) {
        if (!betaEnabled) return
        scheduleNextLocked(context.applicationContext)
    }

    @Synchronized
    fun cancelAutoQueue(context: Context) {
        activeJobTrackId = null
        runCatching { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(SERIAL_WORK_NAME) }
    }

    private fun scheduleNextLocked(appContext: Context) {
        val consent = StemConsentSettings.getInstance(appContext)
        if (!consent.consentGranted.value) return

        val cache = StemDiskCache.getInstance(appContext)
        val modelManager = StemModelManager.getInstance(appContext)
        val desc = modelManager.activeDescriptor()

        // Priority order: current song -> upcoming queue -> recently played (supported local/downloaded only).
        val ordered = LinkedHashMap<String, SongInfo>()
        currentSong?.takeIf { it.videoId.isNotBlank() }?.let { ordered[it.videoId] = it }
        for (s in upcomingQueue) {
            if (s.videoId.isNotBlank() && s.videoId !in ordered) ordered[s.videoId] = s
        }
        val history = PlayHistoryManager.getInstance(appContext).history.value
        for (h in history) {
            if (h.videoId.isNotBlank() && h.videoId !in ordered) {
                ordered[h.videoId] = SongInfo(
                    videoId = h.videoId,
                    title = h.title,
                    artist = h.artist,
                    albumArtUrl = h.albumArtUrl,
                    durationSeconds = 0L
                )
            }
        }

        var chosen: Pair<SongInfo, Uri>? = null
        for ((trackId, song) in ordered) {
            val cached = cache.findForTrack(trackId, desc.modelVersion)
            if (cached != null) {
                publish(trackId, SeparationJobStatus.Ready(trackId, cached))
                continue
            }
            val localUri = resolveLocalAudioUri(appContext, trackId, song.audioStreamUrl)
            if (localUri == null) {
                publish(
                    trackId,
                    SeparationJobStatus.Unsupported(
                        trackId,
                        if (song.isEpisode) "Podcast streams stay stereo" else "Download song for 3D"
                    )
                )
                continue
            }
            if (chosen == null) {
                chosen = song to localUri
            }
        }

        val (targetSong, targetUri) = chosen ?: return

        val wm = WorkManager.getInstance(appContext)
        val runningId = activeJobTrackId
        val workInfos = runCatching { wm.getWorkInfosForUniqueWork(SERIAL_WORK_NAME).get() }.getOrNull()
        val hasLiveWork = workInfos?.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } == true
        if (hasLiveWork) {
            val isPreemptingForCurrent =
                targetSong.videoId == currentSong?.videoId && runningId != null && runningId != targetSong.videoId
            if (!isPreemptingForCurrent) {
                return // Strict one-at-a-time execution
            }
        }

        enqueueInternal(appContext, targetSong, targetUri, policy = ExistingWorkPolicy.REPLACE)
    }

    /** Manual / direct enqueue used by Developer Options or explicit triggers. */
    fun enqueue(context: Context, song: SongInfo): Boolean {
        val consent = StemConsentSettings.getInstance(context)
        if (!consent.consentGranted.value) return false
        val appContext = context.applicationContext
        val cache = StemDiskCache.getInstance(appContext)
        val desc = StemModelManager.getInstance(appContext).activeDescriptor()
        cache.findForTrack(song.videoId, desc.modelVersion)?.let { existing ->
            publish(song.videoId, SeparationJobStatus.Ready(song.videoId, existing))
            return true
        }
        val uri = resolveLocalAudioUri(appContext, song.videoId, song.audioStreamUrl)
        if (uri == null) {
            publish(song.videoId, SeparationJobStatus.Unsupported(song.videoId, "Download song for 3D"))
            return false
        }
        enqueueInternal(appContext, song, uri, policy = ExistingWorkPolicy.REPLACE)
        return true
    }

    private fun enqueueInternal(
        appContext: Context,
        song: SongInfo,
        sourceUri: Uri,
        policy: ExistingWorkPolicy
    ) {
        val consent = StemConsentSettings.getInstance(appContext)
        val modelManager = StemModelManager.getInstance(appContext)
        val desc = modelManager.activeDescriptor()
        val modelReadyOnDisk = modelManager.isBundledModeActive() ||
            modelManager.modelFileFor(desc).let { it.exists() && it.length() > 1024L }

        val networkType = when {
            modelReadyOnDisk -> NetworkType.NOT_REQUIRED
            consent.wifiOnly.value -> NetworkType.UNMETERED
            else -> NetworkType.CONNECTED
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .setRequiresCharging(consent.requireCharging.value)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()

        val inputData = Data.Builder()
            .putString(StemSeparationWorker.KEY_TRACK_ID, song.videoId)
            .putString(StemSeparationWorker.KEY_TITLE, song.title)
            .putString(StemSeparationWorker.KEY_ARTIST, song.artist)
            .putLong(StemSeparationWorker.KEY_DURATION, song.durationSeconds)
            .putString(StemSeparationWorker.KEY_SOURCE_URI, sourceUri.toString())
            .build()

        val req = OneTimeWorkRequestBuilder<StemSeparationWorker>()
            .setConstraints(constraints)
            .setInputData(inputData)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(StemConsentSettings.WORK_TAG_STEMS)
            .addTag("stem_${song.videoId}")
            .build()

        activeJobTrackId = song.videoId
        publish(song.videoId, SeparationJobStatus.Queued(song.videoId, song.title))
        WorkManager.getInstance(appContext).enqueueUniqueWork(SERIAL_WORK_NAME, policy, req)
    }
}

/**
 * Offline neural stem separation WorkManager worker.
 *
 * Separates only legitimately stored local or downloaded tracks one at a time, enforces thermal,
 * <15% battery, and low-storage safeguards with automatic retry/resume, and persists separated WAV stems +
 * StageScore JSON for seamless section-boundary 3D crossfade.
 */
class StemSeparationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val trackId = inputData.getString(KEY_TRACK_ID).orEmpty()
        val title = inputData.getString(KEY_TITLE).orEmpty()
        val artist = inputData.getString(KEY_ARTIST).orEmpty()
        val sourceUriStr = inputData.getString(KEY_SOURCE_URI)
        if (trackId.isBlank()) return@withContext Result.failure()

        try {
            val consent = StemConsentSettings.getInstance(applicationContext)
            if (!consent.consentGranted.value) {
                StemSeparationScheduler.publish(trackId, SeparationJobStatus.Failed(trackId, "Separation disabled"))
                return@withContext Result.failure()
            }

            val cache = StemDiskCache.getInstance(applicationContext)
            val modelManager = StemModelManager.getInstance(applicationContext)
            val descriptor = modelManager.activeDescriptor()

            cache.findForTrack(trackId, descriptor.modelVersion)?.let { cached ->
                StemSeparationScheduler.publish(trackId, SeparationJobStatus.Ready(trackId, cached))
                return@withContext Result.success()
            }

            // 1. Safeguards: thermal, battery <15%, low storage
            checkDeviceSafeguards()?.let { reason ->
                StemSeparationScheduler.publish(trackId, SeparationJobStatus.Failed(trackId, reason))
                return@withContext Result.retry()
            }

            // 2. Ensure ONNX weights are installed/downloaded and SHA-256 verified
            StemSeparationScheduler.publish(trackId, SeparationJobStatus.DownloadingModel(trackId, 0f))
            val modelFile = modelManager.ensureModelReady().getOrElse { err ->
                StemSeparationScheduler.publish(
                    trackId,
                    SeparationJobStatus.Failed(trackId, err.message ?: "Model error: ${err.javaClass.simpleName}")
                )
                return@withContext Result.retry()
            }

            // 3. Only separate legitimately stored local files or offline downloads (never streamed URLs)
            val sourceUri = StemSeparationScheduler.resolveLocalAudioUri(applicationContext, trackId, sourceUriStr)
                ?: run {
                    StemSeparationScheduler.publish(
                        trackId,
                        SeparationJobStatus.Unsupported(trackId, "Download song for 3D")
                    )
                    return@withContext Result.success()
                }

            val thermBefore = readThermalLabel()
            val battTempBefore = readBatteryTempC()
            val t0 = System.nanoTime()

            // 4. Decode directly to a temp 16-bit 44.1 kHz stereo WAV (<1 MB heap)
            val safeKey = trackId.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val mixWav = File(applicationContext.cacheDir, "stem_mix_${safeKey}.wav")
            try {
                val totalFrames = AudioPcmDecoder.decodeToStereoWavFile(
                    context = applicationContext,
                    uri = sourceUri,
                    outWavFile = mixWav,
                    targetSampleRate = descriptor.sampleRate
                )
                val audioSec = totalFrames.toDouble() / descriptor.sampleRate.coerceAtLeast(1)

                // 5. Streaming low-RAM OverlapAddSeparator + ONNX Runtime -> WAV stem files directly
                val separator = OverlapAddSeparator(
                    roles = descriptor.stemRoles,
                    sampleRate = descriptor.sampleRate,
                    segmentFrames = descriptor.segmentSamples,
                    overlapRatio = SeparationConfig.OVERLAP_RATIO,
                    transitionPower = SeparationConfig.TRANSITION_POWER,
                    // Never fold residual `e = x_orig - sum(stem_k)` into OTHER so mix-preserving delta keeps `e` in place.
                    maxResidualRmsRatio = Float.POSITIVE_INFINITY
                )
                val stemFiles = cache.prepareStreamingStemFiles(trackId, descriptor)

                var peakPssKb = Debug.getPss()
                var peakNativeMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
                var epLabel = "CPU"

                val summary = OnnxDemucsRunner(modelFile, descriptor.stemRoles.size).use { runner ->
                    epLabel = runner.executionProviderLabel
                    separator.separateFromWavToFiles(mixWav, totalFrames, stemFiles, runner) { done, total ->
                        if (isStopped) throw InterruptedException("Cancelled/preempted")
                        checkDeviceSafeguards()?.let { reason ->
                            throw SafeguardPauseException(reason)
                        }
                        val pss = Debug.getPss()
                        if (pss > peakPssKb) peakPssKb = pss
                        val nat = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
                        if (nat > peakNativeMb) peakNativeMb = nat
                        Log.i("RivaraStemSep", "progress track=$trackId seg=$done/$total ep=$epLabel pss=${pss / 1024}MB nat=${nat.toInt()}MB")
                        StemSeparationScheduler.publish(trackId, SeparationJobStatus.Separating(trackId, done, total))
                    }
                }

                // 6. Commit manifest + streaming StageScore analysis (<4 MB RAM) atomically
                val manifest = cache.commitStreamingStore(trackId, descriptor, summary)
                val analysis = StemAnalyzer.analyzeStreaming(
                    stemFiles = stemFiles,
                    sampleRate = summary.sampleRate,
                    rawResidualRmsRatio = summary.rawResidualRmsRatio
                )
                val score = StageDirector.compose(
                    trackId = trackId,
                    title = title,
                    artist = artist,
                    modelVersion = descriptor.modelVersion,
                    analysis = analysis
                )
                AtomicFiles.writeText(cache.stageScoreFile(manifest.cacheKey), stageScoreJson.encodeToString(score))

                val elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0
                val rtf = if (elapsedSec > 0.0) audioSec / elapsedSec else 0.0
                val thermAfter = readThermalLabel()
                val battTempAfter = readBatteryTempC()
                Log.i(
                    "RivaraStemSep",
                    String.format(
                        Locale.US,
                        "track=%s title=%s audio=%.1fs sep=%.2fs rtf=%.2fx ep=%s peakPss=%.1fMB peakNative=%.1fMB thermal=%s->%s batt=%.1fC->%.1fC residual=%.2f%%",
                        trackId, title, audioSec, elapsedSec, rtf, epLabel,
                        peakPssKb / 1024f, peakNativeMb, thermBefore, thermAfter, battTempBefore, battTempAfter,
                        summary.rawResidualRmsRatio * 100f
                    )
                )

                StemSeparationScheduler.publish(trackId, SeparationJobStatus.Ready(trackId, manifest))
                Result.success()
            } finally {
                mixWav.delete()
            }
        } catch (p: SafeguardPauseException) {
            StemSeparationScheduler.publish(trackId, SeparationJobStatus.Failed(trackId, p.reason))
            Result.retry()
        } catch (_: InterruptedException) {
            Result.success()
        } catch (e: Exception) {
            Log.w("RivaraStemSep", "Separation failed for $trackId: ${e.message}", e)
            StemSeparationScheduler.publish(
                trackId,
                SeparationJobStatus.Failed(trackId, e.message ?: "Separation failed")
            )
            Result.failure()
        } finally {
            if (StemSeparationScheduler.activeJobTrackId == trackId) {
                StemSeparationScheduler.activeJobTrackId = null
            }
            StemSeparationScheduler.scheduleNext(applicationContext)
        }
    }

    private fun checkDeviceSafeguards(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                return "phone too warm (auto-resumes)"
            }
        }
        val bIntent = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bIntent != null) {
            val tempC = (bIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)) / 10f
            if (tempC >= 42.0f) {
                return "phone warm ${String.format(Locale.US, "%.1fC", tempC)} (auto-resumes)"
            }
            val level = bIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = bIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = bIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = (level * 100f) / scale
            if (!charging && level >= 0 && pct < 15f) {
                return "battery ${pct.toInt()}% (<15%)"
            }
        }
        val availBytes = runCatching {
            val stat = StatFs(applicationContext.filesDir.absolutePath)
            if (stat.blockCountLong > 0L) stat.availableBytes else Long.MAX_VALUE
        }.getOrDefault(Long.MAX_VALUE)
        if (availBytes < MIN_STORAGE_FOR_STEMS_BYTES) {
            return "low storage (${availBytes / (1024 * 1024)} MB free)"
        }
        return null
    }

    private fun readBatteryTempC(): Float {
        val intent = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        return if (tenths > 0) tenths / 10f else Float.NaN
    }

    private fun readThermalLabel(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "n/a"
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return "n/a"
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            else -> "${pm.currentThermalStatus}"
        }
    }

    private class SafeguardPauseException(val reason: String) : RuntimeException(reason)

    companion object {
        private const val MIN_STORAGE_FOR_STEMS_BYTES = 200L * 1024L * 1024L
        private val stageScoreJson = Json { prettyPrint = true }

        const val KEY_TRACK_ID = "track_id"
        const val KEY_TITLE = "title"
        const val KEY_ARTIST = "artist"
        const val KEY_DURATION = "duration"
        const val KEY_SOURCE_URI = "source_uri"
    }
}
