package com.example.musicapp.data.catalog

import com.example.musicapp.data.network.OkHttpDownloader
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import java.util.concurrent.ConcurrentHashMap

/**
 * Music videos for the player's Song / Video switch. Episodes from YouTube channels are their
 * own video. For songs, looks up the official music video on YouTube Music using strict title,
 * artist, duration and noise-word filtering, and prefetches both video & audio URLs so toggling
 * Video mode starts near-instantly.
 */
object VideoMatch {
    private val cache = ConcurrentHashMap<String, String>()
    private val streamCache = ConcurrentHashMap<String, CachedStreams>()
    private const val NONE = "-"
    private const val STREAM_TTL_MS = 20 * 60 * 1000L

    private data class CachedStreams(
        val videoByHeight: List<Pair<Int, String>>,
        val audioUrl: String?,
        val expiresAtMs: Long
    ) {
        fun bestVideoFor(maxHeight: Int): String? =
            videoByHeight.filter { it.first in 1..maxHeight }.maxByOrNull { it.first }?.second
                ?: videoByHeight.minByOrNull { it.first }?.second
    }

    init {
        runCatching { if (NewPipe.getDownloader() == null) NewPipe.init(OkHttpDownloader()) }
    }

    fun isYouTubeId(id: String): Boolean = id.length == 11 && Regex("[A-Za-z0-9_-]{11}").matches(id)

    /** YouTube video id to show for [song], or null when no confident match exists. */
    suspend fun find(song: SongInfo): String? {
        if (song.isEpisode) return song.videoId.takeIf(::isYouTubeId)
        cache[song.videoId]?.let { return it.takeIf { v -> v != NONE } }
        val artists = song.artist.split(",", "&", " feat.", " ft.", " x ")
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val query = "${song.title} ${artists.take(2).joinToString(" ")}".trim()
        val candidates = withTimeoutOrNull(4_500L) {
            runCatching { YouTubeMusic.searchVideos(query, 8) }.getOrDefault(emptyList())
        }.orEmpty()
        val wantedTitle = normalize(song.title)
        val best = candidates.asSequence()
            .map { it to score(wantedTitle, artists, song.durationSeconds, it) }
            .filter { it.second >= 0.72 }
            .maxByOrNull { it.second }
            ?.first
        val id = best?.videoId
        cache[song.videoId] = id ?: NONE
        return id
    }

    internal fun score(wantedTitle: String, artists: List<String>, duration: Long, candidate: SongInfo): Double {
        val rawTitleLower = candidate.title.lowercase()
        val title = normalize(candidate.title)
        if (wantedTitle.isBlank() || title.isBlank()) return 0.0

        val noiseWords = listOf(
            "cover", "karaoke", "remix", "lofi", "lo fi", "slowed", "reverb", "instrumental",
            "8d", "reaction", "shorts", "status", "whatsapp", "mashup", "teaser", "trailer",
            "jukebox", "making", "interview", "behind the scenes", "dance", "choreography",
            "ringtone", "compilation", "full album", "live", "unplugged", "parody",
            "review", "explained", "sped up", "nightcore", "bass boosted", "lyrical", "lyrics"
        )
        val wantedLower = wantedTitle.lowercase()
        if (noiseWords.any { word ->
                Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(rawTitleLower) &&
                    !wantedLower.contains(word)
            }
        ) return 0.0

        val titleScore = when {
            title == wantedTitle -> 1.0
            title.contains(wantedTitle) || wantedTitle.contains(title) -> 0.88
            else -> {
                val words = wantedTitle.split(" ").filter { it.length > 1 }
                val candWords = title.split(" ").filter { it.length > 1 }
                if (words.isEmpty() || candWords.isEmpty()) 0.0
                else {
                    val forward = words.count { w -> candWords.any { it == w || it.startsWith(w) } }.toDouble() / words.size
                    val backward = candWords.count { c -> words.any { it == c || c.startsWith(it) } }.toDouble() / candWords.size
                    (forward * 0.7 + backward * 0.3)
                }
            }
        }
        if (titleScore < 0.70) return 0.0

        val candidateArtist = (candidate.artist + " " + rawTitleLower)
        val artistScore = if (artists.isEmpty()) 0.5 else {
            val matchedArtists = artists.count { a ->
                val tokens = a.lowercase().split(" ").filter { it.length > 1 }
                tokens.isNotEmpty() && tokens.all { candidateArtist.contains(it) }
            }
            matchedArtists.toDouble() / artists.size
        }
        if (artists.isNotEmpty() && artistScore < 0.35) return 0.0

        val durationScore = if (duration > 0 && candidate.durationSeconds > 0) {
            val diff = kotlin.math.abs(candidate.durationSeconds - duration)
            when {
                diff <= 20 -> 1.0
                diff <= 65 -> 0.7
                diff <= 110 -> 0.35
                else -> 0.0
            }
        } else 0.55

        val officialBonus = if (
            rawTitleLower.contains("official") ||
            candidate.artist.contains("official", ignoreCase = true) ||
            candidate.artist.contains("vevo", ignoreCase = true)
        ) 0.06 else 0.0

        return (titleScore * 0.54 + artistScore * 0.31 + durationScore * 0.15 + officialBonus).coerceAtMost(1.0)
    }

