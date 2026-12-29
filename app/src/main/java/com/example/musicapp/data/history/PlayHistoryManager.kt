package com.example.musicapp.data.history

import android.content.Context
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar

@Serializable
data class PlayedSongRecord(
    val id: String,
    val userId: String,
    val videoId: String,
    val title: String,
    val artist: String,
    val albumArtUrl: String,
    val playedAtMs: Long = System.currentTimeMillis()
)

data class MonthlyCapsuleStats(
    val monthName: String,
    val year: Int,
    val totalMinutes: Int,
    val topArtist: String,
    val topSongTitle: String,
    val topSongArtist: String,
    val topSongUrl: String,
    val playCount: Int,
    val uniqueArtistsCount: Int
)

class PlayHistoryManager private constructor(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }
    private val historyFile = File(context.filesDir, "play_history.json")
    private val historyBackupFile = File(context.filesDir, "play_history.backup.json")
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rivara-history-writer").apply { isDaemon = true }
    }

    private val _history = MutableStateFlow<List<PlayedSongRecord>>(emptyList())
    val history: StateFlow<List<PlayedSongRecord>> = _history.asStateFlow()

    init {
        loadHistory()
    }

    private fun loadHistory() {
        fun read(file: File): List<PlayedSongRecord>? =
            if (!file.exists()) null
            else runCatching { json.decodeFromString<List<PlayedSongRecord>>(file.readText()) }.getOrNull()
        _history.value = read(historyFile) ?: read(historyBackupFile) ?: emptyList()
    }

    private fun saveHistory() {
        writer.execute {
            try {
                val content = json.encodeToString(_history.value)
                com.example.musicapp.data.storage.AtomicFiles.writeText(historyFile, content)
                com.example.musicapp.data.storage.AtomicFiles.writeText(historyBackupFile, content)
            } catch (e: Exception) {
                android.util.Log.e("PlayHistoryManager", "Could not save play history", e)
            }
        }
    }

    fun recordPlay(song: SongInfo, userId: String) {
        val record = PlayedSongRecord(
            id = "rec_${System.currentTimeMillis()}_${(1000..9999).random()}",
            userId = userId,
            videoId = song.videoId,
            title = song.title,
            artist = song.artist,
            albumArtUrl = song.albumArtUrl,
            playedAtMs = System.currentTimeMillis()
        )
        // Keep newest at front, cap at 500 items
        _history.update { (listOf(record) + it).take(500) }
        saveHistory()
    }

    fun getUserHistory(userId: String): List<PlayedSongRecord> {
        return _history.value.filter { it.userId == userId || it.userId.isEmpty() }
    }

    fun getMonthlyStats(userId: String, targetMonth: Int, targetYear: Int): MonthlyCapsuleStats {
        val coreHistory = _history.value.map {
            com.example.musicapp.data.recommend.CorePlayedSongRecord(
                id = it.id,
                userId = it.userId,
                videoId = it.videoId,
                title = it.title,
                artist = it.artist,
                albumArtUrl = it.albumArtUrl,
                playedAtMs = it.playedAtMs
            )
        }
        val coreEvents = com.example.musicapp.data.recommend.ListeningLog.getInstance(context).forUser(userId).map {
            com.example.musicapp.data.recommend.CoreListenEvent(
                userId = it.userId,
                videoId = it.videoId,
                title = it.title,
                artist = it.artist,
                language = it.language,
                atMs = it.atMs,
                listenedMs = it.listenedMs,
                durationMs = it.durationMs,
                completed = it.completed,
                skipped = it.skipped,
                hourOfDay = it.hourOfDay
            )
        }
        val coreStats = com.example.musicapp.data.recommend.SoundCapsuleCalculator.computeMonthlyStats(
            history = coreHistory,
            listenEvents = coreEvents,
            userId = userId,
            targetMonth = targetMonth,
            targetYear = targetYear
        )
        return MonthlyCapsuleStats(
            monthName = coreStats.monthName,
            year = coreStats.year,
            totalMinutes = coreStats.totalMinutes,
            topArtist = coreStats.topArtist,
            topSongTitle = coreStats.topSongTitle,
            topSongArtist = coreStats.topSongArtist,
            topSongUrl = coreStats.topSongUrl,
            playCount = coreStats.playCount,
            uniqueArtistsCount = coreStats.uniqueArtistsCount.coerceAtLeast(1)
        )
    }

    companion object {
        @Volatile
        private var instance: PlayHistoryManager? = null

        fun getInstance(context: Context): PlayHistoryManager {
            return instance ?: synchronized(this) {
                instance ?: PlayHistoryManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
