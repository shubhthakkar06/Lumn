package com.example.musicapp.data.download

import android.content.Context
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Serializable
data class DownloadedTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val albumArtUrl: String,
    val localFilePath: String,
    val sizeBytes: Long,
    val downloadedAtMs: Long = System.currentTimeMillis(),
    val albumName: String = "",
    val durationSeconds: Long = 0L
) {
    fun toSongInfo(): SongInfo {
        return SongInfo(
            videoId = videoId,
            title = title,
            artist = artist,
            albumArtUrl = albumArtUrl,
            audioStreamUrl = "file://$localFilePath",
            albumName = albumName,
            durationSeconds = durationSeconds
        )
    }
}

sealed interface DownloadStatus {
    object NotDownloaded : DownloadStatus
    data class Downloading(val progress: Float) : DownloadStatus
    data class Downloaded(val filePath: String) : DownloadStatus
}

class MusicDownloadManager private constructor(private val context: Context) {
    // Bound simultaneous transfers so album downloads remain stable on mid-range phones.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val okHttpClient = com.example.musicapp.data.network.OkHttpDownloader.SHARED_CLIENT
        .newBuilder()
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    private val downloadsDir = File(context.filesDir, "downloads").apply { if (!exists()) mkdirs() }
    private val catalogFile = File(context.filesDir, "downloaded_tracks.json")
    private val catalogBackupFile = File(context.filesDir, "downloaded_tracks.backup.json")