    private fun normalize(s: String) = s.lowercase()
        .replace(Regex("\\((?:from|official|lyric|full|video|audio)[^)]*\\)|\\[[^]]*]"), " ")
        .replace(Regex("\\b(official|music|video|lyrical|lyrics?|full|song|hd|4k|audio|mv|ft|feat)\\b"), " ")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()

    /** Pre-resolves and caches video & audio streams so toggling Video starts instantaneously. */
    suspend fun prefetch(videoId: String, maxHeight: Int = 720) {
        if (!isYouTubeId(videoId)) return
        val now = System.currentTimeMillis()
        streamCache[videoId]?.takeIf { now < it.expiresAtMs }?.let { return }
        withTimeoutOrNull(8_000L) { extractAndCache(videoId, maxHeight) }
    }

    /** Returns an already-extracted high-quality audio URL for [videoId] if cached and valid. */
    fun cachedAudioStreamUrl(videoId: String): String? {
        val now = System.currentTimeMillis()
        return streamCache[videoId]?.takeIf { now < it.expiresAtMs }?.audioUrl
    }

    /**
     * Video-only stream (MP4/H.264, hardware-decoded on every phone) no taller than [maxHeight].
     * Serves instantly from [streamCache] when prefetched during playback.
     */
    suspend fun videoStreamUrl(videoId: String, maxHeight: Int): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        streamCache[videoId]?.takeIf { now < it.expiresAtMs }?.bestVideoFor(maxHeight)?.let { return@withContext it }
        withTimeoutOrNull(8_000L) { extractAndCache(videoId, maxHeight) }?.bestVideoFor(maxHeight)
    }

    private fun extractAndCache(videoId: String, maxHeight: Int): CachedStreams? = runCatching {
        val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
        extractor.fetchPage()
        val progressiveVideo = extractor.videoOnlyStreams.filter {
            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                it.format == MediaFormat.MPEG_4 && it.height > 0 &&
                it.codec?.startsWith("avc") != false && !it.content.isNullOrBlank()
        }
        val videoByHeight = progressiveVideo
            .ifEmpty {
                extractor.videoOnlyStreams.filter {
                    it.format == MediaFormat.MPEG_4 && it.height > 0 &&
                        it.codec?.startsWith("avc") != false && !it.content.isNullOrBlank()
                }
            }
            .map { it.height to it.content }
            .ifEmpty {
                extractor.videoStreams
                    .filter { it.height > 0 && !it.content.isNullOrBlank() }
                    .map { it.height to it.content }
            }
        val progressiveAudio = extractor.audioStreams
            .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && !it.content.isNullOrBlank() }
            .ifEmpty { extractor.audioStreams.filter { !it.content.isNullOrBlank() } }
        val audioUrl = progressiveAudio.maxByOrNull { stream ->
            val bps = stream.bitrate.takeIf { it > 0 }
                ?: if (stream.averageBitrate in 1..10_000) stream.averageBitrate * 1000 else stream.averageBitrate.coerceAtLeast(0)
            val opusBonus = if (stream.format?.name?.contains("OPUS", ignoreCase = true) == true && bps >= 120_000) 24_000 else 0
            bps + opusBonus
        }?.content
        if (videoByHeight.isEmpty()) return@runCatching null
        val entry = CachedStreams(videoByHeight, audioUrl, System.currentTimeMillis() + STREAM_TTL_MS)
        streamCache[videoId] = entry
        entry
    }.getOrNull()
}
