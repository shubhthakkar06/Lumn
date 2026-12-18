package com.example.musicapp.data.recommend

import android.content.Context
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

/** One listen: how much of the song was heard and whether it finished or was skipped. */
@Serializable
data class ListenEvent(
    val userId: String,
    val videoId: String,
    val title: String,
    val artist: String,
    val language: String = "",
    val atMs: Long,
    val listenedMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val skipped: Boolean,
    val hourOfDay: Int = -1
)

/** Search query or clicked search result recorded continuously to learn user intent & taste. */
@Serializable
data class SearchSignal(
    val userId: String,
    val query: String,
    val clickedVideoId: String = "",
    val clickedTitle: String = "",
    val clickedArtist: String = "",
    val atMs: Long = System.currentTimeMillis()
)

/**
 * On-device listening & search history with real signals (finished, skipped, how long,
 * time-of-day, search queries, and clicked results), kept only on this phone.
 */
class ListeningLog private constructor(context: Context) {
    private val file = File(context.filesDir, "listening_log.json")
    private val searchFile = File(context.filesDir, "search_signals.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "rivara-listening-log").apply { isDaemon = true } }

    private val _events = MutableStateFlow(loadEvents())
    val events: StateFlow<List<ListenEvent>> = _events.asStateFlow()

    private val _searches = MutableStateFlow(loadSearches())
    val searches: StateFlow<List<SearchSignal>> = _searches.asStateFlow()

    private fun loadEvents(): List<ListenEvent> = runCatching {
        if (file.exists()) json.decodeFromString<List<ListenEvent>>(file.readText()) else emptyList()
    }.getOrDefault(emptyList())

    private fun loadSearches(): List<SearchSignal> = runCatching {
        if (searchFile.exists()) json.decodeFromString<List<SearchSignal>>(searchFile.readText()) else emptyList()
    }.getOrDefault(emptyList())

    fun record(event: ListenEvent) {
        val stamped = if (event.hourOfDay >= 0) event else event.copy(
            hourOfDay = Calendar.getInstance().apply { timeInMillis = event.atMs }.get(Calendar.HOUR_OF_DAY)
        )
        _events.update { (it + stamped).takeLast(MAX_EVENTS) }
        writer.execute { runCatching { AtomicFiles.writeText(file, json.encodeToString(_events.value)) } }
    }

    fun recordSearch(signal: SearchSignal) {
        if (signal.query.isBlank() && signal.clickedTitle.isBlank()) return
        _searches.update { list ->
            // Collapse identical consecutive search queries without a click.
            val cleaned = if (signal.clickedVideoId.isBlank() && list.lastOrNull()?.let {
                    it.userId == signal.userId && it.query.equals(signal.query, ignoreCase = true) && it.clickedVideoId.isBlank()
                } == true) {
                list.dropLast(1)
            } else list
            (cleaned + signal).takeLast(MAX_SEARCHES)
        }
        writer.execute { runCatching { AtomicFiles.writeText(searchFile, json.encodeToString(_searches.value)) } }
    }

    fun forUser(userId: String): List<ListenEvent> = _events.value.filter { it.userId == userId }

    fun searchesForUser(userId: String): List<SearchSignal> = _searches.value.filter { it.userId == userId }

    companion object {
        private const val MAX_EVENTS = 5_000
        private const val MAX_SEARCHES = 1_000

        @Volatile private var instance: ListeningLog? = null

        fun getInstance(context: Context): ListeningLog = instance ?: synchronized(this) {
            instance ?: ListeningLog(context.applicationContext).also { instance = it }
        }
    }
}
