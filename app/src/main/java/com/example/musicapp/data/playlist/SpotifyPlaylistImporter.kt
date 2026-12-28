package com.example.musicapp.data.playlist

import android.content.Context
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.network.YouTubeVideoIdParser
import com.example.musicapp.data.provider.ProviderRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class SpotifyImportedTrack(
    val id: String,
    val title: String,
    val artists: String,
    val albumName: String = "",
    val albumArtUrl: String = "",
    val durationSeconds: Long = 0L,
    val resolvedSong: SongInfo? = null,
    /** True when a match was searched for at import time (so a null [resolvedSong] means "no match"). */
    val matchAttempted: Boolean = false
)

data class SpotifyImportedPlaylist(
    val id: String,
    val name: String,
    val spotifyUrl: String,
    val tracks: List<SpotifyImportedTrack>,
    val coverUrl: String = "",
    /** How many tracks the source reported. Larger than [tracks] when only part could be read. */
    val expectedTrackCount: Int = tracks.size
)

/**
 * Universal Playlist Importer for Rivara Mobile.
 *
 * Imports Spotify playlists/albums, YouTube playlists, and multi-line song lists
 * with zero browser popups, zero Spotify Developer OAuth hurdles, full multi-page
 * pagination for large playlists (>100 tracks), and crisp album art thumbnails.
 */
object SpotifyPlaylistImporter {
    private const val PATHFINDER_FETCH_PLAYLIST_HASH = "7982b11e21535cd2594badc40030b745671b61a1fa66766e569d45e6364f3422"

    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun import(
        context: Context,
        playlistUrl: String,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): SpotifyImportedPlaylist = withContext(Dispatchers.IO) {
        val trimmed = playlistUrl.trim()
        require(trimmed.isNotBlank()) { "Please paste a link, upload a CSV/JSON export, or paste song titles." }

        if (trimmed.contains("open.spotify.com/collection/tracks", ignoreCase = true)) {
            throw IllegalArgumentException(
                "Spotify's Liked Songs URL is private to your account. Switch to the \"Liked Songs\" tab above to import via Exportify CSV, YourLibrary.json, copied track links, or Spotify Connect."
            )
        }

        val playlist = extractSpotify(trimmed, onProgress)
            ?: extractSpotifyTrackLinks(trimmed, onProgress)
            ?: extractYouTube(trimmed)
            ?: extractJsonPlaylist(trimmed)
            ?: extractCsvPlaylist(trimmed)
            ?: extractTextList(trimmed)
            ?: throw IllegalArgumentException("Could not read those tracks. Paste a Spotify/YouTube link, Exportify CSV, YourLibrary.json, or song titles.")

        onProgress(playlist.tracks.size, playlist.tracks.size)

        // Pre-match the first tracks with a fast timeout so initial playback is instant. The
        // rest are matched by title/artist when played.
        val router = ProviderRouter.shared
        val preMatchCount = minOf(3, playlist.tracks.size)
        val matchedTopTracks = (0 until preMatchCount).map { i ->
            val track = playlist.tracks[i]
            async {
                // null = search timed out (unknown); Pair(true, match) = searched.
                runCatching {
                    withTimeoutOrNull(3000L) { router.search("${track.title} ${track.artists}") }
                        ?.let { results -> true to SpotifyTrackMatcher.bestMatch(track, results) }
                }.getOrNull()
            }
        }.awaitAll()

        val enrichedTracks = playlist.tracks.mapIndexed { i, track ->
            val attempt = if (i < preMatchCount) matchedTopTracks[i] else null
            track.copy(resolvedSong = attempt?.second, matchAttempted = attempt?.first == true)
        }

        onProgress(playlist.tracks.size, playlist.tracks.size)

        playlist.copy(tracks = enrichedTracks)
    }

