package com.example.musicapp.data.recommend

import android.content.Context
import com.example.musicapp.data.artist.ArtistFollowManager
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.catalog.AlbumRef
import com.example.musicapp.data.catalog.ArtistRef
import com.example.musicapp.data.catalog.DeezerArtists
import com.example.musicapp.data.catalog.SaavnCatalog
import com.example.musicapp.data.catalog.YouTubeMusic
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.provider.ProviderRouter
import com.example.musicapp.data.provider.TrackMatching
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.data.storage.AtomicFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln

/** A personal mix or suggested playlist shown on Home. [id] is what [RecommendationEngine.mixSongs] understands. */
@Serializable
data class MixCard(val id: String, val title: String, val subtitle: String, val imageUrl: String, val reason: String = "")

/**
 * Continuous-learning on-device recommendation engine.
 *
 * 1. Learns continuously from listening events (completions, replays, early skips, time of day),
 *    search queries & search clicks, liked songs, user playlists, and followed artists.
 * 2. Builds diverse song radios & Up Next queues from YouTube Music's `RDAMVM` automix,
 *    JioSaavn song recommendations & radio stations, and similar artists' catalogs — never
 *    falling back to same-named covers or one-artist dumps.
 * 3. Generates personalized mixes and suggested playlists tailored to the listener's taste.
 */
