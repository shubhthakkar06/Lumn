package com.example.musicapp.data.playlist

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Official Spotify Web API OAuth 2.0 PKCE helper for reading a user's Liked Songs (`GET /v1/me/tracks`).
 * Zero client secret needed; requires only a Spotify Developer Client ID configured with
 * redirect URI `rivara://spotify-callback`.
 */
object SpotifyLikedSongsAuth {
    const val REDIRECT_URI = "rivara://spotify-callback"
    private const val PREFS = "spotify_liked_oauth"
    private const val KEY_CLIENT_ID = "client_id"

    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var pendingVerifier: String? = null
    @Volatile private var pendingState: String? = null
    @Volatile private var pendingClientId: String? = null
    @Volatile private var pendingCreatorName: String = "You"
    @Volatile private var pendingAlsoSavePlaylist: Boolean = false

    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()

    fun savedClientId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CLIENT_ID, "").orEmpty()

    fun saveClientId(context: Context, clientId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CLIENT_ID, clientId.trim())
            .apply()
    }

    fun clearError() {
        _authError.value = null
    }

    fun launchAuth(
        context: Context,
        clientId: String,
        creatorName: String,
        alsoSavePlaylist: Boolean
    ) {
        val cleanId = clientId.trim()
        require(cleanId.length >= 16) { "Enter a valid Spotify Client ID." }
        saveClientId(context, cleanId)
        _authError.value = null

        val random = SecureRandom()
        val verifierBytes = ByteArray(48).also(random::nextBytes)
        val verifier = Base64.encodeToString(verifierBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val stateBytes = ByteArray(16).also(random::nextBytes)
        val state = Base64.encodeToString(stateBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

        pendingVerifier = verifier
        pendingState = state
        pendingClientId = cleanId
        pendingCreatorName = creatorName
        pendingAlsoSavePlaylist = alsoSavePlaylist

        val authUri = Uri.parse("https://accounts.spotify.com/authorize").buildUpon()
            .appendQueryParameter("client_id", cleanId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("state", state)
            .appendQueryParameter("scope", "user-library-read")
            .build()

        val intent = Intent(Intent.ACTION_VIEW, authUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** Handles `rivara://spotify-callback?code=...&state=...` returned to [MainActivity]. */
    fun handleRedirectUri(context: Context, uri: Uri): Boolean {
        if (uri.scheme !in setOf("rivara", "lumn") || uri.host != "spotify-callback") return false
        val err = uri.getQueryParameter("error")
        if (!err.isNullOrBlank()) {
            _authError.value = "Spotify login cancelled or denied ($err)."
            return true
        }
        val code = uri.getQueryParameter("code").orEmpty()
        val state = uri.getQueryParameter("state").orEmpty()
        val verifier = pendingVerifier
        val clientId = pendingClientId ?: savedClientId(context)
        if (code.isBlank() || verifier.isNullOrBlank() || clientId.isBlank() || state != pendingState) {
            _authError.value = "Spotify authorization expired. Please try connecting again."
            return true
        }
        pendingVerifier = null
        pendingState = null

        val creator = pendingCreatorName
        val alsoPlaylist = pendingAlsoSavePlaylist
        PlaylistImportManager.startFromLikedAuth(context.applicationContext, creator, alsoPlaylist) { onProgress ->
            fetchLikedTracks(clientId = clientId, code = code, verifier = verifier, onProgress = onProgress)
        }
        return true
    }

    private suspend fun fetchLikedTracks(
        clientId: String,
        code: String,
        verifier: String,
        onProgress: (completed: Int, total: Int) -> Unit
    ): SpotifyImportedPlaylist = withContext(Dispatchers.IO) {
        val tokenBody = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", REDIRECT_URI)
            .add("code_verifier", verifier)
            .build()
        val tokenReq = Request.Builder()
            .url("https://accounts.spotify.com/api/token")
            .post(tokenBody)
            .build()
        val accessToken = http.newCall(tokenReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Spotify token exchange failed (${resp.code}). Verify Client ID and redirect URI ($REDIRECT_URI).")
            }
            val obj = json.parseToJsonElement(raw) as? JsonObject
            (obj?.get("access_token") as? JsonPrimitive)?.content.orEmpty()
        }
        if (accessToken.isBlank()) throw IllegalStateException("Spotify returned an empty access token.")

        val tracks = mutableListOf<SpotifyImportedTrack>()
        var nextUrl: String? = "https://api.spotify.com/v1/me/tracks?limit=50"
        var totalExpected = 0

        while (nextUrl != null && tracks.size < 10_000) {
            val req = Request.Builder()
                .url(nextUrl)
                .header("Authorization", "Bearer $accessToken")
                .build()
            val bodyStr = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Spotify Liked Songs request failed (${resp.code}).")
                resp.body?.string().orEmpty()
            }
            val pageObj = json.parseToJsonElement(bodyStr) as? JsonObject ?: break
            if (totalExpected == 0) {
                totalExpected = (pageObj["total"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
            }
            val items = pageObj["items"] as? JsonArray ?: break
            for (itemEl in items) {
                val trackObj = (itemEl as? JsonObject)?.get("track") as? JsonObject ?: continue
                val title = (trackObj["name"] as? JsonPrimitive)?.content?.trim().orEmpty()
                if (title.isBlank()) continue
                val id = (trackObj["id"] as? JsonPrimitive)?.content.orEmpty()
                val durationMs = (trackObj["duration_ms"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                val artistsArr = trackObj["artists"] as? JsonArray
                val artists = artistsArr?.mapNotNull {
                    ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.content?.trim()
                }?.filter { it.isNotBlank() }?.joinToString(", ").orEmpty().ifBlank { "Unknown Artist" }
                val albumObj = trackObj["album"] as? JsonObject
                val albumName = (albumObj?.get("name") as? JsonPrimitive)?.content.orEmpty()
                val imgs = albumObj?.get("images") as? JsonArray
                val art = (imgs?.firstOrNull { ((it as? JsonObject)?.get("width") as? JsonPrimitive)?.content?.toIntOrNull() == 300 }
                    ?: imgs?.firstOrNull())
                    ?.let { ((it as? JsonObject)?.get("url") as? JsonPrimitive)?.content }.orEmpty()

                tracks += SpotifyImportedTrack(
                    id = id.ifBlank { "${title}_$artists" },
                    title = title,
                    artists = artists,
                    albumName = albumName,
                    albumArtUrl = art,
                    durationSeconds = (durationMs / 1000L).coerceAtLeast(0L)
                )
            }
            onProgress(tracks.size, maxOf(totalExpected, tracks.size))

            val rawNext = (pageObj["next"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            nextUrl = if (!rawNext.isNullOrBlank() && rawNext.startsWith("https://api.spotify.com/v1/me/tracks")) rawNext else null
        }

        if (tracks.isEmpty()) {
            throw IllegalStateException("No Liked Songs were found on that Spotify account.")
        }

        SpotifyImportedPlaylist(
            id = "spotify_liked",
            name = "Spotify Saved Tracks",
            spotifyUrl = "https://open.spotify.com/collection/tracks",
            tracks = tracks,
            coverUrl = tracks.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty(),
            expectedTrackCount = maxOf(totalExpected, tracks.size)
        )
    }
}
