package com.example.musicapp.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.example.musicapp.data.catalog.AlbumRef
import com.example.musicapp.data.catalog.ArtistPage
import com.example.musicapp.data.catalog.ArtistRef
import com.example.musicapp.data.catalog.ChannelRef
import com.example.musicapp.data.catalog.PlaylistRef
import com.example.musicapp.data.catalog.ShowRef
import com.example.musicapp.data.recommend.CoreMixCard
import com.example.musicapp.desktop.data.DesktopDownloadManager
import com.example.musicapp.desktop.data.DesktopInsightsStore
import com.example.musicapp.desktop.data.DesktopLibraryManager
import com.example.musicapp.desktop.data.DesktopMusicRepository
import com.example.musicapp.desktop.data.DesktopShowFollows
import com.example.musicapp.desktop.data.DesktopUser
import com.example.musicapp.desktop.model.DesktopPlaylist
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.model.toDesktopSong
import com.example.musicapp.desktop.theme.RivaraDesktopPalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private data class DesktopArtistHighlight(
    val name: String,
    val imageUrl: String,
    val borderColorHex: Long
)

@Composable
fun DesktopMainContent(
    selectedTab: String,
    currentUser: DesktopUser?,
    currentSong: DesktopSong?,
    isPlaying: Boolean,
    playlists: List<DesktopPlaylist>,
    libraryManager: DesktopLibraryManager,
    musicRepository: DesktopMusicRepository,
    downloadManager: DesktopDownloadManager,
    palette: RivaraDesktopPalette,
    searchFocusRequester: FocusRequester,
    requestedArtistName: String? = null,
    onArtistRequestConsumed: () -> Unit = {},
    onPlaySong: (DesktopSong) -> Unit,
    onPlaySongWithQueue: (DesktopSong, List<DesktopSong>) -> Unit,
    onTogglePlayPause: () -> Unit,
    onPlayAll: (List<DesktopSong>) -> Unit,
    onShufflePlay: (List<DesktopSong>) -> Unit,
    onPlayNext: (DesktopSong) -> Unit,
    onAddToQueue: (DesktopSong) -> Unit,
    onTabSelected: (String) -> Unit,
    onOpenAuth: () -> Unit,
    onOpenSync: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDeviceSelector: () -> Unit,
    onOpenImportPlaylist: () -> Unit,
    onShareSong: (DesktopSong) -> Unit,
    onToast: (String) -> Unit,
    onSearchFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val themeAccent = palette.accent
    val scope = rememberCoroutineScope()

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("All") }
    var displayedSongs by remember { mutableStateOf<List<DesktopSong>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }

    var showResults by remember { mutableStateOf<List<ShowRef>>(emptyList()) }
    var openedShow by remember { mutableStateOf<ShowRef?>(null) }
    var artistResults by remember { mutableStateOf<List<ArtistRef>>(emptyList()) }
    var playlistResults by remember { mutableStateOf<List<PlaylistRef>>(emptyList()) }
    var albumResults by remember { mutableStateOf<List<AlbumRef>>(emptyList()) }
    var moodResults by remember { mutableStateOf<List<ChannelRef>>(emptyList()) }
    var openedCollection by remember { mutableStateOf<String?>(null) }

    var openedArtistPage by remember { mutableStateOf<ArtistPage?>(null) }
    var openedArtistLoading by remember { mutableStateOf(false) }

    var dailyMixes by remember { mutableStateOf<List<CoreMixCard>>(emptyList()) }
    var suggestedMixes by remember { mutableStateOf<List<CoreMixCard>>(emptyList()) }

    val likedSongs by libraryManager.likedSongs.collectAsState()
    val downloadedSongs by downloadManager.downloadedSongs.collectAsState()
    val downloadingIds by downloadManager.downloadingIds.collectAsState()
    val isOfflineOnly by downloadManager.isOfflineOnly.collectAsState()
    val followedShows by DesktopShowFollows.shows.collectAsState()

    val downloadedIds = remember(downloadedSongs) { downloadedSongs.map { it.id }.toSet() }
    val userId = currentUser?.id ?: "guest_default"

    fun openArtist(name: String, idHint: String? = null) {
        val clean = name.trim()
        if (clean.isBlank()) return
        scope.launch {
            openedArtistLoading = true
            openedArtistPage = musicRepository.artistPage(clean, idHint)
            openedArtistLoading = false
        }
    }

    LaunchedEffect(requestedArtistName) {
        if (!requestedArtistName.isNullOrBlank()) {
            openArtist(requestedArtistName)
            onArtistRequestConsumed()
        }
    }

    // Load Home mixes & personalized recommendations
    LaunchedEffect(userId, likedSongs.size, playlists.size, isOfflineOnly) {
        if (!isOfflineOnly) {
            val allPlSongs = playlists.flatMap { libraryManager.getSongsForPlaylist(it.id) }
            val namesLower = playlists.map { it.name.lowercase() }.toSet()
            dailyMixes = runCatching { DesktopInsightsStore.dailyMixes(userId, likedSongs, allPlSongs) }.getOrDefault(emptyList())
            suggestedMixes = runCatching { DesktopInsightsStore.suggestedPlaylists(userId, likedSongs, allPlSongs, namesLower) }.getOrDefault(emptyList())
        }
    }

    // Debounced progressive search + local instant matches
    LaunchedEffect(searchQuery, selectedCategory, openedShow, isOfflineOnly) {
        val q = searchQuery.trim()
        openedCollection = null
        if (q.isNotEmpty() && selectedTab != "Search" && selectedTab != "Home") {
            onTabSelected("Search")
        }
        if (q.isBlank()) {
            isLoading = true
            displayedSongs = if (isOfflineOnly) {
                downloadedSongs
            } else when (selectedCategory) {
                "Podcasts & Shows" -> musicRepository.getPodcastEpisodes("")
                "Songs" -> musicRepository.getTrendingSongs().filter { !it.isEpisode }
                else -> musicRepository.getTrendingSongs()
            }
            isLoading = false
            return@LaunchedEffect
        }

        // 1. Instant local matches before network settles
        val localHits = (downloadedSongs + likedSongs + playlists.flatMap { libraryManager.getSongsForPlaylist(it.id) })
            .distinctBy { it.id }
            .filter { it.title.contains(q, true) || it.artist.contains(q, true) }
            .let { list -> if (isOfflineOnly) list.filter { it.id in downloadedIds } else list }
        displayedSongs = localHits
        if (isOfflineOnly) return@LaunchedEffect

        // 2. Debounce online queries cleanly (150ms)
        delay(150L)
        isLoading = true
        DesktopInsightsStore.recordSearch(q, userId)
        try {
            when (selectedCategory) {
                "All", "Podcasts & Shows" -> showResults = musicRepository.searchShows(q)
                "Artists" -> artistResults = musicRepository.searchArtists(q, 20)
                "Playlists" -> playlistResults = musicRepository.searchPlaylists(q, 20)
                "Albums" -> albumResults = musicRepository.searchAlbums(q, 20)
            }
            if (selectedCategory == "Podcasts & Shows") {
                displayedSongs = (openedShow ?: showResults.firstOrNull())?.let { musicRepository.showEpisodes(it) }.orEmpty()
            } else {
                musicRepository.searchSongsStream(q).collect { remote ->
                    val filtered = if (selectedCategory == "Songs") remote.filter { !it.isEpisode } else remote
                    displayedSongs = (localHits + filtered).distinctBy { it.id }
                    isLoading = false
                }
            }
        } finally {
            isLoading = false
        }
    }

    LaunchedEffect(selectedCategory) {
        if (selectedCategory == "Genres & Moods" && moodResults.isEmpty() && !isOfflineOnly) {
            moodResults = musicRepository.moodChannels()
        }
        if (selectedCategory != "Podcasts & Shows") openedShow = null
    }

    fun openCollection(title: String, load: suspend () -> List<DesktopSong>) {
        scope.launch {
            isLoading = true
            displayedSongs = runCatching { load() }.getOrDefault(emptyList())
            openedCollection = title
            isLoading = false
        }
    }

    val popularArtists = remember {
        listOf(
            DesktopArtistHighlight("Coldplay", "https://c.saavncdn.com/artists/Coldplay_002_20241003070447_500x500.jpg", 0xFF00E5FF),
            DesktopArtistHighlight("Arijit Singh", "https://c.saavncdn.com/artists/Arijit_Singh_004_20241118063717_500x500.jpg", 0xFFE040FB),
            DesktopArtistHighlight("The Weeknd", "https://i.ytimg.com/vi/4NRXx6U8ABQ/hqdefault.jpg", 0xFFFFD700),
            DesktopArtistHighlight("Dua Lipa", "https://i.ytimg.com/vi/k2qgadSvNyU/hqdefault.jpg", 0xFFFF4081),
            DesktopArtistHighlight("Atif Aslam", "https://c.saavncdn.com/artists/Atif_Aslam_500x500.jpg", 0xFF69F0AE),
            DesktopArtistHighlight("Taylor Swift", "https://c.saavncdn.com/artists/Taylor_Swift_003_20200226074119_500x500.jpg", 0xFFBA68C8)
        )
    }
    val categories = listOf("All", "Songs", "Artists", "Albums", "Playlists", "Podcasts & Shows", "Genres & Moods")

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
        // Persistent Top Search & Status Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = searchQuery,
                onValueChange = {
                    searchQuery = it
                    openedArtistPage = null
                },
                singleLine = true,
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                cursorBrush = SolidColor(themeAccent),
                modifier = Modifier
                    .weight(1f)
                    .widthIn(max = 520.dp)
                    .focusRequester(searchFocusRequester)
                    .onFocusChanged { onSearchFocusChanged(it.isFocused) },
                decorationBox = { innerTextField ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .background(palette.surface, RoundedCornerShape(22.dp))
                            .border(1.dp, if (searchQuery.isNotBlank()) themeAccent else palette.outline, RoundedCornerShape(22.dp))
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (searchQuery.isEmpty()) {
                                Text("Search songs, artists, albums, or podcasts (Ctrl/Cmd+F)", color = palette.textMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            innerTextField()
                        }
                        if (searchQuery.isNotBlank()) {
                            IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(22.dp)) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear", tint = palette.textSecondary, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }
            )

            Spacer(Modifier.width(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (isOfflineOnly) Color(0x33FFB300) else palette.surface)
                        .border(1.dp, if (isOfflineOnly) Color(0xFFFFB300) else palette.outline, RoundedCornerShape(20.dp))
                        .clickable { downloadManager.toggleOfflineOnly() }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (isOfflineOnly) Icons.Default.CloudOff else Icons.Default.CloudDone,
                        contentDescription = null,
                        tint = if (isOfflineOnly) Color(0xFFFFB300) else themeAccent,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (isOfflineOnly) "Offline" else "Online", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.outline, RoundedCornerShape(20.dp))
                        .clickable(onClick = onOpenAuth)
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(currentUser?.name ?: "Sign In", color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Artist Detail Override if user clicked an artist
        if (openedArtistLoading || openedArtistPage != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { openedArtistPage = null; openedArtistLoading = false }) {
                    Icon(Icons.Default.ArrowBack, contentDescription = null, tint = themeAccent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Back", color = themeAccent, fontWeight = FontWeight.Bold)
                }
            }
            if (openedArtistLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = themeAccent)
                }
            } else {
                val page = openedArtistPage!!
                val topSongs = remember(page) { page.topSongs.map { it.toDesktopSong() } }
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 110.dp)) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(palette.surfaceRaised).padding(20.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AsyncImage(
                                model = page.imageUrl, contentDescription = page.name, contentScale = ContentScale.Crop,
                                modifier = Modifier.size(88.dp).clip(CircleShape).background(palette.surface)
                            )
                            Spacer(Modifier.width(18.dp))
                            Column(Modifier.weight(1f)) {
                                Text("ARTIST", color = themeAccent, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                                Text(page.name, color = palette.textPrimary, style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold))
                                if (page.followerCount > 0) {
                                    Text("${page.followerCount} followers", color = palette.textSecondary, fontSize = 12.5.sp)
                                }
                            }
                            if (topSongs.isNotEmpty()) {
                                Button(onClick = { onPlayAll(topSongs) }, colors = ButtonDefaults.buttonColors(containerColor = themeAccent, contentColor = Color.Black)) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Play", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                    if (topSongs.isNotEmpty()) {
                        item { Text("Top Songs", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp)) }
                        itemsIndexed(topSongs, key = { idx, s -> "art_${s.id}_$idx" }) { idx, s ->
                            DesktopSongRow(
                                index = idx,
                                song = s,
                                isCurrent = s.id == currentSong?.id,
                                isLiked = likedSongs.any { it.id == s.id },
                                isDownloaded = s.id in downloadedIds,
                                isDownloading = s.id in downloadingIds,
                                palette = palette,
                                playlists = playlists,
                                onPlay = { onPlaySongWithQueue(s, topSongs) },
                                onToggleLike = { libraryManager.toggleLike(s) },
                                onToggleDownload = {
                                    if (s.id in downloadedIds) downloadManager.removeDownload(s.id) else downloadManager.downloadSong(s)
                                },
                                onShareSong = { onShareSong(s) },
                                onPlayNext = { onPlayNext(s) },
                                onAddToQueue = { onAddToQueue(s) },
                                onAddToPlaylist = { plId -> libraryManager.addSongToPlaylist(plId, s) },
                                onArtistClick = { openArtist(it) }
                            )
                        }
                    }
                    if (page.albums.isNotEmpty()) {
                        item { Text("Albums & EPs", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp)) }
                        items(page.albums, key = { it.id }) { alb ->
                            DesktopResultRow(
                                title = alb.title,
                                subtitle = listOfNotNull(alb.year.takeIf { it.isNotBlank() }, alb.subtitle.takeIf { it.isNotBlank() }).joinToString(" • "),
                                imageUrl = alb.imageUrl,
                                accent = themeAccent,
                                surfaceColor = palette.surfaceRaised,
                                textColor = palette.textPrimary,
                                subtitleColor = palette.textSecondary,
                                onClick = {
                                    openedArtistPage = null
                                    openCollection(alb.title) { musicRepository.albumSongs(alb.id) }
                                }
                            )
                        }
                    }
                }
            }
            return@Column
        }

        when {
            selectedTab == "Settings" -> {
                DesktopSettingsContent(
                    palette = palette,
                    currentUser = currentUser,
                    downloadManager = downloadManager,
                    onOpenEqualizer = onOpenEqualizer,
                    onOpenDeviceSelector = onOpenDeviceSelector,
                    onOpenAuth = onOpenAuth,
                    onOpenSync = onOpenSync,
                    onToast = onToast
                )
            }

            selectedTab == "Stats" -> {
                DesktopStatsView(
                    currentUser = currentUser,
                    palette = palette,
                    onPlaySong = onPlaySong,
                    onArtistClick = { openArtist(it) }
                )
            }

            selectedTab == "Downloads" || selectedTab == "Downloaded" -> {
                DownloadedSongsView(
                    downloadedSongs = downloadedSongs,
                    likedSongs = likedSongs,
                    currentSong = currentSong,
                    playlists = playlists,
                    palette = palette,
                    onPlaySong = { s ->
                        val idx = downloadedSongs.indexOfFirst { it.id == s.id }.coerceAtLeast(0)
                        onPlaySongWithQueue(s, downloadedSongs.drop(idx) + downloadedSongs.take(idx))
                    },
                    onPlayAll = { onPlayAll(downloadedSongs) },
                    onToggleLike = { libraryManager.toggleLike(it) },
                    onRemoveDownload = { downloadManager.removeDownload(it.id) },
                    onShareSong = onShareSong,
                    onPlayNext = onPlayNext,
                    onAddToQueue = onAddToQueue,
                    onAddToPlaylist = { plId, s -> libraryManager.addSongToPlaylist(plId, s) },
                    onArtistClick = { openArtist(it) }
                )
            }

            selectedTab == "Liked" -> {
                val resolvedLiked = likedSongs.map { s -> downloadManager.getDownloadedFilePath(s.id)?.let { s.copy(audioUrl = it) } ?: s }
                LikedSongsView(
                    likedSongs = resolvedLiked,
                    currentSong = currentSong,
                    playlists = playlists,
                    palette = palette,
                    downloadedIds = downloadedIds,
                    downloadingIds = downloadingIds,
                    onPlaySong = { s ->
                        val idx = resolvedLiked.indexOfFirst { it.id == s.id }.coerceAtLeast(0)
                        onPlaySongWithQueue(s, resolvedLiked.drop(idx) + resolvedLiked.take(idx))
                    },
                    onPlayAll = {
                        val list = if (isOfflineOnly) resolvedLiked.filter { it.id in downloadedIds } else resolvedLiked
                        if (list.isNotEmpty()) onPlayAll(list)
                    },
                    onDownloadAll = { downloadManager.downloadPlaylist(resolvedLiked) },
                    onToggleLike = { libraryManager.toggleLike(it) },
                    onToggleDownload = { s -> if (s.id in downloadedIds) downloadManager.removeDownload(s.id) else downloadManager.downloadSong(s) },
                    onShareSong = onShareSong,
                    onPlayNext = onPlayNext,
                    onAddToQueue = onAddToQueue,
                    onAddToPlaylist = { plId, s -> libraryManager.addSongToPlaylist(plId, s) },
                    onArtistClick = { openArtist(it) }
                )
            }

            selectedTab == "Playlists" -> {
                PlaylistsHubView(
                    playlists = playlists,
                    palette = palette,
                    onSelectPlaylist = { onTabSelected("Playlist_$it") },
                    onOpenImport = onOpenImportPlaylist,
                    onCreatePlaylist = { libraryManager.createPlaylist(it) },
                    onDeletePlaylist = { libraryManager.deletePlaylist(it) }
                )
            }

            selectedTab == "Library" -> {
                LibraryOverviewView(
                    playlists = playlists,
                    likedCount = likedSongs.size,
                    downloadedCount = downloadedSongs.size,
                    recentSongs = DesktopInsightsStore.recentSongs(userId, 8),
                    palette = palette,
                    onSelectPlaylist = onTabSelected,
                    onSelectLiked = { onTabSelected("Liked") },
                    onSelectDownloaded = { onTabSelected("Downloads") },
                    onPlaySong = onPlaySong
                )
            }

            selectedTab.startsWith("Playlist_") -> {
                val plId = selectedTab.removePrefix("Playlist_")
                val playlist = playlists.firstOrNull { it.id == plId }
                val songs = libraryManager.getSongsForPlaylist(plId).map { s ->
                    downloadManager.getDownloadedFilePath(s.id)?.let { s.copy(audioUrl = it) } ?: s
                }
                PlaylistDetailView(
                    playlist = playlist,
                    songs = songs,
                    likedSongs = likedSongs,
                    currentSong = currentSong,
                    playlists = playlists,
                    palette = palette,
                    downloadedIds = downloadedIds,
                    downloadingIds = downloadingIds,
                    onPlaySong = { s ->
                        val idx = songs.indexOfFirst { it.id == s.id }.coerceAtLeast(0)
                        onPlaySongWithQueue(s, songs.drop(idx) + songs.take(idx))
                    },
                    onPlayAll = { if (songs.isNotEmpty()) onPlayAll(songs) },
                    onShufflePlay = { if (songs.isNotEmpty()) onShufflePlay(songs) },
                    onDownloadPlaylist = { downloadManager.downloadPlaylist(songs) },
                    onRemovePlaylistDownloads = { downloadManager.removePlaylistDownloads(songs) },
                    onRenamePlaylist = { id, n -> libraryManager.renamePlaylist(id, n) },
                    onDeletePlaylist = { id -> libraryManager.deletePlaylist(id); onTabSelected("Home") },
                    onReorder = { id, ordered -> libraryManager.reorderSongs(id, ordered) },
                    onMoveUp = { id, sid -> libraryManager.moveSongUp(id, sid) },
                    onMoveDown = { id, sid -> libraryManager.moveSongDown(id, sid) },
                    onRemoveFromPlaylist = { id, sid -> libraryManager.removeSongFromPlaylist(id, sid) },
                    onToggleLike = { libraryManager.toggleLike(it) },
                    onToggleDownload = { s -> if (s.id in downloadedIds) downloadManager.removeDownload(s.id) else downloadManager.downloadSong(s) },
                    onShareSong = onShareSong,
                    onPlayNext = onPlayNext,
                    onAddToQueue = onAddToQueue,
                    onAddToPlaylist = { pid, s -> libraryManager.addSongToPlaylist(pid, s) },
                    onArtistClick = { openArtist(it) }
                )
            }

            // Home & Search views
            else -> {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    items(categories) { category ->
                        val sel = category == selectedCategory
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(if (sel) themeAccent else palette.surfaceRaised)
                                .border(1.dp, if (sel) themeAccent else palette.outline, RoundedCornerShape(18.dp))
                                .clickable { selectedCategory = category }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = category,
                                color = if (sel) Color.Black else palette.textPrimary,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 110.dp)
                ) {
                    if (selectedTab == "Home" && searchQuery.isBlank() && selectedCategory == "All") {
                        item {
                            HomeHeroBanner(
                                palette = palette,
                                onPlayMix = {
                                    if (displayedSongs.isNotEmpty()) onPlaySongWithQueue(displayedSongs.first(), displayedSongs)
                                },
                                onShuffleMix = {
                                    if (displayedSongs.isNotEmpty()) onShufflePlay(displayedSongs)
                                }
                            )
                        }

                        val mixes = (dailyMixes + suggestedMixes).distinctBy { it.id }
                        if (mixes.isNotEmpty()) {
                            item {
                                Text("Made For You", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                Spacer(Modifier.height(8.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    items(mixes, key = { it.id }) { mix ->
                                        Card(
                                            onClick = {
                                                openCollection(mix.title) {
                                                    val allPlSongs = playlists.flatMap { libraryManager.getSongsForPlaylist(it.id) }
                                                    DesktopInsightsStore.mixSongs(mix.id, userId, likedSongs, allPlSongs)
                                                }
                                            },
                                            colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.width(178.dp)
                                        ) {
                                            Column(Modifier.padding(12.dp)) {
                                                Box(Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(8.dp)).background(palette.surface), contentAlignment = Alignment.Center) {
                                                    if (mix.imageUrl.isNotBlank()) {
                                                        AsyncImage(model = mix.imageUrl, contentDescription = mix.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                                    } else {
                                                        Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = themeAccent, modifier = Modifier.size(34.dp))
                                                    }
                                                }
                                                Spacer(Modifier.height(8.dp))
                                                Text(mix.title, color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(mix.subtitle, color = palette.textSecondary, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Text("Popular Artists", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Spacer(Modifier.height(8.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                items(popularArtists) { artist ->
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier
                                            .width(86.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { openArtist(artist.name) }
                                            .padding(vertical = 4.dp)
                                    ) {
                                        AsyncImage(
                                            model = artist.imageUrl,
                                            contentDescription = artist.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.size(72.dp).clip(CircleShape).border(2.dp, Color(artist.borderColorHex), CircleShape)
                                        )
                                        Spacer(Modifier.height(6.dp))
                                        Text(artist.name, color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                                    }
                                }
                            }
                        }
                    }

                    if (openedCollection != null) {
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { openedCollection = null; searchQuery = searchQuery.trim() }) {
                                    Text("← Back", color = themeAccent, fontWeight = FontWeight.Bold)
                                }
                                Text(openedCollection!!, color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                Spacer(Modifier.weight(1f))
                                if (displayedSongs.isNotEmpty()) {
                                    Button(onClick = { onPlayAll(displayedSongs) }, colors = ButtonDefaults.buttonColors(containerColor = themeAccent, contentColor = Color.Black)) {
                                        Text("Play All", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    if (searchQuery.isNotBlank() && openedCollection == null) {
                        if (selectedCategory == "Artists" && artistResults.isNotEmpty()) {
                            items(artistResults, key = { "ar_${it.id}" }) { ar ->
                                DesktopResultRow(
                                    title = ar.name,
                                    subtitle = "Artist",
                                    imageUrl = ar.imageUrl,
                                    accent = themeAccent,
                                    circle = true,
                                    surfaceColor = palette.surfaceRaised,
                                    textColor = palette.textPrimary,
                                    subtitleColor = palette.textSecondary,
                                    onClick = { openArtist(ar.name, ar.id) }
                                )
                            }
                        }
                        if (selectedCategory == "Albums" && albumResults.isNotEmpty()) {
                            items(albumResults, key = { "al_${it.id}" }) { alb ->
                                DesktopResultRow(
                                    title = alb.title,
                                    subtitle = listOfNotNull(alb.subtitle.takeIf { it.isNotBlank() }, alb.year.takeIf { it.isNotBlank() }).joinToString(" • "),
                                    imageUrl = alb.imageUrl,
                                    accent = themeAccent,
                                    surfaceColor = palette.surfaceRaised,
                                    textColor = palette.textPrimary,
                                    subtitleColor = palette.textSecondary,
                                    onClick = { openCollection(alb.title) { musicRepository.albumSongs(alb.id) } }
                                )
                            }
                        }
                        if (selectedCategory == "Playlists" && playlistResults.isNotEmpty()) {
                            items(playlistResults, key = { "pl_${it.id}" }) { pl ->
                                DesktopResultRow(
                                    title = pl.title,
                                    subtitle = pl.subtitle.ifBlank { "Playlist" },
                                    imageUrl = pl.imageUrl,
                                    accent = themeAccent,
                                    surfaceColor = palette.surfaceRaised,
                                    textColor = palette.textPrimary,
                                    subtitleColor = palette.textSecondary,
                                    onClick = { openCollection(pl.title) { musicRepository.playlistSongs(pl.id) } }
                                )
                            }
                        }
                        if ((selectedCategory == "All" || selectedCategory == "Podcasts & Shows") && showResults.isNotEmpty()) {
                            val list = if (openedShow != null) listOf(openedShow!!) else showResults.take(if (selectedCategory == "All") 3 else 15)
                            items(list, key = { "sh_${it.id}" }) { show ->
                                DesktopResultRow(
                                    title = show.title,
                                    subtitle = show.subtitle.ifBlank { show.author },
                                    imageUrl = show.imageUrl,
                                    accent = themeAccent,
                                    circle = show.isYouTube,
                                    following = followedShows.any { it.id == show.id },
                                    surfaceColor = palette.surfaceRaised,
                                    textColor = palette.textPrimary,
                                    subtitleColor = palette.textSecondary,
                                    onToggleFollow = { DesktopShowFollows.toggle(show.toFollowed()) },
                                    onClick = { openedShow = show; selectedCategory = "Podcasts & Shows" }
                                )
                            }
                        }
                    }

                    if (selectedCategory == "Genres & Moods" && moodResults.isNotEmpty() && openedCollection == null) {
                        items(moodResults, key = { "ch_${it.id}" }) { ch ->
                            DesktopResultRow(
                                title = ch.title,
                                subtitle = "Mood / Genre Channel",
                                imageUrl = ch.imageUrl,
                                accent = themeAccent,
                                surfaceColor = palette.surfaceRaised,
                                textColor = palette.textPrimary,
                                subtitleColor = palette.textSecondary,
                                onClick = {
                                    openCollection(ch.title) {
                                        musicRepository.channelPlaylists(ch.id).firstOrNull()?.let { musicRepository.playlistSongs(it.id) }.orEmpty()
                                    }
                                }
                            )
                        }
                    }

                    if (displayedSongs.isNotEmpty()) {
                        item {
                            val heading = when {
                                openedCollection != null -> "Tracks"
                                searchQuery.isNotBlank() -> "Songs matching \"$searchQuery\""
                                isOfflineOnly -> "Offline Ready"
                                else -> "Trending & Quick Picks"
                            }
                            Text(heading, color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        }
                        itemsIndexed(displayedSongs, key = { idx, s -> "disp_${s.id}_$idx" }) { idx, song ->
                            DesktopSongRow(
                                index = idx,
                                song = song,
                                isCurrent = song.id == currentSong?.id,
                                isLiked = likedSongs.any { it.id == song.id },
                                isDownloaded = song.id in downloadedIds,
                                isDownloading = song.id in downloadingIds,
                                palette = palette,
                                playlists = playlists,
                                onPlay = { onPlaySongWithQueue(song, displayedSongs) },
                                onToggleLike = { libraryManager.toggleLike(song) },
                                onToggleDownload = {
                                    if (song.id in downloadedIds) downloadManager.removeDownload(song.id) else downloadManager.downloadSong(song)
                                },
                                onShareSong = { onShareSong(song) },
                                onPlayNext = { onPlayNext(song) },
                                onAddToQueue = { onAddToQueue(song) },
                                onAddToPlaylist = { pid -> libraryManager.addSongToPlaylist(pid, song) },
                                onArtistClick = { openArtist(it) }
                            )
                        }
                    } else if (isLoading) {
                        item {
                            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = themeAccent)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeHeroBanner(palette: RivaraDesktopPalette, onPlayMix: () -> Unit, onShuffleMix: () -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.horizontalGradient(listOf(palette.surface, palette.accent.copy(alpha = 0.25f), palette.surfaceRaised)))
                .border(1.dp, palette.outline, RoundedCornerShape(18.dp))
                .padding(22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text("RIVARA DESKTOP • STUDIO AUDIO", color = palette.accent, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                Spacer(Modifier.height(6.dp))
                Text("Vibe, Stream & Transcend", color = palette.textPrimary, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Black))
                Spacer(Modifier.height(4.dp))
                Text("Gapless in-process FFmpeg • Cinematic DSP • Live cloud sync", color = palette.textSecondary, fontSize = 12.5.sp)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onPlayMix, colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Play Mix", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = onShuffleMix, border = androidx.compose.foundation.BorderStroke(1.dp, palette.outline)) {
                        Icon(Icons.Default.Shuffle, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Shuffle", color = palette.textPrimary)
                    }
                }
            }
            Image(
                painter = painterResource("assets/rivara_launcher_icon.png"),
                contentDescription = "Rivara",
                modifier = Modifier.size(86.dp).clip(RoundedCornerShape(16.dp))
            )
        }
    }
}

@Composable
private fun LibraryOverviewView(
    playlists: List<DesktopPlaylist>,
    likedCount: Int,
    downloadedCount: Int,
    recentSongs: List<DesktopSong>,
    palette: RivaraDesktopPalette,
    onSelectPlaylist: (String) -> Unit,
    onSelectLiked: () -> Unit,
    onSelectDownloaded: () -> Unit,
    onPlaySong: (DesktopSong) -> Unit
) {
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 110.dp)) {
        item { Text("Your Library", color = palette.textPrimary, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)) }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Card(
                    onClick = onSelectLiked,
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2E1B5B)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(110.dp)
                ) {
                    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
                        Icon(Icons.Default.Favorite, contentDescription = null, tint = palette.liked, modifier = Modifier.size(26.dp))
                        Column {
                            Text("Liked Songs", color = Color.White, fontWeight = FontWeight.Bold)
                            Text("$likedCount tracks", color = Color.LightGray, fontSize = 12.sp)
                        }
                    }
                }
                Card(
                    onClick = onSelectDownloaded,
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF143D59)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(110.dp)
                ) {
                    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
                        Icon(Icons.Default.ArrowCircleDown, contentDescription = null, tint = palette.accent, modifier = Modifier.size(26.dp))
                        Column {
                            Text("Downloaded", color = Color.White, fontWeight = FontWeight.Bold)
                            Text("$downloadedCount tracks offline", color = Color.LightGray, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        item { Text("Playlists", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
        items(playlists, key = { it.id }) { pl ->
            Card(onClick = { onSelectPlaylist("Playlist_${pl.id}") }, colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = palette.accent)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(pl.name, color = palette.textPrimary, fontWeight = FontWeight.SemiBold)
                        Text("${pl.songCount} songs", color = palette.textSecondary, fontSize = 12.sp)
                    }
                    Icon(Icons.Default.ChevronRight, contentDescription = null, tint = palette.textMuted)
                }
            }
        }
        if (recentSongs.isNotEmpty()) {
            item { Text("Recently Played", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
            items(recentSongs, key = { "rec_${it.id}" }) { s ->
                Card(onClick = { onPlaySong(s) }, colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.History, contentDescription = null, tint = palette.textSecondary)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(s.title, color = palette.textPrimary, fontWeight = FontWeight.Medium, maxLines = 1)
                            Text(s.artist, color = palette.textSecondary, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistsHubView(
    playlists: List<DesktopPlaylist>,
    palette: RivaraDesktopPalette,
    onSelectPlaylist: (String) -> Unit,
    onOpenImport: () -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onDeletePlaylist: (String) -> Unit
) {
    var quickName by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 110.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Playlists (${playlists.size})", color = palette.textPrimary, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                Button(onClick = onOpenImport, colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)) {
                    Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import Playlist", fontWeight = FontWeight.Bold)
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = quickName, onValueChange = { quickName = it }, placeholder = { Text("Create new playlist...") }, singleLine = true, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(10.dp))
                Button(
                    onClick = { if (quickName.isNotBlank()) { onCreatePlaylist(quickName.trim()); quickName = "" } },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
                ) { Text("Create", fontWeight = FontWeight.Bold) }
            }
        }
        items(playlists, key = { it.id }) { pl ->
            Card(onClick = { onSelectPlaylist(pl.id) }, colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).clip(RoundedCornerShape(8.dp)).background(palette.accent.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = palette.accent)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(pl.name, color = palette.textPrimary, fontWeight = FontWeight.Bold)
                        Text("${pl.songCount} tracks • ${pl.creator}", color = palette.textSecondary, fontSize = 12.sp)
                    }
                    IconButton(onClick = { onDeletePlaylist(pl.id) }) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = palette.error)
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadedSongsView(
    downloadedSongs: List<DesktopSong>,
    likedSongs: List<DesktopSong>,
    currentSong: DesktopSong?,
    playlists: List<DesktopPlaylist>,
    palette: RivaraDesktopPalette,
    onPlaySong: (DesktopSong) -> Unit,
    onPlayAll: () -> Unit,
    onToggleLike: (DesktopSong) -> Unit,
    onRemoveDownload: (DesktopSong) -> Unit,
    onShareSong: (DesktopSong) -> Unit,
    onPlayNext: (DesktopSong) -> Unit,
    onAddToQueue: (DesktopSong) -> Unit,
    onAddToPlaylist: (String, DesktopSong) -> Unit,
    onArtistClick: (String) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Brush.horizontalGradient(listOf(Color(0xFF0083B0), Color(0xFF00B4DB)))).padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.ArrowCircleDown, contentDescription = null, tint = Color.White, modifier = Modifier.size(42.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Downloads & Local Files", color = Color.White, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                Text("${downloadedSongs.size} offline tracks", color = Color.White.copy(alpha = 0.9f), fontSize = 12.5.sp)
            }
            if (downloadedSongs.isNotEmpty()) {
                Button(onClick = onPlayAll, colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Text("Play All", fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        if (downloadedSongs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No offline tracks yet. Download any song or drag & drop local audio files into the window!", color = palette.textMuted)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(bottom = 110.dp)) {
                itemsIndexed(downloadedSongs, key = { idx, s -> "dl_${s.id}_$idx" }) { idx, song ->
                    DesktopSongRow(
                        index = idx, song = song, isCurrent = song.id == currentSong?.id,
                        isLiked = likedSongs.any { it.id == song.id }, isDownloaded = true, isDownloading = false,
                        palette = palette, playlists = playlists,
                        onPlay = { onPlaySong(song) }, onToggleLike = { onToggleLike(song) },
                        onToggleDownload = { onRemoveDownload(song) }, onShareSong = { onShareSong(song) },
                        onPlayNext = { onPlayNext(song) }, onAddToQueue = { onAddToQueue(song) },
                        onAddToPlaylist = { pid -> onAddToPlaylist(pid, song) }, onArtistClick = onArtistClick
                    )
                }
            }
        }
    }
}

@Composable
private fun LikedSongsView(
    likedSongs: List<DesktopSong>,
    currentSong: DesktopSong?,
    playlists: List<DesktopPlaylist>,
    palette: RivaraDesktopPalette,
    downloadedIds: Set<String>,
    downloadingIds: Set<String>,
    onPlaySong: (DesktopSong) -> Unit,
    onPlayAll: () -> Unit,
    onDownloadAll: () -> Unit,
    onToggleLike: (DesktopSong) -> Unit,
    onToggleDownload: (DesktopSong) -> Unit,
    onShareSong: (DesktopSong) -> Unit,
    onPlayNext: (DesktopSong) -> Unit,
    onAddToQueue: (DesktopSong) -> Unit,
    onAddToPlaylist: (String, DesktopSong) -> Unit,
    onArtistClick: (String) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Brush.horizontalGradient(listOf(Color(0xFF450AF5), palette.accent))).padding(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Favorite, contentDescription = null, tint = Color.White, modifier = Modifier.size(40.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Liked Songs", color = Color.White, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                Text("${likedSongs.size} saved tracks", color = Color.White.copy(alpha = 0.9f), fontSize = 12.5.sp)
            }
            if (likedSongs.isNotEmpty()) {
                OutlinedButton(onClick = onDownloadAll, border = androidx.compose.foundation.BorderStroke(1.dp, Color.White)) {
                    Text("Download All", color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.width(10.dp))
                Button(onClick = onPlayAll, colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black)) {
                    Text("Play All", fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(bottom = 110.dp)) {
            itemsIndexed(likedSongs, key = { idx, s -> "lk_${s.id}_$idx" }) { idx, song ->
                DesktopSongRow(
                    index = idx, song = song, isCurrent = song.id == currentSong?.id,
                    isLiked = true, isDownloaded = song.id in downloadedIds, isDownloading = song.id in downloadingIds,
                    palette = palette, playlists = playlists,
                    onPlay = { onPlaySong(song) }, onToggleLike = { onToggleLike(song) },
                    onToggleDownload = { onToggleDownload(song) }, onShareSong = { onShareSong(song) },
                    onPlayNext = { onPlayNext(song) }, onAddToQueue = { onAddToQueue(song) },
                    onAddToPlaylist = { pid -> onAddToPlaylist(pid, song) }, onArtistClick = onArtistClick
                )
            }
        }
    }
}

@Composable
private fun PlaylistDetailView(
    playlist: DesktopPlaylist?,
    songs: List<DesktopSong>,
    likedSongs: List<DesktopSong>,
    currentSong: DesktopSong?,
    playlists: List<DesktopPlaylist>,
    palette: RivaraDesktopPalette,
    downloadedIds: Set<String>,
    downloadingIds: Set<String>,
    onPlaySong: (DesktopSong) -> Unit,
    onPlayAll: () -> Unit,
    onShufflePlay: () -> Unit,
    onDownloadPlaylist: () -> Unit,
    onRemovePlaylistDownloads: () -> Unit,
    onRenamePlaylist: (String, String) -> Unit,
    onDeletePlaylist: (String) -> Unit,
    onReorder: (String, List<DesktopSong>) -> Unit,
    onMoveUp: (String, String) -> Unit,
    onMoveDown: (String, String) -> Unit,
    onRemoveFromPlaylist: (String, String) -> Unit,
    onToggleLike: (DesktopSong) -> Unit,
    onToggleDownload: (DesktopSong) -> Unit,
    onShareSong: (DesktopSong) -> Unit,
    onPlayNext: (DesktopSong) -> Unit,
    onAddToQueue: (DesktopSong) -> Unit,
    onAddToPlaylist: (String, DesktopSong) -> Unit,
    onArtistClick: (String) -> Unit
) {
    var showRename by remember { mutableStateOf(false) }
    var renameText by remember(playlist?.id) { mutableStateOf(playlist?.name.orEmpty()) }
    val allDownloaded = songs.isNotEmpty() && songs.all { it.id in downloadedIds }

    if (showRename && playlist != null) {
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("Rename Playlist", color = palette.textPrimary) },
            text = { OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true) },
            confirmButton = {
                Button(onClick = { if (renameText.isNotBlank()) onRenamePlaylist(playlist.id, renameText.trim()); showRename = false }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("Cancel") } },
            containerColor = palette.surface
        )
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(palette.surfaceRaised).padding(18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(palette.accent), contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = Color.Black, modifier = Modifier.size(32.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(playlist?.name ?: "Playlist", color = palette.textPrimary, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold))
                Text("${songs.size} tracks", color = palette.textSecondary, fontSize = 12.5.sp)
            }
            if (songs.isNotEmpty()) {
                IconButton(onClick = { if (allDownloaded) onRemovePlaylistDownloads() else onDownloadPlaylist() }) {
                    Icon(if (allDownloaded) Icons.Default.CheckCircle else Icons.Default.ArrowCircleDown, contentDescription = "Download", tint = if (allDownloaded) palette.accent else palette.textPrimary)
                }
                IconButton(onClick = onShufflePlay) { Icon(Icons.Default.Shuffle, contentDescription = "Shuffle", tint = palette.accent) }
                Button(onClick = onPlayAll, colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)) {
                    Text("Play", fontWeight = FontWeight.Bold)
                }
            }
            if (playlist != null) {
                IconButton(onClick = { renameText = playlist.name; showRename = true }) { Icon(Icons.Default.Edit, contentDescription = "Rename", tint = palette.textSecondary) }
                IconButton(onClick = { onDeletePlaylist(playlist.id) }) { Icon(Icons.Default.Delete, contentDescription = "Delete", tint = palette.error) }
            }
        }
        Spacer(Modifier.height(14.dp))
        val listState = rememberLazyListState()
        val keyed = remember(songs) {
            val seen = mutableMapOf<String, Int>()
            songs.map { s -> val n = seen.getOrDefault(s.id, 0); seen[s.id] = n + 1; "${s.id}#$n" to s }
        }
        var ordered by remember(keyed) { mutableStateOf(keyed) }
        val reorderState = rememberReorderableLazyListState(listState) { from, to ->
            val a = ordered.indexOfFirst { it.first == from.key }
            val b = ordered.indexOfFirst { it.first == to.key }
            if (a >= 0 && b >= 0) ordered = ordered.toMutableList().apply { add(b, removeAt(a)) }
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(bottom = 110.dp)) {
            itemsIndexed(ordered, key = { _, e -> e.first }) { idx, entry ->
                val song = entry.second
                ReorderableItem(reorderState, key = entry.first, enabled = playlist != null) {
                    Box(Modifier.then(if (playlist != null) Modifier.draggableHandle(onDragStopped = { onReorder(playlist.id, ordered.map { it.second }) }) else Modifier)) {
                        DesktopSongRow(
                            index = idx, song = song, isCurrent = song.id == currentSong?.id,
                            isLiked = likedSongs.any { it.id == song.id },
                            isDownloaded = song.id in downloadedIds, isDownloading = song.id in downloadingIds,
                            palette = palette, playlists = playlists,
                            onPlay = { onPlaySong(song) }, onToggleLike = { onToggleLike(song) },
                            onToggleDownload = { onToggleDownload(song) }, onShareSong = { onShareSong(song) },
                            onPlayNext = { onPlayNext(song) }, onAddToQueue = { onAddToQueue(song) },
                            onAddToPlaylist = { pid -> onAddToPlaylist(pid, song) },
                            onArtistClick = onArtistClick,
                            onMoveUp = if (playlist != null && idx > 0) { { onMoveUp(playlist.id, song.id) } } else null,
                            onMoveDown = if (playlist != null && idx < songs.size - 1) { { onMoveDown(playlist.id, song.id) } } else null,
                            onRemoveFromPlaylist = if (playlist != null) { { onRemoveFromPlaylist(playlist.id, song.id) } } else null
                        )
                    }
                }
            }
        }
    }
}
