package com.example.musicapp.data.provider

import com.example.musicapp.data.catalog.AlbumDetail
import com.example.musicapp.data.catalog.AlbumRef
import com.example.musicapp.data.catalog.ArtistCatalog
import com.example.musicapp.data.catalog.ArtistPage
import com.example.musicapp.data.catalog.ArtistRef
import com.example.musicapp.data.catalog.ChannelRef
import com.example.musicapp.data.catalog.PlaylistDetail
import com.example.musicapp.data.catalog.PlaylistRef
import com.example.musicapp.data.catalog.SaavnCatalog
import com.example.musicapp.data.catalog.ShowDetail
import com.example.musicapp.data.catalog.ShowRef
import com.example.musicapp.data.catalog.Shows
import com.example.musicapp.data.lyrics.CoreLyricLine
import com.example.musicapp.data.lyrics.LrclibClient
import com.example.musicapp.data.network.PersistentCacheStore
import com.example.musicapp.data.network.SongInfo
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * Shared catalog, search, stream-resolution, and lyrics gateway in `:core`.
 * Allows Desktop (and Android if desired) to talk through a single testable interface backed by
 * [ProviderRouter] + persistent TTL caching + circuit breakers.
 */
interface MusicCatalogGateway {
    suspend fun searchSongs(query: String): List<SongInfo>
    fun searchSongsStream(query: String): Flow<List<SongInfo>>
    suspend fun resolveStream(
        videoId: String,
        title: String = "",
        artist: String = "",
        durationSeconds: Long = 0L,
        quality: StreamQuality = StreamQuality.HIGH,
        excludedProviders: Set<String> = emptySet()
    ): StreamResult

    suspend fun resolveFallbackStream(
        videoId: String,
        title: String = "",
        artist: String = "",
        durationSeconds: Long = 0L,
        quality: StreamQuality = StreamQuality.HIGH
    ): StreamResult

    suspend fun trendingSongs(): List<SongInfo>
    suspend fun artistPage(name: String, idHint: String? = null): ArtistPage?
    suspend fun searchArtists(query: String, limit: Int = 20): List<ArtistRef>
    suspend fun searchAlbums(query: String, limit: Int = 20): List<AlbumRef>
    suspend fun albumDetail(id: String): AlbumDetail?
    suspend fun searchPlaylists(query: String, limit: Int = 20): List<PlaylistRef>
    suspend fun playlistDetail(id: String): PlaylistDetail?
    suspend fun moodChannels(): List<ChannelRef>
    suspend fun channelPlaylists(channelId: String): List<PlaylistRef>
    suspend fun searchShows(query: String, limit: Int = 10): List<ShowRef>
    suspend fun showDetail(show: ShowRef): ShowDetail?
    suspend fun fetchLyrics(title: String, artist: String, album: String = "", durationSeconds: Long = 0L): List<CoreLyricLine>
}

class DefaultMusicCatalogGateway(
    private val router: ProviderRouter = ProviderRouter.shared,
    cacheDir: File? = null
) : MusicCatalogGateway {
    init {
        if (cacheDir != null) {
            PersistentCacheStore.setCacheDir(cacheDir)
        }
    }

    override suspend fun searchSongs(query: String): List<SongInfo> =
        if (query.isBlank()) emptyList() else router.search(query)

    override fun searchSongsStream(query: String): Flow<List<SongInfo>> =
        router.searchStream(query)

    override suspend fun resolveStream(
        videoId: String,
        title: String,
        artist: String,
        durationSeconds: Long,
        quality: StreamQuality,
        excludedProviders: Set<String>
    ): StreamResult = router.resolveStream(
        trackRef = videoId,
        title = title.ifBlank { null },
        artist = artist.ifBlank { null },
        durationSeconds = durationSeconds,
        excludedProviders = excludedProviders,
        quality = quality
    )

    override suspend fun resolveFallbackStream(
        videoId: String,
        title: String,
        artist: String,
        durationSeconds: Long,
        quality: StreamQuality
    ): StreamResult {
        val primary = resolveStream(videoId, title, artist, durationSeconds, quality)
        if (primary is StreamResult.Success) {
            val alt = router.resolveStream(
                trackRef = videoId,
                title = title.ifBlank { null },
                artist = artist.ifBlank { null },
                durationSeconds = durationSeconds,
                excludedProviders = setOf(primary.providerName),
                quality = quality
            )
            if (alt is StreamResult.Success) return alt
        }
        return primary
    }

    override suspend fun trendingSongs(): List<SongInfo> {
        val chart = runCatching { SaavnCatalog.charts().firstOrNull() }.getOrNull() ?: return emptyList()
        return runCatching { SaavnCatalog.playlist(chart.id)?.songs.orEmpty() }.getOrDefault(emptyList())
    }

    override suspend fun artistPage(name: String, idHint: String?): ArtistPage? =
        runCatching { ArtistCatalog.page(name, idHint) }.getOrNull()

    override suspend fun searchArtists(query: String, limit: Int): List<ArtistRef> =
        runCatching { SaavnCatalog.searchArtists(query, limit) }.getOrDefault(emptyList())

    override suspend fun searchAlbums(query: String, limit: Int): List<AlbumRef> =
        runCatching { SaavnCatalog.searchAlbums(query, limit) }.getOrDefault(emptyList())

    override suspend fun albumDetail(id: String): AlbumDetail? =
        runCatching { SaavnCatalog.album(id) }.getOrNull()

    override suspend fun searchPlaylists(query: String, limit: Int): List<PlaylistRef> =
        runCatching { SaavnCatalog.searchPlaylists(query, limit) }.getOrDefault(emptyList())

    override suspend fun playlistDetail(id: String): PlaylistDetail? =
        runCatching { SaavnCatalog.playlist(id) }.getOrNull()

    override suspend fun moodChannels(): List<ChannelRef> =
        runCatching { SaavnCatalog.moodChannels() }.getOrDefault(emptyList())

    override suspend fun channelPlaylists(channelId: String): List<PlaylistRef> =
        runCatching { SaavnCatalog.channelPlaylists(channelId) }.getOrDefault(emptyList())

    override suspend fun searchShows(query: String, limit: Int): List<ShowRef> =
        runCatching { Shows.search(query, limit) }.getOrDefault(emptyList())

    override suspend fun showDetail(show: ShowRef): ShowDetail? =
        runCatching { Shows.detail(show) }.getOrNull()

    override suspend fun fetchLyrics(
        title: String,
        artist: String,
        album: String,
        durationSeconds: Long
    ): List<CoreLyricLine> = LrclibClient.getLyrics(title, artist, album, durationSeconds)
}
