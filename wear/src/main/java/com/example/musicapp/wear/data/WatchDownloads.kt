package com.example.musicapp.wear.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.musicapp.data.network.ResumableHttpDownloader
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.provider.ProviderRouter
import com.example.musicapp.data.provider.StreamQuality
import com.example.musicapp.data.provider.StreamResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Serializable
data class WatchDownloadedTrack(
    val song: SongInfo,
    val localFilePath: String,
    val sizeBytes: Long,
    val downloadedAtMs: Long = System.currentTimeMillis()
)

/**
 * Songs saved on the watch for offline listening without the phone or internet.
 * Uses [ResumableHttpDownloader] (HTTP 206 resume, GoogleVideo chunked ranges, and
 * cross-provider Saavn/YouTube fallback) plus a persisted metadata catalog.
 */
class WatchDownloads private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val dir = File(context.filesDir, "downloads").apply { mkdirs() }
    private val catalogFile = File(context.filesDir, "downloaded_tracks.json")
    private val catalogWriter = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rivara-watch-download-catalog").apply { isDaemon = true }
    }
    private val transferSemaphore = Semaphore(2)
    private val inProgressIds = ConcurrentHashMap.newKeySet<String>()

    private val _records = MutableStateFlow<List<WatchDownloadedTrack>>(emptyList())
    private val _downloaded = MutableStateFlow<Set<String>>(emptySet())
    val downloaded: StateFlow<Set<String>> = _downloaded.asStateFlow()

    private val _downloadedSongs = MutableStateFlow<List<SongInfo>>(emptyList())
    val downloadedSongs: StateFlow<List<SongInfo>> = _downloadedSongs.asStateFlow()

    private val _pending = MutableStateFlow<Set<String>>(emptySet())
    val pending: StateFlow<Set<String>> = _pending.asStateFlow()

    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val progress: StateFlow<Map<String, Float>> = _progress.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    init {
        loadCatalog()
    }

    private fun loadCatalog() {
        val loaded = runCatching {
            if (catalogFile.exists()) json.decodeFromString<List<WatchDownloadedTrack>>(catalogFile.readText())
            else emptyList()
        }.getOrDefault(emptyList())
            .filter { File(it.localFilePath).let { f -> f.exists() && f.length() > 10_000L } }
            .toMutableList()

        // Migrate any legacy `.audio` files created by earlier watch builds.
        val knownPaths = loaded.mapTo(HashSet()) { it.localFilePath }
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".audio") && f.length() > 10_000L && f.absolutePath !in knownPaths) {
                val id = f.name.removeSuffix(".audio")
                loaded += WatchDownloadedTrack(
                    song = SongInfo(
                        videoId = id,
                        title = "Saved Track ($id)",
                        artist = "Watch Storage",
                        albumArtUrl = ""
                    ),
                    localFilePath = f.absolutePath,
                    sizeBytes = f.length()
                )
            } else if (f.isFile && f.name.endsWith(".part") && f.lastModified() < System.currentTimeMillis() - 24 * 60 * 60 * 1000L) {
                f.delete()
            }
        }

        applyRecords(loaded)
        if (loaded.isNotEmpty()) saveCatalog()
    }

    private fun applyRecords(list: List<WatchDownloadedTrack>) {
        val deduped = list.distinctBy { it.song.videoId }
        _records.value = deduped
        _downloaded.value = deduped.mapTo(HashSet()) { it.song.videoId }
        _downloadedSongs.value = deduped.sortedByDescending { it.downloadedAtMs }.map {
            it.song.copy(audioStreamUrl = "file://${it.localFilePath}")
        }
    }

    private fun saveCatalog() {
        val snapshot = _records.value
        catalogWriter.execute {
            runCatching {
                val tmp = File(context.filesDir, "downloaded_tracks.json.tmp")
                tmp.writeText(json.encodeToString(snapshot))
                if (!tmp.renameTo(catalogFile)) {
                    catalogFile.writeText(json.encodeToString(snapshot))
                    tmp.delete()
                }
            }
        }
    }

    fun clearStatus() {
        _statusMessage.value = null
    }

    fun isDownloaded(id: String): Boolean = id in _downloaded.value

    fun file(id: String): File? {
        val rec = _records.value.firstOrNull { it.song.videoId == id }
        return findLocalAudioFile(dir, id, rec?.localFilePath)
    }

    fun toggle(song: SongInfo) {
        if (isDownloaded(song.videoId)) {
            remove(song.videoId)
            _statusMessage.value = "Removed \"${song.title}\""
        } else {
            enqueue(listOf(song))
        }
    }

    fun enqueue(songs: List<SongInfo>) {
        if (songs.isEmpty()) return
        if (!hasNetwork()) {
            val needNetwork = songs.any { !isDownloaded(it.videoId) }
            if (needNetwork) {
                _statusMessage.value = "Connect watch to Wi-Fi or phone to download"
                return
            }
        }
        val toQueue = songs.distinctBy { it.videoId }.filter { !isDownloaded(it.videoId) && inProgressIds.add(it.videoId) }
        if (toQueue.isEmpty()) {
            if (songs.all { isDownloaded(it.videoId) }) {
                _statusMessage.value = "Already saved on watch"
            }
            return
        }
        _statusMessage.value = if (toQueue.size == 1) {
            "Downloading \"${toQueue.first().title}\"…"
        } else {
            "Downloading ${toQueue.size} songs…"
        }
        toQueue.forEach { song ->
            _pending.update { it + song.videoId }
            _progress.update { it + (song.videoId to 0.02f) }
            scope.launch {
                try {
                    val ok = transferSemaphore.withPermit { downloadWithFallback(song) }
                    if (toQueue.size == 1) {
                        _statusMessage.value = if (ok) "Saved \"${song.title}\"" else "Failed to download \"${song.title}\""
                    }
                } finally {
                    inProgressIds.remove(song.videoId)
                    _pending.update { it - song.videoId }
                    _progress.update { it - song.videoId }
                }
            }
        }
    }

    fun remove(id: String) {
        val current = _records.value.firstOrNull { it.song.videoId == id }
        current?.let { runCatching { File(it.localFilePath).delete() } }
        val base = safe(id)
        listOf("m4a", "mp3", "webm", "ogg", "aac", "audio", "partial", "part").forEach { ext ->
            File(dir, "$base.$ext").delete()
        }
        applyRecords(_records.value.filterNot { it.song.videoId == id })
        saveCatalog()
    }

    private suspend fun downloadWithFallback(song: SongInfo): Boolean {
        val partialFile = File(dir, "${safe(song.videoId)}.partial")
        val backoffsMs = longArrayOf(0L, 350L)
        for (attempt in backoffsMs.indices) {
            if (backoffsMs[attempt] > 0L) delay(backoffsMs[attempt])
            val downloaded = attemptDownload(song, partialFile)
            if (downloaded != null) {
                val (ext, sizeBytes) = downloaded
                val finalFile = File(dir, "${safe(song.videoId)}.$ext")
                if (finalFile.exists()) finalFile.delete()
                if (!partialFile.renameTo(finalFile)) {
                    partialFile.delete()
                    return false
                }
                val updated = _records.value.filterNot { it.song.videoId == song.videoId } + WatchDownloadedTrack(
                    song = song.copy(audioStreamUrl = "file://${finalFile.absolutePath}"),
                    localFilePath = finalFile.absolutePath,
                    sizeBytes = sizeBytes
                )
                applyRecords(updated)
                saveCatalog()
                return true
            }
        }
        partialFile.delete()
        return false
    }

    private suspend fun attemptDownload(song: SongInfo, partialFile: File): Pair<String, Long>? {
        val triedUrls = HashSet<String>()
        suspend fun tryCandidate(url: String?): Pair<String, Long>? {
            if (url.isNullOrBlank() || url.startsWith("file://") || !triedUrls.add(url)) return null
            return ResumableHttpDownloader.tryUrl(url, partialFile) { pct ->
                _progress.update { it + (song.videoId to pct.coerceIn(0.02f, 0.99f)) }
            }
        }

        // 1. Direct podcast enclosure if episode.
        if (song.isEpisode) {
            tryCandidate(song.audioStreamUrl)?.let { return it }
        }

        // 2. Primary stream resolution (NORMAL quality suits watch storage & bandwidth).
        val primary = runCatching {
            ProviderRouter.shared.resolveStream(
                trackRef = song.videoId,
                title = song.title,
                artist = song.artist,
                durationSeconds = song.durationSeconds,
                quality = StreamQuality.NORMAL
            )
        }.getOrNull()
        val primaryProvider = (primary as? StreamResult.Success)?.providerName
        tryCandidate((primary as? StreamResult.Success)?.streamUrl)?.let { return it }

        // 3. Refresh URL (compat HIGH/M4A tier) before giving up on primary provider.
        ProviderRouter.shared.invalidateCache(song.videoId, song.title, song.artist)
        val refreshed = runCatching {
            ProviderRouter.shared.resolveStream(
                trackRef = song.videoId,
                title = song.title,
                artist = song.artist,
                durationSeconds = song.durationSeconds,
                quality = StreamQuality.HIGH
            )
        }.getOrNull()
        tryCandidate((refreshed as? StreamResult.Success)?.streamUrl)?.let { return it }

        // 4. Explicit cross-provider fallback (e.g. Saavn <-> YouTube).
        if (primaryProvider != null) {
            val fallback = runCatching {
                ProviderRouter.shared.resolveStream(
                    trackRef = song.videoId,
                    title = song.title,
                    artist = song.artist,
                    durationSeconds = song.durationSeconds,
                    excludedProviders = setOf(primaryProvider),
                    quality = StreamQuality.NORMAL
                )
            }.getOrNull()
            tryCandidate((fallback as? StreamResult.Success)?.streamUrl)?.let { return it }
        }

        // 5. Fallback to any direct HTTP URL already carried on SongInfo.
        return tryCandidate(song.audioStreamUrl)
    }

    private fun hasNetwork(): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching true
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private fun safe(id: String) = safeFileName(id)

    companion object {
        internal fun safeFileName(id: String): String = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

        internal fun findLocalAudioFile(dir: File, id: String, recordedPath: String? = null): File? {
            if (!recordedPath.isNullOrBlank()) {
                val recFile = File(recordedPath)
                if (recFile.exists() && recFile.length() > 10_000L) return recFile
            }
            val base = safeFileName(id)
            return listOf("m4a", "mp3", "webm", "ogg", "aac", "audio")
                .map { ext -> File(dir, "$base.$ext") }
                .firstOrNull { it.exists() && it.length() > 10_000L }
        }

        @Volatile
        private var instance: WatchDownloads? = null
        fun get(context: Context): WatchDownloads = instance ?: synchronized(this) {
            instance ?: WatchDownloads(context.applicationContext).also { instance = it }
        }
    }
}
