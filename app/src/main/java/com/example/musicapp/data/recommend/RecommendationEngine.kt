package com.example.musicapp.data.recommend

import android.content.Context
import com.example.musicapp.data.artist.ArtistFollowManager
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.catalog.AlbumRef
import com.example.musicapp.data.catalog.ArtistRef
import com.example.musicapp.data.catalog.SaavnCatalog
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar

typealias MixCard = CoreMixCard

/**
 * Android facade over `:core`'s [RecommendationCore], feeding Android [ListeningLog],
 * [PlaylistManager], [ArtistFollowManager], [UserManager], and [SettingsManager].
 */
class RecommendationEngine private constructor(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    data class Taste(
        val artistAffinity: Map<String, Double>,
        val playCounts: Map<String, Int>,
        val skipCounts: Map<String, Int>,
        val recentlyPlayed: Set<String>,
        val languageShare: Map<String, Double>,
        val favoriteSongs: List<SongInfo>,
        val topArtists: List<String>,
        val recentSearchQueries: List<String> = emptyList(),
        val timeBucketFavorites: List<SongInfo> = emptyList()
    ) {
        val maxAffinity: Double = artistAffinity.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0

        fun toCore(): TasteProfile = TasteProfile(
            artistAffinity = artistAffinity,
            playCounts = playCounts,
            skipCounts = skipCounts,
            recentlyPlayed = recentlyPlayed,
            languageShare = languageShare,
            favoriteSongs = favoriteSongs,
            topArtists = topArtists,
            recentSearchQueries = recentSearchQueries,
            timeBucketFavorites = timeBucketFavorites
        )
    }

    private var tasteCache: Pair<Long, Taste>? = null

    fun taste(): Taste {
        tasteCache?.takeIf { System.currentTimeMillis() - it.first < 60_000 }?.let { return it.second }
        val user = UserManager.getInstance(context).currentUser.value
        val log = ListeningLog.getInstance(context)
        val events = log.forUser(user.id).map {
            CoreListenEvent(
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
        val searches = log.searchesForUser(user.id).map {
            CoreSearchSignal(
                userId = it.userId,
                query = it.query,
                clickedVideoId = it.clickedVideoId,
                clickedTitle = it.clickedTitle,
                clickedArtist = it.clickedArtist,
                atMs = it.atMs
            )
        }
        val pm = PlaylistManager.getInstance(context)
        val profile = RecommendationCore.computeTaste(
            events = events,
            searches = searches,
            likedSongs = pm.likedSongs.value,
            playlistSongs = pm.playlists.value.flatMap { it.songs },
            followedArtists = ArtistFollowManager.getInstance(context).followedArtists.value.toList(),
            selectedArtists = user.selectedArtists
        )
        val taste = Taste(
            artistAffinity = profile.artistAffinity,
            playCounts = profile.playCounts,
            skipCounts = profile.skipCounts,
            recentlyPlayed = profile.recentlyPlayed,
            languageShare = profile.languageShare,
            favoriteSongs = profile.favoriteSongs,
            topArtists = profile.topArtists,
            recentSearchQueries = profile.recentSearchQueries,
            timeBucketFavorites = profile.timeBucketFavorites
        )
        tasteCache = System.currentTimeMillis() to taste
        return taste
    }

    fun invalidateTaste() {
        tasteCache = null
    }

    private fun explore(): Double = SettingsManager.getInstance(context).discoveryLevel.value / 100.0

    fun rank(
        candidates: List<SongInfo>,
        limit: Int,
        exclude: Set<String> = emptySet(),
        noveltyBias: Double = 0.0,
        blockedTitles: Set<String> = emptySet(),
        seedArtist: String? = null
    ): List<SongInfo> = RecommendationCore.rank(
        candidates = candidates,
        taste = taste().toCore(),
        discoveryRatio = explore(),
        limit = limit,
        exclude = exclude,
        noveltyBias = noveltyBias,
        blockedTitles = blockedTitles,
        seedArtist = seedArtist
    )

    suspend fun saavnPid(song: SongInfo): String? = RecommendationCore.saavnPid(song)

    suspend fun artist(name: String): ArtistRef? = RecommendationCore.artist(name)

    suspend fun radioContinuation(seeds: List<SongInfo>, exclude: Set<String>, count: Int): List<SongInfo> =
        RecommendationCore.radioContinuation(seeds, exclude, count, taste().toCore(), explore())

    suspend fun songRadio(seed: SongInfo, count: Int = 35): List<SongInfo> = withContext(Dispatchers.IO) {
        val next = radioContinuation(listOf(seed), setOf(seed.videoId), count - 1)
        listOf(seed) + next
    }

    suspend fun artistRadio(name: String, count: Int = 40): List<SongInfo> =
        mixSongs("radio:artist:$name").take(count)

    suspend fun dailyMixes(): List<MixCard> =
        RecommendationCore.dailyMixes(
            taste().toCore(),
            UserManager.getInstance(context).currentUser.value.selectedArtists
        )

    suspend fun suggestedPlaylists(): List<MixCard> =
        RecommendationCore.suggestedPlaylists(
            taste = taste().toCore(),
            selectedArtists = UserManager.getInstance(context).currentUser.value.selectedArtists,
            existingPlaylistNamesLower = PlaylistManager.getInstance(context).playlists.value.map { it.name.lowercase() }.toSet()
        )

    suspend fun freshFinds(): List<SongInfo> = withContext(Dispatchers.IO) {
        val user = UserManager.getInstance(context).currentUser.value
        val cal = Calendar.getInstance()
        val key = "${user.id}:${cal.get(Calendar.YEAR)}:${cal.get(Calendar.WEEK_OF_YEAR)}"
        loadCached("fresh_finds.json", key)?.let { return@withContext it }

        val taste = taste()
        val seeds = taste.favoriteSongs.take(8).ifEmpty {
            user.selectedArtists.take(3).flatMap { RecommendationCore.topSongsOf(it, 2) }
        }
        val pids = seeds.mapNotNull { RecommendationCore.saavnPid(it) }
        val ytPool = coroutineScope {
            seeds.take(2).mapNotNull { s ->
                async { RecommendationCore.radioContinuation(listOf(s), emptySet(), 10, taste.toCore(), explore()) }
            }.awaitAll().flatten()
        }
        val candidates = coroutineScope {
            val reco = pids.map { async { SaavnCatalog.recommendations(it) } }
            val station = async { SaavnCatalog.station(pids.take(5), 30) }
            reco.awaitAll().flatten() + station.await() + ytPool
        }
        val familiar = taste.topArtists.take(3).toSet()
        val fresh = candidates.filter { song ->
            val credits = song.artist.lowercase()
            (taste.playCounts[song.videoId] ?: 0) == 0 && familiar.none { credits.contains(it) }
        }
        val result = rank(fresh, 30, noveltyBias = 0.4)
        if (result.isNotEmpty()) saveCached("fresh_finds.json", key, result)
        result
    }

    suspend fun releaseRadarAlbums(): List<AlbumRef> = withContext(Dispatchers.IO) {
        val taste = taste()
        val followed = ArtistFollowManager.getInstance(context).followedArtists.value
        val artists = (followed + taste.topArtists).distinct().take(10)
        val year = Calendar.getInstance().get(Calendar.YEAR)
        coroutineScope {
            artists.map { name ->
                async {
                    val ref = artist(name) ?: return@async emptyList()
                    SaavnCatalog.artistPage(ref.id, latestFirst = true)?.albums.orEmpty()
                        .filter { (it.year.toIntOrNull() ?: 0) >= year - 1 }
                        .take(3)
                }
            }.awaitAll().flatten()
        }.distinctBy { it.id }.sortedByDescending { it.releaseDate.ifBlank { it.year } }.take(20)
    }

    suspend fun becauseYouListened(): Pair<SongInfo, List<SongInfo>>? = withContext(Dispatchers.IO) {
        val seed = taste().favoriteSongs.firstOrNull() ?: return@withContext null
        val songs = songRadio(seed, 13).drop(1)
        if (songs.isEmpty()) null else seed to songs
    }

    suspend fun mixSongs(mixId: String): List<SongInfo> =
        RecommendationCore.mixSongs(
            mixId = mixId,
            taste = taste().toCore(),
            discoveryRatio = explore(),
            selectedArtists = UserManager.getInstance(context).currentUser.value.selectedArtists
        )

    @Serializable
    private data class CachedSongs(val key: String, val songs: List<SongInfo>)

    private fun loadCached(name: String, key: String): List<SongInfo>? = runCatching {
        val file = File(context.filesDir, name)
        if (!file.exists()) return null
        json.decodeFromString<CachedSongs>(file.readText()).takeIf { it.key == key }?.songs
    }.getOrNull()

    private fun saveCached(name: String, key: String, songs: List<SongInfo>) {
        runCatching {
            AtomicFiles.writeText(
                File(context.filesDir, name),
                json.encodeToString(CachedSongs(key, songs.map { it.copy(audioStreamUrl = null) }))
            )
        }
    }

    companion object {
        fun primaryArtist(artist: String): String = RecommendationCore.primaryArtist(artist)
        fun canonicalTitleKey(title: String): String = RecommendationCore.canonicalTitleKey(title)

        @Volatile private var instance: RecommendationEngine? = null

        fun getInstance(context: Context): RecommendationEngine = instance ?: synchronized(this) {
            instance ?: RecommendationEngine(context.applicationContext).also { instance = it }
        }
    }
}
