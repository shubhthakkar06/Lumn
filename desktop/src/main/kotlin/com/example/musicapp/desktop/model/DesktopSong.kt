package com.example.musicapp.desktop.model

import com.example.musicapp.data.network.SongInfo
import kotlinx.serialization.Serializable

@Serializable
data class DesktopSong(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSeconds: Long = 0L,
    val albumArtUrl: String = "",
    val audioUrl: String? = null,
    val isLiked: Boolean = false,
    val isEpisode: Boolean = false,
    val description: String = "",
    val releaseDate: String = "",
    val lyrics: List<String> = emptyList()
) {
    fun toCoreSongInfo(): SongInfo = SongInfo(
        videoId = id,
        title = title,
        artist = artist,
        albumArtUrl = albumArtUrl,
        audioStreamUrl = audioUrl,
        albumName = album,
        durationSeconds = durationSeconds,
        isEpisode = isEpisode,
        description = description,
        releaseDate = releaseDate
    )
}

fun SongInfo.toDesktopSong(isLiked: Boolean = false): DesktopSong = DesktopSong(
    id = videoId,
    title = title,
    artist = artist,
    album = albumName,
    durationSeconds = durationSeconds,
    albumArtUrl = albumArtUrl,
    audioUrl = audioStreamUrl?.takeIf { isEpisode || it.startsWith("file:") || it.startsWith("/") },
    isLiked = isLiked,
    isEpisode = isEpisode,
    description = description,
    releaseDate = releaseDate
)

@Serializable
data class DesktopPlaylist(
    val id: String,
    val name: String,
    val creator: String = "You",
    val songCount: Int = 0,
    val coverUrl: String = ""
)

data class DesktopArtist(
    val name: String,
    val imageUrl: String,
    val borderColorHex: Long = 0xFF00F59BL
)