    private fun extractSpotify(
        input: String,
        onProgress: (completed: Int, total: Int) -> Unit
    ): SpotifyImportedPlaylist? {
        var targetUrl = input.trim()
        if (targetUrl.contains("spotify.link")) {
            try {
                val req = Request.Builder().url(targetUrl).head().build()
                http.newCall(req).execute().use { resp ->
                    targetUrl = resp.request.url.toString()
                }
            } catch (_: Exception) {}
        }

        val match = Regex("""(playlist|album)[:/]([A-Za-z0-9]{10,64})""").find(targetUrl) ?: return null
        val kind = match.groupValues[1]
        val entityId = match.groupValues[2]

        val embedUrl = "https://open.spotify.com/embed/$kind/$entityId"
        val req = Request.Builder()
            .url(embedUrl)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val (code, html) = http.newCall(req).execute().use { response ->
            response.code to (if (response.isSuccessful) response.body?.string().orEmpty() else "")
        }
        if (html.isBlank()) {
            throw IllegalStateException("Spotify playlist could not be loaded ($code).")
        }

        val scriptRegex = Regex("""<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""")
        val scriptMatch = scriptRegex.find(html)
            ?: throw IllegalStateException("Spotify playlist format changed or playlist is private.")

        val jsonStr = scriptMatch.groupValues[1]
        val root = json.parseToJsonElement(jsonStr) as? JsonObject
            ?: throw IllegalStateException("Failed to parse Spotify data.")

        val pageProps = (root["props"] as? JsonObject)?.get("pageProps") as? JsonObject
        val state = pageProps?.get("state") as? JsonObject
        val settings = state?.get("settings") as? JsonObject
        val session = settings?.get("session") as? JsonObject
        val accessToken = (session?.get("accessToken") as? JsonPrimitive)?.content.orEmpty()

        // 1. If this is a playlist and we have an accessToken, use Spotify Pathfinder GraphQL
        // to paginate beyond the 100-track embed cap and extract per-track album thumbnails.
        if (kind == "playlist" && accessToken.isNotBlank()) {
            val pathfinderResult = fetchPathfinderPlaylist(entityId, accessToken, onProgress)
            if (pathfinderResult != null && pathfinderResult.tracks.isNotEmpty()) {
                var pl = pathfinderResult
                if (pl.coverUrl.isBlank()) {
                    val oembedCover = fetchCoverFromOEmbed(kind, entityId)
                    if (oembedCover.isNotBlank()) {
                        pl = pl.copy(
                            coverUrl = oembedCover,
                            tracks = pl.tracks.map { if (it.albumArtUrl.isBlank()) it.copy(albumArtUrl = oembedCover) else it }
                        )
                    }
                }
                return pl
            }
        }

        // 2. Fallback or Album extraction via __NEXT_DATA__
        val data = state?.get("data") as? JsonObject
        val entity = data?.get("entity") as? JsonObject
            ?: throw IllegalStateException("Spotify playlist not found or set to private.")

        val name = (entity["name"] as? JsonPrimitive)?.content
            ?: (entity["title"] as? JsonPrimitive)?.content
            ?: "Spotify Playlist"

        var coverUrl = ""
        val vis = entity["visualIdentity"] as? JsonObject
        val images = vis?.get("image") as? JsonArray
        val maxImg = images?.maxByOrNull { imgEl ->
            val img = imgEl as? JsonObject
            val h = (img?.get("maxHeight") as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            val w = (img?.get("maxWidth") as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            h * w
        } as? JsonObject
        coverUrl = (maxImg?.get("url") as? JsonPrimitive)?.content.orEmpty()

        if (coverUrl.isBlank()) {
            val coverArt = entity["coverArt"] as? JsonObject
            val sources = coverArt?.get("sources") as? JsonArray
            val firstSource = sources?.firstOrNull() as? JsonObject
            coverUrl = (firstSource?.get("url") as? JsonPrimitive)?.content.orEmpty()
        }

        if (coverUrl.isBlank()) {
            coverUrl = fetchCoverFromOEmbed(kind, entityId)
        }

        val trackList = entity["trackList"] as? JsonArray ?: JsonArray(emptyList())
        val tracks = mutableListOf<SpotifyImportedTrack>()

        for (itemEl in trackList) {
            val item = itemEl as? JsonObject ?: continue
            val tId = (item["id"] as? JsonPrimitive)?.content
                ?: (item["uri"] as? JsonPrimitive)?.content?.substringAfterLast(':').orEmpty()
            val title = (item["title"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val subtitle = (item["subtitle"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val durationMs = (item["duration"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L

            if (title.isNotBlank()) {
                tracks += SpotifyImportedTrack(
                    id = tId.ifBlank { "${title}_${subtitle}" },
                    title = title,
                    artists = subtitle.ifBlank { "Unknown Artist" },
                    albumName = name,
                    albumArtUrl = coverUrl,
                    durationSeconds = (durationMs / 1000L).coerceAtLeast(0L)
                )
            }
        }

        if (tracks.isEmpty()) {
            throw IllegalStateException("No playable tracks were found in that Spotify playlist.")
        }

        if (coverUrl.isBlank()) {
            coverUrl = tracks.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
        }

        val reportedTotal = (entity["trackCount"] as? JsonPrimitive)?.content?.toIntOrNull()
            ?: ((entity["tracks"] as? JsonObject)?.get("totalCount") as? JsonPrimitive)?.content?.toIntOrNull()
            ?: tracks.size
        return SpotifyImportedPlaylist(
            id = entityId,
            name = name,
            spotifyUrl = "https://open.spotify.com/$kind/$entityId",
            tracks = tracks,
            coverUrl = coverUrl,
            expectedTrackCount = maxOf(reportedTotal, tracks.size)
        )
    }

    private fun fetchPathfinderPlaylist(
        playlistId: String,
        accessToken: String,
        onProgress: (completed: Int, total: Int) -> Unit
    ): SpotifyImportedPlaylist? {
        return try {
            val tracks = mutableListOf<SpotifyImportedTrack>()
            var playlistName = ""
            var playlistCoverUrl = ""
            var offset = 0
            val limit = 100
            var totalCount: Int? = null
            val maxFetch = 10_000

            while (offset < (totalCount ?: Int.MAX_VALUE) && tracks.size < maxFetch) {
                val variables = """{"uri":"spotify:playlist:$playlistId","offset":$offset,"limit":$limit,"enableWatchFeedEntrypoint":false}"""
                val extensions = """{"persistedQuery":{"version":1,"sha256Hash":"$PATHFINDER_FETCH_PLAYLIST_HASH"}}"""

                val encodedVariables = URLEncoder.encode(variables, StandardCharsets.UTF_8.toString())
                val encodedExtensions = URLEncoder.encode(extensions, StandardCharsets.UTF_8.toString())
                val queryUrl = "https://api-partner.spotify.com/pathfinder/v1/query?operationName=fetchPlaylist&variables=$encodedVariables&extensions=$encodedExtensions"

                val req = Request.Builder()
                    .url(queryUrl)
                    .header("Authorization", "Bearer $accessToken")
                    .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    .build()

                // One retry per page: Spotify occasionally drops a request on long playlists.
                var bodyStr: String? = null
                for (attempt in 0..1) {
                    bodyStr = runCatching {
                        http.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
                    }.getOrNull()
                    if (bodyStr != null) break
                    Thread.sleep(800)
                }
                if (bodyStr == null) break
                val root = json.parseToJsonElement(bodyStr) as? JsonObject ?: break

                val plData = (root["data"] as? JsonObject)?.get("playlistV2") as? JsonObject ?: break

                if (playlistName.isBlank()) {
                    playlistName = (plData["name"] as? JsonPrimitive)?.content.orEmpty()
                }

                if (playlistCoverUrl.isBlank()) {
                    val imagesObj = plData["images"] as? JsonObject
                    val imageItems = imagesObj?.get("items") as? JsonArray
                    val firstImg = imageItems?.firstOrNull() as? JsonObject
                    val sources = firstImg?.get("sources") as? JsonArray
                    playlistCoverUrl = (sources?.firstOrNull() as? JsonObject)?.get("url")?.let { (it as? JsonPrimitive)?.content }.orEmpty()
                }

                val content = plData["content"] as? JsonObject ?: break
                if (totalCount == null) {
                    totalCount = (content["totalCount"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                }

                val items = content["items"] as? JsonArray ?: break
                if (items.isEmpty()) break

                for (itemEl in items) {
                    val itemObj = itemEl as? JsonObject ?: continue
                    val itemV2 = itemObj["itemV2"] as? JsonObject ?: continue
                    val trData = itemV2["data"] as? JsonObject ?: continue
                    val uri = (trData["uri"] as? JsonPrimitive)?.content.orEmpty()
                    val title = (trData["name"] as? JsonPrimitive)?.content?.trim().orEmpty()
                    if (title.isBlank()) continue

                    val artistsObj = trData["artists"] as? JsonObject
                    val artistsItems = artistsObj?.get("items") as? JsonArray
                    val artistsList = mutableListOf<String>()
                    artistsItems?.forEach { aEl ->
                        val profile = (aEl as? JsonObject)?.get("profile") as? JsonObject
                        val aName = (profile?.get("name") as? JsonPrimitive)?.content?.trim()
                        if (!aName.isNullOrBlank()) artistsList.add(aName)
                    }
                    val artists = if (artistsList.isNotEmpty()) artistsList.joinToString(", ") else "Unknown Artist"

                    val albumObj = trData["albumOfTrack"] as? JsonObject
                    val albumName = (albumObj?.get("name") as? JsonPrimitive)?.content.orEmpty()
                    val artSources = (albumObj?.get("coverArt") as? JsonObject)?.get("sources") as? JsonArray
                    var trackCoverUrl = ""
                    if (artSources != null && artSources.isNotEmpty()) {
                        val preferred = artSources.firstOrNull { src ->
                            (src as? JsonObject)?.get("width")?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() == 300 } == true
                        } ?: artSources.firstOrNull()
                        trackCoverUrl = (preferred as? JsonObject)?.get("url")?.let { (it as? JsonPrimitive)?.content }.orEmpty()
                    }

                    val durationMs = (trData["trackDuration"] as? JsonObject)?.get("totalMilliseconds")?.let {
                        (it as? JsonPrimitive)?.content?.toLongOrNull()
                    } ?: 0L

                    val trackId = uri.substringAfterLast(':').ifBlank { "${title}_${artists}" }

                    tracks += SpotifyImportedTrack(
                        id = trackId,
                        title = title,
                        artists = artists,
                        albumName = albumName.ifBlank { playlistName },
                        albumArtUrl = trackCoverUrl,
                        durationSeconds = (durationMs / 1000L).coerceAtLeast(0L)
                    )
                }

                offset += items.size
                onProgress(tracks.size, totalCount)

                if (offset >= (totalCount ?: 0)) break
            }

            if (tracks.isEmpty()) return null

            if (playlistCoverUrl.isBlank()) {
                playlistCoverUrl = tracks.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
            }

            val filledTracks = tracks.map { tr ->
                if (tr.albumArtUrl.isBlank()) tr.copy(albumArtUrl = playlistCoverUrl) else tr
            }

            SpotifyImportedPlaylist(
                id = playlistId,
                name = playlistName.ifBlank { "Spotify Playlist" },
                spotifyUrl = "https://open.spotify.com/playlist/$playlistId",
                tracks = filledTracks,
                coverUrl = playlistCoverUrl,
                expectedTrackCount = maxOf(totalCount ?: filledTracks.size, filledTracks.size)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchCoverFromOEmbed(kind: String, entityId: String): String {
        return try {
            val oembedUrl = "https://open.spotify.com/oembed?url=https://open.spotify.com/$kind/$entityId"
            val req = Request.Builder()
                .url(oembedUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36")
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val obj = json.parseToJsonElement(body) as? JsonObject
                    (obj?.get("thumbnail_url") as? JsonPrimitive)?.content.orEmpty()
                } else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractYouTube(input: String): SpotifyImportedPlaylist? {
        val trimmed = input.trim()
        val isYt = trimmed.contains("youtube.com/playlist") ||
            trimmed.contains("music.youtube.com/playlist") ||
            (trimmed.contains("youtube.com") && trimmed.contains("list="))

        if (!isYt) return null

        return try {
            val extractor = ServiceList.YouTube.getPlaylistExtractor(trimmed)
            extractor.fetchPage()
            val name = extractor.name.ifBlank { "YouTube Playlist" }
            val cover = extractor.thumbnails.maxByOrNull { it.height * it.width }?.url.orEmpty()
            val items = mutableListOf<StreamInfoItem>()
            var page = extractor.initialPage
            items += page.items.filterIsInstance<StreamInfoItem>()
            while (page.hasNextPage() && items.size < 5_000) {
                page = runCatching { extractor.getPage(page.nextPage) }.getOrNull() ?: break
                items += page.items.filterIsInstance<StreamInfoItem>()
            }
            val tracks = items.map { item ->
                val vid = YouTubeVideoIdParser.parse(item.url) ?: item.url
                SpotifyImportedTrack(
                    id = vid,
                    title = item.name.orEmpty(),
                    artists = item.uploaderName.orEmpty(),
                    albumArtUrl = item.thumbnails.maxByOrNull { it.height * it.width }?.url.orEmpty(),
                    durationSeconds = item.duration.coerceAtLeast(0L)
                )
            }
            if (tracks.isEmpty()) null else {
                SpotifyImportedPlaylist(
                    id = "yt_" + System.currentTimeMillis(),
                    name = name,
                    spotifyUrl = trimmed,
                    tracks = tracks,
                    coverUrl = cover
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractTextList(input: String): SpotifyImportedPlaylist? {
        val lines = input.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("#") }
        // Only treat as song list if there's at least one non-URL line
        if (lines.isEmpty() || lines.all { it.startsWith("http://") || it.startsWith("https://") }) return null

        val tracks = lines.mapIndexed { index, line ->
            val parts = when {
                line.contains(" - ") -> line.split(" - ", limit = 2)
                line.contains(" by ", ignoreCase = true) -> line.split(Regex(" by ", RegexOption.IGNORE_CASE), limit = 2)
                line.contains(" | ") -> line.split(" | ", limit = 2)
                else -> listOf(line, "")
            }
            val title = parts[0].trim().replace(Regex("""^\d+[\.\)]\s*"""), "")
            val artist = parts.getOrNull(1)?.trim().orEmpty()
            SpotifyImportedTrack(
                id = "track_${index}_${System.currentTimeMillis()}",
                title = title,
                artists = artist.ifBlank { "Various Artists" },
                albumArtUrl = "",
                durationSeconds = 0L
            )
        }

        return SpotifyImportedPlaylist(
            id = "list_" + System.currentTimeMillis(),
            name = "Imported Mix",
            spotifyUrl = "",
            tracks = tracks,
            coverUrl = ""
        )
    }

    /** Reads UTF-8 text safely from a user-selected document URI (`liked_songs.csv` / `YourLibrary.json`). */
    fun readUriText(context: Context, uri: android.net.Uri): String {
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader(Charsets.UTF_8).readText()
        }?.trimStart('\uFEFF').orEmpty()
    }

    /**
     * Imports pasted multi-line Spotify track links/URIs (e.g. from selecting & copying
     * songs out of Spotify Liked Songs on desktop/web).
     */
    private suspend fun extractSpotifyTrackLinks(
        input: String,
        onProgress: (completed: Int, total: Int) -> Unit
    ): SpotifyImportedPlaylist? {
        val ids = Regex("""(?:open\.spotify\.com/(?:intl-[a-z-]+/)?track/|spotify:track:)([A-Za-z0-9]{10,32})""")
            .findAll(input)
            .map { it.groupValues[1] }
            .distinct()
            .take(500)
            .toList()
        if (ids.isEmpty()) return null

        val tracks = mutableListOf<SpotifyImportedTrack>()
        val scriptRegex = Regex("""<script id="__NEXT_DATA__" type="application/json">(.*?)</script>""")
        val chunkSize = 8
        for ((chunkIdx, chunk) in ids.chunked(chunkSize).withIndex()) {
            val resolvedChunk = kotlinx.coroutines.coroutineScope {
                chunk.map { trackId ->
                    async {
                        fetchSingleSpotifyTrack(trackId, scriptRegex)
                    }
                }.awaitAll()
            }
            tracks += resolvedChunk.filterNotNull()
            val done = minOf((chunkIdx + 1) * chunkSize, ids.size)
            onProgress(done, ids.size)
        }
        if (tracks.isEmpty()) {
            throw IllegalStateException("Could not read track metadata from those Spotify track links.")
        }
        return SpotifyImportedPlaylist(
            id = "spotify_tracks_" + System.currentTimeMillis(),
            name = "Spotify Saved Tracks",
            spotifyUrl = "https://open.spotify.com/collection/tracks",
            tracks = tracks,
            coverUrl = tracks.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty(),
            expectedTrackCount = ids.size
        )
    }

    private fun fetchSingleSpotifyTrack(trackId: String, scriptRegex: Regex): SpotifyImportedTrack? {
        runCatching {
            val req = Request.Builder()
                .url("https://open.spotify.com/embed/track/$trackId")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                .build()
            val html = http.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string().orEmpty() else "" }
            val jsonStr = scriptRegex.find(html)?.groupValues?.getOrNull(1)
            if (!jsonStr.isNullOrBlank()) {
                val root = json.parseToJsonElement(jsonStr) as? JsonObject
                val entity = (((root?.get("props") as? JsonObject)
                    ?.get("pageProps") as? JsonObject)
                    ?.get("state") as? JsonObject)
                    ?.get("data") as? JsonObject
                val entityObj = entity?.get("entity") as? JsonObject
                if (entityObj != null) {
                    val title = (entityObj["name"] as? JsonPrimitive)?.content
                        ?: (entityObj["title"] as? JsonPrimitive)?.content.orEmpty()
                    val artistList = (entityObj["artists"] as? JsonArray)?.mapNotNull {
                        ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.content?.trim()
                    }?.filter { it.isNotBlank() }.orEmpty()
                    val subtitle = (entityObj["subtitle"] as? JsonPrimitive)?.content?.trim().orEmpty()
                    val artists = if (artistList.isNotEmpty()) artistList.joinToString(", ") else subtitle
                    val durationMs = (entityObj["duration"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                    val cover = ((entityObj["visualIdentity"] as? JsonObject)?.get("image") as? JsonArray)
                        ?.firstOrNull()
                        ?.let { ((it as? JsonObject)?.get("url") as? JsonPrimitive)?.content }.orEmpty()
                        .ifBlank { fetchCoverFromOEmbed("track", trackId) }
                    if (title.isNotBlank()) {
                        return SpotifyImportedTrack(
                            id = trackId,
                            title = title.trim(),
                            artists = artists.ifBlank { "Unknown Artist" },
                            albumArtUrl = cover,
                            durationSeconds = (durationMs / 1000L).coerceAtLeast(0L)
                        )
                    }
                }
            }
        }
        // Fallback: oEmbed gives title cleanly ("Song Name by Artist" or title) + thumbnail
        return runCatching {
            val req = Request.Builder()
                .url("https://open.spotify.com/oembed?url=https://open.spotify.com/track/$trackId")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36")
                .build()
            val body = http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
            val obj = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
            val rawTitle = (obj["title"] as? JsonPrimitive)?.content?.trim().orEmpty()
            val cover = (obj["thumbnail_url"] as? JsonPrimitive)?.content.orEmpty()
            if (rawTitle.isBlank()) null else SpotifyImportedTrack(
                id = trackId,
                title = rawTitle,
                artists = "Unknown Artist",
                albumArtUrl = cover
            )
        }.getOrNull()
    }

    /**
     * Parses CSV exports (Exportify `liked_songs.csv`, Soundiiz, TuneMyMusic) into tracks.
     */
    internal fun extractCsvPlaylist(input: String): SpotifyImportedPlaylist? {
        val clean = input.trimStart('\uFEFF').trim()
        val tracks = parseCsvTracks(clean)
        if (tracks.isEmpty()) return null
        return SpotifyImportedPlaylist(
            id = "csv_" + System.currentTimeMillis(),
            name = "Spotify Saved Tracks",
            spotifyUrl = "",
            tracks = tracks,
            coverUrl = tracks.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
        )
    }

    internal fun parseCsvTracks(csvText: String): List<SpotifyImportedTrack> {
        val rows = parseCsvRows(csvText)
        if (rows.size < 2) return emptyList()
        val headers = rows.first().map { it.trim().lowercase().replace(Regex("[^a-z0-9]+"), "") }
        val titleCol = headers.indexOfFirst { it in setOf("trackname", "tracktitle", "songname", "title", "name", "track") }
        val artistCol = headers.indexOfFirst { it in setOf("artistnames", "artistname", "artists", "artist") }
        if (titleCol < 0 || artistCol < 0) return emptyList()
        val albumCol = headers.indexOfFirst { it in setOf("albumname", "album") }
        val uriCol = headers.indexOfFirst { it in setOf("trackuri", "uri", "spotifyid", "id", "isrc") }
        val durMsCol = headers.indexOfFirst { it in setOf("durationms", "durationinms", "duration") }
        val artCol = headers.indexOfFirst { it in setOf("albumimageurl", "imageurl", "coverurl", "artworkurl") }

        val out = mutableListOf<SpotifyImportedTrack>()
        for (i in 1 until rows.size) {
            val row = rows[i]
            val title = row.getOrNull(titleCol)?.trim().orEmpty()
            if (title.isBlank()) continue
            val rawArtist = row.getOrNull(artistCol)?.trim().orEmpty()
            val artists = rawArtist.replace(Regex("\\s*;\\s*"), ", ").replace(Regex(",\\s*,+"), ", ").ifBlank { "Unknown Artist" }
            val album = if (albumCol >= 0) row.getOrNull(albumCol)?.trim().orEmpty() else ""
            val rawUri = if (uriCol >= 0) row.getOrNull(uriCol)?.trim().orEmpty() else ""
            val id = rawUri.substringAfterLast(':').substringAfterLast('/').ifBlank { "csv_${i}_${title.hashCode()}" }
            val rawDur = if (durMsCol >= 0) row.getOrNull(durMsCol)?.trim()?.toLongOrNull() ?: 0L else 0L
            val durationSec = if (rawDur > 1200L) rawDur / 1000L else rawDur
            val art = if (artCol >= 0) row.getOrNull(artCol)?.trim().orEmpty() else ""

            out += SpotifyImportedTrack(
                id = id,
                title = title,
                artists = artists,
                albumName = album,
                albumArtUrl = art,
                durationSeconds = durationSec.coerceAtLeast(0L)
            )
        }
        return out
    }

    private fun parseCsvRows(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
                        currentRow = mutableListOf()
                    }
                    '\r' -> Unit
                    else -> field.append(ch)
                }
            }
            i++
        }
        currentRow.add(field.toString())
        if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
        return rows
    }

    /** Parses Spotify Data Export (`YourLibrary.json`), streaming history, or track JSON arrays. */
    internal fun extractJsonPlaylist(input: String): SpotifyImportedPlaylist? {
        val clean = input.trimStart('\uFEFF').trim()
        if (!clean.startsWith("{") && !clean.startsWith("[")) return null
        val tracks = parseJsonTracks(clean)
        if (tracks.isEmpty()) return null
        return SpotifyImportedPlaylist(
            id = "json_" + System.currentTimeMillis(),
            name = "Spotify Saved Tracks",
            spotifyUrl = "",
            tracks = tracks,
            coverUrl = tracks.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
        )
    }

    internal fun parseJsonTracks(jsonText: String): List<SpotifyImportedTrack> {
        val element = runCatching { json.parseToJsonElement(jsonText) }.getOrNull() ?: return emptyList()
        val array = when (element) {
            is JsonArray -> element
            is JsonObject -> (element["tracks"] as? JsonArray)
                ?: (element["likedSongs"] as? JsonArray)
                ?: (element["items"] as? JsonArray)
                ?: return emptyList()
            else -> return emptyList()
        }
        val seen = HashSet<String>()
        val out = mutableListOf<SpotifyImportedTrack>()
        for ((idx, item) in array.withIndex()) {
            val obj = (item as? JsonObject)?.let { (it["track"] as? JsonObject) ?: it } ?: continue
            val title = listOf("track", "title", "name", "master_metadata_track_name", "ts_track")
                .firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotBlank) }
                ?: continue
            val artist = listOf("artist", "artists", "master_metadata_album_artist_name")
                .firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotBlank) }
                ?: (obj["artists"] as? JsonArray)?.mapNotNull {
                    ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.content?.trim()
                }?.filter(String::isNotBlank)?.joinToString(", ").orEmpty()
            val album = listOf("album", "albumName", "master_metadata_album_album_name")
                .firstNotNullOfOrNull { (obj[it] as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotBlank) }
                .orEmpty()
            val uri = ((obj["uri"] as? JsonPrimitive)?.content ?: (obj["spotify_track_uri"] as? JsonPrimitive)?.content).orEmpty()
            val id = uri.substringAfterLast(':').ifBlank {
                (obj["id"] as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) ?: "json_${idx}_${title.hashCode()}"
            }
            val dedupeKey = "${title.lowercase()}|${artist.lowercase()}"
            if (!seen.add(dedupeKey)) continue
            val durMs = (obj["duration_ms"] as? JsonPrimitive)?.content?.toLongOrNull()
                ?: (obj["durationMs"] as? JsonPrimitive)?.content?.toLongOrNull()
                ?: 0L
            out += SpotifyImportedTrack(
                id = id,
                title = title,
                artists = artist.ifBlank { "Unknown Artist" },
                albumName = album,
                durationSeconds = (durMs / 1000L).coerceAtLeast(0L)
            )
        }
        return out
    }
}

/** Match identity to Rivara's catalog without requiring identical artist spelling. */
internal object SpotifyTrackMatcher {
    private val distinctVersionTerms = setOf(
        "remix", "live", "acoustic", "instrumental", "karaoke", "cover", "sped", "slowed",
        "garba", "unplugged", "remaster", "edit", "demo", "female", "male", "duet", "jhankar", "salman", "reprise", "8d"
    )

    fun bestMatch(track: SpotifyImportedTrack, candidates: List<SongInfo>): SongInfo? = candidates
        .mapNotNull { candidate -> score(track, candidate)?.let { candidate to it } }
        .maxWithOrNull(compareBy<Pair<SongInfo, Double>> { it.second }
            .thenBy { it.first.popularityScore })
        ?.first

    private fun score(source: SpotifyImportedTrack, candidate: SongInfo): Double? {
        val sourceTitle = normalize(source.title)
        val candidateTitle = normalize(candidate.title)
        if (sourceTitle.isBlank() || candidateTitle.isBlank()) return null

        val sourceVersions = versionTerms(sourceTitle)
        val candidateVersions = versionTerms(candidateTitle)
        if (candidateVersions.any { it !in sourceVersions }) return null
        if (sourceVersions.any { it !in candidateVersions }) return null
        if (source.artists.isNotBlank() &&
            com.example.musicapp.data.provider.TrackMatching.hasConflictingPerformerSegment(source.artists, candidate.artist)
        ) return null

        val titleEdit = similarity(sourceTitle, candidateTitle)
        val sourceTokens = sourceTitle.split(' ').filter(String::isNotBlank).toSet()
        val candidateTokens = candidateTitle.split(' ').filter(String::isNotBlank).toSet()
        val tokenCoverage = sourceTokens.intersect(candidateTokens).size.toDouble() / sourceTokens.size.coerceAtLeast(1)
        val titleScore = titleEdit * 0.6 + tokenCoverage * 0.4
        val artistTokens = normalize(source.artists).split(' ').filter { it.length > 1 }.toSet()
        val candidateArtistAndTitleTokens = (normalize(candidate.artist) + " " + normalize(candidate.title))
            .split(' ').filter { it.length > 1 }.toSet()
        val candidateArtistTokens = normalize(candidate.artist).split(' ').filter { it.length > 1 }.toSet()
        val baseArtistOverlap = if (artistTokens.isEmpty()) 0.5 else {
            artistTokens.count { tok ->
                candidateArtistAndTitleTokens.any { cand -> com.example.musicapp.data.provider.TrackMatching.tokenMatches(tok, cand) }
            }.toDouble() / artistTokens.size
        }
        // Multi-artist collabs (e.g. Spotify "K-391, Alan Walker, Julie Bergan, SEUNGRI" vs YTM "K-391"):
        // if at least one listed artist segment matches candidate.artist cleanly without a conflicting performer, keep high match score.
        val sourceSegments = source.artists.split(Regex("[,&/;]|\\bfeat(?:uring)?\\.?\\b|\\bft\\.?\\b", RegexOption.IGNORE_CASE))
            .map { seg -> normalize(seg).split(' ').filter { it.length > 1 }.toSet() }
            .filter { it.isNotEmpty() }
        val anySegmentMatches = sourceSegments.any { seg ->
            seg.all { tok -> candidateArtistTokens.any { cand -> com.example.musicapp.data.provider.TrackMatching.tokenMatches(tok, cand) } }
        }
        val artistOverlap = if (anySegmentMatches) maxOf(baseArtistOverlap, 0.72) else baseArtistOverlap
        val durationDelta = if (source.durationSeconds > 0 && candidate.durationSeconds > 0) {
            kotlin.math.abs(source.durationSeconds - candidate.durationSeconds)
        } else null
        val durationClose = durationDelta != null && durationDelta <= maxOf(8L, source.durationSeconds / 30L)

        if (titleScore < 0.75) return null
        if (artistTokens.isNotEmpty() && artistOverlap < 0.30) return null

        val durationScore = when {
            durationDelta == null -> 0.5
            durationClose -> 1.0 - durationDelta.toDouble() / maxOf(8L, source.durationSeconds / 30L)
            else -> (1.0 - durationDelta.toDouble() / maxOf(18L, source.durationSeconds / 8L)).coerceAtLeast(0.0)
        }
        return titleScore * 0.72 + durationScore * 0.18 + artistOverlap * 0.10
    }

    private fun normalize(value: String): String = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase()
        .replace(Regex("\\b(feat|featuring|ft)\\b.*$"), " ")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()

    private fun versionTerms(title: String): Set<String> = distinctVersionTerms.filterTo(mutableSetOf()) { term ->
        Regex("\\b${Regex.escape(term)}\\b").containsMatchIn(title)
    }

    private fun similarity(a: String, b: String): Double {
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
        return 1.0 - previous[b.length].toDouble() / maxOf(a.length, b.length).coerceAtLeast(1)
    }
}
