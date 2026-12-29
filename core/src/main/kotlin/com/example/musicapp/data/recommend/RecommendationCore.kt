package com.example.musicapp.data.recommend

import com.example.musicapp.data.catalog.AlbumRef
import com.example.musicapp.data.catalog.ArtistRef
import com.example.musicapp.data.catalog.DeezerArtists
import com.example.musicapp.data.catalog.SaavnCatalog
import com.example.musicapp.data.catalog.YouTubeMusic
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.provider.ProviderRouter
import com.example.musicapp.data.provider.SaavnProvider
import com.example.musicapp.data.provider.TrackMatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln

@Serializable
data class CoreListenEvent(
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

@Serializable
data class CoreSearchSignal(
    val userId: String,
    val query: String,
    val clickedVideoId: String = "",
    val clickedTitle: String = "",
    val clickedArtist: String = "",
    val atMs: Long = System.currentTimeMillis()
)

@Serializable
data class CorePlayedSongRecord(
    val id: String,
    val userId: String,
    val videoId: String,
    val title: String,
    val artist: String,
    val albumArtUrl: String,
    val playedAtMs: Long = System.currentTimeMillis()
)

data class CoreMonthlyCapsuleStats(
    val monthName: String,
    val year: Int,
    val totalMinutes: Int,
    val topArtist: String,
    val topSongTitle: String,
    val topSongArtist: String,
    val topSongUrl: String,
    val playCount: Int,
    val uniqueArtistsCount: Int,
    val topArtistsList: List<Pair<String, Int>> = emptyList()
)

@Serializable
data class CoreMixCard(
    val id: String,
    val title: String,
    val subtitle: String,
    val imageUrl: String,
    val reason: String = ""
)

data class TasteProfile(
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
}

/** Shared Sound Capsule monthly/all-time calculator for Android and Desktop. */
object SoundCapsuleCalculator {
    fun computeMonthlyStats(
        history: List<CorePlayedSongRecord>,
        listenEvents: List<CoreListenEvent>,
        userId: String,
        targetMonth: Int,
        targetYear: Int
    ): CoreMonthlyCapsuleStats {
        val cal = Calendar.getInstance()
        val userRecords = history.filter { it.userId == userId || it.userId.isEmpty() }
        val matching = userRecords.filter { record ->
            cal.timeInMillis = record.playedAtMs
            cal.get(Calendar.MONTH) == targetMonth && cal.get(Calendar.YEAR) == targetYear
        }
        val loggedMs = listenEvents.filter { e ->
            (e.userId == userId || e.userId.isEmpty()).also {
                cal.timeInMillis = e.atMs
            } && cal.get(Calendar.MONTH) == targetMonth && cal.get(Calendar.YEAR) == targetYear
        }.sumOf { it.listenedMs }

        val totalPlays = matching.size
        val totalMinutes = if (loggedMs > 0) (loggedMs / 60_000).toInt() else (totalPlays * 7) / 2
        val artistCounts = matching.groupingBy { it.artist }.eachCount()
        val topArtistsList = artistCounts.entries.sortedByDescending { it.value }.map { it.key to it.value }.take(5)
        val topArtist = topArtistsList.firstOrNull()?.first ?: "Your Top Artist"
        val songCounts = matching.groupingBy { it.videoId }.eachCount()
        val topSongId = songCounts.maxByOrNull { it.value }?.key
        val topRecord = matching.find { it.videoId == topSongId } ?: matching.firstOrNull()

        return CoreMonthlyCapsuleStats(
            monthName = monthName(targetMonth),
            year = targetYear,
            totalMinutes = totalMinutes,
            topArtist = topArtist,
            topSongTitle = topRecord?.title ?: "Top Song",
            topSongArtist = topRecord?.artist ?: topArtist,
            topSongUrl = topRecord?.albumArtUrl ?: "",
            playCount = totalPlays,
            uniqueArtistsCount = artistCounts.size.coerceAtLeast(if (totalPlays > 0) 1 else 0),
            topArtistsList = topArtistsList
        )
    }

    fun monthName(month: Int): String = when (month) {
        Calendar.JANUARY -> "January"
        Calendar.FEBRUARY -> "February"
        Calendar.MARCH -> "March"
        Calendar.APRIL -> "April"
        Calendar.MAY -> "May"
        Calendar.JUNE -> "June"
        Calendar.JULY -> "July"
        Calendar.AUGUST -> "August"
        Calendar.SEPTEMBER -> "September"
        Calendar.OCTOBER -> "October"
        Calendar.NOVEMBER -> "November"
        Calendar.DECEMBER -> "December"
        else -> "October"
    }
}

/**
 * Platform-neutral taste scoring, diversity-aware ranking, radio continuation, and personal mix
 * builder shared between Android `RecommendationEngine` and Desktop.
 */
object RecommendationCore {
    private val json = Json { ignoreUnknownKeys = true }
    private val pidCache = ConcurrentHashMap<String, String>()
    private val ytIdCache = ConcurrentHashMap<String, String>()
    private val artistCache = ConcurrentHashMap<String, ArtistRef>()

    fun computeTaste(
        events: List<CoreListenEvent>,
        searches: List<CoreSearchSignal>,
        likedSongs: List<SongInfo>,
        playlistSongs: List<SongInfo>,
        followedArtists: List<String>,
        selectedArtists: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        currentHour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    ): TasteProfile {
        val affinity = HashMap<String, Double>()
        val plays = HashMap<String, Int>()
        val skips = HashMap<String, Int>()
        val recent = HashSet<String>()
        val langs = HashMap<String, Double>()
        val songScore = HashMap<String, Double>()
        val timeSongScore = HashMap<String, Double>()
        val songById = HashMap<String, SongInfo>()

        for (e in events) {
            val ageDays = (nowMs - e.atMs) / 86_400_000.0
            val decay = exp(-ageDays / 21.0)
            val weight = when {
                e.skipped -> -1.1
                e.completed -> 1.35
                e.durationMs > 0 && e.listenedMs > e.durationMs / 2 -> 0.75
                else -> 0.25
            }
            val artist = primaryArtist(e.artist)
            if (artist.isNotBlank()) affinity[artist] = (affinity[artist] ?: 0.0) + weight * decay
            if (e.skipped) skips[e.videoId] = (skips[e.videoId] ?: 0) + 1 else plays[e.videoId] = (plays[e.videoId] ?: 0) + 1
            if (ageDays < 2.0) recent += e.videoId
            if (e.language.isNotBlank() && !e.skipped) langs[e.language] = (langs[e.language] ?: 0.0) + decay
            if (!e.skipped) {
                songScore[e.videoId] = (songScore[e.videoId] ?: 0.0) + weight * decay
                val evHour = if (e.hourOfDay in 0..23) e.hourOfDay else currentHour
                if (timeBucketForHour(evHour) == timeBucketForHour(currentHour)) {
                    timeSongScore[e.videoId] = (timeSongScore[e.videoId] ?: 0.0) + weight * decay
                }
                songById[e.videoId] = SongInfo(e.videoId, e.title, e.artist, "", language = e.language)
            }
        }

        for (s in searches) {
            val ageDays = (nowMs - s.atMs) / 86_400_000.0
            val decay = exp(-ageDays / 14.0)
            if (s.clickedArtist.isNotBlank()) {
                val a = primaryArtist(s.clickedArtist)
                affinity[a] = (affinity[a] ?: 0.0) + 1.15 * decay
            }
            if (s.clickedVideoId.isNotBlank() && s.clickedTitle.isNotBlank()) {
                songScore[s.clickedVideoId] = (songScore[s.clickedVideoId] ?: 0.0) + 0.9 * decay
                songById.putIfAbsent(s.clickedVideoId, SongInfo(s.clickedVideoId, s.clickedTitle, s.clickedArtist, ""))
            }
        }

        likedSongs.forEach { s ->
            val a = primaryArtist(s.artist)
            if (a.isNotBlank()) affinity[a] = (affinity[a] ?: 0.0) + 2.2
            songScore[s.videoId] = (songScore[s.videoId] ?: 0.0) + 2.2
            songById[s.videoId] = s
            if (s.language.isNotBlank()) langs[s.language] = (langs[s.language] ?: 0.0) + 0.6
        }

        playlistSongs.forEach { s ->
            val a = primaryArtist(s.artist)
            if (a.isNotBlank()) affinity[a] = (affinity[a] ?: 0.0) + 0.55
            songScore[s.videoId] = (songScore[s.videoId] ?: 0.0) + 0.4
            songById.putIfAbsent(s.videoId, s)
            if (s.language.isNotBlank()) langs[s.language] = (langs[s.language] ?: 0.0) + 0.25
        }

        followedArtists.forEach { a -> affinity[a.lowercase()] = (affinity[a.lowercase()] ?: 0.0) + 3.0 }
        selectedArtists.forEach { a -> affinity[a.lowercase()] = (affinity[a.lowercase()] ?: 0.0) + 1.5 }

        val recentSearches = searches
            .sortedByDescending { it.atMs }
            .map { it.query.trim() }
            .filter { it.length >= 3 }
            .distinctBy { it.lowercase() }
            .take(8)

        val totalLang = langs.values.sum().takeIf { it > 0 } ?: 1.0
        return TasteProfile(
            artistAffinity = affinity,
            playCounts = plays,
            skipCounts = skips,
            recentlyPlayed = recent,
            languageShare = langs.mapValues { it.value / totalLang },
            favoriteSongs = songScore.entries.sortedByDescending { it.value }.mapNotNull { songById[it.key] }.take(25),
            topArtists = affinity.entries.filter { it.value > 0 }.sortedByDescending { it.value }.map { it.key }.take(15),
            recentSearchQueries = recentSearches,
            timeBucketFavorites = timeSongScore.entries.sortedByDescending { it.value }.mapNotNull { songById[it.key] }.take(12)
        )
    }

    fun rank(
        candidates: List<SongInfo>,
        taste: TasteProfile,
        discoveryRatio: Double,
        limit: Int,
        exclude: Set<String> = emptySet(),
        noveltyBias: Double = 0.0,
        blockedTitles: Set<String> = emptySet(),
        seedArtist: String? = null
    ): List<SongInfo> {
        val explore = (discoveryRatio + noveltyBias).coerceIn(0.0, 1.0)
        val blockedCanonical = blockedTitles.map(::canonicalTitleKey).filter { it.isNotBlank() }.toSet()
        val seedArtistNorm = seedArtist?.let(::primaryArtist)?.takeIf { it.isNotBlank() }

        val seenTitles = HashSet<String>()
        val scored = candidates.asSequence()
            .filter { it.videoId !in exclude && it.title.isNotBlank() }
            .filter { song ->
                val canon = canonicalTitleKey(song.title)
                canon.isBlank() || canon !in blockedCanonical
            }
            .distinctBy { it.videoId }
            .mapIndexed { index, song ->
                val artist = primaryArtist(song.artist)
                val familiarity = ((taste.artistAffinity[artist] ?: 0.0) / taste.maxAffinity).coerceIn(-1.0, 1.0)
                val plays = taste.playCounts[song.videoId] ?: 0
                val skips = taste.skipCounts[song.videoId] ?: 0
                var score = 1.0 - index * 0.004
                score += familiarity * (0.85 - 0.55 * explore)
                score += if (plays == 0) 0.55 * explore else -0.15 * plays * explore
                if (song.videoId in taste.recentlyPlayed) score -= 1.1
                score -= 0.9 * skips
                if (seedArtistNorm != null && artist == seedArtistNorm) score -= 0.45
                if (taste.languageShare.isNotEmpty() && song.language.isNotBlank()) {
                    score += 0.45 * (taste.languageShare[song.language] ?: -0.2)
                }
                score += 0.02 * ln(1.0 + song.popularityScore / 1_000_000.0)
                song to score
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .toList()

        val perArtistCap = maxOf(2, limit / 6)
        val perArtist = HashMap<String, Int>()
        val out = ArrayList<SongInfo>(limit)
        val deferred = ArrayList<SongInfo>()
        for (song in scored) {
            val titleKey = canonicalTitleKey(song.title).ifBlank { TrackMatching.normalize(song.title) }
            if (!seenTitles.add(titleKey)) continue
            val artist = primaryArtist(song.artist)
            val cap = if (seedArtistNorm != null && artist == seedArtistNorm) 1 else perArtistCap
            val count = perArtist[artist] ?: 0
            if (count >= cap) {
                deferred += song
                continue
            }
            perArtist[artist] = count + 1
            out += song
            if (out.size >= limit) return out
        }
        out += deferred.take(limit - out.size)
        return out
    }

    suspend fun saavnPid(song: SongInfo): String? {
        if (song.videoId.startsWith("saavn_")) return song.videoId.removePrefix("saavn_")
        pidCache[song.videoId]?.let { return it }
        val hits = runCatching { SaavnProvider().search("${song.title} ${song.artist}") }.getOrDefault(emptyList())
        val match = hits.firstOrNull {
            it.videoId.startsWith("saavn_") &&
                TrackMatching.confidence(song.title, song.artist, song.durationSeconds, it) >= TrackMatching.MIN_CONFIDENCE
        } ?: return null
        return match.videoId.removePrefix("saavn_").also { pidCache[song.videoId] = it }
    }

    suspend fun youtubeVideoId(song: SongInfo): String? {
        if (song.videoId.length == 11 && !song.videoId.startsWith("saavn_") && !song.videoId.startsWith("track_")) {
            return song.videoId
        }
        ytIdCache[song.videoId]?.let { return it }
        val hits = runCatching { YouTubeMusic.searchSongs("${song.title} ${song.artist}", 6) }.getOrDefault(emptyList())
        val match = hits.firstOrNull {
            TrackMatching.confidence(song.title, song.artist, song.durationSeconds, it) >= TrackMatching.MIN_CONFIDENCE
        } ?: hits.firstOrNull() ?: return null
        return match.videoId.also { ytIdCache[song.videoId] = it }
    }

    suspend fun artist(name: String): ArtistRef? {
        val key = primaryArtist(name)
        artistCache[key]?.let { return it }
        return SaavnCatalog.findArtist(name)?.also { artistCache[key] = it }
    }

    suspend fun similarArtistNames(name: String, limit: Int): List<String> {
        val ref = artist(name)
        val fromSaavn = ref?.let { SaavnCatalog.artistPage(it.id)?.similar?.map { s -> s.name } }.orEmpty()
        if (fromSaavn.size >= limit) return fromSaavn.take(limit)
        val fromDeezer = runCatching { DeezerArtists.relatedArtistNames(name, limit) }.getOrDefault(emptyList())
        return (fromSaavn + fromDeezer).distinctBy { it.lowercase() }.take(limit)
    }

    suspend fun topSongsOf(name: String, limit: Int): List<SongInfo> {
        val ref = artist(name)
        val saavn = ref?.let { SaavnCatalog.artistPage(it.id)?.topSongs.orEmpty() }.orEmpty()
        if (saavn.isNotEmpty()) return saavn.take(limit)
        return runCatching { YouTubeMusic.artistSongs(name, limit) }.getOrDefault(emptyList())
    }

    suspend fun radioContinuation(
        seeds: List<SongInfo>,
        exclude: Set<String>,
        count: Int,
        taste: TasteProfile,
        discoveryRatio: Double
    ): List<SongInfo> = withContext(Dispatchers.IO) {
        val activeSeeds = seeds.takeLast(3)
        val last = activeSeeds.lastOrNull() ?: return@withContext emptyList()
        val blockedTitles = activeSeeds.map { it.title }.toSet()

        val candidates = coroutineScope {
            val ytJob = async {
                youtubeVideoId(last)?.let { ytId ->
                    runCatching { YouTubeMusic.upNextRadio(ytId, 25) }.getOrDefault(emptyList())
                }.orEmpty()
            }
            val saavnJob = async {
                val pids = activeSeeds.mapNotNull { saavnPid(it) }
                if (pids.isEmpty()) emptyList()
                else {
                    val reco = pids.map { async { SaavnCatalog.recommendations(it) } }
                    val station = async { SaavnCatalog.station(pids, 20) }
                    reco.awaitAll().flatten() + station.await()
                }
            }
            val simArtistsJob = async {
                similarArtistNames(last.artist, 4).map { async { topSongsOf(it, 4) } }.awaitAll().flatten()
            }
            val tasteBridgeJob = async {
                val fav = taste.topArtists.firstOrNull { !it.equals(primaryArtist(last.artist), true) }
                if (fav != null) topSongsOf(fav, 4) else emptyList()
            }
            interleave(listOf(saavnJob.await(), ytJob.await(), simArtistsJob.await(), tasteBridgeJob.await()))
        }

        val ranked = rank(candidates, taste, discoveryRatio, count, exclude, 0.15, blockedTitles, last.artist)
        if (ranked.isNotEmpty()) return@withContext ranked

        val simFallback = similarArtistNames(last.artist, 3).flatMap { topSongsOf(it, 4) }
        rank(simFallback, taste, discoveryRatio, count, exclude, blockedTitles = blockedTitles, seedArtist = last.artist)
            .ifEmpty { fallbackByArtist(last, exclude, count, blockedTitles) }
    }

    private suspend fun fallbackByArtist(
        seed: SongInfo?,
        exclude: Set<String>,
        count: Int,
        blockedTitles: Set<String>
    ): List<SongInfo> {
        seed ?: return emptyList()
        val blocked = blockedTitles.map(::canonicalTitleKey).toSet()
        val artist = primaryArtist(seed.artist)
        return ProviderRouter.shared.search(seed.artist.split(",").first())
            .filter { it.videoId !in exclude && primaryArtist(it.artist) == artist && canonicalTitleKey(it.title) !in blocked }
            .distinctBy { canonicalTitleKey(it.title) }
            .take(count)
    }

    suspend fun dailyMixes(taste: TasteProfile, selectedArtists: List<String>): List<CoreMixCard> = withContext(Dispatchers.IO) {
        val seeds = (taste.topArtists + selectedArtists.map { it.lowercase() }).distinct().take(4)
        coroutineScope {
            seeds.mapIndexed { i, seed ->
                async {
                    val ref = artist(seed) ?: return@async null
                    val related = similarArtistNames(ref.name, 3)
                    CoreMixCard(
                        id = "daily:${i + 1}:${ref.name}",
                        title = "Daily Mix ${i + 1}",
                        subtitle = (listOf(ref.name) + related).take(3).joinToString(", ") + " and more",
                        imageUrl = ref.imageUrl,
                        reason = "Because you listen to ${ref.name}"
                    )
                }
            }.awaitAll().filterNotNull()
        }
    }

    suspend fun suggestedPlaylists(
        taste: TasteProfile,
        selectedArtists: List<String>,
        existingPlaylistNamesLower: Set<String>
    ): List<CoreMixCard> = withContext(Dispatchers.IO) {
        val out = mutableListOf<CoreMixCard>()
        val bucket = currentTimeBucket()
        val vibeArt = taste.timeBucketFavorites.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl
            ?: taste.favoriteSongs.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
        if (taste.favoriteSongs.isNotEmpty() || taste.topArtists.isNotEmpty()) {
            out += CoreMixCard(
                id = "vibe:$bucket",
                title = bucketTitle(bucket),
                subtitle = "Tailored to what you play around this hour",
                imageUrl = vibeArt,
                reason = "Adapts to your daily listening rhythm"
            )
        }
        val recentQuery = taste.recentSearchQueries.firstOrNull()
        if (!recentQuery.isNullOrBlank()) {
            val cover = taste.favoriteSongs.firstOrNull {
                it.title.contains(recentQuery, true) || it.artist.contains(recentQuery, true)
            }?.albumArtUrl?.ifBlank { vibeArt } ?: vibeArt
            out += CoreMixCard(
                id = "searchmix:$recentQuery",
                title = "Inspired by \"$recentQuery\"",
                subtitle = "Tracks & similar artists around your searches",
                imageUrl = cover,
                reason = "Picked from what you've been exploring"
            )
        }
        if (taste.topArtists.isNotEmpty() || selectedArtists.isNotEmpty()) {
            val seedArtist = taste.topArtists.firstOrNull() ?: selectedArtists.first()
            val art = artist(seedArtist)?.imageUrl.orEmpty().ifBlank { vibeArt }
            out += CoreMixCard(
                id = "explore:new",
                title = "Taste Explorer",
                subtitle = "Unheard artists matching your listening profile",
                imageUrl = art,
                reason = "Fresh discoveries shaped by your plays & skips"
            )
        }

        val queries = (taste.recentSearchQueries.take(2) + taste.topArtists.take(2) + selectedArtists.take(1))
            .distinctBy { it.lowercase() }
            .take(3)
        val curated = coroutineScope {
            queries.map { q -> async { runCatching { SaavnCatalog.searchPlaylists(q, 4) }.getOrDefault(emptyList()) } }
                .awaitAll().flatten()
        }.distinctBy { it.id }.filter { it.title.lowercase() !in existingPlaylistNamesLower }.take(6)

        curated.forEach { pl ->
            out += CoreMixCard(
                id = "playlist:${pl.id}",
                title = pl.title,
                subtitle = pl.subtitle.ifBlank { "Curated playlist" },
                imageUrl = pl.imageUrl,
                reason = "Matches your taste profile"
            )
        }
        out.distinctBy { it.id }
    }

    suspend fun mixSongs(
        mixId: String,
        taste: TasteProfile,
        discoveryRatio: Double,
        selectedArtists: List<String>
    ): List<SongInfo> = withContext(Dispatchers.IO) {
        withTimeoutOrNull(45_000) {
            when {
                mixId.startsWith("daily:") -> dailyMixSongs(mixId.substringAfter(':').substringAfter(':'), taste, discoveryRatio)
                mixId.startsWith("vibe:") -> {
                    val seeds = (taste.timeBucketFavorites.take(3) + taste.favoriteSongs.take(3)).distinctBy { it.videoId }.take(3)
                    if (seeds.isEmpty()) dailyMixSongs(taste.topArtists.firstOrNull().orEmpty(), taste, discoveryRatio)
                    else {
                        val pool = coroutineScope { seeds.map { s -> async { radioContinuation(listOf(s), emptySet(), 12, taste, discoveryRatio) } }.awaitAll().flatten() }
                        rank(seeds + pool, taste, discoveryRatio, 30, noveltyBias = 0.1)
                    }
                }
                mixId.startsWith("searchmix:") -> {
                    val query = mixId.removePrefix("searchmix:")
                    val hits = runCatching { ProviderRouter.shared.search(query) }.getOrDefault(emptyList()).take(4)
                    val radio = coroutineScope { hits.take(2).map { s -> async { radioContinuation(listOf(s), emptySet(), 12, taste, discoveryRatio) } }.awaitAll().flatten() }
                    val curated = runCatching { SaavnCatalog.searchPlaylists(query, 2).firstOrNull()?.let { SaavnCatalog.playlist(it.id)?.songs }.orEmpty() }.getOrDefault(emptyList())
                    rank(hits + radio + curated, taste, discoveryRatio, 30, noveltyBias = 0.2)
                }
                mixId.startsWith("explore:") -> {
                    val seedArtists = (taste.topArtists.take(4) + selectedArtists).distinctBy { it.lowercase() }.take(4)
                    val simNames = coroutineScope { seedArtists.map { a -> async { similarArtistNames(a, 4) } }.awaitAll().flatten() }
                        .distinctBy { it.lowercase() }
                        .filterNot { name -> taste.topArtists.take(5).any { it.equals(name, ignoreCase = true) } }
                        .take(8)
                    val pool = coroutineScope { simNames.map { a -> async { topSongsOf(a, 4) } }.awaitAll().flatten() }
                    val unseen = pool.filter { (taste.playCounts[it.videoId] ?: 0) == 0 }
                    rank(unseen.ifEmpty { pool }, taste, discoveryRatio, 30, noveltyBias = 0.55)
                }
                mixId == "radar" -> {
                    val year = Calendar.getInstance().get(Calendar.YEAR)
                    val albums = coroutineScope {
                        taste.topArtists.distinct().take(10).map { name ->
                            async {
                                val ref = artist(name) ?: return@async emptyList<AlbumRef>()
                                SaavnCatalog.artistPage(ref.id, latestFirst = true)?.albums.orEmpty()
                                    .filter { (it.year.toIntOrNull() ?: 0) >= year - 1 }.take(3)
                            }
                        }.awaitAll().flatten()
                    }.distinctBy { it.id }.take(12)
                    coroutineScope { albums.map { async { SaavnCatalog.album(it.id)?.songs.orEmpty().take(2) } }.awaitAll().flatten() }
                }
                mixId.startsWith("radio:artist:") -> {
                    val name = mixId.removePrefix("radio:artist:")
                    val own = topSongsOf(name, 12)
                    val sim = similarArtistNames(name, 5)
                    val others = coroutineScope { sim.map { async { topSongsOf(it, 6) } }.awaitAll().flatten() }
                    val station = SaavnCatalog.station(own.take(3).mapNotNull { saavnPid(it) }, 20)
                    rank(own.take(6) + station + others + own.drop(6), taste, discoveryRatio, 40, noveltyBias = 0.1)
                }
                mixId.startsWith("radio:song:") -> {
                    val seed = runCatching { json.decodeFromString<SongInfo>(mixId.removePrefix("radio:song:")) }.getOrNull()
                    if (seed == null) emptyList() else listOf(seed) + radioContinuation(listOf(seed), setOf(seed.videoId), 34, taste, discoveryRatio)
                }
                mixId.startsWith("playlist:") -> SaavnCatalog.playlist(mixId.removePrefix("playlist:"))?.songs.orEmpty()
                mixId.startsWith("channel:") -> {
                    val lists = SaavnCatalog.channelPlaylists(mixId.removePrefix("channel:")).take(3)
                    val songs = coroutineScope { lists.map { async { SaavnCatalog.playlist(it.id)?.songs.orEmpty() } }.awaitAll().flatten() }
                    rank(songs, taste, discoveryRatio, 50)
                }
                else -> emptyList()
            }
        }.orEmpty()
    }

    private suspend fun dailyMixSongs(artistName: String, taste: TasteProfile, discoveryRatio: Double): List<SongInfo> = coroutineScope {
        if (artistName.isBlank()) return@coroutineScope emptyList()
        val own = async { topSongsOf(artistName, 15) }
        val related = similarArtistNames(artistName, 4)
        val others = related.map { async { topSongsOf(it, 6) } }
        val favoritesByArtist = taste.favoriteSongs.filter { primaryArtist(it.artist) == primaryArtist(artistName) }.take(3)
        val reco = favoritesByArtist.mapNotNull { saavnPid(it) }.map { async { SaavnCatalog.recommendations(it) } }
        val pool = own.await() + reco.awaitAll().flatten() + others.awaitAll().flatten()
        rank(pool, taste, discoveryRatio, 30, noveltyBias = -0.15)
    }

    private fun interleave(lists: List<List<SongInfo>>): List<SongInfo> {
        val maxLen = lists.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<SongInfo>()
        for (i in 0 until maxLen) {
            for (list in lists) if (i < list.size) out += list[i]
        }
        return out
    }

    fun currentTimeBucket(): String = timeBucketForHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))

    fun timeBucketForHour(hour: Int): String = when (hour) {
        in 5..11 -> "morning"
        in 12..16 -> "afternoon"
        in 17..21 -> "evening"
        else -> "night"
    }

    fun bucketTitle(bucket: String): String = when (bucket) {
        "morning" -> "Morning Focus Mix"
        "afternoon" -> "Afternoon Flow Mix"
        "evening" -> "Evening Drive Mix"
        else -> "Late Night Chill Mix"
    }

    fun primaryArtist(artist: String): String =
        artist.split(",", "&", " feat.", " ft.", " x ").first().trim().lowercase()

    fun canonicalTitleKey(title: String): String {
        val stripped = title
            .replace(Regex("\\([^)]*\\)|\\[[^]]*]"), " ")
            .replace(Regex("(?i)\\b(slowed|reverb|lofi|lo-fi|remix|cover|acoustic|unplugged|instrumental|karaoke|sped\\s*up|8d|version|edit|official|audio|video|lyrics?)\\b"), " ")
        return TrackMatching.normalize(stripped)
    }
}
