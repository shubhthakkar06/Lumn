package com.example.musicapp.data.provider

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
        // YouTube Music's own search gives full artist credits, album and play counts in ~300ms.
        // Avoid slow HTML scraping fallback unless YouTubeMusic itself failed with an exception.
        val music = runCatching { com.example.musicapp.data.catalog.YouTubeMusic.searchSongs(query) }
        if (music.isSuccess) return@withContext music.getOrDefault(emptyList())
        val results = mutableListOf<SongInfo>()
        try {
            val searchExtractor = ServiceList.YouTube.getSearchExtractor(
                query,
                listOf(org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory.MUSIC_SONGS),
                null
            )
            searchExtractor.fetchPage()
            for (item in searchExtractor.initialPage.items) {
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
                    results.add(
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
        } catch (e: Exception) {
            e.printStackTrace()
        }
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

                // Probe top candidates in parallel (max 1.4s total instead of sequential 4x probes)
                val top = ranked.take(3).mapNotNull { cand -> cand.content?.takeIf { it.isNotBlank() }?.let { cand to it } }
                if (top.size == 1) {
                    val (cand, url) = top[0]
                    val kbps = cand.averageBitrate.takeIf { it in 1..2_000 }
                        ?: (cand.bitrate / 1000).takeIf { it > 0 } ?: 128
                    return url to kbps.coerceAtLeast(64)
                } else if (top.isNotEmpty()) {
                    val passed = runBlocking {
                        coroutineScope {
                            top.map { (cand, url) ->
                                async(Dispatchers.IO) { cand to (url to probeAudioUrl(url)) }
                            }.map { it.await() }
                        }
                    }.firstOrNull { it.second.second }
                    if (passed != null) {
                        val cand = passed.first
                        val kbps = cand.averageBitrate.takeIf { it in 1..2_000 }
                            ?: (cand.bitrate / 1000).takeIf { it > 0 } ?: 128
                        return passed.second.first to kbps.coerceAtLeast(64)
                    }
                }

                val fallbackUrl = ranked.firstNotNullOfOrNull { stream ->
                    stream.content?.takeIf { it.isNotBlank() }?.let { url ->
                        val kbps = stream.averageBitrate.takeIf { it in 1..2_000 } ?: 128
                        url to kbps.coerceAtLeast(64)
                    }
                }
                if (fallbackUrl != null) return fallbackUrl
                val vUrl = streamExtractor.videoStreams.firstOrNull { !it.content.isNullOrBlank() }?.content
                if (vUrl != null) return vUrl to 128
                return null
            } catch (_: org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException) {
                return null
            } catch (_: Exception) {
                if (attempt == 1) return null
            }
        }
        return null
    }

    override suspend fun resolveStream(
        trackRef: String,
        title: String?,
        artist: String?,
        durationSeconds: Long,
        quality: StreamQuality
    ): StreamResult = withContext(Dispatchers.IO) {
        val cacheKey = "$trackRef@${quality.name}"
        // 1. Direct memory cache check (45m TTL so expired CDN links never cause 403/404)
        memoryStreamCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() < cached.expiresAtMs) {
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

        // 4. If direct extraction failed (or non-YouTube trackRef such as spotify_/saavn_), search YouTube Music
        if (stream == null && (!title.isNullOrBlank() || !artist.isNullOrBlank())) {
            val primaryArtist = artist?.split(",", "&", "feat.", "ft.", " with ")?.firstOrNull()?.trim()
            val queries = listOfNotNull(
                listOfNotNull(title, artist).joinToString(" ").takeIf { it.isNotBlank() },
                listOfNotNull(title, primaryArtist).joinToString(" ").takeIf { it.isNotBlank() }
            ).distinct()
            val wantedTitle = TrackMatching.normalize(title.orEmpty())
            val wantedArtist = TrackMatching.normalize(artist.orEmpty())
            outer@ for (q in queries) {
                try {
                    val searchResults = search(q)
                    val topMatches = searchResults
                        .asSequence()
                        .filter { it.videoId != ytVideoId }
                        .filter { cand ->
                            TrackMatching.normalize(artist.orEmpty()).isBlank() ||
                                !TrackMatching.hasConflictingPerformerSegment(artist.orEmpty(), cand.artist)
                        }
                        .map { candidate ->
                            candidate to titleMatch(
                                wantedTitle,
                                TrackMatching.normalize(candidate.title),
                                wantedArtist,
                                TrackMatching.normalize(candidate.artist),
                                durationSeconds,
                                candidate.durationSeconds
                            )
                        }
                        .filter { (_, score) -> score >= 0.75 }
                        .sortedByDescending { it.second }
                        .take(3)
                        .toList()
                    for ((match, _) in topMatches) {
                        val extracted = extractStream(match.videoId, quality)
                        if (extracted != null) {
                            stream = extracted
                            ytVideoId = match.videoId
                            break@outer
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        if (stream != null && stream.first.isNotBlank()) {
            val entry = CachedStreamUrl(stream.first, stream.second, System.currentTimeMillis() + 45 * 60 * 1000L)
            memoryStreamCache[cacheKey] = entry
            ytVideoId?.let { memoryStreamCache["$it@${quality.name}"] = entry }
            return@withContext StreamResult.Success(
                streamUrl = stream.first,
                providerName = name,
                bitrateKbps = stream.second
            )
        }

        StreamResult.Failure("No stream found on YouTube for $trackRef", canRetryWithOtherProvider = true)
    }

    override fun invalidateStreamCache(trackRef: String, title: String?, artist: String?) {
        memoryStreamCache.keys.removeIf { it.startsWith("$trackRef@") }
    }

    private fun titleMatch(wantedTitle: String, actualTitle: String, wantedArtist: String, actualArtist: String, wantedDuration: Long, actualDuration: Long): Double {
        if (wantedTitle.isBlank() || actualTitle.isBlank()) return 0.0
        val titleScore = when {
            wantedTitle == actualTitle -> 1.0
            actualTitle.replace(" ", "") == wantedTitle.replace(" ", "") -> 0.96
            actualTitle.contains(wantedTitle) || wantedTitle.contains(actualTitle) -> 0.88
            else -> {
                val wanted = wantedTitle.split(Regex("\\s+")).filter { it.length > 1 }
                val actual = actualTitle.split(Regex("\\s+")).filter { it.length > 1 }
                if (wanted.isEmpty() || actual.isEmpty()) 0.0
                else wanted.count { token ->
                    actual.any { cand -> TrackMatching.tokenMatches(token, cand) }
                }.toDouble() / wanted.size
            }
        }
        val artistScore = if (wantedArtist.isBlank()) 0.5 else {
            val tokens = wantedArtist.split(Regex("\\s+")).filter { it.length > 1 }
            val actual = actualArtist.split(Regex("\\s+")).filter { it.length > 1 }
            if (actualArtist.contains(wantedArtist)) 1.0
            else if (tokens.isEmpty() || actual.isEmpty()) 0.0
            else tokens.count { token ->
                actual.any { cand -> TrackMatching.tokenMatches(token, cand) }
            }.toDouble() / tokens.size
        }
        if (wantedArtist.isNotBlank() && artistScore < 0.45) return 0.0
        val versionWords = listOf(
            "live", "remix", "slowed", "reverb", "acoustic", "instrumental", "karaoke",
            "cover", "sped", "lofi", "garba", "unplugged", "female", "male", "duet", "jhankar", "salman", "reprise"
        )
        if (versionWords.any { word ->
                val re = Regex("\\b${Regex.escape(word)}\\b")
                re.containsMatchIn(actualTitle) != re.containsMatchIn(wantedTitle)
            }
        ) return 0.0
        val durationScore = if (wantedDuration > 0L && actualDuration > 0L) {
            val difference = kotlin.math.abs(wantedDuration - actualDuration)
            if (difference > maxOf(22L, (wantedDuration * 0.18).toLong())) return 0.0
            1.0 - difference.toDouble() / maxOf(wantedDuration, actualDuration)
        } else 0.72
        return titleScore * 0.62 + artistScore * 0.28 + durationScore * 0.10
    }
}
