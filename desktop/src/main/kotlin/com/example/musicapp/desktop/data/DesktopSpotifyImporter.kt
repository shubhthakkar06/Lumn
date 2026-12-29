package com.example.musicapp.desktop.data

import com.example.musicapp.data.playlist.PlaylistImportCore
import com.example.musicapp.desktop.model.DesktopSong

data class DesktopImportedPlaylist(
    val id: String,
    val name: String,
    val coverUrl: String,
    val songs: List<DesktopSong>
)

/**
 * Desktop playlist importer delegating directly to `:core`'s [PlaylistImportCore],
 * supporting Spotify playlists/albums, track links, YouTube playlists, CSV, JSON, and text lists.
 */
object DesktopSpotifyImporter {
    fun isSpotifyUrl(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.contains("open.spotify.com/playlist") ||
            trimmed.contains("open.spotify.com/album") ||
            trimmed.contains("spotify.link")
    }

    suspend fun importPlaylist(
        url: String,
        musicRepository: DesktopMusicRepository,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): DesktopImportedPlaylist? {
        val imported = runCatching {
            PlaylistImportCore.importPlaylist(input = url, preMatchTopCount = 3, onProgress = onProgress)
        }.getOrNull() ?: return null

        val songs = imported.tracks.map { tr ->
            val resolved = tr.resolvedSong
            if (resolved != null) {
                DesktopSong(
                    id = resolved.videoId,
                    title = tr.title.ifBlank { resolved.title },
                    artist = tr.artists.ifBlank { resolved.artist },
                    album = tr.albumName.ifBlank { resolved.albumName },
                    durationSeconds = tr.durationSeconds.takeIf { it > 0 } ?: resolved.durationSeconds,
                    albumArtUrl = tr.albumArtUrl.ifBlank { resolved.albumArtUrl.ifBlank { imported.coverUrl } },
                    audioUrl = resolved.audioStreamUrl
                )
            } else {
                DesktopSong(
                    id = tr.id,
                    title = tr.title,
                    artist = tr.artists,
                    album = tr.albumName,
                    durationSeconds = tr.durationSeconds,
                    albumArtUrl = tr.albumArtUrl.ifBlank { imported.coverUrl }
                )
            }
        }
        return DesktopImportedPlaylist(
            id = imported.id,
            name = imported.name,
            coverUrl = imported.coverUrl,
            songs = songs
        )
    }
}
