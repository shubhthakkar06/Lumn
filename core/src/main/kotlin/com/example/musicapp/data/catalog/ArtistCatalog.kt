package com.example.musicapp.data.catalog

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Artist pages from JioSaavn, filled in from YouTube Music. JioSaavn cannot carry some
 * artists in India (many Pakistani singers, for example), so a thin or missing JioSaavn page
 * is completed with the artist's most played YouTube Music songs.
 */
object ArtistCatalog {
    suspend fun page(artistName: String, saavnId: String?, fallbackImage: String = ""): ArtistPage? = coroutineScope {
        val name = artistName.trim()
        val saavnJob = async { saavnId?.let { runCatching { SaavnCatalog.artistPage(it) }.getOrNull() } }
        val youtubeJob = async { runCatching { YouTubeMusic.artistCatalog(name, limit = 35) }.getOrNull() }
        val saavn = saavnJob.await()
        val youtube = youtubeJob.await()
        val sameArtist = saavn?.takeIf { it.name.equals(name, ignoreCase = true) }

        fun normTitle(t: String): String = t.lowercase().replace(Regex("\\s*\\([^)]*\\)"), "").trim()

        when {
            sameArtist != null && youtube != null -> {
                val knownSongs = sameArtist.topSongs.mapTo(HashSet()) { normTitle(it.title) }
                val mergedSongs = sameArtist.topSongs + youtube.topSongs.filter { normTitle(it.title) !in knownSongs }
                val knownAlbums = sameArtist.albums.mapTo(HashSet()) { normTitle(it.title) }
                val mergedAlbums = sameArtist.albums + youtube.albums.filter { normTitle(it.title) !in knownAlbums }
                sameArtist.copy(
                    imageUrl = sameArtist.imageUrl.ifBlank { youtube.imageUrl.ifBlank { fallbackImage } },
                    topSongs = mergedSongs,
                    albums = mergedAlbums
                )
            }
            youtube != null -> youtube.copy(imageUrl = youtube.imageUrl.ifBlank { fallbackImage })
            sameArtist != null -> sameArtist
            else -> saavn
        }
    }
}
