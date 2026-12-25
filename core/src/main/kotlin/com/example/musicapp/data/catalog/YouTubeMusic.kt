package com.example.musicapp.data.catalog

import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * YouTube Music's own search (the "WEB_REMIX" InnerTube client). Unlike the generic YouTube
 * extractor it returns every credited artist ("Pritam, Atif Aslam & Chinmayi"), the album,
 * the duration and the play count. It covers artists JioSaavn cannot license in India.
 */
object YouTubeMusic {
    private const val SEARCH_URL = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
    private const val NEXT_URL = "https://music.youtube.com/youtubei/v1/next?prettyPrint=false"
    private const val BROWSE_URL = "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false"
    private const val CLIENT_VERSION = "1.20241127.01.00"
    /** Search filter "Songs". */
    private const val SONGS_PARAMS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"
    /** Search filter "Artists". */
    private const val ARTISTS_PARAMS = "EgWKAQIgAWoKEAkQBRAKEAMQBA%3D%3D"
    /** Search filter "Albums" (studio + soundtrack/movie albums). */
    private const val ALBUMS_PARAMS = "EgWKAQIYAWoKEAkQBRAKEAMQBA%3D%3D"

    private val json = Json { ignoreUnknownKeys = true }
    private val http = com.example.musicapp.data.network.OkHttpDownloader.FAST_SEARCH_CLIENT

    private fun defaultCountry(): String {
        val code = java.util.Locale.getDefault().country
        return if (code.length == 2 && code.all { it in 'A'..'Z' || it in 'a'..'z' }) code.uppercase() else "US"
    }

    data class Credit(val name: String, val browseId: String)

    /** Songs credited to [artistName], most played first. */
    suspend fun artistSongs(artistName: String, limit: Int = 25): List<SongInfo> {
        val wanted = artistName.trim().lowercase()
        if (wanted.isBlank()) return emptyList()
        fun matchesArtist(song: SongInfo): Boolean =
            song.artist.split(",", "&").any { it.trim().lowercase() == wanted }

        val base = searchSongs(artistName, 40).filter(::matchesArtist)
        val combined = if (base.size < limit) {
            (base + searchSongs("$artistName hits", 30).filter(::matchesArtist))
        } else base
        return combined
            .distinctBy { it.videoId }
            .sortedByDescending { it.popularityScore }
            .distinctBy { it.title.lowercase().replace(Regex("\\s*\\(.*?\\)"), "") }
            .take(limit)
    }

    /** Search filter "Videos" (official music videos, live performances). */
    private const val VIDEOS_PARAMS = "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D"

    suspend fun searchSongs(query: String, limit: Int = 20): List<SongInfo> = search(query, SONGS_PARAMS, limit)

    suspend fun searchVideos(query: String, limit: Int = 10): List<SongInfo> = search(query, VIDEOS_PARAMS, limit)

