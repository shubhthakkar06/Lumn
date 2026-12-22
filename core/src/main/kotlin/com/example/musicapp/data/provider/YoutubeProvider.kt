package com.example.musicapp.data.provider

import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.network.YouTubeVideoIdParser
import kotlinx.coroutines.Dispatchers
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

    private val memoryStreamCache = ConcurrentHashMap<String, Pair<String, Int>>()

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

    private fun probeAudioUrl(url: String): Boolean = runCatching {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", OkHttpDownloader.DESKTOP_USER_AGENT)
            .header("Accept", "*/*")
            .header("Range", "bytes=0-1023")
            .build()
        OkHttpDownloader.SHARED_CLIENT.newCall(req).execute().use { resp ->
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

                // Verify top candidates so HTTP 403 streams (e.g. restricted itag) fall forward automatically.
                for (cand in ranked.take(4)) {
                    val u = cand.content ?: continue
                    if (ranked.size == 1 || probeAudioUrl(u)) {
                        val kbps = cand.averageBitrate.takeIf { it in 1..2_000 }
                            ?: (cand.bitrate / 1000).takeIf { it > 0 }
                            ?: 128
                        return u to kbps.coerceAtLeast(64)
                    }
                }

                // Last-resort candidate if all probes failed transiently or video-only fallback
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
            } catch (e: org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException) {
                return null
            } catch (e: Exception) {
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
        // 1. Direct memory cache check
        memoryStreamCache[cacheKey]?.let {
            return@withContext StreamResult.Success(
                streamUrl = it.first,
                providerName = name,
                bitrateKbps = it.second
            )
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
            memoryStreamCache[cacheKey] = stream
            ytVideoId?.let { memoryStreamCache["$it@${quality.name}"] = stream }
            return@withContext StreamResult.Success(
                streamUrl = stream.first,
                providerName = name,
                bitrateKbps = stream.second
            )
        }

        StreamResult.Failure("No stream found on YouTube for $trackRef", canRetryWithOtherProvider = true)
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
