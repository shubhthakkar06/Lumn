package com.example.musicapp.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import coil3.compose.AsyncImage
import com.example.musicapp.data.playlist.PlaylistImportCore
import com.example.musicapp.design.DesktopUpdateInfo
import com.example.musicapp.desktop.audio.DesktopAudioPlayer
import com.example.musicapp.desktop.data.*
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.model.toDesktopSong
import com.example.musicapp.desktop.platform.DesktopPlatformIntegration
import com.example.musicapp.desktop.sync.DesktopCloudSync
import com.example.musicapp.desktop.sync.DesktopSyncService
import com.example.musicapp.desktop.theme.DesktopThemeManager
import com.example.musicapp.desktop.theme.RivaraDesktopTypography
import com.example.musicapp.desktop.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.Dimension
import java.awt.Taskbar
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.imageio.ImageIO

fun main() {
    runCatching {
        if (Taskbar.isTaskbarSupported()) {
            val taskbar = Taskbar.getTaskbar()
            if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("assets/rivara_launcher_icon.png")
                    ?: object {}.javaClass.getResourceAsStream("/assets/rivara_launcher_icon.png")
                stream?.let(ImageIO::read)?.let { taskbar.iconImage = it }
            }
        }
    }

    application {
        val savedGeom = remember { DesktopPreferences.config.value.window }
        val windowState = rememberWindowState(
            size = DpSize(savedGeom.widthDp.dp.coerceAtLeast(900.dp), savedGeom.heightDp.dp.coerceAtLeast(600.dp)),
            position = if (savedGeom.xDp != null && savedGeom.yDp != null) WindowPosition(savedGeom.xDp.dp, savedGeom.yDp.dp) else WindowPosition.PlatformDefault,
            placement = if (savedGeom.isMaximized) WindowPlacement.Maximized else WindowPlacement.Floating
        )
        val miniWindowState = rememberWindowState(size = DpSize(440.dp, 128.dp))

        var isWindowVisible by remember { mutableStateOf(true) }
        var isMiniPlayerMode by remember { mutableStateOf(false) }

        val musicRepository = remember { DesktopMusicRepository() }
        val libraryManager = remember { DesktopLibraryManager() }
        val userManager = remember { DesktopUserManager() }
        val cloudSync = remember { DesktopCloudSync(libraryManager, userManager).also { it.start() } }
        val downloadManager = remember { DesktopDownloadManager(musicRepository) }
        val audioPlayer = remember { DesktopAudioPlayer(musicRepository) }
        val searchFocusRequester = remember { FocusRequester() }
        val scope = rememberCoroutineScope()

        val currentTheme by DesktopThemeManager.currentTheme.collectAsState()
        val isDarkMode by DesktopThemeManager.isDarkMode.collectAsState()
        val palette = remember(currentTheme, isDarkMode) { DesktopThemeManager.paletteFor(currentTheme, isDarkMode) }
        val prefs by DesktopPreferences.config.collectAsState()
        val cloudState by cloudSync.state.collectAsState()

        val currentUser by userManager.currentUser.collectAsState()
        val currentSong by audioPlayer.currentSong.collectAsState()
        val isPlaying by audioPlayer.isPlaying.collectAsState()
        val progressMs by audioPlayer.progressMs.collectAsState()
        val volume by audioPlayer.volume.collectAsState()
        val isMuted by audioPlayer.isMuted.collectAsState()
        val queue by audioPlayer.queue.collectAsState()
        val isShuffle by audioPlayer.isShuffle.collectAsState()
        val repeatMode by audioPlayer.repeatMode.collectAsState()
        val playbackSpeed by audioPlayer.playbackSpeed.collectAsState()
        val sleepTimerRemainingSeconds by audioPlayer.sleepTimerRemainingSeconds.collectAsState()
        val sleepTimerLabel by audioPlayer.sleepTimerLabel.collectAsState()
        val playlists by libraryManager.playlists.collectAsState()
        val likedSongs by libraryManager.likedSongs.collectAsState()
        val downloadedSongs by downloadManager.downloadedSongs.collectAsState()
        val downloadingIds by downloadManager.downloadingIds.collectAsState()

        var selectedTab by remember { mutableStateOf("Home") }
        var requestedArtistName by remember { mutableStateOf<String?>(null) }
        var currentLyrics by remember { mutableStateOf<List<SyncedLyricLine>>(emptyList()) }
        var isLyricsOpen by remember { mutableStateOf(false) }
        var isQueueOpen by remember { mutableStateOf(false) }
        var isSearchFocused by remember { mutableStateOf(false) }
        var isSidebarDialogActive by remember { mutableStateOf(false) }
        var showAuthDialog by remember { mutableStateOf(false) }
        var showCloudLink by remember { mutableStateOf(false) }
        var showSyncDialog by remember { mutableStateOf(false) }
        var showEqualizerDialog by remember { mutableStateOf(false) }
        var showDeviceSelectorDialog by remember { mutableStateOf(false) }
        var showPlaylistImportDialog by remember { mutableStateOf(false) }
        var isFullscreenPlayerOpen by remember { mutableStateOf(false) }
        var showLaunchSplash by remember { mutableStateOf(true) }
        var selectedDeviceName by remember { mutableStateOf("System Default") }
        var toastMessage by remember { mutableStateOf<String?>(null) }
        var availableUpdate by remember { mutableStateOf<DesktopUpdateInfo?>(null) }

        val isCurrentSongLiked = currentSong?.let { s -> likedSongs.any { it.id == s.id } } ?: false

        // Persist window geometry cleanly
        LaunchedEffect(windowState.size, windowState.position, windowState.placement, windowState.isMinimized) {
            if (!windowState.isMinimized) {
                delay(400)
                val pos = windowState.position
                DesktopPreferences.saveWindowGeometry(
                    widthDp = windowState.size.width.value,
                    heightDp = windowState.size.height.value,
                    xDp = if (pos is WindowPosition.Absolute) pos.x.value else null,
                    yDp = if (pos is WindowPosition.Absolute) pos.y.value else null,
                    maximized = windowState.placement == WindowPlacement.Maximized
                )
            }
        }

        LaunchedEffect(Unit) {
            audioPlayer.libraryManager = libraryManager
            audioPlayer.downloadManager = downloadManager
            audioPlayer.activeUserIdProvider = { userManager.currentUser.value?.id ?: "guest_default" }
            audioPlayer.onTrackChangedNotification = { song ->
                DesktopPlatformIntegration.notifyTrackChanged(song.title, song.artist)
            }
            DesktopSyncService.start(libraryManager, currentUser)
            DesktopSyncService.onSyncCompleted = { payload ->
                toastMessage = "Synced with ${payload.deviceName} (${payload.playlists.size} playlists)"
            }
            DesktopPlatformIntegration.setupTray(
                onPlayPause = { audioPlayer.togglePlayPause() },
                onNext = { audioPlayer.skipNext() },
                onPrev = { audioPlayer.skipPrevious() },
                onShowWindow = { isWindowVisible = true },
                onQuit = { audioPlayer.release(); exitApplication() }
            )
            scope.launch { availableUpdate = DesktopUpdater.checkForUpdate() }
            delay(1400)
            showLaunchSplash = false
            if (currentUser == null) showAuthDialog = true
        }

        LaunchedEffect(currentUser) {
            libraryManager.switchUser(currentUser)
            DesktopSyncService.updateUser(currentUser)
        }

        LaunchedEffect(currentSong) {
            val s = currentSong
            currentLyrics = if (s != null) musicRepository.fetchLyrics(s.title, s.artist, s.album, s.durationSeconds) else emptyList()
        }

        LaunchedEffect(currentSong, isPlaying) {
            currentSong?.let { DesktopPlatformIntegration.updateNowPlaying(it.title, it.artist, isPlaying) }
        }

        LaunchedEffect(toastMessage) {
            if (toastMessage != null) { delay(2800); toastMessage = null }
        }

        fun shareSong(song: DesktopSong) {
            runCatching {
                val sel = StringSelection("Listening to \"${song.title}\" by ${song.artist} on Rivara!")
                Toolkit.getDefaultToolkit().systemClipboard.setContents(sel, sel)
            }
            toastMessage = "Copied track info to clipboard"
        }

        fun handleKey(keyEvent: KeyEvent): Boolean {
            if (keyEvent.type != KeyEventType.KeyDown) return false
            val textInputActive = isSearchFocused || isSidebarDialogActive || showAuthDialog || showSyncDialog ||
                showCloudLink || showPlaylistImportDialog
            val ctrlOrMeta = keyEvent.isCtrlPressed || keyEvent.isMetaPressed
            return when {
                keyEvent.key == Key.MediaPlayPause || keyEvent.key == Key.MediaPlay || keyEvent.key == Key.MediaPause -> {
                    audioPlayer.togglePlayPause(); true
                }
                keyEvent.key == Key.MediaNext -> { audioPlayer.skipNext(); true }
                keyEvent.key == Key.MediaPrevious -> { audioPlayer.skipPrevious(); true }
                ctrlOrMeta && keyEvent.key == Key.F -> {
                    selectedTab = "Search"
                    runCatching { searchFocusRequester.requestFocus() }
                    true
                }
                keyEvent.key == Key.Slash && !textInputActive -> {
                    selectedTab = "Search"
                    runCatching { searchFocusRequester.requestFocus() }
                    true
                }
                keyEvent.key == Key.Spacebar && !textInputActive -> { audioPlayer.togglePlayPause(); true }
                (keyEvent.isShiftPressed || ctrlOrMeta) && keyEvent.key == Key.DirectionRight && !textInputActive -> {
                    audioPlayer.seekTo(progressMs + 10_000L); true
                }
                (keyEvent.isShiftPressed || ctrlOrMeta) && keyEvent.key == Key.DirectionLeft && !textInputActive -> {
                    audioPlayer.seekTo((progressMs - 10_000L).coerceAtLeast(0L)); true
                }
                keyEvent.isAltPressed && keyEvent.key == Key.DirectionRight && !textInputActive -> { audioPlayer.skipNext(); true }
                keyEvent.isAltPressed && keyEvent.key == Key.DirectionLeft && !textInputActive -> { audioPlayer.skipPrevious(); true }
                ctrlOrMeta && keyEvent.key == Key.DirectionUp -> { audioPlayer.setVolume(volume + 0.08f); true }
                ctrlOrMeta && keyEvent.key == Key.DirectionDown -> { audioPlayer.setVolume(volume - 0.08f); true }
                keyEvent.key == Key.M && !textInputActive -> { audioPlayer.toggleMute(); true }
                keyEvent.key == Key.L && !textInputActive -> { isLyricsOpen = !isLyricsOpen; if (isLyricsOpen) isQueueOpen = false; true }
                keyEvent.key == Key.Q && !textInputActive -> { isQueueOpen = !isQueueOpen; if (isQueueOpen) isLyricsOpen = false; true }
                keyEvent.key == Key.F11 -> { if (currentSong != null) isFullscreenPlayerOpen = !isFullscreenPlayerOpen; true }
                keyEvent.key == Key.Escape && isFullscreenPlayerOpen -> { isFullscreenPlayerOpen = false; true }
                else -> false
            }
        }

        val colorScheme = if (palette.isDark) {
            darkColorScheme(primary = palette.accent, background = palette.background, surface = palette.surface, onBackground = palette.textPrimary, onSurface = palette.textPrimary)
        } else {
            lightColorScheme(primary = palette.accent, background = palette.background, surface = palette.surface, onBackground = palette.textPrimary, onSurface = palette.textPrimary)
        }

        if (isWindowVisible && isMiniPlayerMode) {
            Window(
                onCloseRequest = { isMiniPlayerMode = false },
                title = "Rivara Mini Player",
                state = miniWindowState,
                alwaysOnTop = true,
                resizable = false,
                icon = painterResource("assets/rivara_launcher_icon.png"),
                onKeyEvent = ::handleKey
            ) {
                MaterialTheme(colorScheme = colorScheme, typography = RivaraDesktopTypography) {
                    Surface(Modifier.fillMaxSize(), color = palette.playerBarBg) {
                        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.SpaceBetween) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(palette.surfaceRaised), contentAlignment = Alignment.Center) {
                                    val art = currentSong?.albumArtUrl.orEmpty()
                                    if (art.startsWith("assets/")) Image(painterResource(art), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                    else if (art.isNotBlank()) AsyncImage(model = art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                    else Icon(Icons.Default.MusicNote, contentDescription = null, tint = palette.textMuted)
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(currentSong?.title ?: "Rivara Mini", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(currentSong?.artist ?: "Ready", color = palette.textSecondary, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(onClick = { audioPlayer.skipPrevious() }, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.SkipPrevious, null, tint = palette.textPrimary) }
                                IconButton(onClick = { audioPlayer.togglePlayPause() }, modifier = Modifier.size(34.dp).clip(CircleShape).background(palette.accent)) {
                                    Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null, tint = Color.Black, modifier = Modifier.size(20.dp))
                                }
                                IconButton(onClick = { audioPlayer.skipNext() }, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.SkipNext, null, tint = palette.textPrimary) }
                                IconButton(onClick = { isMiniPlayerMode = false }, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.OpenInFull, null, tint = palette.textSecondary) }
                            }
                            DesktopAdaptiveSeekbar(
                                style = prefs.playback.seekbarStyle,
                                trackSeed = currentSong?.id ?: "mini",
                                progressMs = progressMs,
                                durationMs = ((currentSong?.durationSeconds ?: 1L) * 1000L).coerceAtLeast(1000L),
                                isPlaying = isPlaying,
                                activeColor = palette.accent,
                                inactiveColor = palette.outline,
                                thumbColor = palette.textPrimary,
                                timeColor = palette.textMuted,
                                onSeek = { audioPlayer.seekTo(it) },
                                showTimestamps = false,
                                compact = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }

        if (isWindowVisible && !isMiniPlayerMode) {
            Window(
                onCloseRequest = {
                    if (prefs.minimizeToTrayOnClose) isWindowVisible = false
                    else { audioPlayer.release(); exitApplication() }
                },
                title = "Rivara",
                icon = painterResource("assets/rivara_launcher_icon.png"),
                state = windowState,
                onKeyEvent = ::handleKey
            ) {
                LaunchedEffect(window) {
                    window.minimumSize = Dimension(900, 600)
                    DesktopPlatformIntegration.installDropTarget(window) { files ->
                        scope.launch {
                            val importedSongs = mutableListOf<DesktopSong>()
                            files.forEach { file ->
                                when (file.extension.lowercase()) {
                                    "csv", "json" -> {
                                        val pl = runCatching { PlaylistImportCore.importPlaylist(file.readText(), preMatchTopCount = 3) }.getOrNull()
                                        if (pl != null && pl.tracks.isNotEmpty()) {
                                            val created = libraryManager.createPlaylist(pl.name.ifBlank { file.nameWithoutExtension })
                                            pl.tracks.forEach { tr ->
                                                val s = tr.resolvedSong?.toDesktopSong() ?: DesktopSong(tr.id, tr.title, tr.artists, tr.albumName, tr.durationSeconds, tr.albumArtUrl)
                                                libraryManager.addSongToPlaylist(created.id, s)
                                            }
                                            toastMessage = "Imported playlist: ${created.name} (${pl.tracks.size} tracks)"
                                        }
                                    }
                                    else -> downloadManager.registerLocalAudioFile(file)?.let { importedSongs += it }
                                }
                            }
                            if (importedSongs.isNotEmpty()) {
                                audioPlayer.play(importedSongs.first(), queueContext = importedSongs)
                                toastMessage = "Playing ${importedSongs.first().title} (${importedSongs.size} dropped)"
                            }
                        }
                    }
                }

                MaterialTheme(colorScheme = colorScheme, typography = RivaraDesktopTypography) {
                    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(palette.background)) {
                        val compactWidth = maxWidth < 1080.dp

                        Column(modifier = Modifier.fillMaxSize()) {
                            availableUpdate?.let { upd ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(palette.accent.copy(alpha = 0.16f))
                                        .padding(horizontal = 16.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "Rivara Desktop v${upd.versionName} is available" + if (upd.releaseNotes.isNotBlank()) " — ${upd.releaseNotes}" else "",
                                        color = palette.textPrimary,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { DesktopUpdater.openDownloadPage(upd.downloadUrl) }) {
                                            Text("Download", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                        }
                                        TextButton(onClick = { availableUpdate = null }) {
                                            Text("Dismiss", color = palette.textSecondary, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }

                            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                DesktopSidebar(
                                    selectedTab = selectedTab,
                                    onTabSelected = { selectedTab = it },
                                    playlists = playlists,
                                    palette = palette,
                                    compactWidth = compactWidth,
                                    currentUser = currentUser,
                                    isCloudLive = cloudState is DesktopCloudSync.State.Live,
                                    onOpenAuth = { showAuthDialog = true },
                                    onCreatePlaylist = { libraryManager.createPlaylist(it) },
                                    onRenamePlaylist = { id, n -> libraryManager.renamePlaylist(id, n) },
                                    onDeletePlaylist = { libraryManager.deletePlaylist(it); if (selectedTab == "Playlist_$it") selectedTab = "Home" },
                                    onPlayPlaylist = { pid ->
                                        val sList = libraryManager.getSongsForPlaylist(pid)
                                        if (sList.isNotEmpty()) audioPlayer.play(sList.first(), queueContext = sList)
                                    },
                                    onOpenImportPlaylist = { showPlaylistImportDialog = true },
                                    onOpenSync = { showSyncDialog = true },
                                    onDialogStateChanged = { isSidebarDialogActive = it }
                                )

                                DesktopMainContent(
                                    selectedTab = selectedTab,
                                    currentUser = currentUser,
                                    currentSong = currentSong,
                                    isPlaying = isPlaying,
                                    playlists = playlists,
                                    libraryManager = libraryManager,
                                    musicRepository = musicRepository,
                                    downloadManager = downloadManager,
                                    palette = palette,
                                    searchFocusRequester = searchFocusRequester,
                                    requestedArtistName = requestedArtistName,
                                    onArtistRequestConsumed = { requestedArtistName = null },
                                    onPlaySong = { audioPlayer.play(it) },
                                    onPlaySongWithQueue = { s, q -> audioPlayer.play(s, queueContext = q) },
                                    onTogglePlayPause = { audioPlayer.togglePlayPause() },
                                    onPlayAll = { if (it.isNotEmpty()) audioPlayer.play(it.first(), queueContext = it) },
                                    onShufflePlay = {
                                        if (it.isNotEmpty()) {
                                            if (!isShuffle) audioPlayer.toggleShuffle()
                                            audioPlayer.play(it.random(), queueContext = it)
                                        }
                                    },
                                    onPlayNext = { audioPlayer.playNextInQueue(it); toastMessage = "Playing next: ${it.title}" },
                                    onAddToQueue = { audioPlayer.addToQueue(it); toastMessage = "Added to queue: ${it.title}" },
                                    onTabSelected = { selectedTab = it },
                                    onOpenAuth = { showAuthDialog = true },
                                    onOpenSync = { showSyncDialog = true },
                                    onOpenEqualizer = { showEqualizerDialog = true },
                                    onOpenDeviceSelector = { audioPlayer.refreshOutputDevices(); showDeviceSelectorDialog = true },
                                    onOpenImportPlaylist = { showPlaylistImportDialog = true },
                                    onShareSong = ::shareSong,
                                    onToast = { toastMessage = it },
                                    onSearchFocusChanged = { isSearchFocused = it },
                                    modifier = Modifier.weight(1f)
                                )

                                if (isLyricsOpen || isQueueOpen) {
                                    DesktopLyricsPanel(
                                        currentSong = currentSong,
                                        lyrics = currentLyrics,
                                        progressMs = progressMs,
                                        isQueueMode = isQueueOpen,
                                        queue = queue,
                                        palette = palette,
                                        onClose = { isLyricsOpen = false; isQueueOpen = false },
                                        onOpenFullscreen = { if (currentSong != null) isFullscreenPlayerOpen = true },
                                        onShareSong = { currentSong?.let(::shareSong) },
                                        onSongSelected = { audioPlayer.play(it) },
                                        onReorderQueue = { from, to -> audioPlayer.reorderQueue(from, to) },
                                        onRemoveFromQueue = { idx -> audioPlayer.removeFromQueue(idx) },
                                        onSeek = { audioPlayer.seekTo(it) }
                                    )
                                }
                            }

                            DesktopPlayerBar(
                                currentSong = currentSong,
                                isPlaying = isPlaying,
                                progressMs = progressMs,
                                volume = volume,
                                isMuted = isMuted,
                                isShuffle = isShuffle,
                                repeatMode = repeatMode,
                                isLyricsOpen = isLyricsOpen,
                                isQueueOpen = isQueueOpen,
                                isLiked = isCurrentSongLiked,
                                isDownloaded = currentSong?.let { downloadManager.isDownloaded(it.id) } ?: false,
                                isDownloading = currentSong?.let { downloadManager.isDownloading(it.id) } ?: false,
                                seekbarStyle = prefs.playback.seekbarStyle,
                                palette = palette,
                                onTogglePlayPause = { audioPlayer.togglePlayPause() },
                                onSkipNext = { audioPlayer.skipNext() },
                                onSkipPrev = { audioPlayer.skipPrevious() },
                                onSeek = { audioPlayer.seekTo(it) },
                                onVolumeChange = { audioPlayer.setVolume(it) },
                                onToggleMute = { audioPlayer.toggleMute() },
                                onToggleShuffle = { audioPlayer.toggleShuffle() },
                                onCycleRepeat = { audioPlayer.cycleRepeatMode() },
                                onToggleLyrics = { isLyricsOpen = !isLyricsOpen; if (isLyricsOpen) isQueueOpen = false },
                                onToggleQueue = { isQueueOpen = !isQueueOpen; if (isQueueOpen) isLyricsOpen = false },
                                onToggleLike = { currentSong?.let { libraryManager.toggleLike(it) } },
                                onToggleDownload = {
                                    currentSong?.let { s ->
                                        if (downloadManager.isDownloaded(s.id)) downloadManager.removeDownload(s.id) else downloadManager.downloadSong(s)
                                    }
                                },
                                onOpenEqualizer = { showEqualizerDialog = true },
                                onOpenDeviceSelector = { audioPlayer.refreshOutputDevices(); showDeviceSelectorDialog = true },
                                onOpenFullscreen = { if (currentSong != null) isFullscreenPlayerOpen = true },
                                onOpenMiniPlayer = { isMiniPlayerMode = true },
                                onArtistClick = { requestedArtistName = it; selectedTab = "Home" }
                            )
                        }

                        if (isFullscreenPlayerOpen && currentSong != null) {
                            DesktopFullScreenPlayer(
                                song = currentSong!!,
                                isPlaying = isPlaying,
                                progressMs = progressMs,
                                volume = volume,
                                isMuted = isMuted,
                                isShuffle = isShuffle,
                                repeatMode = repeatMode,
                                isLiked = isCurrentSongLiked,
                                seekbarStyle = prefs.playback.seekbarStyle,
                                palette = palette,
                                lyrics = currentLyrics,
                                queue = queue,
                                downloadManager = downloadManager,
                                playbackSpeed = playbackSpeed,
                                onSpeedChange = { audioPlayer.setPlaybackSpeed(it) },
                                sleepTimerRemainingSeconds = sleepTimerRemainingSeconds,
                                sleepTimerLabel = sleepTimerLabel,
                                onSetSleepTimerMinutes = { m, lbl -> audioPlayer.setSleepTimerMinutes(m, lbl) },
                                onSetSleepTimerEndOfTrack = { audioPlayer.setSleepTimerEndOfTrack() },
                                onCancelSleepTimer = { audioPlayer.cancelSleepTimer() },
                                onTogglePlayPause = { audioPlayer.togglePlayPause() },
                                onSkipNext = { audioPlayer.skipNext() },
                                onSkipPrev = { audioPlayer.skipPrevious() },
                                onSeek = { audioPlayer.seekTo(it) },
                                onVolumeChange = { audioPlayer.setVolume(it) },
                                onToggleMute = { audioPlayer.toggleMute() },
                                onToggleShuffle = { audioPlayer.toggleShuffle() },
                                onCycleRepeat = { audioPlayer.cycleRepeatMode() },
                                onToggleLike = { libraryManager.toggleLike(currentSong!!) },
                                onToggleDownload = {
                                    val s = currentSong!!
                                    if (downloadManager.isDownloaded(s.id)) downloadManager.removeDownload(s.id) else downloadManager.downloadSong(s)
                                },
                                onOpenEqualizer = { showEqualizerDialog = true },
                                onOpenDeviceSelector = { audioPlayer.refreshOutputDevices(); showDeviceSelectorDialog = true },
                                onShareSong = { shareSong(currentSong!!) },
                                onArtistClick = { requestedArtistName = it; selectedTab = "Home" },
                                onSongSelectedFromQueue = { audioPlayer.play(it) },
                                onReorderQueue = { from, to -> audioPlayer.reorderQueue(from, to) },
                                onRemoveFromQueue = { idx -> audioPlayer.removeFromQueue(idx) },
                                onClose = { isFullscreenPlayerOpen = false }
                            )
                        }

                        AnimatedVisibility(visible = showLaunchSplash, enter = fadeIn(tween(150)), exit = fadeOut(tween(450))) {
                            DesktopLaunchSplash(modifier = Modifier.fillMaxSize())
                        }

                        if (showAuthDialog) {
                            DesktopAuthDialog(
                                userManager = userManager,
                                cloudSync = cloudSync,
                                palette = palette,
                                onDismiss = { showAuthDialog = false },
                                onSignInWithPhone = { showAuthDialog = false; showCloudLink = true }
                            )
                        }

                        if (showCloudLink) {
                            DesktopCloudLinkDialog(cloud = cloudSync, accent = palette.accent, onDismiss = { showCloudLink = false })
                        }

                        if (showSyncDialog) {
                            DesktopSyncDialog(
                                libraryManager = libraryManager,
                                userManager = userManager,
                                themeAccent = palette.accent,
                                onOpenAuth = { showAuthDialog = true },
                                onDismiss = { showSyncDialog = false }
                            )
                        }

                        if (showEqualizerDialog) {
                            DesktopEqualizerDialog(themeAccent = palette.accent, onDismiss = { showEqualizerDialog = false })
                        }

                        if (showDeviceSelectorDialog) {
                            DesktopDeviceSelectorDialog(
                                themeAccent = palette.accent,
                                selectedDeviceName = selectedDeviceName,
                                onDeviceSelected = { selectedDeviceName = it; audioPlayer.setOutputDevice(it) },
                                onDismiss = { showDeviceSelectorDialog = false }
                            )
                        }

                        if (showPlaylistImportDialog) {
                            DesktopPlaylistImportDialog(
                                themeAccent = palette.accent,
                                libraryManager = libraryManager,
                                musicRepository = musicRepository,
                                onDismiss = { showPlaylistImportDialog = false }
                            )
                        }

                        toastMessage?.let { msg ->
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 108.dp)
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(palette.surface)
                                    .border(1.dp, palette.accent.copy(alpha = 0.6f), RoundedCornerShape(24.dp))
                                    .padding(horizontal = 20.dp, vertical = 10.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Check, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(msg, color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
