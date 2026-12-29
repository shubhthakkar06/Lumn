package com.example.musicapp.desktop.data

import com.example.musicapp.data.catalog.ArtistPage
import com.example.musicapp.data.catalog.ChannelRef
import com.example.musicapp.data.catalog.ShowRef
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.provider.DefaultMusicCatalogGateway
import com.example.musicapp.data.provider.MusicCatalogGateway
import com.example.musicapp.data.provider.StreamQuality
import com.example.musicapp.data.provider.StreamResult
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.model.toDesktopSong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File

data class SyncedLyricLine(val timestampMs: Long, val text: String)

/**
 * Desktop music repository backed by `:core`'s [MusicCatalogGateway] (shared provider routing,
 * persistent TTL cache, InnerTube fast resolution, artist/album/show catalogs, and LRCLIB).
 */
class DesktopMusicRepository(
    private val gateway: MusicCatalogGateway = DefaultMusicCatalogGateway(
        cacheDir = File(System.getProperty("user.home"), ".rivara/cache")
    )
) {
    private fun desiredStreamQuality(): StreamQuality =
        StreamQuality.fromLabel(DesktopPreferences.config.value.playback.streamingQuality)

    private fun desiredDownloadQuality(): StreamQuality =
        StreamQuality.fromLabel(DesktopPreferences.config.value.playback.downloadQuality)

    suspend fun resolveAudioUrl(song: DesktopSong, forDownload: Boolean = false): String? = withContext(Dispatchers.IO) {
        song.audioUrl?.takeIf { it.startsWith("file:") || it.startsWith("/") || song.isEpisode }
            ?.let { return@withContext it }
        val q = if (forDownload) desiredDownloadQuality() else desiredStreamQuality()
        when (val result = gateway.resolveStream(song.id, song.title, song.artist, song.durationSeconds, quality = q)) {
            is StreamResult.Success -> result.streamUrl
            is StreamResult.Failure -> null
        }
    }

    suspend fun resolveFallbackAudioUrl(song: DesktopSong, forDownload: Boolean = false): String? = withContext(Dispatchers.IO) {
        val q = if (forDownload) desiredDownloadQuality() else desiredStreamQuality()
        when (val result = gateway.resolveFallbackStream(song.id, song.title, song.artist, song.durationSeconds, quality = q)) {
            is StreamResult.Success -> result.streamUrl
            is StreamResult.Failure -> null
        }
    }

    suspend fun searchSongs(query: String): List<DesktopSong> = withContext(Dispatchers.IO) {
        gateway.searchSongs(query).map { it.toDesktopSong() }
    }

    fun searchSongsStream(query: String): Flow<List<DesktopSong>> =
        gateway.searchSongsStream(query).map { list -> list.map { it.toDesktopSong() } }

    suspend fun getTrendingSongs(): List<DesktopSong> = withContext(Dispatchers.IO) {
        gateway.trendingSongs().map { it.toDesktopSong() }
    }

    suspend fun getPodcastEpisodes(query: String): List<DesktopSong> = withContext(Dispatchers.IO) {
        val show = gateway.searchShows(query.ifBlank { "podcast" }, 5).firstOrNull() ?: return@withContext emptyList()
        showEpisodes(show)
    }

    suspend fun searchShows(query: String): List<ShowRef> = gateway.searchShows(query, 10)

    suspend fun showEpisodes(show: ShowRef): List<DesktopSong> =
        gateway.showDetail(show)?.episodes.orEmpty().map { it.toDesktopSong() }

    suspend fun artistPage(name: String, idHint: String? = null): ArtistPage? =
        gateway.artistPage(name, idHint)

    suspend fun searchArtists(query: String, limit: Int = 20) = gateway.searchArtists(query, limit)

    suspend fun searchAlbums(query: String, limit: Int = 20) = gateway.searchAlbums(query, limit)

    suspend fun searchPlaylists(query: String, limit: Int = 20) = gateway.searchPlaylists(query, limit)

    suspend fun moodChannels(): List<ChannelRef> = gateway.moodChannels()

    suspend fun channelPlaylists(channelId: String) = gateway.channelPlaylists(channelId)

    suspend fun playlistSongs(id: String): List<DesktopSong> =
        gateway.playlistDetail(id)?.songs.orEmpty().map { it.toDesktopSong() }

    suspend fun albumSongs(id: String): List<DesktopSong> =
        gateway.albumDetail(id)?.songs.orEmpty().map { it.toDesktopSong() }

    suspend fun fetchLyrics(
        title: String,
        artist: String,
        album: String = "",
        durationSeconds: Long = 0L
    ): List<SyncedLyricLine> =
        gateway.fetchLyrics(title, artist, album, durationSeconds)
            .map { SyncedLyricLine(it.timestampMs, it.text) }

    fun SongInfo.toDesktop() = toDesktopSong()
}
