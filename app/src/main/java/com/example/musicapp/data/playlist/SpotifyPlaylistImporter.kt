package com.example.musicapp.data.playlist

import android.content.Context
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

private fun ImportedTrack.toAndroid(): SpotifyImportedTrack = SpotifyImportedTrack(
    id = id,
    title = title,
    artists = artists,
    albumName = albumName,
    albumArtUrl = albumArtUrl,
    durationSeconds = durationSeconds,
    resolvedSong = resolvedSong,
    matchAttempted = matchAttempted
)

private fun SpotifyImportedTrack.toCore(): ImportedTrack = ImportedTrack(
    id = id,
    title = title,
    artists = artists,
    albumName = albumName,
    albumArtUrl = albumArtUrl,
    durationSeconds = durationSeconds,
    resolvedSong = resolvedSong,
    matchAttempted = matchAttempted
)

private fun ImportedPlaylist.toAndroid(): SpotifyImportedPlaylist = SpotifyImportedPlaylist(
    id = id,
    name = name,
    spotifyUrl = sourceUrl,
    tracks = tracks.map { it.toAndroid() },
    coverUrl = coverUrl,
    expectedTrackCount = expectedTrackCount
)

/**
 * Android facade delegating playlist import & matching to `:core`'s [PlaylistImportCore].
 */
object SpotifyPlaylistImporter {
    suspend fun import(
        context: Context,
        playlistUrl: String,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): SpotifyImportedPlaylist = withContext(Dispatchers.IO) {
        if (PlaylistImportCore.isSpotifyLikedSongsUrl(playlistUrl)) {
            throw IllegalArgumentException(
                "Spotify's Liked Songs URL is private to your account. Switch to the \"Liked Songs\" tab above to import via Exportify CSV, YourLibrary.json, copied track links, or Spotify Connect."
            )
        }
        PlaylistImportCore.importPlaylist(
            input = playlistUrl,
            preMatchTopCount = 3,
            onProgress = onProgress
        ).toAndroid()
    }

    /** Reads UTF-8 text safely from a user-selected document URI (`liked_songs.csv` / `YourLibrary.json`). */
    fun readUriText(context: Context, uri: android.net.Uri): String {
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader(Charsets.UTF_8).readText()
        }?.trimStart('\uFEFF').orEmpty()
    }

    internal fun extractCsvPlaylist(input: String): SpotifyImportedPlaylist? =
        PlaylistImportCore.extractCsvPlaylist(input)?.toAndroid()

    internal fun parseCsvTracks(csvText: String): List<SpotifyImportedTrack> =
        PlaylistImportCore.parseCsvTracks(csvText).map { it.toAndroid() }

    internal fun extractJsonPlaylist(input: String): SpotifyImportedPlaylist? =
        PlaylistImportCore.extractJsonPlaylist(input)?.toAndroid()

    internal fun parseJsonTracks(jsonText: String): List<SpotifyImportedTrack> =
        PlaylistImportCore.parseJsonTracks(jsonText).map { it.toAndroid() }
}

/** Match identity to Rivara's catalog without requiring identical artist spelling. */
internal object SpotifyTrackMatcher {
    fun bestMatch(track: SpotifyImportedTrack, candidates: List<SongInfo>): SongInfo? =
        ImportTrackMatcher.bestMatch(track.toCore(), candidates)
}
