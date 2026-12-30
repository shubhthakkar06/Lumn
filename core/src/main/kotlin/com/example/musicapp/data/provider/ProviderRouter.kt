package com.example.musicapp.data.provider

import com.example.musicapp.data.network.LatencyTelemetry
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

    // Sliding window of last 20 outcomes per provider + circuit breaker cooldown on repeated failures
    private val providerHistory = ConcurrentHashMap<String, ConcurrentLinkedQueue<Boolean>>()
    private val consecutiveFailures = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val circuitOpenUntilMs = ConcurrentHashMap<String, Long>()

    private val circuitBreakerThreshold = 5
    private val circuitCooldownMs = 15_000L

    fun isCircuitOpen(providerName: String): Boolean {
        val until = circuitOpenUntilMs[providerName] ?: return false
        if (System.currentTimeMillis() < until) return true
        circuitOpenUntilMs.remove(providerName)
        return false
    }

    private fun recordSearchHealth(providerName: String, healthy: Boolean) {
        val history = providerHistory.getOrPut(providerName) { ConcurrentLinkedQueue() }
        history.add(healthy)
        while (history.size > 20) history.poll()
        // Secondary catalogs (Audius/Jamendo) use search outages for circuit breaking too;
        // primary catalogs keep search health separate from stream resolution so stress bursts never mute YouTube/Saavn.
        if (providerName != "YouTube" && providerName != "Saavn") {
            recordOutcome(providerName, healthy)
        }
    }

    companion object {
        /** One router per process, so stream caches and provider health are shared. */
        val shared: ProviderRouter by lazy { ProviderRouter() }
    }

    init {
        allProviders.forEach { p ->
            providerHistory[p.name] = ConcurrentLinkedQueue()
            consecutiveFailures[p.name] = java.util.concurrent.atomic.AtomicInteger(0)
        }
    }

    private fun recordOutcome(providerName: String, healthy: Boolean) {
        val history = providerHistory.getOrPut(providerName) { ConcurrentLinkedQueue() }
        history.add(healthy)
        while (history.size > 20) {
            history.poll()
        }
        val streak = consecutiveFailures.getOrPut(providerName) { java.util.concurrent.atomic.AtomicInteger(0) }
        if (healthy) {
            streak.set(0)
            circuitOpenUntilMs.remove(providerName)
        } else if (streak.incrementAndGet() >= circuitBreakerThreshold) {
            circuitOpenUntilMs[providerName] = System.currentTimeMillis() + circuitCooldownMs
            streak.set(0)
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

    fun warmupAsync() {
        runCatching { com.example.musicapp.data.network.OkHttpDownloader.warmSearchConnections() }
    }

    private fun indexCrossMatches(resultsByProvider: List<Pair<MusicProvider, List<SongInfo>>>) {
        resultsByProvider.forEach { (provider, songs) ->
            if (provider.name == "Saavn") {
                songs.forEach { song ->
                    if (!song.audioStreamUrl.isNullOrBlank()) {
                        val key = "${normalize(TrackMatching.cleanTitle(song.title))}|${normalize(song.artist.split(",", "&").firstOrNull())}"
                        com.example.musicapp.data.network.PersistentCacheStore.putCrossMatch(key, song)
                    }
                }
            }
        }
    }

    private fun rankAndDeduplicate(
        query: String,
        resultsByProvider: List<Pair<MusicProvider, List<SongInfo>>>
    ): List<SongInfo> {
        indexCrossMatches(resultsByProvider)
        val positionBonus = HashMap<SongInfo, Int>()
        resultsByProvider.forEach { (_, songs) ->
            songs.forEachIndexed { index, song ->
                // Equal rank weighting across primary catalogs + modest tie-breaker for direct CDN streams
                val bonus = maxOf(0, 8 - 2 * index) + if (!song.audioStreamUrl.isNullOrBlank()) 2 else 0
                positionBonus.merge(song, bonus, ::maxOf)
            }
        }
        val ranked = resultsByProvider.flatMap { it.second }
            .sortedWith(
                compareByDescending<SongInfo> { relevance(query, it) + (positionBonus[it] ?: 0) }
                    .thenByDescending { it.popularityScore }
                    .thenByDescending { !it.audioStreamUrl.isNullOrBlank() }
            )
        val uniqueIds = LinkedHashMap<String, SongInfo>()
        ranked.forEach { song -> uniqueIds.putIfAbsent(song.videoId, song) }
        return SearchResultDeduplicator.deduplicate(uniqueIds.values.toList()).take(40)
    }

    /**
     * Progressive search stream: checks persistent disk/memory TTL cache first, emits fast initial hits
     * (Saavn ~290ms) immediately and updates cleanly when YouTube Music arrives.
     */
    fun searchStream(query: String): Flow<List<SongInfo>> = channelFlow {
        val searchStartMs = System.currentTimeMillis()
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            send(emptyList())
            return@channelFlow
        }
        val cacheKey = normalize(trimmed)
        com.example.musicapp.data.network.PersistentCacheStore.getSearch(cacheKey)?.let { cached ->
            LatencyTelemetry.recordStage("search_first_result", trimmed, System.currentTimeMillis() - searchStartMs, "cache=true count=${cached.size}")
            send(cached)
            return@channelFlow
        }

        val primary = allProviders.filter { it.name == "Saavn" || it.name == "YouTube" }
            .ifEmpty { allProviders }
            .filterNot { isCircuitOpen(it.name) }
            .ifEmpty { allProviders.filter { it.name == "Saavn" || it.name == "YouTube" }.ifEmpty { allProviders } }
        val secondary = allProviders.filterNot { it in primary }.filterNot { isCircuitOpen(it.name) }
        val collected = java.util.Collections.synchronizedList(mutableListOf<Pair<MusicProvider, List<SongInfo>>>())
        val emitMutex = kotlinx.coroutines.sync.Mutex()
        var emittedNonEmpty = false
        var loggedFirst = false

        val deadlineDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        val remainingPrimary = java.util.concurrent.atomic.AtomicInteger(primary.size)
        val searchJob = kotlinx.coroutines.SupervisorJob()
        val searchScope = kotlinx.coroutines.CoroutineScope(searchJob + Dispatchers.IO)
        primary.forEach { provider ->
            searchScope.launch {
                val timeoutMs = if (provider.name == "YouTube") 3_600L else 1_600L
                val pStart = System.currentTimeMillis()
                val hits = runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { provider.search(trimmed) }
                }.getOrNull()
                if (hits == null) {
                    LatencyTelemetry.recordProvider(
                        LatencyTelemetry.ProviderEvent(provider.name, "search_timeout", trimmed, System.currentTimeMillis() - pStart, null, false, 0, "timeout_${timeoutMs}ms")
                    )
                }
                recordSearchHealth(provider.name, hits != null)
                val safeHits = hits.orEmpty()
                collected.add(provider to safeHits)
                if (safeHits.isNotEmpty()) {
                    val merged = synchronized(collected) { rankAndDeduplicate(trimmed, collected.toList()) }
                    if (merged.isNotEmpty()) {
                        emitMutex.lock()
                        try {
                            emittedNonEmpty = true
                            if (!loggedFirst) {
                                loggedFirst = true
                                LatencyTelemetry.recordStage("search_first_result", trimmed, System.currentTimeMillis() - searchStartMs, "provider=${provider.name} count=${merged.size}")
                            }
                            send(merged)
                        } finally {
                            emitMutex.unlock()
                        }
                    }
                }
                if (remainingPrimary.decrementAndGet() == 0) deadlineDone.complete(Unit)
            }
        }
        // Let cancellable OkHttp calls finish within the 3.9s search budget without stalling the flow.
        withTimeoutOrNull(3_900L) { deadlineDone.await() }
        searchJob.cancel()

        var finalList = synchronized(collected) { rankAndDeduplicate(trimmed, collected.toList()) }
        if (finalList.size < 8 && secondary.isNotEmpty()) {
            val extra = coroutineScope {
                secondary.map { provider ->
                    async(Dispatchers.IO) {
                        val hits = try {
                            withTimeoutOrNull(1_200L) { provider.search(trimmed) }
                        } catch (_: Exception) {
                            null
                        }
                        provider to hits.orEmpty()
                    }
                }.awaitAll()
            }
            collected.addAll(extra)
            finalList = synchronized(collected) { rankAndDeduplicate(trimmed, collected.toList()) }
        }

        val ytSucceeded = synchronized(collected) {
            collected.any { (p, hits) -> p.name == "YouTube" && hits.isNotEmpty() }
        }
        LatencyTelemetry.recordStage("search_complete", trimmed, System.currentTimeMillis() - searchStartMs, "count=${finalList.size} yt=$ytSucceeded")
        if (finalList.isNotEmpty()) {
            // Avoid poisoning the 30-min disk cache with cover-only hits when YouTube timed out or was rate-limited.
            val cacheTtlMs = if (ytSucceeded) 30 * 60 * 1000L else 60 * 1000L
            com.example.musicapp.data.network.PersistentCacheStore.putSearch(cacheKey, finalList, cacheTtlMs)
            send(finalList)
        } else if (!emittedNonEmpty) {
            send(emptyList())
        }
    }

    suspend fun search(query: String): List<SongInfo> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext emptyList()
        val cacheKey = normalize(trimmed)
        com.example.musicapp.data.network.PersistentCacheStore.getSearch(cacheKey)?.let { return@withContext it }

        val primary = allProviders.filter { it.name == "Saavn" || it.name == "YouTube" }
            .ifEmpty { allProviders }
            .filterNot { isCircuitOpen(it.name) }
            .ifEmpty { allProviders.filter { it.name == "Saavn" || it.name == "YouTube" }.ifEmpty { allProviders } }
        val secondary = allProviders.filterNot { it in primary }.filterNot { isCircuitOpen(it.name) }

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
                        recordSearchHealth(provider.name, hits != null)
                        provider to hits.orEmpty()
                    }
                }.awaitAll()
            }

        val resultsByProvider = queryProviders(primary, trimmed, ytTimeoutMs = 3_000L, otherTimeoutMs = 1_500L).toMutableList()

        val primaryCount = resultsByProvider.sumOf { it.second.size }
        if (primaryCount < 3) {
            val normalizedVowels = trimmed.replace(Regex("([aeiou])\\1+", RegexOption.IGNORE_CASE), "$1")
            if (!normalizedVowels.equals(trimmed, ignoreCase = true)) {
                resultsByProvider += queryProviders(primary, normalizedVowels, ytTimeoutMs = 2_000L, otherTimeoutMs = 900L)
            }
        }
        if (resultsByProvider.sumOf { it.second.size } < 8 && secondary.isNotEmpty()) {
            resultsByProvider += queryProviders(secondary, trimmed, ytTimeoutMs = 1_200L, otherTimeoutMs = 1_200L)
        }

        val finalResults = rankAndDeduplicate(trimmed, resultsByProvider)
        if (finalResults.isNotEmpty()) {
            val ytSucceeded = resultsByProvider.any { (p, hits) -> p.name == "YouTube" && hits.isNotEmpty() }
            val cacheTtlMs = if (ytSucceeded) 30 * 60 * 1000L else 60 * 1000L
            com.example.musicapp.data.network.PersistentCacheStore.putSearch(cacheKey, finalResults, cacheTtlMs)
        }
        finalResults
    }

    private suspend fun tryProviderWithTimeout(
        provider: MusicProvider,
        trackRef: String,
        title: String?,
        artist: String?,
        durationSeconds: Long,
        quality: StreamQuality,
        timeoutMs: Long
    ): StreamResult {
        return try {
            val res = withTimeoutOrNull(timeoutMs) {
                provider.resolveStream(trackRef, title, artist, durationSeconds, quality)
            }
            if (res == null) {
                recordOutcome(provider.name, false)
                LatencyTelemetry.recordProvider(
                    LatencyTelemetry.ProviderEvent(provider.name, "resolve_timeout", trackRef, timeoutMs, null, false, 0, "timeout_${timeoutMs}ms")
                )
                StreamResult.Failure("${provider.name} timed out (>${timeoutMs}ms)")
            } else {
                // "Not in catalog" (StreamResult.Failure) is a normal negative answer, not a network outage.
                recordOutcome(provider.name, true)
                res
            }
        } catch (e: Exception) {
            recordOutcome(provider.name, false)
            StreamResult.Failure("${provider.name} exception: ${e.message}")
        }
    }

    suspend fun resolveStream(
        trackRef: String,
        title: String? = null,
        artist: String? = null,
        durationSeconds: Long = 0L,
        excludedProviders: Set<String> = emptySet(),
        quality: StreamQuality = StreamQuality.HIGH
    ): StreamResult = withContext(Dispatchers.IO) {
        val resolveStartMs = System.currentTimeMillis()
        val cacheKey = "$trackRef:${normalize(title)}:${normalize(artist)}:${quality.name}"

        // 1. Check persistent memory + disk stream cache
        com.example.musicapp.data.network.PersistentCacheStore.getStream(cacheKey, excludedProviders)?.let { cached ->
            LatencyTelemetry.recordStage("stream_resolve", trackRef, System.currentTimeMillis() - resolveStartMs, "provider=${cached.providerName} cache=true")
            return@withContext StreamResult.Success(
                streamUrl = cached.url,
                providerName = cached.providerName,
                bitrateKbps = cached.bitrateKbps
            )
        }

        // 2. Fast exact cross-match hit (cached from search) for non-Saavn IDs when Saavn isn't excluded
        val wantsSpecificVersion = listOf("live", "remix", "slowed", "reverb", "acoustic", "instrumental", "karaoke", "cover", "lofi", "unplugged", "8d")
            .any { title.orEmpty().contains(it, ignoreCase = true) }
        if (!trackRef.startsWith("saavn_") && !wantsSpecificVersion && "Saavn" !in excludedProviders && !title.isNullOrBlank()) {
            val crossKey = "${normalize(TrackMatching.cleanTitle(title))}|${normalize(artist?.split(",", "&")?.firstOrNull())}"
            com.example.musicapp.data.network.PersistentCacheStore.getCrossMatch(crossKey)?.let { cross ->
                if (TrackMatching.confidence(title, artist.orEmpty(), durationSeconds, cross) >= TrackMatching.MIN_CONFIDENCE &&
                    !cross.audioStreamUrl.isNullOrBlank()
                ) {
                    val sized = quality.applyToSaavnUrl(cross.audioStreamUrl)
                    com.example.musicapp.data.network.PersistentCacheStore.putStream(cacheKey, sized, "Saavn", quality.kbps, 25 * 60 * 1000L)
                    LatencyTelemetry.recordStage("stream_resolve", trackRef, System.currentTimeMillis() - resolveStartMs, "provider=Saavn cross_cache=true")
                    return@withContext StreamResult.Success(streamUrl = sized, providerName = "Saavn", bitrateKbps = quality.kbps)
                }
            }
        }

        // 3. Active healthy providers (never circuit-break explicit YouTube catalog lookups)
        val isExplicitYtId = trackRef.length == 11 && !trackRef.startsWith("track_")
        val prioritized = getPrioritizedProviders().filterNot { p ->
            p.name in excludedProviders || (isCircuitOpen(p.name) && !(isExplicitYtId && p.name == "YouTube"))
        }.ifEmpty { getPrioritizedProviders().filterNot { it.name in excludedProviders } }
        val byName = prioritized.associateBy { it.name }
        var lastFailureReason = "No provider could resolve track $trackRef"

        fun cacheAndReturn(res: StreamResult.Success): StreamResult.Success {
            com.example.musicapp.data.network.PersistentCacheStore.putStream(
                cacheKey, res.streamUrl, res.providerName, res.bitrateKbps, 25 * 60 * 1000L
            )
            LatencyTelemetry.recordStage("stream_resolve", trackRef, System.currentTimeMillis() - resolveStartMs, "provider=${res.providerName} cache=false")
            return res
        }

        fun timeoutFor(p: MusicProvider): Long = when (p.name) {
            "YouTube" -> 6_500L
            "Saavn" -> 2_200L
            "Audius" -> 1_600L
            else -> 1_200L
        }

        val explicitProvider = when {
            trackRef.startsWith("saavn_") -> byName["Saavn"]
            trackRef.startsWith("audius_") -> byName["Audius"]
            trackRef.startsWith("jamendo_") -> byName["Jamendo"]
            else -> null
        }
        if (explicitProvider != null) {
            val res = tryProviderWithTimeout(explicitProvider, trackRef, title, artist, durationSeconds, quality, timeoutFor(explicitProvider))
            if (res is StreamResult.Success) return@withContext cacheAndReturn(res)
            lastFailureReason = (res as StreamResult.Failure).reason
        }

        // 4. Parallel race across Saavn + YouTube so slow extraction never blocks a 290ms verified Saavn CDN hit
        val raceCandidates = buildList {
            if (!wantsSpecificVersion && "Saavn" != explicitProvider?.name) byName["Saavn"]?.let { if (!title.isNullOrBlank()) add(it) }
            if ("YouTube" != explicitProvider?.name) byName["YouTube"]?.let { add(it) }
        }
        if (raceCandidates.size >= 2) {
            val winnerDeferred = kotlinx.coroutines.CompletableDeferred<StreamResult.Success?>()
            val remainingCount = java.util.concurrent.atomic.AtomicInteger(raceCandidates.size)
            val raceJob = kotlinx.coroutines.SupervisorJob()
            val raceScope = kotlinx.coroutines.CoroutineScope(raceJob + Dispatchers.IO)
            raceCandidates.forEach { provider ->
                raceScope.launch {
                    val r = tryProviderWithTimeout(provider, trackRef, title, artist, durationSeconds, quality, timeoutFor(provider))
                    if (r is StreamResult.Success) {
                        if (winnerDeferred.complete(r)) {
                            raceJob.cancel()
                        }
                    } else {
                        if (r is StreamResult.Failure) lastFailureReason = r.reason
                        if (remainingCount.decrementAndGet() == 0) {
                            winnerDeferred.complete(null)
                        }
                    }
                }
            }
            val winner = try {
                winnerDeferred.await()
            } finally {
                raceJob.cancel()
            }
            if (winner != null) return@withContext cacheAndReturn(winner)
        } else if (raceCandidates.size == 1) {
            val p = raceCandidates[0]
            val res = tryProviderWithTimeout(p, trackRef, title, artist, durationSeconds, quality, timeoutFor(p))
            if (res is StreamResult.Success) return@withContext cacheAndReturn(res)
            lastFailureReason = (res as StreamResult.Failure).reason
        }

        // 5. Fallback to remaining healthy providers (Audius / Jamendo / skipped primary if primary miss occurred)
        val skippedPrimary = getPrioritizedProviders().filter {
            (it.name == "Saavn" || it.name == "YouTube") && it.name !in excludedProviders && it !in raceCandidates && it.name != explicitProvider?.name
        }
        val remaining = (skippedPrimary + prioritized.filterNot { it.name == explicitProvider?.name || it in raceCandidates }).distinct()
        for (provider in remaining) {
            val res = tryProviderWithTimeout(provider, trackRef, title, artist, durationSeconds, quality, timeoutFor(provider))
            if (res is StreamResult.Success) return@withContext cacheAndReturn(res)
            lastFailureReason = (res as StreamResult.Failure).reason
        }

        LatencyTelemetry.recordStage("stream_resolve_failed", trackRef, System.currentTimeMillis() - resolveStartMs, lastFailureReason)
        StreamResult.Failure(lastFailureReason, canRetryWithOtherProvider = false)
    }

    fun invalidateCache(trackRef: String, title: String? = null, artist: String? = null) {
        val prefix = "$trackRef:${normalize(title)}:${normalize(artist)}:"
        com.example.musicapp.data.network.PersistentCacheStore.invalidateStreamPrefix(prefix)
        allProviders.forEach { it.invalidateStreamCache(trackRef, title, artist) }
    }
}
