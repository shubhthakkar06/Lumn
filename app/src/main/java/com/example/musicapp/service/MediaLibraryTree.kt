package com.example.musicapp.service

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import com.example.musicapp.data.DefaultDataRepository
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.catalog.ShowRef
import com.example.musicapp.data.catalog.Shows
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.history.PlayHistoryManager
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.data.shows.ShowFollowManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Browse tree shown by Android Auto and other media browsers:
 * - Queue (live current playback queue; tapping jumps straight to that track)
 * - Playlists (Liked Songs + every user playlist as visual cards, with Shuffle Play)
 * - Downloads (all offline songs, with Shuffle Downloads)
 * - Recent (user's recently played songs + followed Shows, without unsolicited recommendations)
 * - Voice / keyboard Search across local downloads, playlists, and online catalog
 */
@OptIn(UnstableApi::class)
class MediaLibraryTree(
    private val context: Context,
    private val queueProvider: () -> Pair<List<SongInfo>, Int> = {
        val saved = QueueStore(context).load()
        (saved?.songs.orEmpty()) to (saved?.index ?: 0)
    }
) {
    private val playlists get() = PlaylistManager.getInstance(context)
    private val downloads get() = MusicDownloadManager.getInstance(context)
    private val shows get() = ShowFollowManager.getInstance(context)
    private val loadedLists = ConcurrentHashMap<String, List<SongInfo>>()
    private val searchResults = ConcurrentHashMap<String, List<SongInfo>>()

    fun root(): MediaItem = folder(
        id = ROOT,
        title = "Rivara",
        type = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_HOME)
    )

    fun recentRoot(): MediaItem = folder(
        id = RECENT_ROOT,
        title = "Recently Played",
        type = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_HOME)
    )

    fun isAsyncFolder(parentId: String): Boolean =
        parentId.startsWith(SHOW_PREFIX)

    fun childrenSync(parentId: String): List<MediaItem> = when {
        parentId == ROOT -> listOf(
            folder(
                id = QUEUE,
                title = "Queue",
                type = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                artworkUri = queueProvider().first.firstOrNull { it.albumArtUrl.isNotBlank() }
                    ?.let { RivaraArtworkProvider.uriFor(it.videoId, it.albumArtUrl, RivaraArtworkProvider.KIND_HOME) }
                    ?: RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_HOME)
            ),
            folder(
                id = PLAYLISTS,
                title = "Playlists",
                type = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                artworkUri = playlists.playlists.value.firstOrNull { it.coverUrl.isNotBlank() }
                    ?.let { RivaraArtworkProvider.uriFor(it.id, it.coverUrl, RivaraArtworkProvider.KIND_PLAYLISTS) }
                    ?: RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_PLAYLISTS)
            ),
            folder(
                id = DOWNLOADED,
                title = "Downloads",
                type = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
                artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_DOWNLOADS)
            ),
            folder(
                id = RECENT,
                title = "Recent",
                type = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                artworkUri = recentSongs().firstOrNull { it.albumArtUrl.isNotBlank() }
                    ?.let { RivaraArtworkProvider.uriFor(it.videoId, it.albumArtUrl, RivaraArtworkProvider.KIND_HOME) }
                    ?: RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_SHOWS)
            )
        )

        parentId == RECENT_ROOT -> {
            val (qSongs, qIndex) = queueProvider()
            val resume = listOfNotNull(qSongs.getOrNull(qIndex))
                .ifEmpty { recentSongs().take(5) }
                .ifEmpty { playlists.likedSongs.value.take(5) }
                .ifEmpty { downloads.downloadedSongs.value.take(5).map { it.toSongInfo() } }
            playable(RECENT, resume, includeShuffle = false)
        }

        parentId == QUEUE -> {
            val (qSongs, qIndex) = queueProvider()
            val items = if (qSongs.isNotEmpty()) qSongs else recentSongs()
            val activeIdx = if (qSongs.isNotEmpty()) qIndex else 0
            if (items.isEmpty()) {
                emptyList()
            } else {
                items.take(200).mapIndexed { idx, song ->
                    val prefix = if (idx == activeIdx) "▶ " else ""
                    val extras = Bundle().apply {
                        if (downloads.isDownloaded(song.videoId)) {
                            putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
                        }
                        putString(
                            MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE,
                            if (idx == activeIdx) "Now Playing" else "Up Next"
                        )
                    }
                    val base = TrackMediaItems.toMediaItem(song, extras)
                    base.buildUpon()
                        .setMediaId("$QUEUE_ITEM_PREFIX$idx$SEPARATOR${song.videoId}")
                        .setMediaMetadata(
                            base.mediaMetadata.buildUpon()
                                .setTitle("$prefix${song.title}")
                                .setDisplayTitle("$prefix${song.title}")
                                .build()
                        )
                        .build()
                }
            }
        }

        parentId == LIKED -> {
            val songs = playlists.likedSongs.value
            loadedLists[LIKED] = songs
            playable(LIKED, songs, includeShuffle = songs.size > 1)
        }

        parentId == RECENT -> {
            val songs = recentSongs()
            loadedLists[RECENT] = songs
            playable(RECENT, songs, includeShuffle = songs.size > 1)
        }

        parentId == DOWNLOADED -> {
            val songs = downloads.downloadedSongs.value.map { it.toSongInfo() }
            loadedLists[DOWNLOADED] = songs
            playable(DOWNLOADED, songs, includeShuffle = songs.size > 1)
        }

        parentId == PLAYLISTS -> buildList {
            val liked = playlists.likedSongs.value
            val likedArt = liked.firstOrNull { it.albumArtUrl.isNotBlank() }?.let {
                RivaraArtworkProvider.uriFor(it.videoId, it.albumArtUrl, RivaraArtworkProvider.KIND_LIKED)
            } ?: RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_LIKED)
            add(
                folder(
                    id = LIKED,
                    title = "Liked Songs",
                    subtitle = "${liked.size} ${if (liked.size == 1) "song" else "songs"}",
                    type = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    artworkUri = likedArt,
                    listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            )
            playlists.playlists.value.forEach { pl ->
                val cover = pl.coverUrl.ifBlank { pl.songs.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty() }
                val artUri = if (cover.isNotBlank()) {
                    RivaraArtworkProvider.uriFor(pl.songs.firstOrNull()?.videoId.orEmpty(), cover, RivaraArtworkProvider.KIND_PLAYLISTS)
                } else {
                    RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_PLAYLISTS)
                }
                add(
                    folder(
                        id = "$PLAYLIST_PREFIX${pl.id}",
                        title = pl.name,
                        subtitle = "${pl.songs.size} ${if (pl.songs.size == 1) "song" else "songs"}",
                        type = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = artUri,
                        listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    )
                )
            }
        }

        parentId == SHOWS -> shows.shows.value.map { show ->
            folder(
                id = "$SHOW_PREFIX${show.id}",
                title = show.title,
                subtitle = show.author.ifBlank { "Show" },
                type = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                artworkUri = RivaraArtworkProvider.uriFor(show.id, show.imageUrl, RivaraArtworkProvider.KIND_SHOWS)
            )
        }

        parentId.startsWith(PLAYLIST_PREFIX) -> {
            val id = parentId.removePrefix(PLAYLIST_PREFIX)
            val songs = playlists.getPlaylist(id)?.songs.orEmpty()
            loadedLists[parentId] = songs
            playable(parentId, songs, includeShuffle = songs.size > 1)
        }

        else -> loadedLists[parentId]?.let { playable(parentId, it, includeShuffle = it.size > 1) } ?: emptyList()
    }

    suspend fun childrenAsync(parentId: String): List<MediaItem> {
        if (!isAsyncFolder(parentId)) return childrenSync(parentId)
        val songs: List<SongInfo> = if (parentId.startsWith(SHOW_PREFIX)) {
            val showId = parentId.removePrefix(SHOW_PREFIX)
            val followed = shows.shows.value.find { it.id == showId }
            if (followed != null) {
                runCatching {
                    Shows.detail(ShowRef(followed.id, followed.title, followed.author, followed.imageUrl))?.episodes.orEmpty()
                }.getOrDefault(emptyList())
            } else emptyList()
        } else emptyList()
        if (songs.isNotEmpty()) loadedLists[parentId] = songs
        return playable(parentId, songs, includeShuffle = songs.size > 1)
    }

    suspend fun searchSongsList(query: String): List<SongInfo> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()

        val localDownloads = downloads.downloadedSongs.value
            .filter { it.title.contains(clean, true) || it.artist.contains(clean, true) }
            .map { it.toSongInfo() }
        val localPlaylistSongs = (playlists.likedSongs.value + playlists.playlists.value.flatMap { it.songs })
            .filter { it.title.contains(clean, true) || it.artist.contains(clean, true) }

        val online = if (!SettingsManager.getInstance(context).offlineMode.value) {
            kotlinx.coroutines.withTimeoutOrNull(2_800L) {
                runCatching { DefaultDataRepository(context).searchSongs(clean) }.getOrDefault(emptyList())
            }.orEmpty()
        } else emptyList()

        return (localDownloads + localPlaylistSongs + online)
            .distinctBy { it.videoId }
            .take(25)
    }

    suspend fun search(query: String): List<MediaItem> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()
        val combined = searchSongsList(clean)
        val key = "$SEARCH_PREFIX$clean"
        searchResults[key] = combined
        loadedLists[key] = combined
        return playable(key, combined, includeShuffle = false)
    }

    fun cachedSearch(query: String): List<MediaItem> {
        val key = "$SEARCH_PREFIX${query.trim()}"
        val songs = searchResults[key].orEmpty()
        return playable(key, songs, includeShuffle = false)
    }

    fun item(mediaId: String): MediaItem? {
        if (mediaId == ROOT) return root()
        if (mediaId == RECENT_ROOT) return recentRoot()
        childrenSync(ROOT).firstOrNull { it.mediaId == mediaId }?.let { return it }
        childrenSync(PLAYLISTS).firstOrNull { it.mediaId == mediaId }?.let { return it }
        childrenSync(SHOWS).firstOrNull { it.mediaId == mediaId }?.let { return it }
        queueIndexFor(mediaId)?.let { idx ->
            val song = queueProvider().first.getOrNull(idx) ?: return null
            return TrackMediaItems.toMediaItem(song)
        }
        val context = playContext(mediaId) ?: return null
        val song = context.songs.getOrNull(context.index) ?: return null
        return TrackMediaItems.toMediaItem(song)
    }

    /** Returns the queue index if [mediaId] came from the `Queue` tab (`qidx:<index>|<videoId>`). */
    fun queueIndexFor(mediaId: String): Int? {
        if (!mediaId.startsWith(QUEUE_ITEM_PREFIX)) return null
        val raw = mediaId.removePrefix(QUEUE_ITEM_PREFIX).substringBefore(SEPARATOR, "")
        return raw.toIntOrNull()
    }

    data class PlayContext(
        val songs: List<SongInfo>,
        val index: Int,
        val queueTitle: String,
        val shuffle: Boolean = false
    )

    /** Resolves any browsed track (`parent|videoId`) or shuffle entry (`shuffle:parent`) into its full queue. */
    fun playContext(mediaId: String): PlayContext? {
        if (mediaId.startsWith(SHUFFLE_PREFIX)) {
            val parent = mediaId.removePrefix(SHUFFLE_PREFIX)
            val songs = songsForParent(parent)
            if (songs.isEmpty()) return null
            val shuffled = songs.shuffled()
            return PlayContext(shuffled, 0, queueTitleFor(parent), shuffle = true)
        }
        queueIndexFor(mediaId)?.let { idx ->
            val (qSongs, _) = queueProvider()
            if (idx in qSongs.indices) {
                return PlayContext(qSongs, idx, "Queue")
            }
        }
        val parent = mediaId.substringBefore(SEPARATOR, "")
        val videoId = mediaId.substringAfter(SEPARATOR, "")
        if (parent.isEmpty() || videoId.isEmpty()) return null
        val songs = songsForParent(parent)
        val index = songs.indexOfFirst { it.videoId == videoId }
        if (index < 0) return null
        // When tapping a single search result in Android Auto, seed a radio queue from it instead
        // of queuing 20 same-named search copies.
        if (parent.startsWith(SEARCH_PREFIX)) {
            return PlayContext(listOf(songs[index]), 0, "Up Next")
        }
        return PlayContext(songs, index, queueTitleFor(parent))
    }

    private fun songsForParent(parent: String): List<SongInfo> = when {
        parent == LIKED -> playlists.likedSongs.value
        parent == RECENT -> recentSongs()
        parent == DOWNLOADED -> downloads.downloadedSongs.value.map { it.toSongInfo() }
        parent.startsWith(PLAYLIST_PREFIX) -> playlists.getPlaylist(parent.removePrefix(PLAYLIST_PREFIX))?.songs.orEmpty()
        else -> loadedLists[parent].orEmpty()
    }

    fun queueTitleFor(parent: String): String = when {
        parent == LIKED -> "Liked Songs"
        parent == RECENT -> "Recently Played"
        parent == DOWNLOADED -> "Downloads"
        parent.startsWith(PLAYLIST_PREFIX) -> playlists.getPlaylist(parent.removePrefix(PLAYLIST_PREFIX))?.name ?: "Playlist"
        parent.startsWith(SHOW_PREFIX) -> shows.shows.value.find { it.id == parent.removePrefix(SHOW_PREFIX) }?.title ?: "Show"
        parent.startsWith(SEARCH_PREFIX) -> "Search Results"
        else -> "Queue"
    }

    private fun recentSongs(): List<SongInfo> {
        val userId = UserManager.getInstance(context).currentUser.value.id
        return PlayHistoryManager.getInstance(context).getUserHistory(userId)
            .distinctBy { it.videoId }
            .take(30)
            .map { SongInfo(it.videoId, it.title, it.artist, it.albumArtUrl) }
    }

    private fun playable(parent: String, songs: List<SongInfo>, includeShuffle: Boolean): List<MediaItem> = buildList {
        if (includeShuffle && songs.size > 1) {
            add(
                MediaItem.Builder()
                    .setMediaId("$SHUFFLE_PREFIX$parent")
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle("Shuffle Play")
                            .setSubtitle("Shuffle ${songs.size} tracks")
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                            .setArtworkUri(RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_SHUFFLE))
                            .build()
                    )
                    .build()
            )
        }
        songs.take(200).forEach { song ->
            add(playableItem(parent, song))
        }
    }

    private fun playableItem(parent: String, song: SongInfo, groupTitle: String? = null): MediaItem {
        val extras = Bundle().apply {
            if (downloads.isDownloaded(song.videoId)) {
                putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
            }
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
        }
        return TrackMediaItems.toMediaItem(song, extras)
            .buildUpon()
            .setMediaId("$parent$SEPARATOR${song.videoId}")
            .build()
    }

    private fun folder(
        id: String,
        title: String,
        type: Int,
        artworkUri: Uri,
        subtitle: String = "",
        groupTitle: String? = null,
        listStyle: Int? = null
    ): MediaItem {
        val extras = Bundle().apply {
            if (!groupTitle.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, groupTitle)
            }
            if (listStyle != null) {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, listStyle)
            }
        }
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle.ifBlank { null })
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(type)
                    .setArtworkUri(artworkUri)
                    .apply { if (!extras.isEmpty) setExtras(extras) }
                    .build()
            )
            .build()
    }

    companion object {
        const val ROOT = "root"
        const val RECENT_ROOT = "recent_root"
        const val QUEUE = "queue"
        const val LIKED = "liked"
        const val RECENT = "recent"
        const val PLAYLISTS = "playlists"
        const val DOWNLOADED = "downloaded"
        const val SHOWS = "shows"
        const val PLAYLIST_PREFIX = "playlist:"
        const val SHOW_PREFIX = "show:"
        const val SEARCH_PREFIX = "search:"
        const val SHUFFLE_PREFIX = "shuffle:"
        const val QUEUE_ITEM_PREFIX = "qidx:"
        private const val SEPARATOR = "|"
    }
}