    // Catalog writes are serialized on one thread so parallel downloads can't interleave
    // writes to the same file (which used to corrupt it and wipe every download).
    private val catalogWriter = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rivara-download-catalog").apply { isDaemon = true }
    }

    private val _downloadedSongs = MutableStateFlow<List<DownloadedTrack>>(emptyList())
    val downloadedSongs: StateFlow<List<DownloadedTrack>> = _downloadedSongs.asStateFlow()

    private val _downloadStates = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())
    val downloadStates: StateFlow<Map<String, DownloadStatus>> = _downloadStates.asStateFlow()

    private val inProgressVideos = ConcurrentHashMap.newKeySet<String>()
    private val transferSemaphore = kotlinx.coroutines.sync.Semaphore(3)

    init {
        loadCatalog()
        scope.launch {
            com.example.musicapp.data.cache.ArtworkCache.backfillDownloads(context, _downloadedSongs.value)
        }
    }

    private fun readCatalog(file: File): List<DownloadedTrack>? {
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<List<DownloadedTrack>>(file.readText()) }.getOrNull()
    }

    private fun loadCatalog() {
        // Fall back to the backup if the main file is unreadable, rather than treating a bad
        // read as "no downloads".
        val list = readCatalog(catalogFile) ?: readCatalog(catalogBackupFile) ?: emptyList()
        val validList = list.filter { File(it.localFilePath).let { f -> f.exists() && f.length() > 0 } }
        _downloadedSongs.value = validList
        _downloadStates.value = validList.associate { it.videoId to DownloadStatus.Downloaded(it.localFilePath) }
        // Clean up stale temp files older than 24h while keeping recent .partial files resumable.
        val expiryCutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        downloadsDir.listFiles { f -> f.name.endsWith(".tmp") || (f.name.endsWith(".partial") && f.lastModified() < expiryCutoff) }
            ?.forEach { it.delete() }
    }

    private fun saveCatalog() {
        catalogWriter.execute {
            try {
                // Always write the latest state, so a burst of finished downloads coalesces.
                val content = json.encodeToString(_downloadedSongs.value)
                AtomicFiles.writeText(catalogFile, content)
                AtomicFiles.writeText(catalogBackupFile, content)
            } catch (e: Exception) {
                android.util.Log.e("MusicDownloadManager", "Could not save download catalog", e)
            }
        }
    }

    fun isDownloaded(videoId: String): Boolean {
        return _downloadedSongs.value.any { it.videoId == videoId }
    }

    fun getDownloadedFile(videoId: String): File? {
        val track = _downloadedSongs.value.find { it.videoId == videoId } ?: return null
        val file = File(track.localFilePath)
        return if (file.exists() && file.length() > 0) file else null
    }

    private fun toast(message: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    enum class Outcome { SUCCESS, ALREADY_DONE, FAILED }

    /**
     * Queues [song] for download. The work runs through WorkManager, so it continues when the
     * app is closed, resumes after it is killed, and waits for a network connection.
     */
    fun downloadSong(song: SongInfo, notify: Boolean = true) {
        if (com.example.musicapp.data.auth.UserManager.getInstance(context).currentUser.value.isGuest) {
            if (notify) toast("Sign in to download music")
            return
        }
        if (isDownloaded(song.videoId)) {
            if (notify) toast("\"${song.title}\" is already downloaded")
            return
        }
        if (_downloadStates.value[song.videoId] is DownloadStatus.Downloading) return

        updateState(song.videoId, DownloadStatus.Downloading(0.02f))
        if (notify) toast("Downloading ${song.title}…")

        val request = androidx.work.OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(
                androidx.work.workDataOf(
                    DownloadWorker.KEY_SONG to DownloadWorker.encode(song),
                    DownloadWorker.KEY_NOTIFY to notify
                )
            )
            .setConstraints(
                androidx.work.Constraints.Builder()
                    .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(androidx.work.BackoffPolicy.LINEAR, 5, TimeUnit.SECONDS)
            .addTag(WORK_TAG)
            .build()
        androidx.work.WorkManager.getInstance(context)
            .enqueueUniqueWork("download_${song.videoId}", androidx.work.ExistingWorkPolicy.KEEP, request)
    }

    /** Runs one download attempt. Called by [DownloadWorker]. */
    internal suspend fun performDownload(song: SongInfo, notify: Boolean): Outcome {
        if (isDownloaded(song.videoId)) return Outcome.ALREADY_DONE
        if (!inProgressVideos.add(song.videoId)) return Outcome.ALREADY_DONE
        val startMs = System.currentTimeMillis()
        updateState(song.videoId, DownloadStatus.Downloading(0.02f))
        val tempFile = File(downloadsDir, "${safeName(song.videoId)}.partial")
        try {
            val repository = com.example.musicapp.data.DefaultDataRepository(context)
            val result = copyFromPlayerCache(song.videoId, tempFile) ?: run {
                transferSemaphore.acquire()
                try {
                    downloadWithRetries(song, tempFile, repository)
                } finally {
                    transferSemaphore.release()
                }
            }
            if (result == null) {
                com.example.musicapp.data.network.LatencyTelemetry.recordStage(
                    "download_failed", song.videoId, System.currentTimeMillis() - startMs, "title=${song.title}"
                )
                updateState(song.videoId, DownloadStatus.Downloading(0.02f))
                return Outcome.FAILED
            }
            val (extension, size) = result
            val targetFile = File(downloadsDir, "${safeName(song.videoId)}.$extension")
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.delete()
                return Outcome.FAILED
            }
            val downloadedTrack = DownloadedTrack(
                videoId = song.videoId,
                title = song.title,
                artist = song.artist,
                albumArtUrl = song.albumArtUrl,
                localFilePath = targetFile.absolutePath,
                sizeBytes = size,
                albumName = song.albumName,
                durationSeconds = song.durationSeconds
            )
            runCatching {
                com.example.musicapp.data.cache.ArtworkCache.saveForDownload(context, song.videoId, song.albumArtUrl)
            }
            _downloadedSongs.update { list -> list.filter { it.videoId != song.videoId } + downloadedTrack }
            saveCatalog()
            updateState(song.videoId, DownloadStatus.Downloaded(targetFile.absolutePath))
            com.example.musicapp.data.network.LatencyTelemetry.recordStage(
                "download_done", song.videoId, System.currentTimeMillis() - startMs, "bytes=$size ext=$extension"
            )
            if (notify) toast("Downloaded: ${song.title}")
            return Outcome.SUCCESS
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicDownloadManager", "Download failed for ${song.videoId}", e)
            return Outcome.FAILED
        } finally {
            inProgressVideos.remove(song.videoId)
        }
    }

    /** Called after the last retry fails. */
    internal fun markFailed(song: SongInfo, notify: Boolean) {
        File(downloadsDir, "${safeName(song.videoId)}.partial").delete()
        updateState(song.videoId, DownloadStatus.NotDownloaded)
        if (notify) toast("Couldn't download \"${song.title}\". Please try again.")
    }

    internal fun resetStateIfNotDownloaded(videoId: String) {
        if (!isDownloaded(videoId)) {
            updateState(videoId, DownloadStatus.NotDownloaded)
        }
    }

    /** If this track is already completely cached from playback, copy it to disk in milliseconds. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun copyFromPlayerCache(videoId: String, tempFile: File): Pair<String, Long>? = runCatching {
        val cache = com.example.musicapp.data.cache.MediaCacheProvider.getSimpleCache(context)
        val length = androidx.media3.datasource.cache.ContentMetadata.getContentLength(cache.getContentMetadata(videoId))
        if (length < MIN_AUDIO_BYTES || !cache.isCached(videoId, 0, length)) return@runCatching null

        val source = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(androidx.media3.datasource.PlaceholderDataSource.FACTORY)
            .createDataSource()
        val spec = androidx.media3.datasource.DataSpec.Builder()
            .setUri("https://cache.rivara.invalid/$videoId")
            .setKey(videoId)
            .build()
        var total = 0L
        try {
            source.open(spec)
            FileOutputStream(tempFile).buffered(64 * 1024).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = source.read(buf, 0, buf.size)
                    if (read == -1) break
                    out.write(buf, 0, read)
                    total += read
                }
            }
        } finally {
            runCatching { source.close() }
        }
        if (total < MIN_AUDIO_BYTES) {
            tempFile.delete()
            return@runCatching null
        }
        sniffExtension(tempFile) to total
    }.getOrNull()

    private fun sniffExtension(file: File): String = MusicDownloadManager.sniffExtension(file)

    /**
     * Retries transient drops with short exponential backoff while preserving `.partial` bytes
     * when the server supports HTTP byte-range resume (`206 Partial Content`).
     */
    private suspend fun downloadWithRetries(
        song: SongInfo,
        partialFile: File,
        repository: com.example.musicapp.data.DefaultDataRepository
    ): Pair<String, Long>? {
        val backoffsMs = longArrayOf(0L, 250L, 650L)
        for (attempt in backoffsMs.indices) {
            if (backoffsMs[attempt] > 0) kotlinx.coroutines.delay(backoffsMs[attempt])
            val res = download(song, partialFile, repository)
            if (res != null) return res
        }
        return null
    }

    /**
     * Downloads into [tempFile]. Tries the fastest healthy source first, using HTTP byte-range resume
     * or 3-way parallel range chunks when supported, and falls back to alternate providers if rejected.
     */
    private suspend fun download(
        song: SongInfo,
        tempFile: File,
        repository: com.example.musicapp.data.DefaultDataRepository
    ): Pair<String, Long>? {
        val tried = mutableSetOf<String>()
        val episodeUrl = song.audioStreamUrl?.takeIf { song.isEpisode && it.startsWith("http") }

        suspend fun tryUrl(url: String?): Pair<String, Long>? {
            if (url.isNullOrBlank() || url.startsWith("file://") || !tried.add(url)) return null
            return com.example.musicapp.data.network.ResumableHttpDownloader.tryUrl(url, tempFile) { p ->
                updateState(song.videoId, DownloadStatus.Downloading(p))
            }
        }

        // 1. Podcast enclosures are direct permanent MP3 links; skip music catalog searches.
        tryUrl(episodeUrl)?.let { return it }

        // 2. Primary resolved stream at user's download quality.
        val primary = runCatching {
            repository.getDownloadStreamUrl(song.videoId, song.title, song.artist, song.durationSeconds)
        }.getOrNull()
        tryUrl(primary)?.let { return it }

        // 3. Re-extract fresh stream (e.g. M4A compatibility / different CDN URL) before abandoning primary provider.
        val refreshed = runCatching {
            repository.getFreshStreamUrl(song.videoId, song.title, song.artist, song.durationSeconds, preferCompatibilityQuality = true)
        }.getOrNull()
        tryUrl(refreshed)?.let { return it }

        // 4. Immediate fallback provider (e.g. Saavn <-> YouTube) without waiting for WorkManager backoff.
        val fallback = runCatching {
            repository.getFallbackStreamUrl(song.videoId, song.title, song.artist, song.durationSeconds)
        }.getOrNull()
        tryUrl(fallback)?.let { return it }

        // 4. Last resort: any HTTP URL attached directly to the SongInfo object.
        tryUrl(song.audioStreamUrl?.takeIf { it.startsWith("http") })?.let { return it }
        return null
    }

    private fun safeName(videoId: String): String = videoId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    fun deleteDownload(videoId: String) {
        scope.launch {
            val track = _downloadedSongs.value.find { it.videoId == videoId } ?: return@launch
            File(track.localFilePath).delete()
            com.example.musicapp.data.cache.ArtworkCache.deleteForDownload(context, videoId)
            _downloadedSongs.update { list -> list.filter { it.videoId != videoId } }
            saveCatalog()
            updateState(videoId, DownloadStatus.NotDownloaded)
            toast("Removed from downloads: ${track.title}")
        }
    }

    private fun updateState(videoId: String, status: DownloadStatus) {
        _downloadStates.update { it + (videoId to status) }
    }

    companion object {
        const val WORK_TAG = "rivara_download"

        /** Anything smaller than this is an error response or a truncated file, not a song. */
        private const val MIN_AUDIO_BYTES = com.example.musicapp.data.network.ResumableHttpDownloader.MIN_AUDIO_BYTES

        @Volatile
        private var instance: MusicDownloadManager? = null

        internal fun sniffExtension(file: File): String =
            com.example.musicapp.data.network.ResumableHttpDownloader.sniffExtension(file)

        internal fun extensionFor(contentType: String): String =
            com.example.musicapp.data.network.ResumableHttpDownloader.extensionFor(contentType)

        fun getInstance(context: Context): MusicDownloadManager {
            return instance ?: synchronized(this) {
                instance ?: MusicDownloadManager(context.applicationContext).also { instance = it }
            }
        }

        fun resetForTesting(context: Context) {
            synchronized(this) {
                instance = null
            }
            java.io.File(context.filesDir, "downloaded_tracks.json").delete()
            java.io.File(context.filesDir, "downloaded_tracks.backup.json").delete()
        }
    }
}
