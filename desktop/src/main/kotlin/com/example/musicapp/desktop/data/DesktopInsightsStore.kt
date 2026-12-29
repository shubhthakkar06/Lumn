package com.example.musicapp.desktop.data

import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.recommend.CoreListenEvent
import com.example.musicapp.data.recommend.CoreMixCard
import com.example.musicapp.data.recommend.CorePlayedSongRecord
import com.example.musicapp.data.recommend.CoreSearchSignal
import com.example.musicapp.data.recommend.RecommendationCore
import com.example.musicapp.data.recommend.SoundCapsuleCalculator
import com.example.musicapp.data.recommend.TasteProfile
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.model.toDesktopSong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * Tracks real play history, listening duration/skip signals, and search signals on Desktop,
 * backing both the real-time Sound Capsule stats screen and RecommendationCore radio/mixes.
 */
object DesktopInsightsStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val dir = File(System.getProperty("user.home"), ".rivara").apply { mkdirs() }
    private val historyFile = File(dir, "play_history.json")
    private val eventsFile = File(dir, "listening_log.json")
    private val searchesFile = File(dir, "search_signals.json")
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rivara-desktop-insights").apply { isDaemon = true }
    }

    private val _history = MutableStateFlow<List<CorePlayedSongRecord>>(load(historyFile))
    val history: StateFlow<List<CorePlayedSongRecord>> = _history.asStateFlow()

    private val _events = MutableStateFlow<List<CoreListenEvent>>(load(eventsFile))
    val events: StateFlow<List<CoreListenEvent>> = _events.asStateFlow()

    private val _searches = MutableStateFlow<List<CoreSearchSignal>>(load(searchesFile))
    val searches: StateFlow<List<CoreSearchSignal>> = _searches.asStateFlow()

    fun recordPlay(song: DesktopSong, userId: String) {
        val now = System.currentTimeMillis()
        val rec = CorePlayedSongRecord(
            id = "rec_${now}_${(1000..9999).random()}",
            userId = userId,
            videoId = song.id,
            title = song.title,
            artist = song.artist,
            albumArtUrl = song.albumArtUrl,
            playedAtMs = now
        )
        _history.update { (listOf(rec) + it).take(500) }
        writer.execute { save(historyFile, _history.value) }
    }

    fun recordListenEvent(
        song: DesktopSong,
        userId: String,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        skipped: Boolean
    ) {
        if (listenedMs <= 0L && !skipped) return
        val now = System.currentTimeMillis()
        val ev = CoreListenEvent(
            userId = userId,
            videoId = song.id,
            title = song.title,
            artist = song.artist,
            atMs = now,
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            skipped = skipped,
            hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        )
        _events.update { (it + ev).takeLast(5_000) }
        writer.execute { save(eventsFile, _events.value) }
    }

    fun recordSearch(query: String, userId: String, clicked: DesktopSong? = null) {
        if (query.isBlank() && clicked == null) return
        val sig = CoreSearchSignal(
            userId = userId,
            query = query.trim(),
            clickedVideoId = clicked?.id.orEmpty(),
            clickedTitle = clicked?.title.orEmpty(),
            clickedArtist = clicked?.artist.orEmpty(),
            atMs = System.currentTimeMillis()
        )
        _searches.update { list -> (list + sig).takeLast(1_000) }
        writer.execute { save(searchesFile, _searches.value) }
    }

    fun recentSongs(userId: String, limit: Int = 20): List<DesktopSong> =
        _history.value
            .filter { it.userId == userId || it.userId.isEmpty() }
            .distinctBy { it.videoId }
            .take(limit)
            .map { DesktopSong(id = it.videoId, title = it.title, artist = it.artist, albumArtUrl = it.albumArtUrl) }

    fun monthlyStats(userId: String, monthOffset: Int = 0) = Calendar.getInstance().let { cal ->
        cal.add(Calendar.MONTH, monthOffset)
        SoundCapsuleCalculator.computeMonthlyStats(
            history = _history.value,
            listenEvents = _events.value,
            userId = userId,
            targetMonth = cal.get(Calendar.MONTH),
            targetYear = cal.get(Calendar.YEAR)
        )
    }

    fun tasteProfile(
        userId: String,
        likedSongs: List<DesktopSong>,
        playlistSongs: List<DesktopSong>
    ): TasteProfile = RecommendationCore.computeTaste(
        events = _events.value.filter { it.userId == userId || it.userId.isEmpty() },
        searches = _searches.value.filter { it.userId == userId || it.userId.isEmpty() },
        likedSongs = likedSongs.map { it.toCoreSongInfo() },
        playlistSongs = playlistSongs.map { it.toCoreSongInfo() },
        followedArtists = emptyList(),
        selectedArtists = emptyList()
    )

    suspend fun dailyMixes(
        userId: String,
        likedSongs: List<DesktopSong>,
        playlistSongs: List<DesktopSong>
    ): List<CoreMixCard> {
        val taste = tasteProfile(userId, likedSongs, playlistSongs)
        return RecommendationCore.dailyMixes(taste, emptyList())
    }

    suspend fun suggestedPlaylists(
        userId: String,
        likedSongs: List<DesktopSong>,
        playlistSongs: List<DesktopSong>,
        existingPlaylistNamesLower: Set<String>
    ): List<CoreMixCard> {
        val taste = tasteProfile(userId, likedSongs, playlistSongs)
        return RecommendationCore.suggestedPlaylists(taste, emptyList(), existingPlaylistNamesLower)
    }

    suspend fun mixSongs(
        mixId: String,
        userId: String,
        likedSongs: List<DesktopSong>,
        playlistSongs: List<DesktopSong>
    ): List<DesktopSong> {
        val taste = tasteProfile(userId, likedSongs, playlistSongs)
        val discoveryRatio = DesktopPreferences.config.value.playback.discoveryLevel / 100.0
        return RecommendationCore.mixSongs(mixId, taste, discoveryRatio, emptyList())
            .map { it.toDesktopSong() }
    }

    suspend fun radioContinuation(
        seeds: List<DesktopSong>,
        excludeIds: Set<String>,
        userId: String,
        likedSongs: List<DesktopSong>,
        playlistSongs: List<DesktopSong>,
        count: Int = 15
    ): List<DesktopSong> {
        val taste = tasteProfile(userId, likedSongs, playlistSongs)
        val discoveryRatio = DesktopPreferences.config.value.playback.discoveryLevel / 100.0
        val coreSeeds = seeds.map { it.toCoreSongInfo() }
        return RecommendationCore.radioContinuation(coreSeeds, excludeIds, count, taste, discoveryRatio)
            .map { it.toDesktopSong() }
    }

    private inline fun <reified T> load(file: File): List<T> = runCatching {
        if (file.exists()) json.decodeFromString<List<T>>(file.readText()) else emptyList()
    }.getOrDefault(emptyList())

    private inline fun <reified T> save(file: File, value: List<T>) {
        runCatching { json.encodeToString(value) }.onSuccess { text ->
            runCatching { file.writeText(text) }
        }
    }
}