class RecommendationEngine private constructor(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }
    private val pidCache = ConcurrentHashMap<String, String>()
    private val ytIdCache = ConcurrentHashMap<String, String>()
    private val artistCache = ConcurrentHashMap<String, ArtistRef>()

    // ---------------------------------------------------------------- taste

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
    }

    private var tasteCache: Pair<Long, Taste>? = null

    fun taste(): Taste {
        tasteCache?.takeIf { System.currentTimeMillis() - it.first < 60_000 }?.let { return it.second }
        val user = UserManager.getInstance(context).currentUser.value
        val now = System.currentTimeMillis()
        val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val log = ListeningLog.getInstance(context)
        val events = log.forUser(user.id)
        val searches = log.searchesForUser(user.id)
        val pm = PlaylistManager.getInstance(context)
        val liked = pm.likedSongs.value
        val userPlaylists = pm.playlists.value
        val followed = ArtistFollowManager.getInstance(context).followedArtists.value

        val affinity = HashMap<String, Double>()
        val plays = HashMap<String, Int>()
        val skips = HashMap<String, Int>()
        val recent = HashSet<String>()
        val langs = HashMap<String, Double>()
        val songScore = HashMap<String, Double>()
        val timeSongScore = HashMap<String, Double>()
        val songById = HashMap<String, SongInfo>()

        for (e in events) {
            val ageDays = (now - e.atMs) / 86_400_000.0
            val decay = exp(-ageDays / 21.0) // ~3-week exponential decay
            val weight = when {
                e.skipped -> -1.1
                e.completed -> 1.35
                e.durationMs > 0 && e.listenedMs > e.durationMs / 2 -> 0.75
                else -> 0.25
            }
            val artist = primaryArtist(e.artist)
            if (artist.isNotBlank()) {
                affinity[artist] = (affinity[artist] ?: 0.0) + weight * decay
            }
            if (e.skipped) skips[e.videoId] = (skips[e.videoId] ?: 0) + 1 else plays[e.videoId] = (plays[e.videoId] ?: 0) + 1
            if (ageDays < 2.0) recent += e.videoId
            if (e.language.isNotBlank() && !e.skipped) langs[e.language] = (langs[e.language] ?: 0.0) + decay
            if (!e.skipped) {
                songScore[e.videoId] = (songScore[e.videoId] ?: 0.0) + weight * decay
                val evHour = if (e.hourOfDay in 0..23) e.hourOfDay else currentHour
                if (sameTimeBucket(evHour, currentHour)) {
                    timeSongScore[e.videoId] = (timeSongScore[e.videoId] ?: 0.0) + weight * decay
                }
                songById[e.videoId] = SongInfo(e.videoId, e.title, e.artist, "", language = e.language)
            }
        }

        // Learn from searches and clicked search tracks (14-day half-life).
        for (s in searches) {
            val ageDays = (now - s.atMs) / 86_400_000.0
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

        liked.forEach { s ->
            val a = primaryArtist(s.artist)
            if (a.isNotBlank()) affinity[a] = (affinity[a] ?: 0.0) + 2.2
            songScore[s.videoId] = (songScore[s.videoId] ?: 0.0) + 2.2
            songById[s.videoId] = s
            if (s.language.isNotBlank()) langs[s.language] = (langs[s.language] ?: 0.0) + 0.6
        }

        userPlaylists.flatMap { it.songs }.forEach { s ->
            val a = primaryArtist(s.artist)
            if (a.isNotBlank()) affinity[a] = (affinity[a] ?: 0.0) + 0.55
            songScore[s.videoId] = (songScore[s.videoId] ?: 0.0) + 0.4
            songById.putIfAbsent(s.videoId, s)
            if (s.language.isNotBlank()) langs[s.language] = (langs[s.language] ?: 0.0) + 0.25
        }

        followed.forEach { a -> affinity[a.lowercase()] = (affinity[a.lowercase()] ?: 0.0) + 3.0 }
        user.selectedArtists.forEach { a -> affinity[a.lowercase()] = (affinity[a.lowercase()] ?: 0.0) + 1.5 }

        val recentSearches = searches
            .sortedByDescending { it.atMs }
            .map { it.query.trim() }
            .filter { it.length >= 3 }
            .distinctBy { it.lowercase() }
            .take(8)

        val totalLang = langs.values.sum().takeIf { it > 0 } ?: 1.0
        val taste = Taste(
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
        tasteCache = now to taste
        return taste
    }

    fun invalidateTaste() {
        tasteCache = null
    }

    /** 0 = stick to what I know, 1 = surprise me. */
    private fun explore(): Double = SettingsManager.getInstance(context).discoveryLevel.value / 100.0

    // ---------------------------------------------------------------- ranking

    /**
     * Ranks [candidates] (best source first) for this listener, excludes same-title covers/remixes
     * of [blockedTitles], and spreads artists out so no single artist dominates.
     */
    fun rank(
        candidates: List<SongInfo>,
        limit: Int,
        exclude: Set<String> = emptySet(),
        noveltyBias: Double = 0.0,
        blockedTitles: Set<String> = emptySet(),
        seedArtist: String? = null
    ): List<SongInfo> {
        val taste = taste()
        val explore = (explore() + noveltyBias).coerceIn(0.0, 1.0)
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
                // Penalize dumping the seed artist's own discography in radio queues so you explore similar artists.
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

        // Diversity: spread artists out (seed artist capped tighter so radio explores new voices).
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

    // ---------------------------------------------------------------- building blocks

    /** JioSaavn id for a song, finding the matching JioSaavn recording if needed. */
    suspend fun saavnPid(song: SongInfo): String? {
        if (song.videoId.startsWith("saavn_")) return song.videoId.removePrefix("saavn_")
        pidCache[song.videoId]?.let { return it }
        val hits = runCatching {
            com.example.musicapp.data.provider.SaavnProvider().search("${song.title} ${song.artist}")
        }.getOrDefault(emptyList())
        val match = hits.firstOrNull {
            it.videoId.startsWith("saavn_") &&
                TrackMatching.confidence(song.title, song.artist, song.durationSeconds, it) >= TrackMatching.MIN_CONFIDENCE
        } ?: return null
        return match.videoId.removePrefix("saavn_").also { pidCache[song.videoId] = it }
    }

    /** YouTube videoId for a song so we can pull YouTube Music's RDAMVM vibe radio even for Saavn seeds. */
    private suspend fun youtubeVideoId(song: SongInfo): String? {
        if (song.videoId.length == 11 && !song.videoId.startsWith("saavn_") && !song.videoId.startsWith("track_")) {
            return song.videoId
        }
        ytIdCache[song.videoId]?.let { return it }
        val hits = runCatching {
            YouTubeMusic.searchSongs("${song.title} ${song.artist}", 6)
        }.getOrDefault(emptyList())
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

    private suspend fun similarArtistNames(name: String, limit: Int): List<String> {
        val ref = artist(name)
        val fromSaavn = ref?.let { SaavnCatalog.artistPage(it.id)?.similar?.map { s -> s.name } }.orEmpty()
        if (fromSaavn.size >= limit) return fromSaavn.take(limit)
        val fromDeezer = runCatching { DeezerArtists.relatedArtistNames(name, limit) }.getOrDefault(emptyList())
        return (fromSaavn + fromDeezer).distinctBy { it.lowercase() }.take(limit)
    }

    private suspend fun topSongsOf(name: String, limit: Int): List<SongInfo> {
        val ref = artist(name)
        val saavn = ref?.let { SaavnCatalog.artistPage(it.id)?.topSongs.orEmpty() }.orEmpty()
        if (saavn.isNotEmpty()) return saavn.take(limit)
        return runCatching { YouTubeMusic.artistSongs(name, limit) }.getOrDefault(emptyList())
    }

    // ---------------------------------------------------------------- radio & continuation

    /** Songs to append when the queue is about to end or right after playing a single song from Search. */
    suspend fun radioContinuation(seeds: List<SongInfo>, exclude: Set<String>, count: Int): List<SongInfo> = withContext(Dispatchers.IO) {
        val activeSeeds = seeds.takeLast(3)
        val last = activeSeeds.lastOrNull() ?: return@withContext emptyList()
        val blockedTitles = activeSeeds.map { it.title }.toSet()

        val candidates = coroutineScope {
            val ytJob = async {
                val ytId = youtubeVideoId(last)
                if (ytId != null) runCatching { YouTubeMusic.upNextRadio(ytId, 25) }.getOrDefault(emptyList()) else emptyList()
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
                val sim = similarArtistNames(last.artist, 4)
                sim.map { async { topSongsOf(it, 4) } }.awaitAll().flatten()
            }
            val tasteBridgeJob = async {
                val fav = taste().topArtists.firstOrNull { !it.equals(primaryArtist(last.artist), true) }
                if (fav != null) topSongsOf(fav, 4) else emptyList()
            }
            val yt = ytJob.await()
            val sv = saavnJob.await()
            val sim = simArtistsJob.await()
            val bridge = tasteBridgeJob.await()
            // Interleave YT Radio, Saavn Radio, Similar Artists, and Taste Bridge.
            interleave(listOf(sv, yt, sim, bridge))
        }

        val ranked = rank(
            candidates = candidates,
            limit = count,
            exclude = exclude,
            noveltyBias = 0.15,
            blockedTitles = blockedTitles,
            seedArtist = last.artist
        )
        if (ranked.isNotEmpty()) return@withContext ranked

        // Last resort: search similar artists rather than returning same-name or single-artist duplicates.
        val simFallback = similarArtistNames(last.artist, 3).flatMap { topSongsOf(it, 4) }
        rank(simFallback, count, exclude, blockedTitles = blockedTitles, seedArtist = last.artist)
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
            .filter {
                it.videoId !in exclude &&
                    primaryArtist(it.artist) == artist &&
                    canonicalTitleKey(it.title) !in blocked
            }
            .distinctBy { canonicalTitleKey(it.title) }
            .take(count)
    }

    /** "Song radio": endless diverse music starting from one song. */
    suspend fun songRadio(seed: SongInfo, count: Int = 35): List<SongInfo> = withContext(Dispatchers.IO) {
        val next = radioContinuation(listOf(seed), setOf(seed.videoId), count - 1)
        listOf(seed) + next
    }

    /** "Artist radio": the artist plus similar artists. */
    suspend fun artistRadio(name: String, count: Int = 40): List<SongInfo> = withContext(Dispatchers.IO) {
        val own = topSongsOf(name, 12)
        val similar = similarArtistNames(name, 5)
        val others = coroutineScope { similar.map { async { topSongsOf(it, 6) } }.awaitAll().flatten() }
        val station = SaavnCatalog.station(own.take(3).mapNotNull { saavnPid(it) }, 20)
        rank(own.take(6) + station + others + own.drop(6), count, noveltyBias = 0.1)
    }

    // ---------------------------------------------------------------- personalized mixes & suggested playlists

    /** Up to four Daily Mixes, each built around one of your favourite/searched artists. */
    suspend fun dailyMixes(): List<MixCard> = withContext(Dispatchers.IO) {
        val taste = taste()
        val user = UserManager.getInstance(context).currentUser.value
        val seeds = (taste.topArtists + user.selectedArtists.map { it.lowercase() }).distinct().take(4)
        coroutineScope {
            seeds.mapIndexed { i, seed ->
                async {
                    val ref = artist(seed) ?: return@async null
                    val related = similarArtistNames(ref.name, 3)
                    MixCard(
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

    /** Personalized playlists tailored dynamically to your listening, time-of-day vibe, and searches. */
    suspend fun suggestedPlaylists(): List<MixCard> = withContext(Dispatchers.IO) {
        val taste = taste()
        val user = UserManager.getInstance(context).currentUser.value
        val savedNames = PlaylistManager.getInstance(context).playlists.value.map { it.name.lowercase() }.toSet()
        val out = mutableListOf<MixCard>()

        val bucket = currentTimeBucket()
        val vibeArt = taste.timeBucketFavorites.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl
            ?: taste.favoriteSongs.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
        if (taste.favoriteSongs.isNotEmpty() || taste.topArtists.isNotEmpty()) {
            out += MixCard(
                id = "vibe:$bucket",
                title = bucketTitle(bucket),
                subtitle = "Tailored to what you play around this hour",
                imageUrl = vibeArt,
                reason = "Adapts to your daily listening rhythm"
            )
        }

        // Playlist seeded from user's recent search interests.
        val recentQuery = taste.recentSearchQueries.firstOrNull()
        if (!recentQuery.isNullOrBlank()) {
            val cover = taste.favoriteSongs.firstOrNull {
                it.title.contains(recentQuery, true) || it.artist.contains(recentQuery, true)
            }?.albumArtUrl?.ifBlank { vibeArt } ?: vibeArt
            out += MixCard(
                id = "searchmix:$recentQuery",
                title = "Inspired by \"$recentQuery\"",
                subtitle = "Tracks & similar artists around your searches",
                imageUrl = cover,
                reason = "Picked from what you've been exploring"
            )
        }

        // Discovery playlist built purely from similar artists you haven't played yet.
        if (taste.topArtists.isNotEmpty() || user.selectedArtists.isNotEmpty()) {
            val seedArtist = taste.topArtists.firstOrNull() ?: user.selectedArtists.first()
            val art = artist(seedArtist)?.imageUrl.orEmpty().ifBlank { vibeArt }
            out += MixCard(
                id = "explore:new",
                title = "Taste Explorer",
                subtitle = "Unheard artists matching your listening profile",
                imageUrl = art,
                reason = "Fresh discoveries shaped by your plays & skips"
            )
        }

        // Real curated playlists matched to top artists or search queries.
        val queries = (taste.recentSearchQueries.take(2) + taste.topArtists.take(2) + user.selectedArtists.take(1))
            .distinctBy { it.lowercase() }
            .take(3)
        val curated = coroutineScope {
            queries.map { q ->
                async { runCatching { SaavnCatalog.searchPlaylists(q, 4) }.getOrDefault(emptyList()) }
            }.awaitAll().flatten()
        }
            .distinctBy { it.id }
            .filter { it.title.lowercase() !in savedNames }
            .take(6)

        curated.forEach { pl ->
            out += MixCard(
                id = "playlist:${pl.id}",
                title = pl.title,
                subtitle = pl.subtitle.ifBlank { "Curated playlist" },
                imageUrl = pl.imageUrl,
                reason = "Matches your taste profile"
            )
        }
        out.distinctBy { it.id }
    }

    private suspend fun vibeMixSongs(bucket: String): List<SongInfo> {
        val taste = taste()
        val seeds = (taste.timeBucketFavorites.take(3) + taste.favoriteSongs.take(3)).distinctBy { it.videoId }.take(3)
        if (seeds.isEmpty()) return dailyMixSongs(taste.topArtists.firstOrNull().orEmpty())
        val pool = coroutineScope {
            seeds.map { s -> async { radioContinuation(listOf(s), emptySet(), 12) } }.awaitAll().flatten()
        }
        return rank(seeds + pool, 30, noveltyBias = 0.1)
    }

    private suspend fun searchMixSongs(query: String): List<SongInfo> {
        val hits = runCatching { ProviderRouter.shared.search(query) }.getOrDefault(emptyList()).take(4)
        val radio = coroutineScope {
            hits.take(2).map { s -> async { radioContinuation(listOf(s), emptySet(), 12) } }.awaitAll().flatten()
        }
        val curated = runCatching { SaavnCatalog.searchPlaylists(query, 2).firstOrNull()?.let { SaavnCatalog.playlist(it.id)?.songs }.orEmpty() }
            .getOrDefault(emptyList())
        return rank(hits + radio + curated, 30, noveltyBias = 0.2)
    }

    private suspend fun tasteExplorerSongs(): List<SongInfo> {
        val taste = taste()
        val user = UserManager.getInstance(context).currentUser.value
        val seedArtists = (taste.topArtists.take(4) + user.selectedArtists).distinctBy { it.lowercase() }.take(4)
        val simNames = coroutineScope {
            seedArtists.map { a -> async { similarArtistNames(a, 4) } }.awaitAll().flatten()
        }.distinctBy { it.lowercase() }.filterNot { name ->
            taste.topArtists.take(5).any { it.equals(name, ignoreCase = true) }
        }.take(8)
        val pool = coroutineScope {
            simNames.map { a -> async { topSongsOf(a, 4) } }.awaitAll().flatten()
        }
        val unseen = pool.filter { (taste.playCounts[it.videoId] ?: 0) == 0 }
        return rank(unseen.ifEmpty { pool }, 30, noveltyBias = 0.55)
    }

    private suspend fun dailyMixSongs(artistName: String): List<SongInfo> = coroutineScope {
        if (artistName.isBlank()) return@coroutineScope emptyList()
        val own = async { topSongsOf(artistName, 15) }
        val related = similarArtistNames(artistName, 4)
        val others = related.map { async { topSongsOf(it, 6) } }
        val favoritesByArtist = taste().favoriteSongs.filter { primaryArtist(it.artist) == primaryArtist(artistName) }.take(3)
        val reco = favoritesByArtist.mapNotNull { saavnPid(it) }.map { async { SaavnCatalog.recommendations(it) } }
        val pool = own.await() + reco.awaitAll().flatten() + others.awaitAll().flatten()
        rank(pool, 30, noveltyBias = -0.15)
    }

    /** New-to-you songs, stable for the week (like Discover Weekly). */
    suspend fun freshFinds(): List<SongInfo> = withContext(Dispatchers.IO) {
        val user = UserManager.getInstance(context).currentUser.value
        val cal = Calendar.getInstance()
        val key = "${user.id}:${cal.get(Calendar.YEAR)}:${cal.get(Calendar.WEEK_OF_YEAR)}"
        loadCached("fresh_finds.json", key)?.let { return@withContext it }

        val taste = taste()
        val seeds = taste.favoriteSongs.take(8).ifEmpty {
            user.selectedArtists.take(3).flatMap { topSongsOf(it, 2) }
        }
        val pids = seeds.mapNotNull { saavnPid(it) }
        val ytPool = coroutineScope {
            seeds.take(2).mapNotNull { s ->
                async { youtubeVideoId(s)?.let { yt -> YouTubeMusic.upNextRadio(yt, 15) }.orEmpty() }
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

    /** Recent releases from artists you follow or play most. */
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

    private suspend fun releaseRadarSongs(): List<SongInfo> = coroutineScope {
        val albums = releaseRadarAlbums().take(12)
        albums.map { async { SaavnCatalog.album(it.id)?.songs.orEmpty().take(2) } }.awaitAll().flatten()
    }

    /** "Because you listened to …": a recent favourite and songs like it. */
    suspend fun becauseYouListened(): Pair<SongInfo, List<SongInfo>>? = withContext(Dispatchers.IO) {
        val seed = taste().favoriteSongs.firstOrNull() ?: return@withContext null
        val songs = songRadio(seed, 13).drop(1)
        if (songs.isEmpty()) null else seed to songs
    }

    /** Songs for any mix or suggested playlist id shown in the app. */
    suspend fun mixSongs(mixId: String): List<SongInfo> = withContext(Dispatchers.IO) {
        withTimeoutOrNull(45_000) {
            when {
                mixId.startsWith("daily:") -> dailyMixSongs(mixId.substringAfter(':').substringAfter(':'))
                mixId.startsWith("vibe:") -> vibeMixSongs(mixId.removePrefix("vibe:"))
                mixId.startsWith("searchmix:") -> searchMixSongs(mixId.removePrefix("searchmix:"))
                mixId.startsWith("explore:") -> tasteExplorerSongs()
                mixId == "fresh" -> freshFinds()
                mixId == "radar" -> releaseRadarSongs()
                mixId.startsWith("radio:artist:") -> artistRadio(mixId.removePrefix("radio:artist:"))
                mixId.startsWith("radio:song:") -> runCatching { json.decodeFromString<SongInfo>(mixId.removePrefix("radio:song:")) }
                    .getOrNull()?.let { songRadio(it) }.orEmpty()
                mixId.startsWith("playlist:") -> SaavnCatalog.playlist(mixId.removePrefix("playlist:"))?.songs.orEmpty()
                mixId.startsWith("channel:") -> {
                    val lists = SaavnCatalog.channelPlaylists(mixId.removePrefix("channel:")).take(3)
                    val songs = coroutineScope { lists.map { async { SaavnCatalog.playlist(it.id)?.songs.orEmpty() } }.awaitAll().flatten() }
                    rank(songs, 50, noveltyBias = 0.0)
                }
                else -> emptyList()
            }
        }.orEmpty()
    }

    // ---------------------------------------------------------------- helpers

    private fun interleave(lists: List<List<SongInfo>>): List<SongInfo> {
        val maxLen = lists.maxOfOrNull { it.size } ?: 0
        val out = ArrayList<SongInfo>()
        for (i in 0 until maxLen) {
            for (list in lists) {
                if (i < list.size) out += list[i]
            }
        }
        return out
    }

    private fun sameTimeBucket(hourA: Int, hourB: Int): Boolean = timeBucketForHour(hourA) == timeBucketForHour(hourB)

    private fun currentTimeBucket(): String = timeBucketForHour(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))

    private fun timeBucketForHour(hour: Int): String = when (hour) {
        in 5..11 -> "morning"
        in 12..16 -> "afternoon"
        in 17..21 -> "evening"
        else -> "night"
    }

    private fun bucketTitle(bucket: String): String = when (bucket) {
        "morning" -> "Morning Focus Mix"
        "afternoon" -> "Afternoon Flow Mix"
        "evening" -> "Evening Drive Mix"
        else -> "Late Night Chill Mix"
    }

    @Serializable
    private data class CachedSongs(val key: String, val songs: List<SongInfo>)

    private fun loadCached(name: String, key: String): List<SongInfo>? = runCatching {
        val file = File(context.filesDir, name)
        if (!file.exists()) return null
        json.decodeFromString<CachedSongs>(file.readText()).takeIf { it.key == key }?.songs
    }.getOrNull()

    private fun saveCached(name: String, key: String, songs: List<SongInfo>) {
        runCatching { AtomicFiles.writeText(File(context.filesDir, name), json.encodeToString(CachedSongs(key, songs.map { it.copy(audioStreamUrl = null) }))) }
    }

    companion object {
        fun primaryArtist(artist: String): String =
            artist.split(",", "&", " feat.", " ft.", " x ").first().trim().lowercase()

        /**
         * Canonical title key stripping version/edition/mix tags so playing a track never queues
         * slowed/reverb/lofi/cover variants or same-named tracks by different artists.
         */
        fun canonicalTitleKey(title: String): String {
            val stripped = title
                .replace(Regex("\\([^)]*\\)|\\[[^]]*]"), " ")
                .replace(Regex("(?i)\\b(slowed|reverb|lofi|lo-fi|remix|cover|acoustic|unplugged|instrumental|karaoke|sped\\s*up|8d|version|edit|official|audio|video|lyrics?)\\b"), " ")
            return TrackMatching.normalize(stripped)
        }

        @Volatile private var instance: RecommendationEngine? = null

        fun getInstance(context: Context): RecommendationEngine = instance ?: synchronized(this) {
            instance ?: RecommendationEngine(context.applicationContext).also { instance = it }
        }
    }
}
