package com.example.musicapp.data.catalog

import com.example.musicapp.data.network.LatencyTelemetry
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.network.awaitExecute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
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
    private const val PLAYER_URL = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false"
    private const val VISITOR_ID_URL = "https://youtubei.googleapis.com/youtubei/v1/visitor_id?prettyPrint=false"
    private const val CLIENT_VERSION = "1.20250414.01.00"
    @Volatile private var cachedVisitorData: String? = null
    @Volatile private var visitorFetchedAtMs: Long = 0L
    @Volatile private var searchRateLimitedUntilMs: Long = 0L
    private val artistRefCache = java.util.concurrent.ConcurrentHashMap<String, ArtistRef>()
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

    /**
     * Streams the YouTube Music artist channel page (`UC...` browseId): emits the shallow
     * `browse(UC...)` response (header + inline Top Songs + Albums) first without waiting for the
     * full `VLOLAK...` playlist, then emits the enriched 35-song catalog once `VLOLAK...` arrives.
     */
    fun artistCatalogStream(artistName: String, limit: Int = 35): Flow<ArtistPage> = channelFlow {
        val clean = artistName.trim()
        if (clean.isBlank()) return@channelFlow
        val key = clean.lowercase()
        val match = artistRefCache[key] ?: run {
            val searched = runCatching { searchArtists(clean, 5) }.getOrDefault(emptyList())
            (searched.firstOrNull { it.name.equals(clean, ignoreCase = true) } ?: searched.firstOrNull())?.also {
                if (it.id.startsWith("UC")) artistRefCache.putIfAbsent(it.name.trim().lowercase(), it)
            }
        }
        val browseId = match?.id?.takeIf { it.startsWith("UC") }
        if (browseId != null) {
            val root = withContext(Dispatchers.IO) { browseJson(browseId) }
            if (root != null) {
                val shelves = mutableListOf<JsonObject>()
                collect(root, "musicShelfRenderer", shelves)
                val topShelf = shelves.firstOrNull()
                val fullListId = topShelf?.obj("bottomEndpoint")?.obj("browseEndpoint")?.str("browseId")

                val inlineRows = mutableListOf<JsonObject>()
                if (topShelf != null) collect(topShelf, "musicResponsiveListItemRenderer", inlineRows)
                val topInline = inlineRows.mapNotNull { row ->
                    parseSong(row)?.let { s -> if (s.artist.isBlank()) s.copy(artist = match.name) else s }
                }

                val twoRows = mutableListOf<JsonObject>()
                collect(root, "musicTwoRowItemRenderer", twoRows)
                val albums = twoRows.mapNotNull(::parseTwoRowAlbum).distinctBy { it.id }.take(16)

                if (topInline.isNotEmpty() || albums.isNotEmpty()) {
                    send(
                        ArtistPage(
                            id = browseId,
                            name = match.name,
                            imageUrl = match.imageUrl.ifBlank { topInline.firstOrNull()?.albumArtUrl.orEmpty() },
                            followerCount = 0L,
                            bio = "",
                            verified = true,
                            topSongs = topInline.distinctBy { it.videoId }.take(limit),
                            albums = albums,
                            similar = emptyList()
                        )
                    )
                }

                val topFromPlaylist = if (!fullListId.isNullOrBlank()) {
                    withContext(Dispatchers.IO) { browseJson(fullListId) }?.let { plRoot ->
                        val plRows = mutableListOf<JsonObject>()
                        collect(plRoot, "musicResponsiveListItemRenderer", plRows)
                        plRows.mapNotNull { row ->
                            parseSong(row)?.let { s -> if (s.artist.isBlank()) s.copy(artist = match.name) else s }
                        }
                    }.orEmpty()
                } else emptyList()

                val extraSongs = if ((topFromPlaylist + topInline).size < 12) artistSongs(clean, limit) else emptyList()
                val mergedSongs = (topFromPlaylist + topInline + extraSongs)
                    .distinctBy { it.videoId }
                    .distinctBy { it.title.lowercase().replace(Regex("\\s*\\([^)]*\\)"), "").trim() }
                    .take(limit)

                if (mergedSongs.isNotEmpty() || albums.isNotEmpty()) {
                    send(
                        ArtistPage(
                            id = browseId,
                            name = match.name,
                            imageUrl = match.imageUrl.ifBlank { mergedSongs.firstOrNull()?.albumArtUrl.orEmpty() },
                            followerCount = 0L,
                            bio = "",
                            verified = true,
                            topSongs = mergedSongs,
                            albums = albums,
                            similar = emptyList()
                        )
                    )
                }
                return@channelFlow
            }
        }
        val fallbackSongs = artistSongs(clean, limit)
        val fallbackAlbums = runCatching { searchAlbums(clean, 10) }.getOrDefault(emptyList())
        if (fallbackSongs.isNotEmpty() || fallbackAlbums.isNotEmpty()) {
            send(
                ArtistPage(
                    id = "yt:$clean",
                    name = clean,
                    imageUrl = match?.imageUrl.orEmpty().ifBlank { fallbackSongs.firstOrNull()?.albumArtUrl.orEmpty() },
                    followerCount = 0L,
                    bio = "",
                    verified = false,
                    topSongs = fallbackSongs,
                    albums = fallbackAlbums,
                    similar = emptyList()
                )
            )
        }
    }

    /**
     * Fetches the real YouTube Music artist channel page (`UC...` browseId -> Top Songs playlist
     * `VLOLAK...` + Albums & Singles carousels), falling back to search-based discovery when
     * no browse channel is available.
     */
    suspend fun artistCatalog(artistName: String, limit: Int = 35): ArtistPage? = withContext(Dispatchers.IO) {
        var latest: ArtistPage? = null
        artistCatalogStream(artistName, limit).collect { latest = it }
        latest
    }

    private fun browseJson(browseId: String): JsonObject? {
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
        }.getOrNull() ?: return null
        return runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    private fun parseTwoRowAlbum(item: JsonObject): AlbumRef? {
        val bid = item.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
            ?.takeIf { it.startsWith("MPREb_") } ?: return null
        val title = runsText(item.obj("title")).takeIf { it.isNotBlank() } ?: return null
        val sub = runsText(item.obj("subtitle"))
        val year = Regex("\\b(19|20)\\d{2}\\b").find(sub)?.value.orEmpty()
        val thumb = (item.obj("thumbnailRenderer")?.obj("musicThumbnailRenderer")?.obj("thumbnail")
            ?.get("thumbnails") as? JsonArray)?.lastOrNull()?.let { (it as? JsonObject)?.str("url") }.orEmpty()
        return AlbumRef(bid, title, sub, normalizeArt(thumb, ""), year, year)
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
        val ref = ArtistRef(browseId, name, normalizeArt(thumb, ""))
        if (browseId.startsWith("UC")) {
            artistRefCache[name.lowercase()] = ref
        }
        return ref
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
        if (first.isNotEmpty() || glPrimary == "US" || System.currentTimeMillis() - start > 1_800L) return first
        return searchOnce(query, params, limit, "US")
    }

    private suspend fun fetchRows(query: String, params: String, gl: String): List<JsonObject> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        if (System.currentTimeMillis() < searchRateLimitedUntilMs) return@withContext emptyList()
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
        val startMs = System.currentTimeMillis()
        var httpCode: Int? = null
        var err: String? = null
        val text = runCatching {
            http.awaitExecute(request).use { resp ->
                httpCode = resp.code
                if (resp.isSuccessful) resp.body?.string() else {
                    if (resp.code == 429) {
                        searchRateLimitedUntilMs = System.currentTimeMillis() + 6_000L
                    }
                    err = "http_${resp.code}"
                    null
                }
            }
        }.onFailure { err = "${it.javaClass.simpleName}:${it.message}" }.getOrNull()
        if (text == null) {
            LatencyTelemetry.recordProvider(
                LatencyTelemetry.ProviderEvent(
                    provider = "YouTubeMusic",
                    operation = "innertube_search_$gl",
                    target = query,
                    elapsedMs = System.currentTimeMillis() - startMs,
                    httpStatus = httpCode,
                    success = false,
                    errorReason = err ?: "null_body"
                )
            )
            return@withContext emptyList()
        }
        val root = runCatching { json.parseToJsonElement(text) }.onFailure { err = "json_${it.javaClass.simpleName}" }.getOrNull()
        if (root == null) {
            LatencyTelemetry.recordProvider(
                LatencyTelemetry.ProviderEvent(
                    provider = "YouTubeMusic",
                    operation = "innertube_search_$gl",
                    target = query,
                    elapsedMs = System.currentTimeMillis() - startMs,
                    httpStatus = httpCode,
                    success = false,
                    errorReason = err ?: "json_parse_null"
                )
            )
            return@withContext emptyList()
        }
        val rows = mutableListOf<JsonObject>()
        collect(root, "musicResponsiveListItemRenderer", rows)
        LatencyTelemetry.recordProvider(
            LatencyTelemetry.ProviderEvent(
                provider = "YouTubeMusic",
                operation = "innertube_search_$gl",
                target = query,
                elapsedMs = System.currentTimeMillis() - startMs,
                httpStatus = httpCode,
                success = rows.isNotEmpty(),
                itemCount = rows.size,
                errorReason = if (rows.isEmpty()) "empty_rows" else null
            )
        )
        rows
    }

    private suspend fun searchOnce(query: String, params: String, limit: Int, gl: String): List<SongInfo> =
        fetchRows(query, params, gl).mapNotNull(::parseSong).distinctBy { it.videoId }.take(limit)

    private fun getVisitorData(clientName: String, clientVersion: String, ua: String): String? {
        val now = System.currentTimeMillis()
        cachedVisitorData?.takeIf { now - visitorFetchedAtMs < 15 * 60 * 1000L }?.let { return it }
        val payload = """{"context":{"client":{"clientName":"$clientName","clientVersion":"$clientVersion"}}}"""
        val req = Request.Builder()
            .url(VISITOR_ID_URL)
            .header("User-Agent", ua)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = runCatching {
            http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }.getOrNull() ?: return null
        val vid = runCatching {
            json.parseToJsonElement(resp).let { (it as? JsonObject)?.obj("responseContext")?.str("visitorData") }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        cachedVisitorData = vid
        visitorFetchedAtMs = now
        return vid
    }

    /**
     * Single-request audio stream lookup via InnerTube `/player` (`VISIONOS`), skipping the
     * 1.8s `/next` comments+recommendations roundtrip that NewPipe `fetchPage()` performs on every track.
     * Returns `(streamUrl, kbps)` only for direct unencrypted progressive audio URLs; returns null to fall back.
     */
    fun directPlayerAudioStream(videoId: String, targetKbps: Int): Pair<String, Int>? {
        if (videoId.isBlank()) return null
        val t0 = System.currentTimeMillis()
        val clientName = "VISIONOS"
        val clientVersion = "1.02"
        val ua = "com.google.ios.youtube.visionos/1.02 (RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; en_US) gzip"
        val visitor = getVisitorData(clientName, clientVersion, ua) ?: ""
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", clientName)
                    put("clientVersion", clientVersion)
                    put("deviceMake", "Apple")
                    put("deviceModel", "RealityDevice14,1")
                    put("osName", "visionOS")
                    put("osVersion", "25.6.0.23O471")
                    put("hl", "en")
                    put("gl", defaultCountry())
                    if (visitor.isNotBlank()) put("visitorData", visitor)
                }
            }
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }.toString()
        val req = Request.Builder()
            .url(PLAYER_URL)
            .header("User-Agent", ua)
            .header("X-YouTube-Client-Name", "101")
            .header("X-YouTube-Client-Version", clientVersion)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        var httpCode: Int? = null
        var rawErr: String? = null
        val text = runCatching {
            http.newCall(req).execute().use { r ->
                httpCode = r.code
                val b = r.body?.string()
                if (r.isSuccessful) b else {
                    rawErr = "http_${r.code}_${b?.take(120).orEmpty()}"
                    null
                }
            }
        }.onFailure { rawErr = "${it.javaClass.simpleName}:${it.message}" }.getOrNull()
        if (text == null) {
            LatencyTelemetry.recordProvider(
                LatencyTelemetry.ProviderEvent("YouTube", "innertube_player", videoId, System.currentTimeMillis() - t0, httpCode, false, 0, rawErr ?: "null_body")
            )
            return null
        }
        val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        val status = root.obj("playabilityStatus")?.str("status")
        if (status != "OK") {
            LatencyTelemetry.recordProvider(
                LatencyTelemetry.ProviderEvent("YouTube", "innertube_player", videoId, System.currentTimeMillis() - t0, httpCode, false, 0, "status_${status ?: "unknown"}")
            )
            return null
        }
        val formats = (root.obj("streamingData")?.get("adaptiveFormats") as? JsonArray).orEmpty()
        data class Cand(val url: String, val bitrateBps: Int, val isOpus: Boolean)
        val candidates = formats.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val mime = o.str("mimeType").orEmpty().lowercase()
            if (!mime.startsWith("audio/")) return@mapNotNull null
            val url = o.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val bps = o["averageBitrate"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }
                ?: o["bitrate"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }
                ?: 128_000
            Cand(url, bps, mime.contains("opus") || mime.contains("webm"))
        }
        if (candidates.isEmpty()) return null
        val picked = if (targetKbps >= 256) {
            candidates.maxByOrNull { it.bitrateBps + if (it.isOpus) 24_000 else 0 }
        } else {
            val targetBps = targetKbps * 1000
            candidates.filter { it.bitrateBps <= targetBps }.maxByOrNull { it.bitrateBps }
                ?: candidates.minByOrNull { it.bitrateBps }
        } ?: return null
        val kbps = (picked.bitrateBps / 1000).coerceIn(64, 320)
        LatencyTelemetry.recordProvider(
            LatencyTelemetry.ProviderEvent("YouTube", "innertube_player", videoId, System.currentTimeMillis() - t0, httpCode, true, 1)
        )
        return picked.url to kbps
    }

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
                pageType == "MUSIC_PAGE_TYPE_ARTIST" || pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" -> {
                    val creditName = textValue.trim()
                    val creditBid = browse?.str("browseId").orEmpty()
                    if (creditName.isNotBlank() && creditBid.startsWith("UC")) {
                        artistRefCache.putIfAbsent(creditName.lowercase(), ArtistRef(creditBid, creditName, ""))
                    }
                    artists += Credit(creditName, creditBid)
                }
                pageType == "MUSIC_PAGE_TYPE_ALBUM" -> album = textValue.trim()
                DURATION.matches(textValue.trim()) -> duration = parseDuration(textValue.trim())
                browse == null && segment == 0 && textValue.isNotBlank() && textValue.trim() !in setOf(",", "&", "and") ->
                    // Artists without an artist page appear as plain text in the first segment.
                    artists += Credit(textValue.trim(), "")
            }
        }
        val plays = columns.drop(1).flatMap { runs -> runs.mapNotNull { (it as? JsonObject)?.str("text") } }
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
