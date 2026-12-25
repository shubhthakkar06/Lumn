package com.example.musicapp.ui.playlist

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import sh.calvin.reorderable.ReorderableItem
import com.example.musicapp.data.download.DownloadStatus
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.theme.AppThemeHelper
import com.example.musicapp.ui.components.ClickableArtistText
import com.example.musicapp.ui.components.TrackArtwork
import com.example.musicapp.ui.main.MainScreenViewModel
import com.example.musicapp.ui.navigation.Screen
import com.example.musicapp.ui.player.PlayerOptionsSheet
import com.example.musicapp.ui.util.rememberDynamicGradient

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlaylistScreen(
    playlistId: String = "",
    title: String,
    coverUrl: String,
    creator: String = "",
    savesAndDuration: String = "",
    viewModel: MainScreenViewModel,
    onBack: () -> Unit,
    onNavigate: ((Screen) -> Unit)? = null,
    unmatchedTracks: List<SongInfo> = emptyList()
) {
    val context = LocalContext.current
    val settingsManager = remember { SettingsManager.getInstance(context) }
    val appTheme by settingsManager.appTheme.collectAsStateWithLifecycle()
    val themeAccent = remember(appTheme) { AppThemeHelper.getThemeAccent(appTheme) }
    val playlistManager = remember { PlaylistManager.getInstance(context) }
    val downloadManager = remember { MusicDownloadManager.getInstance(context) }

    val currentSong by viewModel.currentSong.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val isShuffle by viewModel.isShuffle.collectAsStateWithLifecycle()
    val loadingSongVideoId by viewModel.loadingSongVideoId.collectAsStateWithLifecycle()

    val likedSongs by playlistManager.likedSongs.collectAsStateWithLifecycle()
    val userPlaylists by playlistManager.playlists.collectAsStateWithLifecycle()
    val downloadStates by downloadManager.downloadStates.collectAsStateWithLifecycle()

    val playlistSongs: List<SongInfo> = remember(playlistId, title, likedSongs, userPlaylists) {
        when {
            playlistId == "liked" || title.contains("Liked Songs", ignoreCase = true) -> likedSongs
            else -> {
                val found = userPlaylists.find { it.id == playlistId }
                if (found != null) found.songs
                else emptyList()
            }
        }
    }

    val effectiveCover = remember(coverUrl, playlistSongs) {
        coverUrl.ifBlank { playlistSongs.firstOrNull { it.albumArtUrl.isNotBlank() }?.albumArtUrl.orEmpty() }
    }
    val dynamicColors = rememberDynamicGradient(effectiveCover)
    val isLikedSongsPlaylist = playlistId == "liked" || title.equals("Liked Songs", ignoreCase = true)

    var playlistSearchQuery by remember { mutableStateOf("") }
    var isPlaylistSearchOpen by remember { mutableStateOf(false) }

    val filteredSongs: List<SongInfo> = remember(playlistSongs, playlistSearchQuery) {
        if (playlistSearchQuery.isBlank()) {
            playlistSongs
        } else {
            playlistSongs.filter {
                it.title.contains(playlistSearchQuery, ignoreCase = true) ||
                it.artist.contains(playlistSearchQuery, ignoreCase = true)
            }
        }
    }
    val currentTrackIsVisible = currentSong?.let { active ->
        filteredSongs.any { it.videoId == active.videoId }
    } == true
    val isThisPlaylistPlaying = isPlaying && currentTrackIsVisible
    val filteredSongKeys = remember(filteredSongs) {
        val occurrences = mutableMapOf<String, Int>()
        filteredSongs.map { song ->
            val occurrence = occurrences.getOrDefault(song.videoId, 0)
            occurrences[song.videoId] = occurrence + 1
            "${song.videoId}#$occurrence"
        }
    }

    var playBounced by remember { mutableStateOf(false) }
    val playScale by animateFloatAsState(
        targetValue = if (playBounced) 1.15f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        finishedListener = { playBounced = false },
        label = "playScale"
    )

    val currentPlaylist = remember(playlistId, userPlaylists) {
        userPlaylists.find { it.id == playlistId }
    }
    val isUserPlaylist = currentPlaylist != null

    var showPlaylistMenu by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf(title) }
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }
    var showUnmatchedTracksDialog by remember(unmatchedTracks) { mutableStateOf(unmatchedTracks.isNotEmpty()) }

    if (showUnmatchedTracksDialog) {
        AlertDialog(
            onDismissRequest = { showUnmatchedTracksDialog = false },
            containerColor = Color(0xFF131A26),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFCBD5E1),
            title = { Text("Some tracks need attention", fontWeight = FontWeight.Bold) },
            text = {
                Column(Modifier.heightIn(max = 420.dp)) {
                    Text("${unmatchedTracks.size} tracks were kept in this playlist, but no confident Rivara match was found. Tap a track to search again.")
                    Spacer(Modifier.height(10.dp))
                    LazyColumn {
                        items(unmatchedTracks, key = { "unmatched_${it.videoId}_${it.title}" }) { track ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 7.dp)) {
                                Text(track.title, color = Color.White, fontWeight = FontWeight.SemiBold)
                                Text(track.artist, color = Color(0xFFAAB4C5), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showUnmatchedTracksDialog = false }) {
                    Text("View playlist", color = themeAccent, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    var selectedSongForMenu by remember { mutableStateOf<SongInfo?>(null) }
    var selectedSongIndex by remember { mutableIntStateOf(-1) }
    var showSongMenu by remember { mutableStateOf(false) }
    val playlistListState = rememberLazyListState()
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current

    // Order shown while dragging; saved to the playlist when the drag ends.
    var ordered by remember(filteredSongs, filteredSongKeys) { mutableStateOf(filteredSongKeys.zip(filteredSongs)) }
    val canReorder = isUserPlaylist && playlistSearchQuery.isBlank()
    val reorderState = sh.calvin.reorderable.rememberReorderableLazyListState(playlistListState) { from, to ->
        val fromIndex = ordered.indexOfFirst { it.first == from.key }
        val toIndex = ordered.indexOfFirst { it.first == to.key }
        if (fromIndex >= 0 && toIndex >= 0) {
            ordered = ordered.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
            haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.SegmentFrequentTick)
        }
    }
    val totalSeconds = remember(playlistSongs) { playlistSongs.sumOf { it.durationSeconds } }
    val durationLabel = remember(totalSeconds, playlistSongs) { formatPlaylistDuration(totalSeconds, playlistSongs.count { it.durationSeconds <= 0 }) }

    // Rename Dialog
    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = Color(0xFF131A26),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFCBD5E1),
            title = { Text("Rename Playlist", fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = themeAccent,
                        unfocusedBorderColor = Color(0xFF2E384D),
                        focusedContainerColor = Color(0xFF0A0E14),
                        unfocusedContainerColor = Color(0xFF0A0E14)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (renameText.isNotBlank()) {
                            playlistManager.renamePlaylist(playlistId, renameText)
                            Toast.makeText(context, "Playlist renamed", Toast.LENGTH_SHORT).show()
                        }
                        showRenameDialog = false
                    }
                ) {
                    Text("Save", color = themeAccent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("Cancel", color = Color(0xFFA0A0A0))
                }
            }
        )
    }

    // Delete Playlist Dialog
    if (showDeleteConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmDialog = false },
            containerColor = Color(0xFF131A26),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFCBD5E1),
            title = { Text("Delete Playlist?", fontWeight = FontWeight.Bold) },
            text = { Text("This will permanently delete \"${currentPlaylist?.name ?: title}\".") },
            confirmButton = {
                TextButton(
                    onClick = {
                        playlistManager.deletePlaylist(playlistId)
                        Toast.makeText(context, "Playlist deleted", Toast.LENGTH_SHORT).show()
                        showDeleteConfirmDialog = false
                        onBack()
                    }
                ) {
                    Text("Delete", color = Color(0xFFFF5252), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmDialog = false }) {
                    Text("Cancel", color = Color(0xFFA0A0A0))
                }
            }
        )
    }

    // Song Options BottomSheet
    if (showSongMenu && selectedSongForMenu != null) {
        val song = selectedSongForMenu!!
        PlayerOptionsSheet(
            song = song,
            onDismiss = { showSongMenu = false },
            onPlayNext = {
                viewModel.playNext(song)
                Toast.makeText(context, "Playing next: ${song.title}", Toast.LENGTH_SHORT).show()
                showSongMenu = false
            },
            onAddToQueue = {
                viewModel.addToQueue(song)
                Toast.makeText(context, "Added to queue: ${song.title}", Toast.LENGTH_SHORT).show()
                showSongMenu = false
            },
            onRemoveFromPlaylist = if (isUserPlaylist) {
                {
                    playlistManager.removeSongFromPlaylist(playlistId, song.videoId)
                    Toast.makeText(context, "Removed from playlist", Toast.LENGTH_SHORT).show()
                    showSongMenu = false
                }
            } else null,
            onViewArtist = { artistName ->
                showSongMenu = false
                onNavigate?.invoke(Screen.Artist(artistName))
            },
            onViewAlbum = { albumTitle, artist, cover ->
                showSongMenu = false
                onNavigate?.invoke(Screen.Album(0L, albumTitle, artist, cover))
            }
        )
    }

    LazyColumn(
        state = playlistListState,
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        dynamicColors.firstOrNull() ?: Color(0xFF0F1E36),
                        Color(0xFF0A0E14),
                        Color(0xFF0A0E14)
                    ),
                    startY = 0f,
                    endY = 1200f
                )
            ),
        contentPadding = PaddingValues(bottom = 120.dp)
    ) {
        item {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 44.dp, start = 16.dp, end = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
                IconButton(onClick = { isPlaylistSearchOpen = !isPlaylistSearchOpen }) {
                    Icon(
                        imageVector = if (isPlaylistSearchOpen) Icons.Default.Close else Icons.Default.Search,
                        contentDescription = "Search Playlist",
                        tint = if (isPlaylistSearchOpen) themeAccent else Color.White,
                        modifier = Modifier.size(26.dp)
                    )
                }
            }

            AnimatedVisibility(visible = isPlaylistSearchOpen) {
                OutlinedTextField(
                    value = playlistSearchQuery,
                    onValueChange = { playlistSearchQuery = it },
                    placeholder = { Text("Search songs in playlist...", color = Color(0xFFA0A0A0)) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = themeAccent,
                        unfocusedBorderColor = Color(0xFF2E384D),
                        focusedContainerColor = Color(0xFF131A26),
                        unfocusedContainerColor = Color(0xFF131A26)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                )
            }

            // Cover Art
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (isLikedSongsPlaylist) {
                    Box(
                        modifier = Modifier.size(220.dp).clip(RoundedCornerShape(8.dp))
                            .background(Brush.linearGradient(listOf(Color(0xFF7344E8), Color(0xFF2448B8), Color(0xFF122043)))),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Favorite, contentDescription = "Liked Songs", tint = Color.White, modifier = Modifier.size(76.dp))
                    }
                } else if (effectiveCover.isNotBlank()) {
                    TrackArtwork(
                        model = effectiveCover,
                        contentDescription = "Playlist Cover",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(220.dp).clip(RoundedCornerShape(8.dp))
                    )
                } else {
                    Box(
                        modifier = Modifier.size(220.dp).clip(RoundedCornerShape(8.dp))
                            .background(Brush.linearGradient(dynamicColors)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Favorite, contentDescription = null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(64.dp))
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // Playlist Title
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Creator Row
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFFF5722)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("S", color = Color.Black, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = creator,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                }

                currentPlaylist?.sourceUrl?.takeIf { it.isNotBlank() }?.let { spotifyUrl ->
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(spotifyUrl)))
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                    ) {
                        Text(
                            if (spotifyUrl.contains("youtube")) "Imported from YouTube · Open original playlist"
                            else if (spotifyUrl.contains("spotify")) "Imported from Spotify · Open original playlist"
                            else "Imported Playlist",
                            color = Color(0xFF00D2FF),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Stats row
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Public,
                        contentDescription = null,
                        tint = Color(0xFFA0A0A0),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = listOf("${playlistSongs.size} ${if (playlistSongs.size == 1) "song" else "songs"}", durationLabel).filter { it.isNotBlank() }.joinToString(" • "),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFA0A0A0)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Action Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Added",
                            tint = Color(0xFF00F59B),
                            modifier = Modifier.size(24.dp)
                        )
                        // Download whole playlist button
                        IconButton(
                            onClick = {
                                val songsToDownload = (filteredSongs.ifEmpty { playlistSongs })
                                    .filterNot { downloadManager.isDownloaded(it.videoId) }
                                if (songsToDownload.isEmpty()) {
                                    Toast.makeText(context, "All songs are already downloaded", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "Downloading ${songsToDownload.size} tracks...", Toast.LENGTH_SHORT).show()
                                    songsToDownload.forEach { s ->
                                        downloadManager.downloadSong(s, notify = false)
                                    }
                                }
                            },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Download Playlist",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Box {
                            IconButton(
                                onClick = { showPlaylistMenu = true },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "More",
                                    tint = Color(0xFFA0A0A0),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            DropdownMenu(
                                expanded = showPlaylistMenu,
                                onDismissRequest = { showPlaylistMenu = false },
                                modifier = Modifier.background(Color(0xFF161F2E))
                            ) {
                                if (isUserPlaylist) {
                                    DropdownMenuItem(
                                        text = { Text("Share playlist copy", color = Color.White) },
                                        onClick = {
                                            showPlaylistMenu = false
                                            val shared = currentPlaylist ?: return@DropdownMenuItem
                                            runCatching {
                                                val portablePlaylist = shared.copy(
                                                    songs = shared.songs.map { it.copy(audioStreamUrl = null) }
                                                )
                                                val serialized = kotlinx.serialization.json.Json.encodeToString(portablePlaylist)
                                                val encoded = android.util.Base64.encodeToString(
                                                    serialized.toByteArray(Charsets.UTF_8),
                                                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                                                )
                                                val link = Uri.Builder().scheme("lumn").authority("playlist")
                                                    .appendQueryParameter("data", encoded).build()
                                                val intent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/plain"
                                                    putExtra(Intent.EXTRA_SUBJECT, shared.name)
                                                    putExtra(Intent.EXTRA_TEXT, "Open this playlist in Rivara (imports a local copy): ${shared.name}\n$link")
                                                }
                                                context.startActivity(Intent.createChooser(intent, "Share playlist"))
                                            }.onFailure {
                                                Toast.makeText(context, "Could not create a playlist share link", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Rename Playlist", color = Color.White) },
                                        onClick = {
                                            showPlaylistMenu = false
                                            renameText = currentPlaylist?.name ?: title
                                            showRenameDialog = true
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete Playlist", color = Color(0xFFFF5252)) },
                                        onClick = {
                                            showPlaylistMenu = false
                                            showDeleteConfirmDialog = true
                                        }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text("Save to Your Library", color = Color.White) },
                                        onClick = {
                                            showPlaylistMenu = false
                                            playlistManager.createPlaylist(title, creator, coverUrl)?.let { created ->
                                                filteredSongs.forEach { playlistManager.addSongToPlaylist(created.id, it) }
                                                Toast.makeText(context, "Saved as custom playlist!", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shuffle,
                            contentDescription = "Shuffle",
                            tint = if (isShuffle) themeAccent else Color(0xFFA0A0A0),
                            modifier = Modifier.size(28.dp).clickable { viewModel.toggleShuffle() }
                        )

                        // Glowing Cyber Gradient Play Button
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .scale(playScale)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        listOf(themeAccent, Color(0xFF00D2FF))
                                    )
                                )
                                .clickable {
                                    playBounced = true
                                    if (currentTrackIsVisible) {
                                        viewModel.togglePlayPause()
                                    } else if (filteredSongs.isNotEmpty()) {
                                        val isOnline = com.example.musicapp.data.network.NetworkStatus.isOnline(context)
                                        val start = if (isOnline) {
                                            filteredSongs.first()
                                        } else {
                                            filteredSongs.firstOrNull { downloadManager.isDownloaded(it.videoId) }
                                                ?: filteredSongs.first()
                                        }
                                        viewModel.playSong(start, filteredSongs)
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isThisPlaylistPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = "Play/Pause",
                                tint = Color(0xFF0A0E14),
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }

        // Song Items. Long-press anywhere on a song and drag to move it; the list scrolls by
        // itself near the top and bottom edges, so a song can travel the whole playlist.
        itemsIndexed(ordered, key = { _, entry -> entry.first }) { index, entry ->
            val song = entry.second
            val isCurrent = currentSong?.videoId == song.videoId
            val isLoading = loadingSongVideoId == song.videoId
            val dlStatus = downloadStates[song.videoId] ?: DownloadStatus.NotDownloaded

            ReorderableItem(reorderState, key = entry.first, enabled = canReorder) { isDragging ->
            val lift by androidx.compose.animation.core.animateDpAsState(if (isDragging) 10.dp else 0.dp, label = "lift")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(lift, RoundedCornerShape(10.dp))
                    .background(if (isDragging) Color(0xFF1B2433) else Color.Transparent, RoundedCornerShape(10.dp))
                    .then(
                        if (canReorder) Modifier.longPressDraggableHandle(
                            onDragStarted = { haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) },
                            onDragStopped = { playlistManager.setSongOrder(playlistId, ordered.map { it.second }) }
                        ) else Modifier
                    )
                    .clickable { viewModel.playSong(song, ordered.map { it.second }) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TrackArtwork(
                    model = song.albumArtUrl.ifBlank { effectiveCover },
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(4.dp))
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = if (isCurrent) themeAccent else Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (song.importMatchFound == false) {
                        Text(
                            text = "No confident Rivara match • tap to retry",
                            color = Color(0xFFFFC66D),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (dlStatus is DownloadStatus.Downloaded) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                tint = themeAccent,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        Text(
                            text = song.artist,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFA0A0A0),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = themeAccent,
                        strokeWidth = 2.dp
                    )
                } else if (dlStatus is DownloadStatus.Downloaded) {
                    IconButton(
                        onClick = {
                            Toast.makeText(context, "Downloaded offline", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Downloaded offline",
                            tint = themeAccent,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                IconButton(
                    onClick = {
                        selectedSongForMenu = song
                        selectedSongIndex = index
                        showSongMenu = true
                    },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Song options",
                        tint = Color(0xFFA0A0A0),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            }
        }
    }
}

/** "3 hr 52 min", "47 min 12 sec"; notes songs whose length is not known yet. */
internal fun formatPlaylistDuration(totalSeconds: Long, unknownCount: Int): String {
    if (totalSeconds <= 0L) return ""
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    val base = when {
        hours > 0 -> "$hours hr $minutes min"
        minutes > 0 -> "$minutes min $seconds sec"
        else -> "$seconds sec"
    }
    return if (unknownCount > 0) "about $base" else base
}
