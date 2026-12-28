package com.example.musicapp.data.provider

import com.example.musicapp.data.network.LatencyTelemetry
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/**
 * Jamendo Creative Commons Music Provider.
 */
class JamendoProvider(
    private val httpClient: OkHttpClient = com.example.musicapp.data.network.OkHttpDownloader.FAST_SEARCH_CLIENT,
    private val clientId: String = "b6747d04"
) : MusicProvider {

    override val name: String = "Jamendo"
    override val isOfficial: Boolean = true

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun search(query: String): List<SongInfo> = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val results = mutableListOf<SongInfo>()
        var httpCode: Int? = null
        var err: String? = null
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.jamendo.com/v3.0/tracks/?client_id=$clientId&format=json&limit=15&search=$encoded&audioformat=mp32"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "CyberObsidianMusic/1.0 (Android)")
                .build()

            val jsonStr = httpClient.newCall(request).execute().use { response ->
                httpCode = response.code
                if (response.isSuccessful) response.body?.string() else {
                    err = "http_${response.code}"
                    null
                }
            }
            if (jsonStr != null) {
                val root = json.parseToJsonElement(jsonStr) as? JsonObject
                val array = root?.get("results") as? JsonArray
                array?.forEach { element ->
                    val obj = element as? JsonObject ?: return@forEach
                    val id = obj["id"]?.let { (it as? JsonPrimitive)?.content } ?: ""
                    val name = obj["name"]?.let { (it as? JsonPrimitive)?.content } ?: ""
                    val artistName = obj["artist_name"]?.let { (it as? JsonPrimitive)?.content } ?: "Jamendo Artist"
                    val image = obj["image"]?.let { (it as? JsonPrimitive)?.content } ?: ""
                    val audioUrl = obj["audio"]?.let { (it as? JsonPrimitive)?.content } ?: ""
                    val durationSeconds = obj["duration"]?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: 0L

                    if (id.isNotBlank() && name.isNotBlank()) {
                        results.add(
                            SongInfo(
                                videoId = "jamendo_$id",
                                title = name,
                                artist = artistName,
                                albumArtUrl = image,
                                audioStreamUrl = audioUrl.ifBlank { null },
                                durationSeconds = durationSeconds
                            )
                        )
                    }
                }
                if (results.isEmpty()) err = "empty_results"
            }
        } catch (e: Exception) {
            err = "${e.javaClass.simpleName}:${e.message}"
        }
        LatencyTelemetry.recordProvider(
            LatencyTelemetry.ProviderEvent(
                provider = name,
                operation = "search",
                target = query,
                elapsedMs = System.currentTimeMillis() - startMs,
                httpStatus = httpCode,
                success = results.isNotEmpty(),
                itemCount = results.size,
                errorReason = if (results.isEmpty()) err else null
            )
        )
        results
    }

    override suspend fun resolveStream(
        trackRef: String,
        title: String?,
        artist: String?,
        durationSeconds: Long,
        quality: StreamQuality
    ): StreamResult = withContext(Dispatchers.IO) {
        if (trackRef.startsWith("jamendo_")) {
            val id = trackRef.removePrefix("jamendo_")
            val formats = if (quality == StreamQuality.LOSSLESS) listOf("flac", "mp32") else listOf("mp32")
            for (fmt in formats) {
                try {
                    val url = "https://api.jamendo.com/v3.0/tracks/?client_id=$clientId&format=json&id=$id&audioformat=$fmt"
                    val request = Request.Builder().url(url).build()
                    val body = httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) response.body?.string() else null
                    }
                    if (body != null) {
                        val root = json.parseToJsonElement(body) as? JsonObject
                        val array = root?.get("results") as? JsonArray
                        val first = array?.firstOrNull() as? JsonObject
                        val audioUrl = first?.get("audio")?.let { (it as? JsonPrimitive)?.content }
                        if (!audioUrl.isNullOrBlank()) {
                            return@withContext StreamResult.Success(
                                streamUrl = audioUrl,
                                providerName = name,
                                bitrateKbps = if (fmt == "flac") 1411 else 192
                            )
                        }
                    }
                } catch (_: Exception) {
                    // fall through to next format
                }
            }
        }

        val query = listOfNotNull(title, artist).joinToString(" ")
        if (query.isNotBlank()) {
            val best = TrackMatching.bestPlayable(title, artist, durationSeconds, search(query))
            if (best?.audioStreamUrl != null) {
                return@withContext StreamResult.Success(streamUrl = best.audioStreamUrl, providerName = name, bitrateKbps = 192)
            }
        }

        StreamResult.Failure("No stream found on Jamendo for $trackRef", canRetryWithOtherProvider = true)
    }
}
