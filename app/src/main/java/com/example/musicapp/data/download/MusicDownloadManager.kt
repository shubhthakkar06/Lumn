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
            // If a partial file exists from an interrupted transfer, attempt HTTP 206 resume first.
            if (tempFile.exists() && tempFile.length() > 0L) {
                downloadResume(song.videoId, url, tempFile)?.let { return it }
                tempFile.delete()
            }
            val outcome = downloadParallelRanges(song.videoId, url, tempFile)
                ?: (if (url.contains("googlevideo.com", ignoreCase = true)) {
                    tempFile.delete()
                    downloadRangeChunked(song.videoId, url, tempFile)
                } else null)
                ?: run {
                    tempFile.delete()
                    downloadSingle(song.videoId, url, tempFile)
                }
            if (outcome != null) return outcome
            return null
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

    private fun downloadResume(videoId: String, url: String, partialFile: File): Pair<String, Long>? {
        val existing = partialFile.length()
        if (existing <= 0L) return null
        val ua = if (url.contains("googlevideo.com", ignoreCase = true)) DESKTOP_UA else MOBILE_UA
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Accept", "*/*")
            .header("Range", "bytes=$existing-")
            .build()
        return runCatching {
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 416 && existing >= MIN_AUDIO_BYTES) {
                    return@runCatching sniffExtension(partialFile) to existing
                }
                if (response.code != 206) return@runCatching null
                val body = response.body ?: return@runCatching null
                val contentType = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                if (contentType.startsWith("text/") || contentType.contains("json") || contentType.contains("xml")) return@runCatching null
                val totalLength = response.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: -1L
                var written = existing
                FileOutputStream(partialFile, true).buffered(64 * 1024).use { out ->
                    body.byteStream().use { inp ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val r = inp.read(buf)
                            if (r == -1) break
                            out.write(buf, 0, r)
                            written += r
                            if (totalLength > 0) {
                                updateState(videoId, DownloadStatus.Downloading((written.toFloat() / totalLength).coerceIn(0f, 1f)))
                            }
                        }
                    }
                }
                if (totalLength > 0 && written < totalLength) return@runCatching null
                if (written < MIN_AUDIO_BYTES) return@runCatching null
                extensionFor(contentType).ifBlank { sniffExtension(partialFile) } to written
            }
        }.getOrNull()
    }

    /**
     * Probes `bytes=0-0` to inspect `Accept-Ranges` & `Content-Range` total length; when the CDN serves
     * 206 ranges for files >= 1 MB, downloads up to 3 chunks in parallel into [tempFile].
     */
    private suspend fun downloadParallelRanges(videoId: String, url: String, tempFile: File): Pair<String, Long>? {
        val ua = if (url.contains("googlevideo.com", ignoreCase = true)) DESKTOP_UA else MOBILE_UA
        val probe = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("Accept", "*/*")
                .header("Range", "bytes=0-524287")
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (resp.code != 206) return@runCatching null
                val body = resp.body ?: return@runCatching null
                val ct = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                if (ct.startsWith("text/") || ct.contains("json") || ct.contains("xml")) return@runCatching null
                val total = resp.header("Content-Range")?.substringAfter('/', "")?.toLongOrNull() ?: return@runCatching null
                val firstChunk = body.bytes()
                Triple(total, ct, firstChunk)
            }
        }.getOrNull() ?: return null

        val (totalLength, contentType, firstChunk) = probe
        if (totalLength < 1024 * 1024L || firstChunk.isEmpty()) return null

        return runCatching {
            java.io.RandomAccessFile(tempFile, "rw").use { raf ->
                raf.setLength(totalLength)
                raf.seek(0L)
                raf.write(firstChunk)
            }
            val downloadedBytes = java.util.concurrent.atomic.AtomicLong(firstChunk.size.toLong())
            val ranges = mutableListOf<LongRange>()
            var pos = firstChunk.size.toLong()
            val chunkStep = 768 * 1024L
            while (pos < totalLength) {
                val end = minOf(pos + chunkStep - 1, totalLength - 1)
                ranges += pos..end
                pos = end + 1
            }

            val workerSem = kotlinx.coroutines.sync.Semaphore(3)
            kotlinx.coroutines.coroutineScope {
                ranges.map { range ->
                    async(Dispatchers.IO) {
                        workerSem.acquire()
                        try {
                            val req = Request.Builder()
                                .url(url)
                                .header("User-Agent", ua)
                                .header("Accept", "*/*")
                                .header("Range", "bytes=${range.first}-${range.last}")
                                .build()
                            val bytes = okHttpClient.newCall(req).execute().use { resp ->
                                if (resp.code != 206 && !resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code}")
                                resp.body?.bytes() ?: throw java.io.IOException("Empty range body")
                            }
                            synchronized(tempFile) {
                                java.io.RandomAccessFile(tempFile, "rw").use { raf ->
                                    raf.seek(range.first)
                                    raf.write(bytes)
                                }
                            }
                            val doneNow = downloadedBytes.addAndGet(bytes.size.toLong())
                            updateState(videoId, DownloadStatus.Downloading((doneNow.toFloat() / totalLength).coerceIn(0f, 1f)))
                        } finally {
                            workerSem.release()
                        }
                    }
                }.forEach { it.await() }
            }
            if (downloadedBytes.get() < totalLength || totalLength < MIN_AUDIO_BYTES) return@runCatching null
            extensionFor(contentType) to totalLength
        }.getOrNull()
    }

    private fun downloadSingle(videoId: String, url: String, tempFile: File): Pair<String, Long>? {
        val ua = if (url.contains("googlevideo.com", ignoreCase = true)) DESKTOP_UA else MOBILE_UA
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Accept", "*/*")
            .build()
        return runCatching {
            okHttpClient.newCall(request).execute().use { response -> writeAudio(videoId, response, tempFile) }
        }.getOrNull()
    }

    /** Fetches YouTube streams in 512 KB Range chunks to avoid single-stream throttling. */
    private fun downloadRangeChunked(videoId: String, url: String, tempFile: File): Pair<String, Long>? {
        var offset = 0L
        var totalLength = -1L
        var contentType = ""
        var lastProgress = 0f
        var lastUpdateMs = 0L

        return runCatching {
            FileOutputStream(tempFile).buffered(64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (totalLength < 0 || offset < totalLength) {
                    val end = if (totalLength > 0) minOf(offset + RANGE_CHUNK_BYTES - 1, totalLength - 1) else offset + RANGE_CHUNK_BYTES - 1
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", DESKTOP_UA)
                        .header("Accept", "*/*")
                        .header("Range", "bytes=$offset-$end")
                        .build()
                    val chunkResult = okHttpClient.newCall(request).execute().use { response ->
                        if (response.code == 416 && offset >= MIN_AUDIO_BYTES) return@use true
                        if (!response.isSuccessful) return@runCatching null
                        val body = response.body ?: return@runCatching null
                        val ct = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
                        if (ct.startsWith("text/") || ct.contains("json") || ct.contains("xml")) return@runCatching null
                        if (contentType.isBlank()) contentType = ct

                        if (response.code == 200 && offset == 0L) {
                            // Server ignored Range and sent full file at once.
                            val fullLen = body.contentLength()
                            body.byteStream().use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    offset += read
                                    if (fullLen > 0) {
                                        val progress = (offset.toFloat() / fullLen).coerceIn(0f, 1f)
                                        val now = System.currentTimeMillis()
                                        if (progress - lastProgress >= 0.03f || now - lastUpdateMs > 250) {
                                            lastProgress = progress
                                            lastUpdateMs = now
                                            updateState(videoId, DownloadStatus.Downloading(progress))
                                        }
                                    }
                                }
                            }
                            if (fullLen > 0 && offset < fullLen) return@runCatching null
                            return@use true
                        }

                        if (totalLength < 0) {
                            val cr = response.header("Content-Range")
                            val parsedTotal = cr?.substringAfter('/', "")?.toLongOrNull()
                            if (parsedTotal != null && parsedTotal > 0) {
                                totalLength = parsedTotal
                            } else {
                                val len = body.contentLength()
                                // A shorter-than-requested chunk implies we just hit the end of the stream.
                                if (len in 1 until RANGE_CHUNK_BYTES) totalLength = offset + len
                            }
                        }

                        var chunkRead = 0L
                        body.byteStream().use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                offset += read
                                chunkRead += read
                                if (totalLength > 0) {
                                    val progress = (offset.toFloat() / totalLength).coerceIn(0f, 1f)
                                    val now = System.currentTimeMillis()
                                    if (progress - lastProgress >= 0.03f || now - lastUpdateMs > 250) {
                                        lastProgress = progress
                                        lastUpdateMs = now
                                        updateState(videoId, DownloadStatus.Downloading(progress))
                                    }
                                }
                            }
                        }
                        if (chunkRead == 0L) return@runCatching null
                        if (totalLength < 0 && chunkRead < RANGE_CHUNK_BYTES) totalLength = offset
                        false
                    }
                    if (chunkResult) break // completed via 200 OK full response
                }
            }
            if (totalLength > 0 && offset < totalLength) return@runCatching null
            if (offset < MIN_AUDIO_BYTES) return@runCatching null
            extensionFor(contentType) to offset
        }.getOrNull()
    }

    private fun writeAudio(videoId: String, response: Response, tempFile: File): Pair<String, Long>? {
        if (!response.isSuccessful) return null
        val body = response.body ?: return null
        val contentType = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
        // Error pages and JSON errors used to be saved as songs.
        if (contentType.startsWith("text/") || contentType.contains("json") || contentType.contains("xml")) return null

        val contentLength = body.contentLength()
        var total = 0L
        var lastProgress = 0f
        var lastUpdateMs = 0L
        body.byteStream().use { input ->
            FileOutputStream(tempFile).buffered(64 * 1024).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    total += read
                    if (contentLength > 0) {
                        val progress = (total.toFloat() / contentLength).coerceIn(0f, 1f)
                        val now = System.currentTimeMillis()
                        if (progress - lastProgress >= 0.03f || now - lastUpdateMs > 250) {
                            lastProgress = progress
                            lastUpdateMs = now
                            updateState(videoId, DownloadStatus.Downloading(progress))
                        }
                    }
                }
            }
        }
        if (contentLength > 0 && total < contentLength) return null // connection dropped
        if (total < MIN_AUDIO_BYTES) return null
        return extensionFor(contentType) to total
    }

    private fun extensionFor(contentType: String): String = MusicDownloadManager.extensionFor(contentType)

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
        private const val MIN_AUDIO_BYTES = 64 * 1024L
        private const val RANGE_CHUNK_BYTES = 2 * 1024 * 1024L
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        @Volatile
        private var instance: MusicDownloadManager? = null

        internal fun sniffExtension(file: File): String = runCatching {
            val head = ByteArray(12)
            file.inputStream().use { it.read(head) }
            when {
                head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "webm"
                head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() && head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte() -> "ogg"
                (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) ||
                    (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0) -> "mp3"
                else -> "m4a"
            }
        }.getOrDefault("m4a")

        internal fun extensionFor(contentType: String): String {
            val ct = contentType.lowercase()
            return when {
                ct.contains("mpeg") || ct.contains("mp3") -> "mp3"
                ct.contains("webm") -> "webm"
                ct.contains("ogg") || ct.contains("opus") -> "ogg"
                ct.contains("aac") -> "aac"
                else -> "m4a"
            }
        }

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
