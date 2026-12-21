package com.example.musicapp.ui.library

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.example.musicapp.data.artist.ArtistFollowManager
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.sync.DeviceSyncManager
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.theme.AppThemeHelper
import com.example.musicapp.ui.main.MainScreenViewModel
import com.example.musicapp.ui.navigation.Screen
import kotlinx.coroutines.launch

data class LibraryItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val imageUrl: String,
    val isArtist: Boolean = false,
    val isPinned: Boolean = false,
    val isDownloaded: Boolean = false,
    val isSpecialIcon: Boolean = false,
    /** Set for a followed podcast or YouTube channel. */
    val showId: String? = null,
    val specialIconColor: Color = Color.Transparent,
    val timestampMs: Long = System.currentTimeMillis()
)

@Composable
fun LibraryScreen(
    onOpenDrawer: () -> Unit,
    onNavigate: (Screen) -> Unit,
    viewModel: MainScreenViewModel? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val settingsManager = remember { SettingsManager.getInstance(context) }
    val appTheme by settingsManager.appTheme.collectAsStateWithLifecycle()
    val themeAccent = remember(appTheme) { AppThemeHelper.getThemeAccent(appTheme) }
    val userManager = remember { UserManager.getInstance(context) }
    val playlistManager = remember { PlaylistManager.getInstance(context) }
    val downloadManager = remember { MusicDownloadManager.getInstance(context) }
    val followManager = remember { ArtistFollowManager.getInstance(context) }

    val currentUser by userManager.currentUser.collectAsStateWithLifecycle()
    val likedSongs by playlistManager.likedSongs.collectAsStateWithLifecycle()
    val userPlaylists by playlistManager.playlists.collectAsStateWithLifecycle()
    val downloadedSongs by downloadManager.downloadedSongs.collectAsStateWithLifecycle()
    val followedArtists by followManager.followedArtists.collectAsStateWithLifecycle()
    val followedShows by remember { com.example.musicapp.data.shows.ShowFollowManager.getInstance(context) }.shows.collectAsStateWithLifecycle()

    var selectedFilter by remember { mutableStateOf<String?>(null) }
    val filters = remember { listOf("Playlists", "Shows", "Artists", "Downloaded") }

    var currentSort by remember { mutableStateOf(LibrarySortOption.RECENTS) }
    var isGridView by remember { mutableStateOf(false) }
    var isSearchActive by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    // Sheets & Dialogs
    var showSortSheet by remember { mutableStateOf(false) }
    var showCreateSheet by remember { mutableStateOf(false) }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var showSpotifyImportDialog by remember { mutableStateOf(false) }
    var importLikedSongsMode by remember { mutableStateOf(false) }
    var addToLikedSongs by remember { mutableStateOf(true) }
    var alsoSavePlaylistCopy by remember { mutableStateOf(false) }
    var spotifyPlaylistUrl by remember { mutableStateOf("") }
    var pickedFileName by remember { mutableStateOf<String?>(null) }
    var pickedFileContent by remember { mutableStateOf<String?>(null) }
    var showPkceSection by remember { mutableStateOf(false) }
    var spotifyClientId by remember { mutableStateOf(com.example.musicapp.data.playlist.SpotifyLikedSongsAuth.savedClientId(context)) }
    var spotifyImportError by remember { mutableStateOf<String?>(null) }
    val pkceError by com.example.musicapp.data.playlist.SpotifyLikedSongsAuth.authError.collectAsStateWithLifecycle()
    val importState by com.example.musicapp.data.playlist.PlaylistImportManager.state.collectAsStateWithLifecycle()
    val spotifyImporting = importState is com.example.musicapp.data.playlist.PlaylistImportState.Running

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                val text = com.example.musicapp.data.playlist.SpotifyPlaylistImporter.readUriText(context, uri)
                require(text.isNotBlank()) { "That file was empty." }
                var displayName = uri.lastPathSegment ?: "export_file"
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) displayName = c.getString(0) ?: displayName
                }
                pickedFileName = displayName
                pickedFileContent = text
                spotifyImportError = null
            }.onFailure { e ->
                spotifyImportError = e.message ?: "Could not read that file."
            }
        }
    }

    LaunchedEffect(pkceError) {
        if (!pkceError.isNullOrBlank()) {
            spotifyImportError = pkceError
            showSpotifyImportDialog = true
            com.example.musicapp.data.playlist.SpotifyLikedSongsAuth.clearError()
        }
    }

    // The import runs in the background; react to its result whenever this screen is showing.
    LaunchedEffect(importState) {
        when (val state = importState) {
            is com.example.musicapp.data.playlist.PlaylistImportState.Done -> {
                val pl = state.playlist
                showSpotifyImportDialog = false
                pickedFileName = null
                pickedFileContent = null
                com.example.musicapp.data.playlist.PlaylistImportManager.acknowledge()
                if (state.importedIntoLiked) {
                    onNavigate(Screen.Playlist("liked", "Liked Songs", pl.coverUrl, "Playlist • ${pl.songs.size} songs • ${currentUser.name}"))
                } else {
                    onNavigate(Screen.Playlist(pl.id, pl.name, pl.coverUrl, "Imported Playlist • ${pl.creator}"))
                }
            }
            is com.example.musicapp.data.playlist.PlaylistImportState.Failed -> {
                spotifyImportError = state.message
                showSpotifyImportDialog = true
                com.example.musicapp.data.playlist.PlaylistImportManager.acknowledge()
            }
            else -> Unit
        }
    }
    var showAddArtistsSheet by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    var pendingLibraryDelete by remember { mutableStateOf<Pair<LibraryItem, Boolean>?>(null) }
    var isSyncingWithMac by remember { mutableStateOf(false) }
    var showMacPairingDialog by remember { mutableStateOf(false) }

    LaunchedEffect(currentUser.id) {
        // No-op unless this account has paired a Mac.
        if (!currentUser.isGuest) DeviceSyncManager.triggerSilentSync(context)
    }

    val avatarColor = remember(currentUser.avatarColorHex) {
        try {
            Color(android.graphics.Color.parseColor(currentUser.avatarColorHex))
        } catch (e: Exception) {
            Color(0xFFFF5722)
        }
    }

    // Build complete list of items purely based on user's content and preferences
    val dynamicItems = remember(likedSongs, userPlaylists, downloadedSongs, followedArtists, followedShows, selectedFilter, currentSort, searchQuery, currentUser) {
        val list = mutableListOf<LibraryItem>()

        if (selectedFilter == "Downloaded") {
            downloadedSongs.forEach { dt ->
                val mb = String.format("%.1f MB", dt.sizeBytes / (1024.0 * 1024.0))
                list.add(
                    LibraryItem(
                        id = dt.videoId,
                        title = dt.title,
                        subtitle = "Downloaded • $mb • ${dt.artist}",
                        imageUrl = dt.albumArtUrl,
                        isDownloaded = true,
                        timestampMs = dt.downloadedAtMs
                    )
                )
            }
        } else {
            // Pinned Liked Songs
            list.add(
                LibraryItem(
                    id = "liked",
                    title = "Liked Songs",
                    subtitle = "Playlist • ${likedSongs.size} songs • ${currentUser.name}",
                    imageUrl = "",
                    isPinned = true,
                    isDownloaded = likedSongs.isNotEmpty(),
                    isSpecialIcon = true,
                    specialIconColor = Color(0xFF00D2FF),
                    timestampMs = Long.MAX_VALUE
                )
            )

            // User Playlists
            userPlaylists.forEach { pl ->
                val plCover = pl.coverUrl.ifBlank { pl.songs.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty() }
                list.add(
                    LibraryItem(
                        id = pl.id,
                        title = pl.name,
                        subtitle = "Playlist • ${pl.songs.size} songs • ${pl.creator}",
                        imageUrl = plCover,
                        isDownloaded = pl.songs.any { downloadManager.isDownloaded(it.videoId) },
                        timestampMs = pl.createdAtMs
                    )
                )
            }

            // Followed shows (podcasts and YouTube channels)
            followedShows.forEach { show ->
                list.add(
                    LibraryItem(
                        id = show.id,
                        title = show.title,
                        subtitle = if (show.id.startsWith("yt:")) "Show • YouTube channel" else "Podcast • ${show.author}",
                        imageUrl = show.imageUrl,
                        showId = show.id,
                        timestampMs = show.followedAtMs
                    )
                )
            }

            // Followed and user-selected interest artists
            val allArtistNames = (followedArtists.map { it.replaceFirstChar { c -> c.uppercase() } } + currentUser.selectedArtists).distinct()
            allArtistNames.forEach { artistName ->
                list.add(
                    LibraryItem(
                        id = "artist_" + artistName.lowercase().replace(" ", "_"),
                        title = artistName,
                        subtitle = "Artist",
                        imageUrl = "",
                        isArtist = true,
                        timestampMs = System.currentTimeMillis()
                    )
                )
            }
        }

        // Apply Category Filter
        val filtered = when (selectedFilter) {
            "Playlists" -> list.filter { !it.isArtist && it.showId == null }
            "Shows" -> list.filter { it.showId != null }
            "Artists" -> list.filter { it.isArtist }
            else -> list
        }

        // Apply Search Query
        val searched = if (searchQuery.isNotBlank()) {
            filtered.filter {
                it.title.contains(searchQuery, ignoreCase = true) ||
                it.subtitle.contains(searchQuery, ignoreCase = true)
            }
        } else filtered

        // Apply Sorting
        val pinned = searched.filter { it.isPinned }
        val unpinned = searched.filter { !it.isPinned }

        val sortedUnpinned = when (currentSort) {
            LibrarySortOption.RECENTS -> unpinned
            LibrarySortOption.RECENTLY_ADDED -> unpinned.sortedByDescending { it.timestampMs }
            LibrarySortOption.ALPHABETICAL -> unpinned.sortedBy { it.title.lowercase() }
            LibrarySortOption.CREATOR -> unpinned.sortedBy { it.subtitle.lowercase() }
        }

        pinned + sortedUnpinned
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .statusBarsPadding()
        ) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(avatarColor)
                            .clickable { onOpenDrawer() },
                        contentAlignment = Alignment.Center
                    ) {
                        com.example.musicapp.ui.components.AvatarContent(currentUser, 18.sp)
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(
                        text = "Your Library",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { showMacPairingDialog = true },
                        enabled = !currentUser.isGuest && !isSyncingWithMac
                    ) {
                        if (isSyncingWithMac) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = themeAccent, strokeWidth = 2.dp)
                        } else {
                            Icon(
                                imageVector = Icons.Default.Sync,
                                contentDescription = "Your library on all devices",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    IconButton(onClick = { isSearchActive = !isSearchActive }) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search",
                            tint = if (isSearchActive) themeAccent else Color.White,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    IconButton(onClick = { showCreateSheet = true }, enabled = !currentUser.isGuest) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Create",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            }

            // In-Library Search Input
            AnimatedVisibility(visible = isSearchActive) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Find in Your Library", color = Color(0xFFA0A0A0)) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear", tint = Color.White)
                            }
                        }
                    },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = themeAccent,
                        unfocusedBorderColor = Color(0xFF2E384D),
                        focusedContainerColor = Color(0xFF161F2E),
                        unfocusedContainerColor = Color(0xFF161F2E)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                )
            }

            // Horizontal Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                filters.forEach { filter ->
                    val isSelected = selectedFilter == filter
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (isSelected) themeAccent else Color(0xFF161F2E))
                            .clickable {
                                selectedFilter = if (isSelected) null else filter
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = filter,
                            color = if (isSelected) Color.Black else Color.White,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        )
                    }
                }
            }

            // Sort & View Layout Mode Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { showSortSheet = true }
                ) {
                    Icon(
                        imageVector = Icons.Default.SwapVert,
                        contentDescription = "Sort",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (selectedFilter == "Downloaded") "Downloaded to this phone" else currentSort.displayName,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }

                IconButton(
                    onClick = { isGridView = !isGridView },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = if (isGridView) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                        contentDescription = "Toggle View",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            // Main Content: Grid vs List
            if (isGridView) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 120.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    itemsIndexed(dynamicItems, key = { index, item -> "${item.id}-$index" }) { _, item ->
                        val isOwnedPlaylist = userPlaylists.any { it.id == item.id }
                        val canDelete = selectedFilter == "Downloaded" || isOwnedPlaylist
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    handleItemClick(item, selectedFilter, downloadedSongs, viewModel, onNavigate)
                                }
                        ) {
                            Box(modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
                                if (item.isSpecialIcon) {
                                    Box(
                                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).background(item.specialIconColor),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (item.id == "liked") {
                                            Text("♥", color = Color.White, fontSize = 36.sp)
                                        } else {
                                            Icon(Icons.Default.Bookmark, contentDescription = null, tint = themeAccent, modifier = Modifier.size(36.dp))
                                        }
                                    }
                                } else if (item.isArtist) {
                                    com.example.musicapp.ui.components.TrackArtwork(
                                        model = com.example.musicapp.ui.components.rememberArtistImage(item.title),
                                        contentDescription = item.title,
                                        modifier = Modifier.fillMaxSize().clip(CircleShape)
                                    )
                                } else if (item.imageUrl.isBlank()) {
                                    Box(
                                        modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp))
                                            .background(Brush.linearGradient(listOf(Color(0xFF174C5A), Color(0xFF27214F)))),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(38.dp))
                                    }
                                } else {
                                    com.example.musicapp.ui.components.TrackArtwork(
                                        model = item.imageUrl,
                                        contentDescription = item.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize().clip(if (item.isArtist) CircleShape else RoundedCornerShape(8.dp))
                                    )
                                }
                                if (canDelete) {
                                    IconButton(
                                        onClick = { pendingLibraryDelete = item to (selectedFilter == "Downloaded") },
                                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(38.dp)
                                            .clip(CircleShape).background(Color(0xC9000000))
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.DeleteOutline,
                                            contentDescription = if (selectedFilter == "Downloaded") "Delete download" else "Delete playlist",
                                            tint = Color(0xFFFF8A9A),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = item.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA0A0A0),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 120.dp)
                ) {
                    itemsIndexed(dynamicItems, key = { index, item -> "${item.id}-$index" }) { _, item ->
                        val isOwnedPlaylist = userPlaylists.any { it.id == item.id }
                        val canDelete = selectedFilter == "Downloaded" || isOwnedPlaylist
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    handleItemClick(item, selectedFilter, downloadedSongs, viewModel, onNavigate)
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (item.isSpecialIcon) {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(item.specialIconColor),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (item.id == "liked") {
                                        Text("♥", color = Color.White, fontSize = 28.sp)
                                    } else {
                                        Icon(Icons.Default.Bookmark, contentDescription = null, tint = themeAccent, modifier = Modifier.size(28.dp))
                                    }
                                }
                            } else if (item.isArtist) {
                                com.example.musicapp.ui.components.TrackArtwork(
                                    model = com.example.musicapp.ui.components.rememberArtistImage(item.title),
                                    contentDescription = item.title,
                                    modifier = Modifier.size(64.dp).clip(CircleShape)
                                )
                            } else if (item.imageUrl.isBlank()) {
                                Box(
                                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(4.dp))
                                        .background(Brush.linearGradient(listOf(Color(0xFF174C5A), Color(0xFF27214F)))),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(26.dp))
                                }
                            } else {
                                com.example.musicapp.ui.components.TrackArtwork(
                                    model = item.imageUrl,
                                    contentDescription = item.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(if (item.isArtist) CircleShape else RoundedCornerShape(4.dp))
                                )
                            }

                            Spacer(modifier = Modifier.width(16.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (item.isPinned) {
                                        Icon(Icons.Default.PushPin, contentDescription = null, tint = Color(0xFF1ED760), modifier = Modifier.size(12.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }
                                    if (item.isDownloaded) {
                                        Icon(Icons.Default.Download, contentDescription = null, tint = Color(0xFF1ED760), modifier = Modifier.size(12.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                    }
                                    Text(
                                        text = item.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFFA0A0A0),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            if (canDelete) {
                                IconButton(
                                    onClick = { pendingLibraryDelete = item to (selectedFilter == "Downloaded") },
                                    modifier = Modifier.size(44.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DeleteOutline,
                                        contentDescription = if (selectedFilter == "Downloaded") "Delete download" else "Delete playlist",
                                        tint = Color(0xFFFF7185)
                                    )
                                }
                            }
                        }
                    }

                    // Bottom Discovery Buttons from Screenshot 133538
                    item {
                        Spacer(modifier = Modifier.height(24.dp))
                        AddLibraryButton("+ Add artists") { showAddArtistsSheet = true }
                        if (!currentUser.isGuest) {
                            AddLibraryButton("+ Import Spotify Liked Songs") {
                                importLikedSongsMode = true
                                addToLikedSongs = true
                                alsoSavePlaylistCopy = false
                                spotifyPlaylistUrl = ""
                                pickedFileName = null
                                pickedFileContent = null
                                spotifyImportError = null
                                showSpotifyImportDialog = true
                            }
                            AddLibraryButton("+ Import playlist / link") {
                                importLikedSongsMode = false
                                addToLikedSongs = false
                                alsoSavePlaylistCopy = false
                                spotifyPlaylistUrl = ""
                                pickedFileName = null
                                pickedFileContent = null
                                spotifyImportError = null
                                showSpotifyImportDialog = true
                            }
                        }
                    }
                }
            }
        }

        pendingLibraryDelete?.let { (item, deletingDownload) ->
            AlertDialog(
                onDismissRequest = { pendingLibraryDelete = null },
                containerColor = Color(0xFF151C28),
                titleContentColor = Color.White,
                textContentColor = Color(0xFFB8C2D0),
                title = { Text(if (deletingDownload) "Remove download?" else "Delete playlist?", fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        if (deletingDownload) "Remove the downloaded copy of \"${item.title}\" from this phone?"
                        else "Permanently delete \"${item.title}\" and its playlist contents?"
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (deletingDownload) downloadManager.deleteDownload(item.id)
                        else playlistManager.deletePlaylist(item.id)
                        pendingLibraryDelete = null
                    }) { Text(if (deletingDownload) "Remove" else "Delete", color = Color(0xFFFF7185), fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingLibraryDelete = null }) { Text("Cancel", color = Color(0xFFA0A0A0)) }
                }
            )
        }

        // Sort Sheet
        if (showSortSheet) {
            LibrarySortSheet(
                currentSort = currentSort,
                onSortSelected = { currentSort = it },
                onDismiss = { showSortSheet = false }
            )
        }

        // Create Playlist / Blend Sheet
        if (showCreateSheet) {
            CreatePlaylistSheet(
                onCreatePlaylist = { showCreatePlaylistDialog = true },
                onImportSpotifyPlaylist = {
                    importLikedSongsMode = false
                    addToLikedSongs = false
                    spotifyPlaylistUrl = ""
                    pickedFileName = null
                    pickedFileContent = null
                    spotifyImportError = null
                    showSpotifyImportDialog = true
                },
                onImportLikedSongs = {
                    importLikedSongsMode = true
                    addToLikedSongs = true
                    spotifyPlaylistUrl = ""
                    pickedFileName = null
                    pickedFileContent = null
                    spotifyImportError = null
                    showSpotifyImportDialog = true
                },
                onCreateBlend = {
                    playlistManager.createPlaylist("Blend Mix with Friend", currentUser.name)?.let { blend ->
                        onNavigate(Screen.Playlist(blend.id, blend.name, blend.coverUrl, "Shared Blend • ${currentUser.name}"))
                        Toast.makeText(context, "Created Blend Mix!", Toast.LENGTH_SHORT).show()
                    }
                },
                onDismiss = { showCreateSheet = false }
            )
        }

        if (showMacPairingDialog) {
            com.example.musicapp.ui.sync.CloudLibraryDialog(accent = themeAccent, onDismiss = { showMacPairingDialog = false })
        }

        if (showSpotifyImportDialog) {
            val progress = importState as? com.example.musicapp.data.playlist.PlaylistImportState.Running
            val activeInput = pickedFileContent ?: spotifyPlaylistUrl
            val targetMode = if (importLikedSongsMode && addToLikedSongs) {
                com.example.musicapp.data.playlist.ImportTarget.LIKED_SONGS
            } else {
                com.example.musicapp.data.playlist.ImportTarget.PLAYLIST
            }
            AlertDialog(
                // Closing the dialog no longer cancels the import; it keeps running and opens when done.
                onDismissRequest = { showSpotifyImportDialog = false },
                containerColor = Color(0xFF131A26),
                titleContentColor = Color.White,
                textContentColor = Color(0xFFCBD5E1),
                title = {
                    Text(
                        if (importLikedSongsMode) "Import Spotify Liked Songs" else "Import Playlist",
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = !importLikedSongsMode,
                                onClick = { importLikedSongsMode = false; addToLikedSongs = false },
                                label = { Text("Playlist / Link", fontSize = 12.sp) },
                                enabled = !spotifyImporting
                            )
                            FilterChip(
                                selected = importLikedSongsMode,
                                onClick = { importLikedSongsMode = true; addToLikedSongs = true },
                                label = { Text("Liked Songs", fontSize = 12.sp) },
                                enabled = !spotifyImporting
                            )
                        }

                        if (importLikedSongsMode) {
                            Text(
                                "Spotify has no public link for Liked Songs. Export a CSV via Exportify (1 tap), pick your Spotify YourLibrary.json, or paste copied track links.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF94A3B8)
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://exportify.net")))
                                        }
                                    },
                                    enabled = !spotifyImporting,
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Text("1. Get CSV", fontSize = 12.sp, maxLines = 1)
                                }
                                Button(
                                    onClick = {
                                        filePickerLauncher.launch(
                                            arrayOf("text/csv", "text/comma-separated-values", "application/json", "text/plain", "*/*")
                                        )
                                    },
                                    enabled = !spotifyImporting,
                                    colors = ButtonDefaults.buttonColors(containerColor = themeAccent, contentColor = Color.Black),
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Text("2. Pick File", fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                                }
                            }
                        } else {
                            Text("Paste a Spotify playlist/album link, YouTube playlist, CSV/JSON, or song titles.")
                        }

                        pickedFileName?.let { fname ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0x1F00F59B))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF00F59B), modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("File ready: $fname", color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(
                                    onClick = { pickedFileName = null; pickedFileContent = null },
                                    modifier = Modifier.size(24.dp),
                                    enabled = !spotifyImporting
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear file", tint = Color(0xFF94A3B8), modifier = Modifier.size(16.dp))
                                }
                            }
                        }

                        OutlinedTextField(
                            value = spotifyPlaylistUrl,
                            onValueChange = { spotifyPlaylistUrl = it; spotifyImportError = null },
                            placeholder = {
                                Text(
                                    if (importLikedSongsMode)
                                        "Or paste copied Spotify track links (Ctrl/Cmd+A in Spotify),\nCSV/JSON text, or Song - Artist lines"
                                    else
                                        "https://open.spotify.com/playlist/…\nhttps://youtube.com/playlist?list=…\nOr song titles"
                                )
                            },
                            minLines = 2,
                            maxLines = 4,
                            enabled = !spotifyImporting && pickedFileContent == null,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedBorderColor = themeAccent,
                                unfocusedBorderColor = Color(0xFF2E384D)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (importLikedSongsMode) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = addToLikedSongs,
                                    onCheckedChange = { addToLikedSongs = it },
                                    enabled = !spotifyImporting
                                )
                                Text("Add directly to Rivara Liked Songs", fontSize = 12.sp, color = Color.White)
                            }
                            if (addToLikedSongs) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = alsoSavePlaylistCopy,
                                        onCheckedChange = { alsoSavePlaylistCopy = it },
                                        enabled = !spotifyImporting
                                    )
                                    Text("Also save a playlist copy", fontSize = 12.sp, color = Color(0xFF94A3B8))
                                }
                            }
                            TextButton(
                                onClick = { showPkceSection = !showPkceSection },
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text(
                                    if (showPkceSection) "Hide Spotify API Connect (PKCE)" else "Connect directly with Spotify Client ID (PKCE)",
                                    fontSize = 12.sp,
                                    color = themeAccent
                                )
                            }
                            if (showPkceSection) {
                                Text(
                                    "Redirect URI: rivara://spotify-callback",
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8)
                                )
                                OutlinedTextField(
                                    value = spotifyClientId,
                                    onValueChange = { spotifyClientId = it; spotifyImportError = null },
                                    placeholder = { Text("Paste Spotify Developer Client ID") },
                                    singleLine = true,
                                    enabled = !spotifyImporting,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            com.example.musicapp.data.playlist.SpotifyLikedSongsAuth.launchAuth(
                                                context = context,
                                                clientId = spotifyClientId,
                                                creatorName = currentUser.name,
                                                alsoSavePlaylist = alsoSavePlaylistCopy
                                            )
                                        }.onFailure { e ->
                                            spotifyImportError = e.message ?: "Could not open Spotify login."
                                        }
                                    },
                                    enabled = !spotifyImporting && spotifyClientId.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Authorize & Sync Liked Songs", color = themeAccent, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }

                        if (spotifyImporting) {
                            Text(
                                "You can close this window. The import keeps going and opens when it's ready.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF94A3B8)
                            )
                        }
                        spotifyImportError?.let { Text(it, color = Color(0xFFFF8A9A), style = MaterialTheme.typography.bodySmall) }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !spotifyImporting && activeInput.isNotBlank(),
                        onClick = {
                            spotifyImportError = null
                            com.example.musicapp.data.playlist.PlaylistImportManager.start(
                                context = context,
                                input = activeInput,
                                creatorName = currentUser.name,
                                target = targetMode,
                                alsoSavePlaylist = alsoSavePlaylistCopy
                            )
                        }
                    ) {
                        if (spotifyImporting) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(18.dp), color = themeAccent, strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    progress?.takeIf { it.total > 0 }?.let { "Loading ${it.completed}/${it.total}…" } ?: "Importing tracks…",
                                    color = themeAccent
                                )
                            }
                        } else {
                            Text(
                                if (importLikedSongsMode && addToLikedSongs) "Import Liked Songs" else "Import Playlist",
                                color = themeAccent,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSpotifyImportDialog = false }) {
                        Text(if (spotifyImporting) "Hide" else "Cancel", color = Color(0xFFA0A0A0))
                    }
                }
            )
        }

        // Add Artists Sheet
        if (showAddArtistsSheet) {
            AddArtistsSheet(onDismiss = { showAddArtistsSheet = false })
        }

        // Create Playlist Dialog
        if (showCreatePlaylistDialog) {
            Dialog(onDismissRequest = { showCreatePlaylistDialog = false }) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xFF242424),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                ) {
                    Column(modifier = Modifier.padding(24.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Give your playlist a name",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )
                            IconButton(onClick = { showCreatePlaylistDialog = false }) {
                                Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.Gray)
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        OutlinedTextField(
                            value = newPlaylistName,
                            onValueChange = { newPlaylistName = it },
                            placeholder = { Text("My playlist #1") },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White,
                                focusedBorderColor = Color(0xFF1ED760),
                                unfocusedBorderColor = Color.Gray
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(20.dp))

                        Button(
                            onClick = {
                                if (newPlaylistName.isNotBlank()) {
                                    playlistManager.createPlaylist(newPlaylistName.trim(), currentUser.name)?.let { created ->
                                        showCreatePlaylistDialog = false
                                        newPlaylistName = ""
                                        onNavigate(Screen.Playlist(created.id, created.name, created.coverUrl, "Playlist • ${currentUser.name}"))
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(24.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF1ED760),
                                contentColor = Color.Black
                            )
                        ) {
                            Text("Create", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

private fun handleItemClick(
    item: LibraryItem,
    selectedFilter: String?,
    downloadedSongs: List<com.example.musicapp.data.download.DownloadedTrack>,
    viewModel: MainScreenViewModel?,
    onNavigate: (Screen) -> Unit
) {
    if (selectedFilter == "Downloaded" && viewModel != null) {
        val track = downloadedSongs.find { it.videoId == item.id }
        if (track != null) {
            viewModel.playSong(track.toSongInfo())
        }
    } else if (item.isArtist) {
        onNavigate(Screen.Artist(item.title, item.imageUrl))
    } else if (item.showId != null) {
        onNavigate(Screen.Show(item.showId, item.title, "", item.imageUrl))
    } else {
        onNavigate(Screen.Playlist(item.id, item.title, item.imageUrl, item.subtitle))
    }
}

@Composable
private fun AddLibraryButton(text: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(Color(0xFF242424)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.Add, contentDescription = null, tint = Color(0xFFA0A0A0), modifier = Modifier.size(24.dp))
        }
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = text.removePrefix("+ "),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = Color.White
        )
    }
}
