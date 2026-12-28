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
import com.example.musicapp.data.artist.ArtistFollowManager
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.catalog.ArtistCatalog
import com.example.musicapp.data.catalog.ShowRef
import com.example.musicapp.data.catalog.Shows
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.history.PlayHistoryManager
import com.example.musicapp.data.network.NetworkStatus
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.shows.ShowFollowManager
import java.util.concurrent.ConcurrentHashMap

/**
 * Browse tree shown by Android Auto and other media browsers:
 * - Queue (live current playback queue; tapping jumps straight to that track)
 * - Playlists (Liked Songs + every user playlist as visual cards, with Shuffle Play)
 * - Library (Liked Songs, Downloads, Recently Played, Artists, Shows — internet-aware)
 * - Downloads (all offline songs, with Shuffle Downloads)
 * - Voice / keyboard Search across downloaded tracks when offline, and full online catalog when connected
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
    private val followedArtists get() = ArtistFollowManager.getInstance(context)
    private val loadedLists = ConcurrentHashMap<String, List<SongInfo>>()
    private val searchResults = ConcurrentHashMap<String, List<SongInfo>>()

    data class QueueWindowSlice(
        val startIndex: Int,
        val activeWindowIndex: Int,
        val activeQueueItemId: Long,
        val items: List<IndexedValue<SongInfo>>
    )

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
        parentId == HOME || parentId.startsWith(SHOW_PREFIX) || parentId.startsWith(ARTIST_PREFIX)

    fun childrenSync(parentId: String): List<MediaItem> = when {
        parentId == ROOT -> listOf(
            folder(
                id = HOME,
                title = "Home",
                subtitle = "Continue listening & mixes",
                type = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_HOME),
                listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            ),
            folder(
                id = LIBRARY,
                title = "Library",
                subtitle = if (NetworkStatus.isOnline(context)) "Online • Full library" else "Offline • Downloaded only",
                type = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_DOWNLOADS),
                listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            ),
            folder(
                id = QUEUE,
                title = "Queue",
                type = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                artworkUri = queueProvider().first.getOrNull(queueProvider().second)
                    ?.takeIf { it.albumArtUrl.isNotBlank() }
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
            )
        )

        parentId == HOME -> buildHomeItems(onlineRecs = emptyList())

        parentId == LIBRARY -> buildList {
            val isOnline = NetworkStatus.isOnline(context)
            val liked = playlists.likedSongs.value
            val dlCount = downloads.downloadedSongs.value.size
            val recent = recentSongs()
            val artistsCount = libraryArtists().size
            add(
                folder(
                    id = PLAYLISTS,
                    title = "Playlists",
                    subtitle = "${playlists.playlists.value.size + 1} playlists",
                    type = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                    artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_PLAYLISTS),
                    listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            )
            add(
                folder(
                    id = LIKED,
                    title = "Liked Songs",
                    subtitle = "${liked.size} ${if (liked.size == 1) "song" else "songs"}",
                    type = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    artworkUri = liked.firstOrNull { it.albumArtUrl.isNotBlank() }
                        ?.let { RivaraArtworkProvider.uriFor(it.videoId, it.albumArtUrl, RivaraArtworkProvider.KIND_LIKED) }
                        ?: RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_LIKED),
                    listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            )
            add(
                folder(
                    id = DOWNLOADED,
                    title = "Downloads",
                    subtitle = "$dlCount ${if (dlCount == 1) "song" else "songs"} ready offline",
                    type = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
                    artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_DOWNLOADS),
                    listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            )
            add(
                folder(
                    id = RECENT,
                    title = "Recently Played",
                    subtitle = if (isOnline) "${recent.size} tracks" else "${recent.count { downloads.isDownloaded(it.videoId) }} offline ready",
                    type = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    artworkUri = recent.firstOrNull { it.albumArtUrl.isNotBlank() }
                        ?.let { RivaraArtworkProvider.uriFor(it.videoId, it.albumArtUrl, RivaraArtworkProvider.KIND_HOME) }
                        ?: RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_HOME),
                    listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                )
            )
            if (artistsCount > 0) {
                add(
                    folder(
                        id = ARTISTS,
                        title = "Artists",
                        subtitle = "$artistsCount ${if (artistsCount == 1) "artist" else "artists"}",
                        type = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
                        artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_RADIO),
                        listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    )
                )
            }
            if (isOnline && shows.shows.value.isNotEmpty()) {
                add(
                    folder(
                        id = SHOWS,
                        title = "Shows & Podcasts",
                        subtitle = "${shows.shows.value.size} followed",
                        type = MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS,
                        artworkUri = RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_SHOWS),
                        listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
                    )
                )
            }
        }

        parentId == ARTISTS -> libraryArtists().map { artistName ->
            val matching = localSongsForArtist(artistName)
            val art = matching.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty()
            folder(
                id = "$ARTIST_PREFIX$artistName",
                title = artistName,
                subtitle = if (matching.isNotEmpty()) "${matching.size} in library" else "Artist",
                type = MediaMetadata.MEDIA_TYPE_ARTIST,
                artworkUri = if (art.isNotBlank()) RivaraArtworkProvider.uriFor(artistName, art, RivaraArtworkProvider.KIND_RADIO)
                else RivaraArtworkProvider.kindUri(RivaraArtworkProvider.KIND_RADIO),
                listStyle = MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
            )
        }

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
                val window = sliceQueueWindow(items, activeIdx)
                window.items.map { (absIdx, song) ->
                    val prefix = if (absIdx == activeIdx) "▶ " else ""
                    val group = when {
                        absIdx < activeIdx -> "Played"
                        absIdx == activeIdx -> "Now Playing"
                        else -> "Up Next"
                    }
                    val extras = Bundle().apply {
                        if (downloads.isDownloaded(song.videoId)) {
                            putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
                        }
                        putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
                    }
                    val base = TrackMediaItems.toMediaItem(song, extras)
                    base.buildUpon()
                        .setMediaId("$QUEUE_ITEM_PREFIX$absIdx$SEPARATOR${song.videoId}")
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

    private fun buildHomeItems(onlineRecs: List<SongInfo>): List<MediaItem> {
        val isOnline = NetworkStatus.isOnline(context)
        val (qSongs, qIndex) = queueProvider()
        val downloadedIds = downloads.downloadedSongs.value.mapTo(HashSet()) { it.videoId }
        val continueList = buildList {
            qSongs.getOrNull(qIndex)?.let { add(it) }
            qSongs.drop(qIndex + 1).take(3).forEach { add(it) }
        }.filter { isOnline || it.videoId in downloadedIds }.distinctBy { it.videoId }

        val recent = recentSongs()
            .filter { isOnline || it.videoId in downloadedIds }
            .filterNot { s -> continueList.any { it.videoId == s.videoId } }
            .take(8)

        val recommended = (onlineRecs.ifEmpty {
            playlists.likedSongs.value +
                downloads.downloadedSongs.value.map { it.toSongInfo() } +
                playlists.playlists.value.flatMap { it.songs }
        })
            .filter { isOnline || it.videoId in downloadedIds }
            .filterNot { s -> continueList.any { it.videoId == s.videoId } || recent.any { it.videoId == s.videoId } }
            .distinctBy { it.videoId }
            .take(10)

        val combined = (continueList + recent + recommended).distinctBy { it.videoId }
        if (combined.isNotEmpty()) loadedLists[HOME] = combined

        return buildList {
            continueList.forEach { add(playableItem(HOME, it, groupTitle = "Continue Listening")) }
            recent.forEach { add(playableItem(HOME, it, groupTitle = "Recently Played")) }
            recommended.forEach { add(playableItem(HOME, it, groupTitle = "Recommended For You")) }
        }
    }

    suspend fun childrenAsync(parentId: String): List<MediaItem> {
        if (!isAsyncFolder(parentId)) return childrenSync(parentId)
        if (parentId == HOME) {
            val isOnline = NetworkStatus.isOnline(context)
            val recs = if (isOnline) {
                val seed = queueProvider().first.getOrNull(queueProvider().second)
                    ?: recentSongs().firstOrNull()
                    ?: playlists.likedSongs.value.firstOrNull()
                if (seed != null) {
                    kotlinx.coroutines.withTimeoutOrNull(1_800L) {
                        runCatching {
                            com.example.musicapp.data.recommend.RecommendationEngine.getInstance(context)
                                .radioContinuation(listOf(seed), setOf(seed.videoId), 12)
                        }.getOrDefault(emptyList())
                    }.orEmpty()
                } else emptyList()
            } else emptyList()
            return buildHomeItems(recs)
        }
        val songs: List<SongInfo> = when {
            parentId.startsWith(SHOW_PREFIX) -> {
                val showId = parentId.removePrefix(SHOW_PREFIX)
                val followed = shows.shows.value.find { it.id == showId }
                if (followed != null && NetworkStatus.isOnline(context)) {
                    runCatching {
                        Shows.detail(ShowRef(followed.id, followed.title, followed.author, followed.imageUrl))?.episodes.orEmpty()
                    }.getOrDefault(emptyList())
                } else emptyList()
            }
            parentId.startsWith(ARTIST_PREFIX) -> {
                val artistName = parentId.removePrefix(ARTIST_PREFIX)
                val local = localSongsForArtist(artistName)
                if (!NetworkStatus.isOnline(context)) {
                    local.filter { downloads.isDownloaded(it.videoId) }.ifEmpty { local }
                } else {
                    val online = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                        runCatching { ArtistCatalog.page(artistName, null)?.topSongs.orEmpty() }.getOrNull()
                    }.orEmpty()
                    (local + online).distinctBy { it.videoId }
                }
            }
            else -> emptyList()
        }
        if (songs.isNotEmpty()) loadedLists[parentId] = songs
        return playable(parentId, songs, includeShuffle = songs.size > 1)
    }

    suspend fun searchSongsList(query: String): List<SongInfo> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()

        val onlineAvailable = NetworkStatus.isOnline(context)
        val localDownloads = downloads.downloadedSongs.value
            .filter { it.title.contains(clean, true) || it.artist.contains(clean, true) }
            .map { it.toSongInfo() }
        val localPlaylistSongs = (playlists.likedSongs.value + playlists.playlists.value.flatMap { it.songs })
            .filter { it.title.contains(clean, true) || it.artist.contains(clean, true) }
            .let { list -> if (onlineAvailable) list else list.filter { downloads.isDownloaded(it.videoId) } }

        val online = if (onlineAvailable) {
            kotlinx.coroutines.withTimeoutOrNull(3_200L) {
                runCatching { DefaultDataRepository(context).searchSongs(clean) }.getOrDefault(emptyList())
            }.orEmpty()
        } else emptyList()

        return (localDownloads + localPlaylistSongs + online)
            .distinctBy { it.videoId }
            .take(25)
    }

    private fun libraryArtists(): List<String> {
        val followed = followedArtists.followedArtists.value.map { raw ->
            raw.trim().split(Regex("\\s+")).joinToString(" ") { w ->
                w.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }
            }
        }
        val fromLibrary = (downloads.downloadedSongs.value.map { it.artist } +
            playlists.likedSongs.value.map { it.artist } +
            playlists.playlists.value.flatMap { p -> p.songs.map { it.artist } })
            .flatMap { it.split(",", "&") }
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return (fromLibrary + followed).distinctBy { it.lowercase() }.take(40)
    }

    private fun localSongsForArtist(artistName: String): List<SongInfo> {
        val key = artistName.trim()
        val all = downloads.downloadedSongs.value.map { it.toSongInfo() } +
            playlists.likedSongs.value +
            playlists.playlists.value.flatMap { it.songs }
        return all.filter { it.artist.contains(key, ignoreCase = true) }.distinctBy { it.videoId }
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
        childrenSync(LIBRARY).firstOrNull { it.mediaId == mediaId }?.let { return it }
        childrenSync(PLAYLISTS).firstOrNull { it.mediaId == mediaId }?.let { return it }
        childrenSync(ARTISTS).firstOrNull { it.mediaId == mediaId }?.let { return it }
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
        parent.startsWith(ARTIST_PREFIX) -> parent.removePrefix(ARTIST_PREFIX)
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
        const val HOME = "home"
        const val RECENT_ROOT = "recent_root"
        const val QUEUE = "queue"
        const val LIBRARY = "library"
        const val ARTISTS = "artists"
        const val LIKED = "liked"
        const val RECENT = "recent"
        const val PLAYLISTS = "playlists"
        const val DOWNLOADED = "downloaded"
        const val SHOWS = "shows"
        const val PLAYLIST_PREFIX = "playlist:"
        const val ARTIST_PREFIX = "artist:"
        const val SHOW_PREFIX = "show:"
        const val SEARCH_PREFIX = "search:"
        const val SHUFFLE_PREFIX = "shuffle:"
        const val QUEUE_ITEM_PREFIX = "qidx:"
        private const val SEPARATOR = "|"

        /**
         * Exposes a centered sliding window (~3 previous, current, ~18 next) around [activeIndex]
         * so Android Auto displays the current queue context even when driving limits scroll depth.
         */
        fun sliceQueueWindow(
            songs: List<SongInfo>,
            activeIndex: Int,
            prevCount: Int = 3,
            nextCount: Int = 18
        ): QueueWindowSlice {
            if (songs.isEmpty()) {
                return QueueWindowSlice(startIndex = 0, activeWindowIndex = 0, activeQueueItemId = 0L, items = emptyList())
            }
            val safeActive = activeIndex.coerceIn(0, songs.lastIndex)
            val start = (safeActive - prevCount.coerceAtLeast(0)).coerceAtLeast(0)
            val endExclusive = (safeActive + 1 + nextCount.coerceAtLeast(0)).coerceAtMost(songs.size)
            val indexed = (start until endExclusive).map { idx -> IndexedValue(idx, songs[idx]) }
            return QueueWindowSlice(
                startIndex = start,
                activeWindowIndex = safeActive - start,
                activeQueueItemId = safeActive.toLong(),
                items = indexed
            )
        }
    }
}
