package com.example.musicapp.desktop.data

import com.example.musicapp.data.network.ResumableHttpDownloader
import com.example.musicapp.desktop.model.DesktopSong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class DesktopDownloadManager(
    private val musicRepository: DesktopMusicRepository = DesktopMusicRepository()
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    val downloadDir: File
        get() = DesktopPreferences.effectiveDownloadsDir()

    private val metadataFile: File
        get() = File(DesktopPreferences.appHomeDir, "downloaded_songs.json")

    private val _downloadedSongs = MutableStateFlow<List<DesktopSong>>(emptyList())
    val downloadedSongs: StateFlow<List<DesktopSong>> = _downloadedSongs.asStateFlow()

    private val _downloadingIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingIds: StateFlow<Set<String>> = _downloadingIds.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    private val _isOfflineOnly = MutableStateFlow(DesktopPreferences.config.value.offlineMode)
    val isOfflineOnly: StateFlow<Boolean> = _isOfflineOnly.asStateFlow()

    private val downloadSemaphore = Semaphore(3)

    init {
        loadMetadata()
    }

    fun toggleOfflineOnly() {
        setOfflineOnly(!_isOfflineOnly.value)
    }

    fun setOfflineOnly(enabled: Boolean) {
        _isOfflineOnly.value = enabled
        DesktopPreferences.update { it.copy(offlineMode = enabled) }
    }

    fun getDownloadedSong(songId: String): DesktopSong? =
        _downloadedSongs.value.firstOrNull { it.id == songId }

    fun getDownloadedFilePath(songId: String): String? {
        val downloaded = _downloadedSongs.value.firstOrNull { it.id == songId }
        val path = downloaded?.audioUrl
        if (path != null && File(path).exists() && File(path).length() > 50_000) {
            return path
        }
        val safeId = safeName(songId)
        val dir = downloadDir
        return listOf("m4a", "mp3", "webm", "ogg", "aac", "flac", "wav")
            .map { ext -> File(dir, "$safeId.$ext") }
            .firstOrNull { it.exists() && it.length() > 50_000 }
            ?.absolutePath
    }

    fun isDownloaded(songId: String): Boolean = getDownloadedFilePath(songId) != null

    fun isDownloading(songId: String): Boolean = _downloadingIds.value.contains(songId)

    fun downloadPlaylist(songs: List<DesktopSong>) {
        songs.forEach { song ->
            if (!isDownloaded(song.id) && !isDownloading(song.id)) {
                downloadSong(song)
            }
        }
    }

    fun removePlaylistDownloads(songs: List<DesktopSong>) {
        val songIds = songs.map { it.id }.toSet()
        _downloadedSongs.value.filter { it.id in songIds }.forEach { song ->
            deleteFilesFor(song.id, song.audioUrl)
        }
        _downloadedSongs.value = _downloadedSongs.value.filter { it.id !in songIds }
        saveMetadata()
    }

    fun isPlaylistDownloaded(songs: List<DesktopSong>): Boolean =
        songs.isNotEmpty() && songs.all { isDownloaded(it.id) }

    fun isPlaylistDownloading(songs: List<DesktopSong>): Boolean =
        songs.any { isDownloading(it.id) }

    fun getDownloadedCount(songs: List<DesktopSong>): Int =
        songs.count { isDownloaded(it.id) }

    fun downloadSong(song: DesktopSong, onComplete: ((Boolean) -> Unit)? = null) {
        if (isDownloaded(song.id) || isDownloading(song.id)) return
        _downloadingIds.update { it + song.id }
        _downloadProgress.update { it + (song.id to 0.02f) }

        scope.launch {
            var success = false
            try {
                downloadSemaphore.withPermit {
                    val dir = downloadDir
                    val safeId = safeName(song.id)
                    val partialFile = File(dir, "$safeId.partial")

                    val result = ResumableHttpDownloader.downloadWithRetries(
                        urlCandidates = {
                            buildList {
                                song.audioUrl?.takeIf { it.startsWith("http") && song.isEpisode }?.let(::add)
                                musicRepository.resolveAudioUrl(song, forDownload = true)?.let(::add)
                                musicRepository.resolveFallbackAudioUrl(song, forDownload = true)?.let(::add)
                                song.audioUrl?.takeIf { it.startsWith("http") }?.let(::add)
                            }.distinct()
                        },
                        partialFile = partialFile,
                        onProgress = { p -> _downloadProgress.update { it + (song.id to p) } }
                    )

                    if (result != null) {
                        val (ext, _) = result
                        val targetFile = File(dir, "$safeId.$ext")
                        if (targetFile.exists()) targetFile.delete()
                        if (partialFile.renameTo(targetFile)) {
                            val offlineSong = song.copy(audioUrl = targetFile.absolutePath)
                            _downloadedSongs.update { list -> list.filter { it.id != song.id } + offlineSong }
                            saveMetadata()
                            success = true
                        } else {
                            partialFile.delete()
                        }
                    } else {
                        partialFile.delete()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                _downloadingIds.update { it - song.id }
                _downloadProgress.update { it - song.id }
                onComplete?.invoke(success)
            }
        }
    }

    /** Creates a local DesktopSong entry for a user-dropped local audio file without copying unnecessarily. */
    fun registerLocalAudioFile(file: File): DesktopSong? {
        if (!file.exists() || !file.isFile || file.length() < 4096) return null
        val ext = file.extension.lowercase()
        if (ext !in setOf("mp3", "m4a", "flac", "wav", "ogg", "opus", "aac", "webm")) return null
        val baseTitle = file.nameWithoutExtension
        val parts = baseTitle.split(" - ", limit = 2)
        val artist = if (parts.size == 2) parts[0].trim() else "Local File"
        val title = if (parts.size == 2) parts[1].trim() else baseTitle
        val id = "local_${file.absolutePath.hashCode().toUInt()}"
        val song = DesktopSong(
            id = id,
            title = title,
            artist = artist,
            album = file.parentFile?.name.orEmpty().ifBlank { "Local Files" },
            durationSeconds = 0L,
            audioUrl = file.absolutePath
        )
        _downloadedSongs.update { list -> list.filter { it.id != song.id } + song }
        saveMetadata()
        return song
    }

    fun removeDownload(songId: String) {
        val existing = _downloadedSongs.value.firstOrNull { it.id == songId }
        deleteFilesFor(songId, existing?.audioUrl)
        _downloadedSongs.value = _downloadedSongs.value.filter { it.id != songId }
        saveMetadata()
    }

    fun clearAllDownloads() {
        downloadDir.listFiles()?.forEach { it.delete() }
        _downloadedSongs.value = emptyList()
        saveMetadata()
    }

    private fun deleteFilesFor(songId: String, storedPath: String?) {
        val safeId = safeName(songId)
        listOf("mp3", "m4a", "webm", "ogg", "aac", "partial").forEach { ext ->
            File(downloadDir, "$safeId.$ext").delete()
        }
        if (!storedPath.isNullOrBlank() && !songId.startsWith("local_")) {
            val f = File(storedPath)
            if (f.exists() && f.parentFile == downloadDir) f.delete()
        }
    }

    private fun safeName(songId: String): String = songId.replace(Regex("[^a-zA-Z0-9_-]"), "_")

    private fun loadMetadata() {
        val legacyMeta = File(File(DesktopPreferences.appHomeDir, "downloads"), "downloaded_songs.json")
        val target = if (metadataFile.exists()) metadataFile else legacyMeta
        runCatching {
            if (target.exists()) {
                val list = json.decodeFromString<List<DesktopSong>>(target.readText())
                _downloadedSongs.value = list.filter { it.audioUrl != null && File(it.audioUrl).exists() }
            }
        }.onFailure { _downloadedSongs.value = emptyList() }
    }

    private fun saveMetadata() {
        runCatching { metadataFile.writeText(json.encodeToString(_downloadedSongs.value)) }
    }
}
