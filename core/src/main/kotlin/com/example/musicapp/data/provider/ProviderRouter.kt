package com.example.musicapp.data.provider

import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

class ProviderRouter(
    private val httpClient: OkHttpClient = com.example.musicapp.data.network.OkHttpDownloader.SHARED_CLIENT,
    providers: List<MusicProvider> = emptyList()
) {
    private val saavnProvider = SaavnProvider(httpClient)
    private val youtubeProvider = YoutubeProvider()
    private val audiusProvider = AudiusProvider(httpClient)
    private val jamendoProvider = JamendoProvider(httpClient)

    private val allProviders: List<MusicProvider> = if (providers.isNotEmpty()) providers else listOf(
        saavnProvider,
        youtubeProvider,
        audiusProvider,
        jamendoProvider
    )

    // Sliding window of last 20 outcomes per provider: true = success, false = failure
    private val providerHistory = ConcurrentHashMap<String, ConcurrentLinkedQueue<Boolean>>()

    // Cached stream URLs with expiry timestamp (Epoch ms)
    data class CachedStream(
        val url: String,
        val providerName: String,
        val expiresAtMs: Long
    )
    private data class CachedSearch(val results: List<SongInfo>, val expiresAtMs: Long)
    private val searchCache = ConcurrentHashMap<String, CachedSearch>()
    private val streamCache = ConcurrentHashMap<String, CachedStream>()

    companion object {
        /** One router per process, so stream caches and provider health are shared. */
        val shared: ProviderRouter by lazy { ProviderRouter() }
    }

    init {
        allProviders.forEach { p ->
            providerHistory[p.name] = ConcurrentLinkedQueue()
        }
    }

    private fun recordOutcome(providerName: String, success: Boolean) {
        val history = providerHistory.getOrPut(providerName) { ConcurrentLinkedQueue() }
        history.add(success)
        while (history.size > 20) {
            history.poll()
        }
    }

    fun getFailureRate(providerName: String): Float {
        val history = providerHistory[providerName] ?: return 0f
        if (history.isEmpty()) return 0f
        val failures = history.count { !it }
        return failures.toFloat() / history.size.toFloat()
    }

    /**
     * Orders providers: healthy providers first (<50% failure rate),
     * demoted providers (>50% failure rate) placed at the end.
     */
    private fun getPrioritizedProviders(): List<MusicProvider> {
        return allProviders.sortedBy { provider ->
            val rate = getFailureRate(provider.name)
            if (rate > 0.5f) 1 else 0
        }
    }

    fun normalize(text: String?): String {
        if (text == null) return ""
        return text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }

    private fun editSimilarity(a: String, b: String): Double {
        if (a.isBlank() || b.isBlank()) return 0.0
        val previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            var diagonal = previous[0]
            previous[0] = i + 1
            for (j in b.indices) {
                val old = previous[j + 1]
                previous[j + 1] = minOf(previous[j + 1] + 1, previous[j] + 1, diagonal + if (a[i] == b[j]) 0 else 1)
                diagonal = old
            }
        }
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length)
    }

    internal fun relevance(query: String, song: SongInfo): Int {
        val q = normalize(query)
        val rawCore = song.title.replace(
            Regex("\\s*\\((?:from|original motion picture[^)]*)[^)]*\\)|\\s*-\\s*from\\s+.*$", RegexOption.IGNORE_CASE),
            ""
        )
        val title = normalize(song.title)
        val coreTitle = normalize(rawCore).ifBlank { title }
        val artist = normalize(song.artist)
        if (q.isBlank()) return 0
        // "song artist" and "artist song" queries count as exact matches too.
        val combined = "$coreTitle $artist"
        val reversed = "$artist $coreTitle"
        var score = when {
            title == q || coreTitle == q || combined == q || reversed == q -> 100
            combined.startsWith(q) || reversed.startsWith(q) -> 85
            title.startsWith(q) || coreTitle.startsWith(q) -> 85
            title.contains(q) -> 75
            artist == q -> 68
            artist.contains(q) -> 58
            else -> 0
        }
        val fillerTokens = setOf("by", "ft", "feat", "with", "the", "a", "an")
        val queryTokens = q.split(Regex("\\s+")).filter { it.length > 1 && it !in fillerTokens }
        val titleTokens = title.split(Regex("\\s+")).filter { it.length > 1 }
        val artistTokens = artist.split(Regex("\\s+")).filter { it.length > 1 }
        val artistJoined = artist.replace(" ", "")
        if (queryTokens.isNotEmpty()) {
            val matched = queryTokens.count { token ->
                artistJoined.contains(token) || (titleTokens + artistTokens).any { candidate ->
                    candidate == token || candidate.startsWith(token) || token.startsWith(candidate) || editSimilarity(token, candidate) >= 0.78
                }
            }
            score += (matched * 60) / queryTokens.size
            // Whole-title edit distance catches spelling variants such as Shubhaarambh.
            val bestTitleToken = queryTokens.maxOfOrNull { token ->
                titleTokens.maxOfOrNull { candidate -> editSimilarity(token, candidate) } ?: 0.0
            } ?: 0.0
            score += (bestTitleToken * 12).toInt()

            // Prefer the artist the user named: query words not in the title should be the artist.
            val leftover = queryTokens.filter { token -> titleTokens.none { it == token || it.startsWith(token) } }
            val leftoverJoined = leftover.joinToString("")
            if (leftover.isNotEmpty() && (
                (leftoverJoined.length >= 4 && artistJoined.contains(leftoverJoined)) ||
                leftover.all { token -> artistJoined.contains(token) || artistTokens.any { it == token || it.startsWith(token) } }
            )) score += 25
        }
        // Covers, karaoke, remixes and other versions only rank high when asked for.
        val versionWords = listOf(
            "cover", "karaoke", "remix", "instrumental", "lofi", "lo fi",
            "slowed", "reverb", "sped up", "8d", "piano", "pianoforte",
            "acoustic", "live", "mashup", "ringtone", "nightcore", "bass boosted",
            "female", "male", "duet", "jhankar", "salman"
        )
        versionWords.forEach { word ->
            val pattern = Regex("\\b${Regex.escape(word)}\\b")
            if (pattern.containsMatchIn(title) && !pattern.containsMatchIn(q)) score -= 55
        }
        // Fold popularity logarithmically so authentic hit recordings outrank obscurity uploads
        // with slightly noisy titles, without drowning out exact lesser-known queries.
        if (song.popularityScore > 0L) {
            score += minOf(18, (1.6 * kotlin.math.ln(1.0 + song.popularityScore / 100_000.0)).toInt())
        }
        return score
    }

    suspend fun search(query: String): List<SongInfo> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext emptyList()
        val cacheKey = normalize(trimmed)
        val now = System.currentTimeMillis()
        searchCache[cacheKey]?.takeIf { now < it.expiresAtMs }?.let { return@withContext it.results }

        val prioritized = getPrioritizedProviders()
        val primary = prioritized.filter { it.name == "Saavn" || it.name == "YouTube" }
            .ifEmpty { prioritized }
        val secondary = prioritized.filterNot { it in primary }

        suspend fun queryProviders(targets: List<MusicProvider>, q: String, ytTimeoutMs: Long, otherTimeoutMs: Long): List<Pair<MusicProvider, List<SongInfo>>> =
            coroutineScope {
                targets.map { provider ->
                    async {
                        val timeoutMs = if (provider.name == "YouTube") ytTimeoutMs else otherTimeoutMs
                        val hits = try {
                            withTimeoutOrNull(timeoutMs) { provider.search(q) }
                        } catch (_: Exception) {
                            null
                        }
                        recordOutcome(provider.name, hits != null)
                        provider to hits.orEmpty()
                    }
                }.awaitAll()
            }

        // Tier 1: Fast single-round parallel query on primary catalogs (Saavn + YouTube Music),
        // keeping end-to-end search budget under ~2.0s so search feels instant.
        val resultsByProvider = queryProviders(primary, trimmed, ytTimeoutMs = 1_850L, otherTimeoutMs = 1_500L).toMutableList()

        // Tier 2: Only run normalized-vowel or secondary catalogs if primary yielded < 3 hits, within tight 600ms cap.
        val primaryCount = resultsByProvider.sumOf { it.second.size }
        if (primaryCount < 3) {
            val normalizedVowels = trimmed.replace(Regex("([aeiou])\\1+", RegexOption.IGNORE_CASE), "$1")
            if (!normalizedVowels.equals(trimmed, ignoreCase = true)) {
                resultsByProvider += queryProviders(primary, normalizedVowels, ytTimeoutMs = 700L, otherTimeoutMs = 700L)
            } else if (secondary.isNotEmpty()) {
                resultsByProvider += queryProviders(secondary, trimmed, ytTimeoutMs = 700L, otherTimeoutMs = 700L)
            }
        }

        // Each provider's own ordering is a strong signal; top results get a modest position boost.
        val positionBonus = HashMap<SongInfo, Int>()
        resultsByProvider.forEach { (provider, songs) ->
            songs.forEachIndexed { index, song ->
                val bonus = if (provider.name == "YouTube") maxOf(0, 12 - 3 * index) else maxOf(0, 6 - 2 * index)
                positionBonus.merge(song, bonus, ::maxOf)
            }
        }
        val ranked = resultsByProvider.flatMap { it.second }
            .sortedWith(
                compareByDescending<SongInfo> { relevance(trimmed, it) + (positionBonus[it] ?: 0) }
                    .thenByDescending { it.popularityScore }
                    .thenByDescending { !it.audioStreamUrl.isNullOrBlank() }
            )
        val uniqueIds = LinkedHashMap<String, SongInfo>()
        ranked.forEach { song -> uniqueIds.putIfAbsent(song.videoId, song) }
        val finalResults = SearchResultDeduplicator.deduplicate(uniqueIds.values.toList()).take(40)
        if (finalResults.isNotEmpty()) {
            searchCache[cacheKey] = CachedSearch(finalResults, now + 10 * 60 * 1000L)
        }
        finalResults
    }

    suspend fun resolveStream(
        trackRef: String,
        title: String? = null,
        artist: String? = null,
        durationSeconds: Long = 0L,
        excludedProviders: Set<String> = emptySet(),
        quality: StreamQuality = StreamQuality.HIGH
    ): StreamResult = withContext(Dispatchers.IO) {
        // Keep stream caches ID-specific. Two recordings can share title/artist text
        // while mapping to different language versions or remasters.
        val cacheKey = "$trackRef:${normalize(title)}:${normalize(artist)}:${quality.name}"

        // 1. Check valid cache
        streamCache[cacheKey]?.let { cached ->
            // A retry may explicitly exclude the provider that supplied this cached URL.
            // Returning it here defeats fallback and replays the same broken stream.
            if (System.currentTimeMillis() < cached.expiresAtMs && cached.providerName !in excludedProviders) {
                return@withContext StreamResult.Success(
                    streamUrl = cached.url,
                    providerName = cached.providerName
                )
            } else {
                streamCache.remove(cacheKey)
            }
        }

        // 2. Try prioritized providers with adaptive timeout (6s for YouTube, 3s for CDN)
        val prioritized = getPrioritizedProviders()
        val sourceOrdered = when {
            trackRef.startsWith("saavn_") -> prioritized.sortedBy { if (it.name == "Saavn") 0 else 1 }
            trackRef.startsWith("audius_") -> prioritized.sortedBy { if (it.name == "Audius") 0 else 1 }
            trackRef.startsWith("jamendo_") -> prioritized.sortedBy { if (it.name == "Jamendo") 0 else 1 }
            trackRef.length == 11 && !trackRef.startsWith("track_") -> prioritized.sortedBy { if (it.name == "YouTube") 0 else 1 }
            else -> prioritized
        }
        val providers = sourceOrdered.filterNot { it.name in excludedProviders }
        var lastFailureReason = "No provider could resolve track $trackRef"

        for (provider in providers) {
            try {
                val timeoutMs = if (provider.name == "YouTube") 8_000L else 2_800L
                val result = withTimeoutOrNull(timeoutMs) {
                    provider.resolveStream(trackRef, title, artist, durationSeconds, quality)
                }

                if (result is StreamResult.Success) {
                    recordOutcome(provider.name, true)
                    // Cache stream for 30 minutes
                    val expiry = System.currentTimeMillis() + (30 * 60 * 1000L)
                    streamCache[cacheKey] = CachedStream(
                        url = result.streamUrl,
                        providerName = provider.name,
                        expiresAtMs = expiry
                    )
                    return@withContext result
                } else if (result is StreamResult.Failure) {
                    // "Not in this catalog" is an answer, not an outage.
                    lastFailureReason = "${provider.name}: ${result.reason}"
                } else {
                    // Timed out (null)
                    recordOutcome(provider.name, false)
                    lastFailureReason = "${provider.name} timed out (>${timeoutMs}ms)"
                }
            } catch (e: Exception) {
                recordOutcome(provider.name, false)
                lastFailureReason = "${provider.name} exception: ${e.message}"
            }
        }

        StreamResult.Failure(lastFailureReason, canRetryWithOtherProvider = false)
    }

    fun invalidateCache(trackRef: String, title: String? = null, artist: String? = null) {
        val prefix = "$trackRef:${normalize(title)}:${normalize(artist)}:"
        streamCache.keys.removeIf { it.startsWith(prefix) }
        allProviders.forEach { it.invalidateStreamCache(trackRef, title, artist) }
    }
}
