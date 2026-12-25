package com.example.musicapp.ui.main

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.ui.artist.ArtistScreen
import com.example.musicapp.ui.capsule.SoundCapsuleScreen
import com.example.musicapp.ui.drawer.ProfileDrawerContent
import com.example.musicapp.ui.home.HomeScreen
import com.example.musicapp.ui.library.LibraryScreen
import com.example.musicapp.ui.navigation.Screen
import com.example.musicapp.data.playlist.UserPlaylist
import com.example.musicapp.ui.player.FullScreenPlayerSheet
import com.example.musicapp.ui.player.SpotifyConnectSheet
import com.example.musicapp.ui.playlist.PlaylistScreen
import com.example.musicapp.ui.recents.RecentsScreen
import com.example.musicapp.ui.search.SearchScreen
import com.example.musicapp.ui.settings.SettingsScreen
import com.example.musicapp.ui.settings.StageDirectorDebugScreen
import kotlinx.coroutines.launch

@Composable
fun MainScreen(
    viewModel: MainScreenViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
    modifier: Modifier = Modifier,
    sharedPlaylist: UserPlaylist? = null,
    onSharedPlaylistOpened: () -> Unit = {}
) {
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val currentSong by viewModel.currentSong.collectAsStateWithLifecycle()

    val context = androidx.compose.ui.platform.LocalContext.current
    val settingsManager = remember { com.example.musicapp.data.settings.SettingsManager.getInstance(context) }
    val appTheme by settingsManager.appTheme.collectAsStateWithLifecycle()
    val themeGradientColors = remember(appTheme) { com.example.musicapp.theme.AppThemeHelper.getThemeGradient(appTheme) }
    val themeAccent = remember(appTheme) { com.example.musicapp.theme.AppThemeHelper.getThemeAccent(appTheme) }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // Per-tab back stacks that survive rotation and process death; each screen's own state
    // (scroll position, expanded sections) is kept while it is anywhere in a stack.
    var nav by androidx.compose.runtime.saveable.rememberSaveable(stateSaver = com.example.musicapp.ui.navigation.TabStacks.saver) {
        mutableStateOf(com.example.musicapp.ui.navigation.TabStacks())
    }
    val currentScreen = nav.current
    val screenStateHolder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()

    var isPlayerExpanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var showConnectFromMini by remember { mutableStateOf(false) }
    val stemConsent = remember { com.example.musicapp.data.stems.StemConsentSettings.getInstance(context) }
    val firstRun3dPromptShown by stemConsent.firstRunPromptShown.collectAsStateWithLifecycle()

    if (!com.example.musicapp.BuildConfig.BUNDLED_MODEL && !firstRun3dPromptShown) {
        AlertDialog(
            onDismissRequest = { viewModel.declinePublic3dFromFirstRun() },
            containerColor = Color(0xFF131A26),
            title = { Text("Enable 3D audio?", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Enable 3D audio? (downloads about 57 MB, Wi-Fi only)",
                    color = Color(0xFFCBD5E1)
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.enablePublic3dFromFirstRun() }) {
                    Text("Yes", color = Color(0xFF00F59B), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.declinePublic3dFromFirstRun() }) {
                    Text("No", color = Color(0xFF94A3B8))
                }
            }
        )
    }

    LaunchedEffect(sharedPlaylist) {
        sharedPlaylist?.let { playlist ->
            nav = nav.copy(activeTab = 0).replaceActive(
                listOf(
                    Screen.Home,
                    Screen.Playlist(playlist.id, playlist.name, playlist.coverUrl, "Playlist • ${playlist.creator}")
                )
            )
            onSharedPlaylistOpened()
        }
    }

    fun navigateTo(screen: Screen) {
        val tab = com.example.musicapp.ui.navigation.TabStacks.tabOf(screen)
        nav = if (tab != null) nav.copy(activeTab = tab) else nav.push(screen)
    }

    fun popBack() {
        val before = nav
        val after = before.pop()
        // Forget the saved state of the screen that was popped.
        if (after.stacks[before.activeTab].size < before.stacks[before.activeTab].size) {
            screenStateHolder.removeState("${before.activeTab}:${before.stacks[before.activeTab].lastIndex}:${before.current.hashCode()}")
        }
        nav = after
    }

    fun switchTab(screen: Screen) {
        val tab = com.example.musicapp.ui.navigation.TabStacks.tabOf(screen) ?: return
        nav = nav.selectTab(tab)
    }

    BackHandler(enabled = nav.canGoBack || isPlayerExpanded) {
        if (isPlayerExpanded) {
            isPlayerExpanded = false
        } else {
            popBack()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ProfileDrawerContent(
                onNavigate = { screen ->
                    scope.launch { drawerState.close() }
                    navigateTo(screen)
                },
                onClose = {
                    scope.launch { drawerState.close() }
                }
            )
        }
    ) {
        BoxWithConstraints(modifier = modifier.fillMaxSize().background(Color(0xFF121212))) {
            // Tablets, foldables and landscape get a side navigation rail instead of the bottom bar.
            val wideLayout = maxWidth >= 600.dp
            val railWidth = if (wideLayout) 88.dp else 0.dp
            // Main Content Area
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = railWidth)
                    .background(
                        brush = Brush.verticalGradient(
                            colors = themeGradientColors,
                            startY = 0f,
                            endY = 1200f
                        )
                    )
            ) {
                val entryKey = "${nav.activeTab}:${nav.stacks[nav.activeTab].lastIndex}:${currentScreen.hashCode()}"
                screenStateHolder.SaveableStateProvider(entryKey) {
                when (currentScreen) {
                    is Screen.Home -> HomeScreen(
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onNavigate = { navigateTo(it) },
                        viewModel = viewModel
                    )
                    is Screen.Search -> SearchScreen(
                        viewModel = viewModel,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onNavigate = { navigateTo(it) },
                        onOpenPlayer = { if (currentSong != null) isPlayerExpanded = true }
                    )
                    is Screen.Library -> LibraryScreen(
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onNavigate = { navigateTo(it) },
                        viewModel = viewModel
                    )
                    is Screen.Playlist -> PlaylistScreen(
                        playlistId = currentScreen.playlistId,
                        title = currentScreen.title,
                        coverUrl = currentScreen.coverUrl,
                        creator = currentScreen.subtitle.removePrefix("Playlist • "),
                        savesAndDuration = currentScreen.saves,
                        unmatchedTracks = currentScreen.unmatchedTracks,
                        viewModel = viewModel,
                        onBack = { popBack() },
                        onNavigate = { navigateTo(it) }
                    )
                    is Screen.Artist -> ArtistScreen(
                        artistName = currentScreen.artistName,
                        imageUrl = currentScreen.imageUrl,
                        monthlyListeners = currentScreen.listeners,
                        viewModel = viewModel,
                        onBack = { popBack() },
                        onNavigate = { navigateTo(it) }
                    )
                    is Screen.Settings -> SettingsScreen(
                        onBack = { popBack() },
                        onOpenDirectorDebug = { navigateTo(Screen.StageDirectorDebug) }
                    )
                    is Screen.StageDirectorDebug -> StageDirectorDebugScreen(
                        viewModel = viewModel,
                        onBack = { popBack() }
                    )
                    is Screen.Recents -> RecentsScreen(
                        onBack = { popBack() },
                        viewModel = viewModel,
                        onNavigate = { navigateTo(it) }
                    )
                    is Screen.SoundCapsule -> SoundCapsuleScreen(
                        onBack = { popBack() },
                        viewModel = viewModel,
                        onNavigate = { navigateTo(it) }
                    )
                    is Screen.Album -> com.example.musicapp.ui.album.AlbumScreen(
                        screen = currentScreen,
                        viewModel = viewModel,
                        onBack = { popBack() },
                        onNavigate = { navigateTo(it) }
                    )
                    is Screen.Show -> com.example.musicapp.ui.show.ShowScreen(
                        screen = currentScreen,
                        viewModel = viewModel,
                        onBack = { popBack() }
                    )
                    is Screen.Mix -> com.example.musicapp.ui.mix.MixScreen(
                        screen = currentScreen,
                        viewModel = viewModel,
                        onBack = { popBack() },
                        onNavigate = { navigateTo(it) }
                    )
                }
                }
            }

            // Bottom Navigation and Floating MiniPlayer Overlay
            if (!isPlayerExpanded) {
                // Use one blue-tinted translucent surface behind both the tabs
                // and the system gesture inset, with no separate edge strip.
                val navigationBarColor = Color(0xE80A1018)
                Column(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = railWidth)) {
                    // Floating MiniPlayer
                    if (currentSong != null) {
                        FloatingCapsulePlayer(
                            song = currentSong!!,
                            isPlaying = isPlaying,
                            viewModel = viewModel,
                            onClick = { isPlayerExpanded = true },
                            onOpenConnect = { showConnectFromMini = true },
                            accentColor = themeAccent
                        )
                    }

                    // Draw the same surface behind the system inset so the panel
                    // reaches the physical bottom edge without a color break.
                    if (!wideLayout) Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(navigationBarColor)
                            .navigationBarsPadding()
                    ) {
                        NavigationBar(
                            containerColor = Color.Transparent,
                            contentColor = Color.White,
                            windowInsets = WindowInsets(0, 0, 0, 0),
                            modifier = Modifier.fillMaxWidth().height(64.dp)
                        ) {
                            val isHome = nav.activeTab == 0
                            val isSearch = nav.activeTab == 1
                            val isLibrary = nav.activeTab == 2

                            val navItemColors = NavigationBarItemDefaults.colors(
                                selectedIconColor = themeAccent,
                                unselectedIconColor = Color(0xFF94A3B8),
                                selectedTextColor = themeAccent,
                                unselectedTextColor = Color(0xFF94A3B8),
                                indicatorColor = Color.Transparent
                            )

                            NavigationBarItem(
                                icon = { Icon(Icons.Default.Home, contentDescription = "Home", modifier = Modifier.size(28.dp)) },
                                label = { Text("Home", style = MaterialTheme.typography.labelSmall) },
                                selected = isHome,
                                onClick = { switchTab(Screen.Home) },
                                colors = navItemColors
                            )
                            NavigationBarItem(
                                icon = { Icon(Icons.Default.Search, contentDescription = "Search", modifier = Modifier.size(28.dp)) },
                                label = { Text("Search", style = MaterialTheme.typography.labelSmall) },
                                selected = isSearch,
                                onClick = { switchTab(Screen.Search) },
                                colors = navItemColors
                            )
                            NavigationBarItem(
                                icon = { Icon(Icons.Default.LibraryMusic, contentDescription = "Your Library", modifier = Modifier.size(28.dp)) },
                                label = { Text("Your Library", style = MaterialTheme.typography.labelSmall) },
                                selected = isLibrary,
                                onClick = { switchTab(Screen.Library) },
                                colors = navItemColors
                            )
                        }
                    } else Spacer(Modifier.navigationBarsPadding().height(8.dp))
                }

                if (wideLayout) {
                    NavigationRail(
                        modifier = Modifier.align(Alignment.CenterStart).fillMaxHeight().width(railWidth),
                        containerColor = navigationBarColor,
                        contentColor = Color.White
                    ) {
                        Spacer(Modifier.statusBarsPadding().height(24.dp))
                        val railColors = NavigationRailItemDefaults.colors(
                            selectedIconColor = themeAccent,
                            unselectedIconColor = Color(0xFF94A3B8),
                            selectedTextColor = themeAccent,
                            unselectedTextColor = Color(0xFF94A3B8),
                            indicatorColor = Color.Transparent
                        )
                        listOf(
                            Triple(Screen.Home, Icons.Default.Home, "Home"),
                            Triple(Screen.Search, Icons.Default.Search, "Search"),
                            Triple(Screen.Library, Icons.Default.LibraryMusic, "Your Library")
                        ).forEachIndexed { index, (screen, icon, label) ->
                            NavigationRailItem(
                                selected = nav.activeTab == index,
                                onClick = { switchTab(screen) },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                colors = railColors
                            )
                        }
                    }
                }
            }

            // Full Screen Player Animated Overlay
            AnimatedVisibility(
                visible = isPlayerExpanded,
                enter = slideInVertically(initialOffsetY = { it }),
                exit = slideOutVertically(targetOffsetY = { it }),
                modifier = Modifier.fillMaxSize()
            ) {
                if (currentSong != null) {
                    FullScreenPlayerSheet(
                        song = currentSong!!,
                        viewModel = viewModel,
                        onClose = { isPlayerExpanded = false },
                        onNavigateToArtist = { artistName ->
                            isPlayerExpanded = false
                            navigateTo(Screen.Artist(artistName.trim()))
                        },
                        onNavigateToAlbum = { albumTitle, artistName, coverUrl ->
                            isPlayerExpanded = false
                            navigateTo(Screen.Album(0L, albumTitle, artistName, coverUrl))
                        }
                    )
                }
            }
            // Connect Sheet from MiniPlayer
            if (showConnectFromMini && currentSong != null) {
                SpotifyConnectSheet(
                    song = currentSong!!,
                    onDismiss = { showConnectFromMini = false }
                )
            }
        }
    }
}

