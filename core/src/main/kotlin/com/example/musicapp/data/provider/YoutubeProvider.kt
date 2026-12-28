package com.example.musicapp.data.provider

import com.example.musicapp.data.network.LatencyTelemetry
import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.network.YouTubeVideoIdParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube Music Provider via NewPipeExtractor (Robust Fallback).
 * Provides 100% catalog coverage for any track, videoId, or obscure song.
 */
class YoutubeProvider : MusicProvider {
    override val name: String = "YouTube"
    override val isOfficial: Boolean = false

    private data class CachedStreamUrl(val url: String, val kbps: Int, val expiresAtMs: Long)
    private val memoryStreamCache = ConcurrentHashMap<String, CachedStreamUrl>()

    init {
        try {
            if (NewPipe.getDownloader() == null) {
                NewPipe.init(OkHttpDownloader())
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override suspend fun search(query: String): List<SongInfo> = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        // YouTube Music's own search gives full artist credits, album and play counts cleanly.
        // Fall back to NewPipe extraction if YouTubeMusic returned empty or failed.
        val music = runCatching { com.example.musicapp.data.catalog.YouTubeMusic.searchSongs(query) }.getOrNull()
        if (!music.isNullOrEmpty()) {
            LatencyTelemetry.recordProvider(
                LatencyTelemetry.ProviderEvent(
                    provider = name,
                    operation = "search",
                    target = query,
                    elapsedMs = System.currentTimeMillis() - startMs,
                    success = true,
                    itemCount = music.size
                )
            )
            return@withContext music
        }
        val results = mutableListOf<SongInfo>()
        var err: String? = null
        try {
            // Fall back to standard www.youtube.com VIDEOS search (independent endpoint from music.youtube.com 403s)
            val fallbackHits = kotlinx.coroutines.withTimeoutOrNull(2_600L) {
                val searchExtractor = ServiceList.YouTube.getSearchExtractor(
                    query,
                    listOf(org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory.VIDEOS),
                    null
                )
                searchExtractor.fetchPage()
                buildList {
                    for (item in searchExtractor.initialPage.items.take(12)) {
                        if (item is StreamInfoItem) {
                            val videoId = YouTubeVideoIdParser.parse(item.url) ?: continue
                            val bestThumb = item.thumbnails.maxByOrNull { it.height * it.width }?.url
                                ?: item.thumbnails.lastOrNull()?.url
                                ?: "https://i.ytimg.com/vi/${videoId}/hqdefault.jpg"
                            val highResArt = when {
                                bestThumb.contains("googleusercontent.com") -> bestThumb.replace(Regex("=w\\d+-h\\d+.*"), "=w544-h544-l90-rj")
                                bestThumb.contains("ytimg.com") -> "https://i.ytimg.com/vi/${videoId}/hqdefault.jpg"
                                else -> bestThumb
                            }
                            add(
                                SongInfo(
                                    videoId = videoId,
                                    title = item.name,
                                    artist = item.uploaderName,
                                    albumArtUrl = highResArt,
                                    audioStreamUrl = null,
                                    durationSeconds = item.duration.coerceAtLeast(0L)
                                )
                            )
                        }
                    }
                }
            }
            if (fallbackHits != null) {
                results.addAll(fallbackHits)
                if (results.isEmpty()) err = "empty_newpipe_search"
            } else {
                err = "newpipe_search_timeout"
            }
        } catch (e: Exception) {
            err = "${e.javaClass.simpleName}:${e.message}"
        }
        LatencyTelemetry.recordProvider(
            LatencyTelemetry.ProviderEvent(
                provider = name,
                operation = "search_newpipe_fallback",
                target = query,
                elapsedMs = System.currentTimeMillis() - startMs,
                success = results.isNotEmpty(),
                itemCount = results.size,
                errorReason = if (results.isEmpty()) err else null
            )
        )
        results
    }

    private val probeHttp = OkHttpDownloader.SHARED_CLIENT.newBuilder()
        .connectTimeout(1_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(1_200, java.util.concurrent.TimeUnit.MILLISECONDS)
        .callTimeout(1_400, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    private fun probeAudioUrl(url: String): Boolean = runCatching {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", OkHttpDownloader.DESKTOP_USER_AGENT)
            .header("Accept", "*/*")
            .header("Range", "bytes=0-511")
            .build()
        probeHttp.newCall(req).execute().use { resp ->
            val ct = resp.body?.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty().lowercase()
            resp.isSuccessful && !ct.startsWith("text/") && !ct.contains("html") && !ct.contains("json")
        }
    }.getOrDefault(false)

    private fun extractStream(vid: String, quality: StreamQuality = StreamQuality.HIGH): Pair<String, Int>? {
        // Fast single-request InnerTube /player lookup (~280-400ms instead of NewPipe's 4.5s 7-request fetchPage).
        runCatching {
            com.example.musicapp.data.catalog.YouTubeMusic.directPlayerAudioStream(vid, quality.kbps)
        }.getOrNull()?.let { return it }

        val startMs = System.currentTimeMillis()
        var lastError: String? = null
        for (attempt in 0..1) {
            try {
                val streamExtractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$vid")
                streamExtractor.fetchPage()
                val progressive = streamExtractor.audioStreams
                    .filter { !it.content.isNullOrBlank() && it.deliveryMethod == org.schabi.newpipe.extractor.stream.DeliveryMethod.PROGRESSIVE_HTTP }
                    .ifEmpty { streamExtractor.audioStreams.filter { !it.content.isNullOrBlank() } }
                val targetBps = quality.kbps * 1000
                fun trueBps(s: org.schabi.newpipe.extractor.stream.AudioStream): Int =
                    s.averageBitrate.takeIf { it in 1..2_000 }?.times(1000) ?: s.bitrate.coerceAtLeast(0)

                val ranked = if (quality == StreamQuality.HIGH || quality == StreamQuality.LOSSLESS) {
                    progressive.sortedByDescending { stream ->
                        val bps = trueBps(stream)
                        val fmtName = stream.format?.name.orEmpty()
                        val codecBonus = if (fmtName.contains("OPUS", ignoreCase = true) && bps >= 120_000) 24_000 else 0
                        bps + codecBonus
                    }
                } else {
                    val under = progressive.filter { trueBps(it) in 1..targetBps }.sortedByDescending { trueBps(it) }
                    val over = progressive.filter { trueBps(it) > targetBps }.sortedBy { trueBps(it) }
                    val unknown = progressive.filter { trueBps(it) <= 0 }
                    under + over + unknown
                }

                // Fast path: pick the highest-ranked progressive stream without adding a 1.4s blocking HEAD/Range probe.
                // PlaybackService handles 403/timeout recovery automatically if a CDN edge rejects a stream.
                val top = ranked.mapNotNull { cand -> cand.content?.takeIf { it.isNotBlank() }?.let { cand to it } }
                val primary = top.firstOrNull()
                if (primary != null) {
                    val (cand, url) = primary
                    val kbps = cand.averageBitrate.takeIf { it in 1..2_000 }
                        ?: (cand.bitrate / 1000).takeIf { it > 0 } ?: 128
                    LatencyTelemetry.recordProvider(
                        LatencyTelemetry.ProviderEvent(name, "extract_stream", vid, System.currentTimeMillis() - startMs, null, true, 1)
                    )
                    return url to kbps.coerceAtLeast(64)
                }

                val fallbackUrl = ranked.firstNotNullOfOrNull { stream ->
                    stream.content?.takeIf { it.isNotBlank() }?.let { url ->
                        val kbps = stream.averageBitrate.takeIf { it in 1..2_000 } ?: 128
                        url to kbps.coerceAtLeast(64)
                    }
                }
                if (fallbackUrl != null) {
                    LatencyTelemetry.recordProvider(
                        LatencyTelemetry.ProviderEvent(name, "extract_stream", vid, System.currentTimeMillis() - startMs, null, true, 1, lastError)
                    )
                    return fallbackUrl
                }
                val vUrl = streamExtractor.videoStreams.firstOrNull { !it.content.isNullOrBlank() }?.content
                if (vUrl != null) {
                    LatencyTelemetry.recordProvider(
                        LatencyTelemetry.ProviderEvent(name, "extract_stream", vid, System.currentTimeMillis() - startMs, null, true, 1, "video_fallback")
                    )
                    return vUrl to 128
                }
                lastError = "no_audio_or_video_streams"
                break
            } catch (e: org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException) {
                lastError = "ContentNotAvailable:${e.message}"
                break
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}:${e.message}"
                if (attempt == 1) break
            }
        }
        LatencyTelemetry.recordProvider(
            LatencyTelemetry.ProviderEvent(name, "extract_stream", vid, System.currentTimeMillis() - startMs, null, false, 0, lastError ?: "unknown")
        )
        return null
    }

    override suspend fun resolveStream(
        trackRef: String,
        title: String?,
        artist: String?,
        durationSeconds: Long,
        quality: StreamQuality
    ): StreamResult = withContext(Dispatchers.IO) {
        val resolveStartMs = System.currentTimeMillis()
        val cacheKey = "$trackRef@${quality.name}"
        // 1. Direct memory cache check (45m TTL so expired CDN links never cause 403/404)
        memoryStreamCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() < cached.expiresAtMs) {
                LatencyTelemetry.recordProvider(
                    LatencyTelemetry.ProviderEvent(name, "resolve_stream", "$trackRef|${title.orEmpty()}", System.currentTimeMillis() - resolveStartMs, null, true, 1, "cache_hit")
                )
                return@withContext StreamResult.Success(
                    streamUrl = cached.url,
                    providerName = name,
                    bitrateKbps = cached.kbps
                )
            } else {
                memoryStreamCache.remove(cacheKey)
            }
        }

        // 2. Identify target YouTube videoId if trackRef is an 11-char ID
        var ytVideoId: String? = null
        if (trackRef.length == 11 && !trackRef.startsWith("saavn_") && !trackRef.startsWith("track_")) {
            ytVideoId = trackRef
        }

        // 3. Try direct videoId extraction first
        var stream = if (!ytVideoId.isNullOrBlank()) extractStream(ytVideoId, quality) else null
        var failureNote: String? = if (!ytVideoId.isNullOrBlank() && stream == null) "direct_extract_failed" else null

        // 4. If direct extraction failed (or non-YouTube trackRef such as spotify_/saavn_), search YouTube across variants
        if (stream == null && (!title.isNullOrBlank() || !artist.isNullOrBlank())) {
            val queries = TrackMatching.queryVariants(title, artist).take(3)
            var candidateCount = 0
            var keptCount = 0
            outer@ for (q in queries) {
                try {
                    val searchResults = kotlinx.coroutines.withTimeoutOrNull(2_600L) { search(q) }.orEmpty()
                    candidateCount += searchResults.size
                    val topMatches = searchResults
                        .asSequence()
                        .filter { it.videoId != ytVideoId }
                        .map { candidate ->
                            candidate to TrackMatching.confidence(
                                title.orEmpty(),
                                artist.orEmpty(),
                                durationSeconds,
                                candidate
                            )
                        }
                        .filter { (_, score) -> score >= 0.74 }
                        .sortedByDescending { it.second }
                        .take(3)
                        .toList()
                    keptCount += topMatches.size
                    for ((match, _) in topMatches) {
                        val extracted = extractStream(match.videoId, quality)
                        if (extracted != null) {
                            stream = extracted
                            ytVideoId = match.videoId
                            break@outer
                        }
                    }
                } catch (e: Exception) {
                    failureNote = "search_err:${e.javaClass.simpleName}"
                }
            }
            if (stream == null) {
                failureNote = if (candidateCount == 0) "yt_search_empty"
                else if (keptCount == 0) "filtered_all_${candidateCount}_candidates"
                else "extract_failed_${keptCount}_candidates"
            }
        }

        if (stream != null && stream.first.isNotBlank()) {
            val entry = CachedStreamUrl(stream.first, stream.second, System.currentTimeMillis() + 45 * 60 * 1000L)
            memoryStreamCache[cacheKey] = entry
            ytVideoId?.let { memoryStreamCache["$it@${quality.name}"] = entry }
            LatencyTelemetry.recordProvider(
                LatencyTelemetry.ProviderEvent(name, "resolve_stream", "$trackRef|${title.orEmpty()}", System.currentTimeMillis() - resolveStartMs, null, true, 1)
            )
            return@withContext StreamResult.Success(
                streamUrl = stream.first,
                providerName = name,
                bitrateKbps = stream.second
            )
        }

        val reason = failureNote ?: "No stream found on YouTube for $trackRef"
        LatencyTelemetry.recordProvider(
            LatencyTelemetry.ProviderEvent(name, "resolve_stream", "$trackRef|${title.orEmpty()}", System.currentTimeMillis() - resolveStartMs, null, false, 0, reason)
        )
        StreamResult.Failure("No stream found on YouTube for $trackRef ($reason)", canRetryWithOtherProvider = true)
    }

    override fun invalidateStreamCache(trackRef: String, title: String?, artist: String?) {
        memoryStreamCache.keys.removeIf { it.startsWith("$trackRef@") }
    }
}
