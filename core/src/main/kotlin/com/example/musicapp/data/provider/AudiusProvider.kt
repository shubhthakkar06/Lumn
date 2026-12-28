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
 * Official Audius Music Provider.
 * Free, legal streaming of full-length tracks with verified audio/mpeg endpoints.
 */
class AudiusProvider(
    private val httpClient: OkHttpClient = com.example.musicapp.data.network.OkHttpDownloader.FAST_SEARCH_CLIENT
) : MusicProvider {

    override val name: String = "Audius"
    override val isOfficial: Boolean = true

    private val json = Json { ignoreUnknownKeys = true }
    private val appName = "CYBER_OBSIDIAN"

    override suspend fun search(query: String): List<SongInfo> = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val results = mutableListOf<SongInfo>()
        var httpCode: Int? = null
        var err: String? = null
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.audius.co/v1/tracks/search?query=$encoded&app_name=$appName"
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
                val array = root?.get("data") as? JsonArray
                array?.forEach { element ->
                    val obj = element as? JsonObject ?: return@forEach
                    val id = obj["id"]?.let { (it as? JsonPrimitive)?.content } ?: ""
                    val title = obj["title"]?.let { (it as? JsonPrimitive)?.content } ?: ""
                    val durationSeconds = obj["duration"]?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: 0L
                    val userObj = obj["user"] as? JsonObject
                    val artistName = userObj?.get("name")?.let { (it as? JsonPrimitive)?.content } ?: "Audius Artist"
                    val artworkObj = obj["artwork"] as? JsonObject
                    val artUrl = artworkObj?.get("480x480")?.let { (it as? JsonPrimitive)?.content }
                        ?: artworkObj?.get("150x150")?.let { (it as? JsonPrimitive)?.content }
                        ?: "https://audius.co/assets/img/imagePlaceholder.png"

                    if (id.isNotBlank() && title.isNotBlank()) {
                        val streamUrl = "https://api.audius.co/v1/tracks/$id/stream?app_name=$appName"
                        results.add(
                            SongInfo(
                                videoId = "audius_$id",
                                title = title,
                                artist = artistName,
                                albumArtUrl = artUrl,
                                audioStreamUrl = streamUrl,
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
        if (trackRef.startsWith("audius_")) {
            val id = trackRef.removePrefix("audius_")
            val streamUrl = "https://api.audius.co/v1/tracks/$id/stream?app_name=$appName"
            return@withContext StreamResult.Success(streamUrl = streamUrl, providerName = name, bitrateKbps = 320)
        }

        // Search by query if trackRef is not an Audius ID
        val query = listOfNotNull(title, artist).joinToString(" ")
        if (query.isNotBlank()) {
            // Only stand in for the requested song when the hit really is that recording.
            val best = TrackMatching.bestPlayable(title, artist, durationSeconds, search(query))
            if (best?.audioStreamUrl != null) {
                return@withContext StreamResult.Success(
                    streamUrl = best.audioStreamUrl,
                    providerName = name,
                    bitrateKbps = 320
                )
            }
        }

        StreamResult.Failure("No Audius track found for $trackRef", canRetryWithOtherProvider = true)
    }
}