    /** Searches YouTube Music artists (works globally for Western/Pakistani/Indie artists missing on Saavn). */
    suspend fun searchArtists(query: String, limit: Int = 10): List<ArtistRef> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isBlank()) return@withContext emptyList()
        val rows = fetchRows(clean, ARTISTS_PARAMS, defaultCountry())
        rows.mapNotNull(::parseArtist).distinctBy { it.name.lowercase() }.take(limit)
    }

    /** Searches YouTube Music albums including movie soundtracks (works globally). */
    suspend fun searchAlbums(query: String, limit: Int = 12): List<AlbumRef> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isBlank()) return@withContext emptyList()
        val rows = fetchRows(clean, ALBUMS_PARAMS, defaultCountry())
        rows.mapNotNull(::parseAlbum).distinctBy { it.id }.take(limit)
    }

    /** Fetches tracks for a YouTube Music album browseId (`MPREb_...`). */
    suspend fun album(browseId: String): AlbumDetail? = withContext(Dispatchers.IO) {
        if (browseId.isBlank()) return@withContext null
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", CLIENT_VERSION)
                    put("hl", "en")
                    put("gl", defaultCountry())
                }
            }
            put("browseId", browseId)
        }.toString()
        val request = Request.Builder()
            .url(BROWSE_URL)
            .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36")
            .header("Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val text = runCatching {
            http.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull() ?: return@withContext null
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return@withContext null

        val headerRows = mutableListOf<JsonObject>()
        collect(root, "musicResponsiveHeaderRenderer", headerRows)
        collect(root, "musicDetailHeaderRenderer", headerRows)
        val hdr = headerRows.firstOrNull()
        val albumTitle = runsText(hdr?.obj("title"))
        val headerSub = runsText(hdr?.obj("subtitle")).split("•").map { it.trim() }
        val albumYear = headerSub.firstOrNull { it.length == 4 && it.all(Char::isDigit) }.orEmpty()
        val albumArtist = runsText(hdr?.obj("straplineTextOne"))
            .ifBlank { headerSub.firstOrNull { !it.equals("Album", true) && !it.equals("EP", true) && !it.equals("Single", true) && !(it.length == 4 && it.all(Char::isDigit)) }.orEmpty() }
        val hdrThumb = ((hdr?.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.get("thumbnails")
            ?: hdr?.obj("thumbnail")?.obj("croppedSquareThumbnailRenderer")?.obj("thumbnail")?.get("thumbnails")) as? JsonArray)
            ?.lastOrNull()?.let { (it as? JsonObject)?.str("url") }.orEmpty()
        val art = normalizeArt(hdrThumb, "")

        val rows = mutableListOf<JsonObject>()
        collect(root, "musicResponsiveListItemRenderer", rows)
        val songs = rows.mapIndexedNotNull { _, row ->
            parseAlbumTrack(row, albumTitle, albumArtist, art)
        }.distinctBy { it.videoId }
        if (songs.isEmpty()) return@withContext null
        AlbumDetail(
            ref = AlbumRef(browseId, albumTitle.ifBlank { songs.first().albumName }, albumArtist, art, albumYear, albumYear),
            artist = albumArtist,
            songs = songs
        )
    }

    private fun normalizeArt(thumb: String, videoId: String): String = when {
        thumb.contains("googleusercontent.com") -> thumb.replace(Regex("=w\\d+-h\\d+.*$"), "=w544-h544-l90-rj")
        thumb.isNotBlank() -> thumb
        videoId.isNotBlank() -> "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        else -> ""
    }

    private fun runsText(obj: JsonObject?): String =
        (obj?.get("runs") as? JsonArray)?.joinToString("") { (it as? JsonObject)?.str("text").orEmpty() }?.trim().orEmpty()

    private fun parseArtist(row: JsonObject): ArtistRef? {
        val columns = (row["flexColumns"] as? JsonArray)?.mapNotNull { col ->
            ((col as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject)?.obj("text")?.get("runs") as? JsonArray
        } ?: return null
        val name = columns.firstOrNull()?.joinToString("") { (it as? JsonObject)?.str("text").orEmpty() }?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val browseId = row.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
            ?: columns.firstOrNull()?.firstNotNullOfOrNull { (it as? JsonObject)?.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId") }
            ?: return null
        val thumb = (row.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.get("thumbnails") as? JsonArray)
            ?.lastOrNull()?.let { (it as? JsonObject)?.str("url") }.orEmpty()
        return ArtistRef(browseId, name, normalizeArt(thumb, ""))
    }

    private fun parseAlbum(row: JsonObject): AlbumRef? {
        val columns = (row["flexColumns"] as? JsonArray)?.mapNotNull { col ->
            ((col as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject)?.obj("text")?.get("runs") as? JsonArray
        } ?: return null
        val title = columns.firstOrNull()?.joinToString("") { (it as? JsonObject)?.str("text").orEmpty() }?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val browseId = row.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
            ?: columns.firstOrNull()?.firstNotNullOfOrNull { (it as? JsonObject)?.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId") }
            ?: return null
        val detail = columns.getOrNull(1)?.joinToString("") { (it as? JsonObject)?.str("text").orEmpty() }.orEmpty()
        val parts = detail.split("•").map { it.trim() }.filter { it.isNotBlank() }
        val year = parts.firstOrNull { it.length == 4 && it.all(Char::isDigit) }.orEmpty()
        val subtitle = parts.filterNot { it.equals("Album", true) || it.equals("EP", true) || it.equals("Single", true) || it == year }
            .joinToString(", ")
        val thumb = (row.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")?.get("thumbnails") as? JsonArray)
            ?.lastOrNull()?.let { (it as? JsonObject)?.str("url") }.orEmpty()
        return AlbumRef(browseId, title, subtitle, normalizeArt(thumb, ""), year, year)
    }

    private fun parseAlbumTrack(row: JsonObject, albumTitle: String, fallbackArtist: String, fallbackArt: String): SongInfo? {
        val base = parseSong(row) ?: return null
        return base.copy(
            artist = base.artist.ifBlank { fallbackArtist },
            albumName = base.albumName.ifBlank { albumTitle },
            albumArtUrl = base.albumArtUrl.ifBlank { fallbackArt }
        )
    }

    private suspend fun search(query: String, params: String, limit: Int): List<SongInfo> {
        val glPrimary = defaultCountry()
        val start = System.currentTimeMillis()
        val first = searchOnce(query, params, limit, glPrimary)
        if (first.isNotEmpty() || glPrimary == "US" || System.currentTimeMillis() - start > 750L) return first
        return searchOnce(query, params, limit, "US")
    }

    private suspend fun fetchRows(query: String, params: String, gl: String): List<JsonObject> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", CLIENT_VERSION)
                    put("hl", "en")
                    put("gl", gl)
                }
            }
            put("query", query)
            put("params", java.net.URLDecoder.decode(params, "UTF-8"))
        }.toString()
        val request = Request.Builder()
            .url(SEARCH_URL)
            .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36")
            .header("Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val text = runCatching {
            http.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull() ?: return@withContext emptyList()
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return@withContext emptyList()
        val rows = mutableListOf<JsonObject>()
        collect(root, "musicResponsiveListItemRenderer", rows)
        rows
    }

    private suspend fun searchOnce(query: String, params: String, limit: Int, gl: String): List<SongInfo> =
        fetchRows(query, params, gl).mapNotNull(::parseSong).distinctBy { it.videoId }.take(limit)

    /**
     * Fetches YouTube Music's own "Start Radio / Up Next" automix (`RDAMVM<videoId>`) for
     * any YouTube videoId, returning vibe-matched tracks across diverse artists.
     */
    suspend fun upNextRadio(videoId: String, limit: Int = 25): List<SongInfo> = withContext(Dispatchers.IO) {
        if (videoId.isBlank() || videoId.startsWith("saavn_") || videoId.startsWith("jamendo_") || videoId.startsWith("track_")) {
            return@withContext emptyList()
        }
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB_REMIX")
                    put("clientVersion", CLIENT_VERSION)
                    put("hl", "en")
                    put("gl", "IN")
                }
            }
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("isAudioOnly", true)
        }.toString()
        val request = Request.Builder()
            .url(NEXT_URL)
            .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36")
            .header("Origin", "https://music.youtube.com")
            .header("Referer", "https://music.youtube.com/")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val text = runCatching {
            http.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull() ?: return@withContext emptyList()
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return@withContext emptyList()
        val rows = mutableListOf<JsonObject>()
        collect(root, "playlistPanelVideoRenderer", rows)
        rows.mapNotNull(::parseRadioItem)
            .filter { it.videoId != videoId }
            .distinctBy { it.videoId }
            .take(limit)
    }

    /** Parses one item from YouTube Music's Up Next radio panel. Visible for tests. */
    fun parseRadioItem(row: JsonObject): SongInfo? {
        val videoId = row.str("videoId")?.takeIf { it.isNotBlank() } ?: return null
        val title = (row.obj("title")?.get("runs") as? JsonArray)
            ?.joinToString("") { (it as? JsonObject)?.str("text").orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null

        val bylineRuns = row.obj("longBylineText")?.get("runs") as? JsonArray
            ?: row.obj("shortBylineText")?.get("runs") as? JsonArray
            ?: JsonArray(emptyList())
        val artists = mutableListOf<String>()
        var album = ""
        var segment = 0
        bylineRuns.forEach { el ->
            val run = el as? JsonObject ?: return@forEach
            val txt = run.str("text").orEmpty()
            val pageType = run.obj("navigationEndpoint")?.obj("browseEndpoint")
                ?.obj("browseEndpointContextSupportedConfigs")
                ?.obj("browseEndpointContextMusicConfig")?.str("pageType").orEmpty()
            when {
                txt.trim() == "•" -> segment++
                pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" -> artists += txt.trim()
                pageType == "MUSIC_PAGE_TYPE_ALBUM" -> album = txt.trim()
                segment == 0 && txt.isNotBlank() && txt.trim() !in setOf(",", "&", "and") -> artists += txt.trim()
            }
        }
        val lengthText = (row.obj("lengthText")?.get("runs") as? JsonArray)
            ?.firstOrNull()?.let { (it as? JsonObject)?.str("text")?.trim() }
        val duration = lengthText?.takeIf { DURATION.matches(it) }?.let(::parseDuration) ?: 0L
        val thumb = (row.obj("thumbnail")?.get("thumbnails") as? JsonArray)
            ?.lastOrNull()?.let { (it as? JsonObject)?.str("url") }.orEmpty()
        val art = when {
            thumb.contains("googleusercontent.com") -> thumb.replace(Regex("=w\\d+-h\\d+.*$"), "=w544-h544-l90-rj")
            thumb.isNotBlank() -> thumb
            else -> "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        }
        return SongInfo(
            videoId = videoId,
            title = title,
            artist = artists.filter { it.isNotBlank() }.distinct().joinToString(", "),
            albumArtUrl = art,
            albumName = album,
            durationSeconds = duration
        )
    }

    /** Parses one song row. Visible for tests. */
    fun parseSong(row: JsonObject): SongInfo? {
        val columns = (row["flexColumns"] as? JsonArray)?.mapNotNull { col ->
            ((col as? JsonObject)?.get("musicResponsiveListItemFlexColumnRenderer") as? JsonObject)
                ?.obj("text")?.get("runs") as? JsonArray
        } ?: return null
        if (columns.isEmpty()) return null
        val titleRuns = columns[0]
        val title = titleRuns.joinToString("") { (it as? JsonObject)?.str("text").orEmpty() }.trim()
        val videoId = row.obj("playlistItemData")?.str("videoId")
            ?: titleRuns.firstNotNullOfOrNull { (it as? JsonObject)?.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId") }
            ?: return null
        if (title.isBlank()) return null

        val detail = columns.getOrNull(1) ?: JsonArray(emptyList())
        val artists = mutableListOf<Credit>()
        var album = ""
        var duration = 0L
        // Runs look like: Artist, Artist & Artist • Album • 4:24. Artist and album runs carry a
        // browse endpoint whose page type says which is which.
        var segment = 0
        detail.forEach { element ->
            val run = element as? JsonObject ?: return@forEach
            val textValue = run.str("text").orEmpty()
            val browse = run.obj("navigationEndpoint")?.obj("browseEndpoint")
            val pageType = browse?.obj("browseEndpointContextSupportedConfigs")
                ?.obj("browseEndpointContextMusicConfig")?.str("pageType").orEmpty()
            when {
                textValue.trim() == "•" -> segment++
                pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" ->
                    artists += Credit(textValue.trim(), browse?.str("browseId").orEmpty())
                pageType == "MUSIC_PAGE_TYPE_ALBUM" -> album = textValue.trim()
                DURATION.matches(textValue.trim()) -> duration = parseDuration(textValue.trim())
                browse == null && segment == 0 && textValue.isNotBlank() && textValue.trim() !in setOf(",", "&", "and") ->
                    // Artists without an artist page appear as plain text in the first segment.
                    artists += Credit(textValue.trim(), "")
            }
        }
        val plays = columns.drop(2).flatMap { runs -> runs.mapNotNull { (it as? JsonObject)?.str("text") } }
            .firstNotNullOfOrNull { parsePlays(it) } ?: 0L
        val thumb = row.obj("thumbnail")?.obj("musicThumbnailRenderer")?.obj("thumbnail")
            ?.get("thumbnails")?.let { it as? JsonArray }?.lastOrNull()?.let { (it as? JsonObject)?.str("url") }
            .orEmpty()
        val art = when {
            thumb.contains("googleusercontent.com") -> thumb.replace(Regex("=w\\d+-h\\d+.*$"), "=w544-h544-l90-rj")
            thumb.isNotBlank() -> thumb
            else -> "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        }
        return SongInfo(
            videoId = videoId,
            title = title,
            artist = artists.map { it.name }.filter { it.isNotBlank() }.distinct().joinToString(", "),
            albumArtUrl = art,
            albumName = album,
            popularityScore = plays,
            durationSeconds = duration
        )
    }

    private val DURATION = Regex("^(\\d+:)?\\d{1,2}:\\d{2}$")

    internal fun parseDuration(value: String): Long =
        value.split(":").fold(0L) { acc, part -> acc * 60 + (part.toLongOrNull() ?: 0L) }

    internal fun parsePlays(value: String): Long? {
        val match = Regex("^([\\d.,]+)\\s*([KMB]?)\\s+(plays?|views?)$", RegexOption.IGNORE_CASE).find(value.trim()) ?: return null
        val number = match.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        val scale = when (match.groupValues[2].uppercase()) {
            "K" -> 1_000.0
            "M" -> 1_000_000.0
            "B" -> 1_000_000_000.0
            else -> 1.0
        }
        return (number * scale).toLong()
    }

    private fun collect(element: JsonElement, key: String, out: MutableList<JsonObject>) {
        when (element) {
            is JsonObject -> element.forEach { (k, v) ->
                if (k == key && v is JsonObject) out += v else collect(v, key, out)
            }
            is JsonArray -> element.forEach { collect(it, key, out) }
            else -> Unit
        }
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.content
}