@Composable
fun FloatingCapsulePlayer(
    song: SongInfo,
    isPlaying: Boolean,
    viewModel: MainScreenViewModel? = null,
    onClick: () -> Unit,
    onOpenConnect: () -> Unit = {},
    accentColor: Color = Color(0xFF00F59B)
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val playlistManager = remember { com.example.musicapp.data.playlist.PlaylistManager.getInstance(context) }
    val audioDeviceManager = remember { com.example.musicapp.ui.util.AudioDeviceManager.getInstance(context) }
    val devices by audioDeviceManager.devices.collectAsStateWithLifecycle()
    val activeDeviceId by audioDeviceManager.activeDeviceId.collectAsStateWithLifecycle()
    val activeDevice = remember(devices, activeDeviceId) { audioDeviceManager.getActiveDevice() }

    val likedSongs by playlistManager.likedSongs.collectAsStateWithLifecycle()
    val isLiked = remember(likedSongs, song.videoId) { playlistManager.isLiked(song.videoId) }

    var playBounced by remember { mutableStateOf(false) }
    val playScale by animateFloatAsState(
        targetValue = if (playBounced) 1.25f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        finishedListener = { playBounced = false },
        label = "capsulePlayBounce"
    )

    var heartBounced by remember { mutableStateOf(false) }
    val heartScale by animateFloatAsState(
        targetValue = if (heartBounced) 1.3f else 1.0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        finishedListener = { heartBounced = false },
        label = "capsuleHeartBounce"
    )

    var dragX by remember { mutableStateOf(0f) }
    var dragY by remember { mutableStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .shadow(elevation = 14.dp, shape = RoundedCornerShape(22.dp), spotColor = accentColor)
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(Color(0xF00F1722), Color(0xF5090E15))
                )
            )
            .border(
                1.dp,
                Brush.horizontalGradient(listOf(accentColor.copy(alpha = 0.45f), Color(0x3300D2FF))),
                RoundedCornerShape(22.dp)
            )
            .pointerInput(Unit) {
                detectDragGestures(
                    onDrag = { change, dragAmount ->
                        change.consume()
                        dragX += dragAmount.x
                        dragY += dragAmount.y
                    },
                    onDragEnd = {
                        if (dragY < -50f) {
                            onClick()
                        } else if (dragX < -60f) {
                            viewModel?.skipToNext()
                        } else if (dragX > 60f) {
                            viewModel?.skipToPrevious()
                        }
                        dragX = 0f
                        dragY = 0f
                    },
                    onDragCancel = {
                        dragX = 0f
                        dragY = 0f
                    }
                )
            }
            .clickable(onClick = onClick)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .border(1.dp, accentColor.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                ) {
                    com.example.musicapp.ui.components.TrackArtwork(
                        model = song.albumArtUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { onOpenConnect() }
                    ) {
                        Icon(
                            imageVector = activeDevice.icon,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = activeDevice.name,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = accentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Connect Device Button
                IconButton(
                    onClick = onOpenConnect,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(
                        imageVector = activeDevice.icon,
                        contentDescription = "Audio Routing",
                        tint = accentColor,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Heart Button
                IconButton(
                    onClick = {
                        heartBounced = true
                        playlistManager.toggleLike(song)
                    },
                    modifier = Modifier.size(34.dp).scale(heartScale)
                ) {
                    Icon(
                        imageVector = if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = "Like",
                        tint = if (isLiked) Color(0xFFFF416C) else Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Play / Pause glowing pill button
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .scale(playScale)
                        .clip(CircleShape)
                        .background(accentColor)
                        .clickable {
                            playBounced = true
                            viewModel?.togglePlayPause()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = Color.Black,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Rivara Song-Barcode Scrubber (unique per song, draggable cursor to seek back/forward)
            val currentPosition = viewModel?.currentPosition?.collectAsStateWithLifecycle()?.value ?: 0L
            val duration = viewModel?.duration?.collectAsStateWithLifecycle()?.value ?: (song.durationSeconds * 1000L)
            com.example.musicapp.ui.player.SongBarcodeSlider(
                songId = song.videoId,
                currentPositionMs = currentPosition,
                totalDurationMs = duration,
                onSeek = { targetMs -> viewModel?.seekTo(targetMs) },
                activeColor = accentColor,
                compact = true,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
            )
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
fun MiniPlayerProgressBar(
    viewModel: MainScreenViewModel? = null,
    modifier: Modifier = Modifier,
    accentColor: Color = Color(0xFF00F59B)
) {
    val currentPosition = viewModel?.currentPosition?.collectAsStateWithLifecycle()?.value ?: 0L
    val duration = viewModel?.duration?.collectAsStateWithLifecycle()?.value ?: 0L
    val totalDuration = if (duration > 0) duration else 216000L
    val progress = (currentPosition.toFloat() / totalDuration.toFloat()).coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = androidx.compose.animation.core.tween(durationMillis = 350),
        label = "miniPlayerProgress"
    )

    androidx.compose.foundation.Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(7.dp)
            .padding(horizontal = 10.dp)
    ) {
        val barHeight = size.height * 0.66f
        val top = (size.height - barHeight) / 2f
        val radius = androidx.compose.ui.geometry.CornerRadius(barHeight / 2f)
        drawRoundRect(Color(0x55242E3B), topLeft = androidx.compose.ui.geometry.Offset(0f, top), size = androidx.compose.ui.geometry.Size(size.width, barHeight), cornerRadius = radius)
        val fillWidth = size.width * animatedProgress
        if (fillWidth > 0f) {
            drawRoundRect(
                brush = Brush.horizontalGradient(listOf(Color(0xFF536DFF), accentColor), endX = size.width),
                topLeft = androidx.compose.ui.geometry.Offset(0f, top),
                size = androidx.compose.ui.geometry.Size(fillWidth, barHeight),
                cornerRadius = radius
            )
            drawCircle(accentColor.copy(alpha = 0.35f), radius = barHeight * 1.15f, center = androidx.compose.ui.geometry.Offset(fillWidth, size.height / 2f))
            drawCircle(Color.White, radius = barHeight * 0.42f, center = androidx.compose.ui.geometry.Offset(fillWidth, size.height / 2f))
        }
    }
}
