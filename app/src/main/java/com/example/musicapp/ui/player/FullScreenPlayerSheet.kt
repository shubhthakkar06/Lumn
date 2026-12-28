package com.example.musicapp.ui.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Velocity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.musicapp.ui.components.TrackArtwork
import com.example.musicapp.data.download.DownloadStatus
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.lyrics.LyricLine
import com.example.musicapp.data.lyrics.LyricsManager
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.PlaylistManager
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.theme.AppThemeHelper
import com.example.musicapp.ui.main.MainScreenViewModel
import com.example.musicapp.ui.util.rememberDynamicGradient

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullScreenPlayerSheet(
    song: SongInfo,
    viewModel: MainScreenViewModel,
    onClose: () -> Unit,
    onNavigateToArtist: ((String) -> Unit)? = null,
    onNavigateToAlbum: ((albumTitle: String, artist: String, coverUrl: String) -> Unit)? = null
) {
    val context = LocalContext.current
    val settingsManager = remember { SettingsManager.getInstance(context) }
    val appTheme by settingsManager.appTheme.collectAsStateWithLifecycle()
    val themeAccent = remember(appTheme) { AppThemeHelper.getThemeAccent(appTheme) }
    val playlistManager = remember { PlaylistManager.getInstance(context) }
    val downloadManager = remember { MusicDownloadManager.getInstance(context) }
    val currentUser by remember { UserManager.getInstance(context).currentUser }.collectAsStateWithLifecycle()
    val lyricsManager = remember { LyricsManager.getInstance(context) }

    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val currentPosition by viewModel.currentPosition.collectAsStateWithLifecycle()
    val duration by viewModel.duration.collectAsStateWithLifecycle()
    val isShuffle by viewModel.isShuffle.collectAsStateWithLifecycle()
    val isRepeat by viewModel.isRepeat.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle()
    val currentQueue by viewModel.currentQueue.collectAsStateWithLifecycle()
    val upcomingQueue = remember(currentQueue, song.videoId) { viewModel.getUpcomingQueue() }

    val likedSongs by playlistManager.likedSongs.collectAsStateWithLifecycle()
    val isLiked = remember(likedSongs, song.videoId) { playlistManager.isLiked(song.videoId) }

    val downloadStates by downloadManager.downloadStates.collectAsStateWithLifecycle()
    val downloadStatus = downloadStates[song.videoId] ?: DownloadStatus.NotDownloaded

    var showConnectDialog by remember { mutableStateOf(false) }
    var showOptionsDialog by remember { mutableStateOf(false) }
    var showQueueDialog by remember { mutableStateOf(false) }
    var showAudioEffectsSheet by remember { mutableStateOf(false) }
    var isLyricsExpanded by remember { mutableStateOf(false) }
    val soundOutput by viewModel.soundOutput.collectAsStateWithLifecycle()
    val soundSettings by viewModel.soundSettings.collectAsStateWithLifecycle()
    val useBarcodeSeekbar by settingsManager.useBarcodeSeekbar.collectAsStateWithLifecycle()

    // Dynamic gradient extracted from artwork
    val gradientColors = rememberDynamicGradient(song.albumArtUrl)

    // Genre-adaptive lyrics typography helper
    val lyricStyle = remember(song.videoId) { LyricsTypographyHelper.getFontStyle(song) }

    // Similar Songs & Fans Also Like
    var similarSongs by remember(song.videoId) { mutableStateOf<List<SongInfo>>(emptyList()) }
    var similarArtists by remember(song.artist) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    LaunchedEffect(song.videoId) {
        if (!song.isEpisode) {
            similarSongs = runCatching {
                com.example.musicapp.data.recommend.RecommendationEngine.getInstance(context).songRadio(song, 8).drop(1).take(5)
            }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(song.artist) {
        if (!song.isEpisode) {
            val primary = song.artist.split(",", "&").first().trim()
            val names = runCatching { com.example.musicapp.data.catalog.DeezerArtists.relatedArtistNames(primary, 6) }.getOrDefault(emptyList())
            similarArtists = names.map { name ->
                name to (runCatching { com.example.musicapp.data.catalog.SaavnCatalog.findArtist(name)?.imageUrl }.getOrNull().orEmpty())
            }
        }
    }

    // Lyrics State
    var lyrics by remember(song.videoId) { mutableStateOf<List<LyricLine>>(emptyList()) }
    LaunchedEffect(song.videoId) {
        lyrics = lyricsManager.getLyrics(song.title, song.artist, song.albumName, song.durationSeconds)
    }

    // LRCLIB timestamps are used directly; a fixed offset desynchronizes alternate recordings.
    val lyricSyncOffsetMs = 0L
    val hasSyncedLyrics = remember(lyrics) { lyrics.any { it.timestampMs > 0L } }
    val activeLyricIndex = remember(lyrics, currentPosition) {
        if (lyrics.isEmpty() || !hasSyncedLyrics) -1
        else {
            val adjustedPos = currentPosition - lyricSyncOffsetMs
            val firstTimestamp = lyrics.firstOrNull()?.timestampMs ?: 0L
            if (adjustedPos < firstTimestamp) {
                -1
            } else {
                lyrics.indexOfLast { it.timestampMs <= adjustedPos }
            }
        }
    }

    val lyricsListState = rememberLazyListState()
    LaunchedEffect(activeLyricIndex, isLyricsExpanded) {
        if (isLyricsExpanded) {
            if (activeLyricIndex in lyrics.indices) {
                val targetIndex = (activeLyricIndex - 1).coerceAtLeast(0)
                lyricsListState.animateScrollToItem(targetIndex)
            } else if (activeLyricIndex < 0) {
                lyricsListState.animateScrollToItem(0)
            }
        }
    }

    val totalDuration = if (duration > 0) duration else 216000L

    // Spring bouncy scale for play button
    var playButtonBounced by remember { mutableStateOf(false) }
    val playButtonScale by animateFloatAsState(
        targetValue = if (playButtonBounced) 1.15f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        finishedListener = { playButtonBounced = false },
        label = "playBounce"
    )

    // Spring bouncy scale for heart button
    var heartBounced by remember { mutableStateOf(false) }
    val heartScale by animateFloatAsState(
        targetValue = if (heartBounced) 1.25f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        finishedListener = { heartBounced = false },
        label = "heartBounce"
    )

    fun shareCurrentSong() {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, song.title)
            val id = Uri.encode(song.videoId)
            val title = Uri.encode(song.title)
            val artist = Uri.encode(song.artist)
            val art = Uri.encode(song.albumArtUrl)
            val appLink = "https://lumnmusic.streamlit.app/?song=$id&title=$title&artist=$artist&art=$art"
            putExtra(Intent.EXTRA_TEXT, "Listen to \"${song.title}\" by ${song.artist}\n$appLink\n\nOpen directly in Rivara: rivara://song/$id?title=$title&artist=$artist&art=$art")
        }
        context.startActivity(Intent.createChooser(shareIntent, "Share song via"))
    }

    val scrollState = rememberScrollState()
    var swipeOffsetY by remember { mutableFloatStateOf(0f) }
    val animatedOffsetY by animateFloatAsState(targetValue = swipeOffsetY, label = "swipeDismiss")
    val dismissThresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 72.dp.toPx() }
    var horizontalDragArtwork by remember { mutableFloatStateOf(0f) }

    val handleDragState = rememberDraggableState { delta ->
        swipeOffsetY = (swipeOffsetY + delta).coerceAtLeast(0f)
    }

    val nestedScrollConnection = remember(dismissThresholdPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (swipeOffsetY > 0f && available.y != 0f) {
                    val consumed = available.y.coerceAtLeast(-swipeOffsetY)
                    swipeOffsetY = (swipeOffsetY + consumed).coerceAtLeast(0f)
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && scrollState.value == 0 && available.y > 0f) {
                    swipeOffsetY = (swipeOffsetY + available.y).coerceAtLeast(0f)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (swipeOffsetY > 0f) {
                    if (swipeOffsetY > dismissThresholdPx || available.y > 900f) {
                        onClose()
                    } else {
                        swipeOffsetY = 0f
                    }
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (swipeOffsetY > 0f) {
                    if (swipeOffsetY > dismissThresholdPx || available.y > 900f) {
                        onClose()
                    } else {
                        swipeOffsetY = 0f
                    }
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    val isLightSystem = !androidx.compose.foundation.isSystemInDarkTheme()
    val backdropBase = if (isLightSystem) Color(0xFFF3F6FA) else Color(0xFF090D14)
    val backdropOverlayBottom = if (isLightSystem) Color(0xEEDFE7F2) else Color(0xEE080B10)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { androidx.compose.ui.unit.IntOffset(0, animatedOffsetY.toInt()) }
            .nestedScroll(nestedScrollConnection)
            .background(backdropBase)
    ) {
        // Rich blurred full-bleed thumbnail backdrop + palette scrim (instead of flat solid dark fill)
        if (song.albumArtUrl.isNotBlank()) {
            TrackArtwork(
                model = song.albumArtUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = if (isLightSystem) 0.22f else 0.42f
                        scaleX = 1.18f
                        scaleY = 1.18f
                    }
                    .blur(64.dp)
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = if (isLightSystem) {
                            listOf(
                                gradientColors.first().copy(alpha = 0.16f),
                                gradientColors.last().copy(alpha = 0.24f),
                                backdropOverlayBottom
                            )
                        } else {
                            listOf(
                                gradientColors.first().copy(alpha = 0.72f),
                                gradientColors.last().copy(alpha = 0.84f),
                                backdropOverlayBottom
                            )
                        },
                        startY = 0f,
                        endY = 1700f
                    )
                )
        )
        FullScreenPlayerBody(
            song = song,
            totalDuration = totalDuration,
            currentPosition = currentPosition,
            isPlaying = isPlaying,
            isShuffle = isShuffle,
            isRepeat = isRepeat,
            repeatMode = repeatMode,
            isLiked = isLiked,
            canLike = !currentUser.isGuest,
            downloadStatus = downloadStatus,
            useBarcodeSeekbar = useBarcodeSeekbar,
            themeAccent = themeAccent,
            gradientColors = gradientColors,
            soundOutput = soundOutput,
            soundSettings = soundSettings,
            availableVideoId = viewModel.availableVideoId.collectAsStateWithLifecycle().value,
            isVideoMode = viewModel.isVideoMode.collectAsStateWithLifecycle().value,
            lyrics = lyrics,
            activeLyricIndex = activeLyricIndex,
            lyricStyle = lyricStyle,
            similarSongs = similarSongs,
            similarArtists = similarArtists,
            playButtonScale = playButtonScale,
            heartScale = heartScale,
            lightTheme = isLightSystem,
            onClose = onClose,
            onOpenOptions = { showOptionsDialog = true },
            onSelectVideoMode = { enabled -> viewModel.setVideoMode(enabled) },
            videoContent = {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { ctx ->
                        androidx.media3.ui.PlayerView(ctx).apply {
                            useController = false
                            setShutterBackgroundColor(android.graphics.Color.BLACK)
                            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                            viewModel.attachVideo(this)
                        }
                    },
                    onRelease = { it.player = null },
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black)
                )
            },
            onSkipNext = { viewModel.skipToNext() },
            onSkipPrevious = { viewModel.skipToPrevious() },
            onTogglePlayPause = {
                playButtonBounced = true
                viewModel.togglePlayPause()
            },
            onToggleShuffle = { viewModel.toggleShuffle() },
            onToggleRepeat = { viewModel.toggleRepeat() },
            onSeek = { viewModel.seekTo(it) },
            onToggleLike = {
                heartBounced = true
                playlistManager.toggleLike(song)
            },
            onDownload = {
                if (downloadStatus is DownloadStatus.NotDownloaded) {
                    downloadManager.downloadSong(song)
                }
            },
            onNavigateToArtist = onNavigateToArtist,
            onExpandLyrics = { isLyricsExpanded = true },
            onOpenAudioEffects = { showAudioEffectsSheet = true },
            onShare = { shareCurrentSong() },
            onOpenQueue = { showQueueDialog = true },
            onPlaySimilarSong = { viewModel.playSong(it) },
            onPlayNextSimilar = { simSong ->
                viewModel.playNext(simSong)
                Toast.makeText(context, "Playing next: ${simSong.title}", Toast.LENGTH_SHORT).show()
            },
            onSwipeDismiss = { swipeOffsetY = 0f },
            onDragDelta = { delta -> swipeOffsetY = (swipeOffsetY + delta).coerceAtLeast(0f) },
            onSwipeEnd = { velocity ->
                if (swipeOffsetY > dismissThresholdPx || velocity > 900f) onClose()
                else swipeOffsetY = 0f
            },
            scrollState = scrollState
        )

        // Full Screen Translucent Synchronized Lyrics View with Genre Typography
        AnimatedVisibility(visible = isLyricsExpanded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                (gradientColors.firstOrNull() ?: Color(0xFF1B3B4B)).copy(alpha = 0.97f),
                                Color(0xF70A0E17),
                                Color(0xFC06080E)
                            )
                        )
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 24.dp)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { isLyricsExpanded = false }) {
                            Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Close", tint = Color.White, modifier = Modifier.size(32.dp))
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = song.title,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontFamily = lyricStyle.fontFamily,
                                    fontStyle = lyricStyle.fontStyle,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                com.example.musicapp.ui.components.ClickableArtistText(
                                    artistText = song.artist,
                                    onArtistClick = if (song.isEpisode || onNavigateToArtist == null) null else { artist ->
                                        isLyricsExpanded = false
                                        onNavigateToArtist(artist)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFA0A0A0)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "• ${lyricStyle.genreLabel}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF00F59B)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(32.dp))
                    }

                    if (lyrics.isNotEmpty() && !hasSyncedLyrics) {
                        Text(
                            "Lyrics available · not synced to playback",
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFB9A6D8)
                        )
                    }

                    // Lyrics list; tapping seeks only when the source has timestamps.
                    LazyColumn(
                        state = lyricsListState,
                        contentPadding = PaddingValues(top = 80.dp, bottom = 220.dp),
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 12.dp)
                    ) {
                        itemsIndexed(lyrics, key = { index, item -> "${item.timestampMs}_$index" }) { index, line ->
                            val isCurrent = index == activeLyricIndex

                            val animatedScale by animateFloatAsState(
                                targetValue = if (hasSyncedLyrics && isCurrent) 1.07f else 1f,
                                animationSpec = spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessLow),
                                label = "lyricScale"
                            )
                            val animatedAlpha by animateFloatAsState(
                                targetValue = if (!hasSyncedLyrics || isCurrent) 1.0f else 0.48f,
                                animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing),
                                label = "lyricAlpha"
                            )
                            val animatedColor by animateColorAsState(
                                targetValue = if (!hasSyncedLyrics || isCurrent) Color.White else Color(0x99FFFFFF),
                                animationSpec = tween(durationMillis = 400),
                                label = "lyricColor"
                            )

                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        scaleX = animatedScale
                                        scaleY = animatedScale
                                        alpha = animatedAlpha
                                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                                    }
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = hasSyncedLyrics) { viewModel.seekTo(line.timestampMs) }
                                    .padding(vertical = 10.dp, horizontal = 4.dp)
                            ) {
                                Text(
                                    text = line.text,
                                    style = MaterialTheme.typography.headlineSmall.copy(
                                        fontFamily = lyricStyle.fontFamily,
                                        fontStyle = lyricStyle.fontStyle,
                                        fontWeight = if (!hasSyncedLyrics || isCurrent) lyricStyle.activeWeight else lyricStyle.inactiveWeight,
                                        letterSpacing = lyricStyle.letterSpacing,
                                        fontSize = 24.sp,
                                        lineHeight = 34.sp
                                    ),
                                    color = animatedColor
                                )
                            }
                        }
                    }

                    // Bottom Controls Row in Expanded Lyrics (Matching Screenshot 133846)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { shareCurrentSong() }) {
                            Icon(Icons.Default.Share, contentDescription = "Share", tint = Color.White, modifier = Modifier.size(24.dp))
                        }
                        IconButton(onClick = { showOptionsDialog = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Options", tint = Color.White, modifier = Modifier.size(24.dp))
                        }
                    }

                    // Seekbar in lyrics screen hoisted
                    PlayerProgressBarSection(
                        viewModel = viewModel,
                        songId = song.videoId,
                        totalDuration = totalDuration,
                        useBarcode = useBarcodeSeekbar,
                        activeColor = themeAccent
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    // Play/Pause circular button centered
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                                .clickable { viewModel.togglePlayPause() },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(36.dp)
                            )
                        }
                    }
                }
            }
        }

        // Spotify Connect Bottom Sheet
        if (showConnectDialog) {
            SpotifyConnectSheet(
                song = song,
                onDismiss = { showConnectDialog = false }
            )
        }

        // Player Options Bottom Sheet
        if (showOptionsDialog) {
            PlayerOptionsSheet(
                song = song,
                onDismiss = { showOptionsDialog = false },
                onPlayNext = {
                    viewModel.playNext(song)
                    android.widget.Toast.makeText(context, "Playing next: ${song.title}", android.widget.Toast.LENGTH_SHORT).show()
                    showOptionsDialog = false
                },
                onAddToQueue = {
                    viewModel.addToQueue(song)
                    android.widget.Toast.makeText(context, "Added to queue: ${song.title}", android.widget.Toast.LENGTH_SHORT).show()
                    showOptionsDialog = false
                },
                onViewArtist = { artistName ->
                    showOptionsDialog = false
                    onClose()
                    onNavigateToArtist?.invoke(artistName)
                },
                onViewAlbum = onNavigateToAlbum?.let { openAlbum ->
                    { albumTitle, artistName, coverUrl ->
                        showOptionsDialog = false
                        onClose()
                        openAlbum(albumTitle, artistName, coverUrl)
                    }
                }
            )
        }

        // Up Next Queue Bottom Sheet
        if (showQueueDialog) {
            QueueSheet(
                currentSong = song,
                queue = upcomingQueue,
                onSongSelected = { index, _ -> viewModel.playUpcomingQueueItem(index) },
                onMoveItem = viewModel::moveUpcomingQueueItem,
                onArtistClick = onNavigateToArtist?.let { navigate ->
                    { artist ->
                        showQueueDialog = false
                        navigate(artist)
                    }
                },
                onDismiss = { showQueueDialog = false }
            )
        }

        // Adaptive Audio Effects & EQ Bottom Sheet
        if (showAudioEffectsSheet) {
            AudioEffectsSheet(
                viewModel = viewModel,
                onDismiss = { showAudioEffectsSheet = false }
            )
        }
    }
}

@Composable
fun FullScreenPlayerBody(
    song: SongInfo,
    totalDuration: Long,
    currentPosition: Long,
    isPlaying: Boolean,
    isShuffle: Boolean,
    isRepeat: Boolean,
    repeatMode: Int,
    isLiked: Boolean,
    canLike: Boolean,
    downloadStatus: DownloadStatus,
    useBarcodeSeekbar: Boolean,
    themeAccent: Color,
    gradientColors: List<Color>,
    soundOutput: com.example.musicapp.audio.SoundEngine.Output,
    soundSettings: com.example.musicapp.audio.SoundSettings,
    availableVideoId: String?,
    isVideoMode: Boolean,
    lyrics: List<LyricLine>,
    activeLyricIndex: Int,
    lyricStyle: LyricsTypographyHelper.LyricFontStyle,
    similarSongs: List<SongInfo>,
    similarArtists: List<Pair<String, String>>,
    playButtonScale: Float = 1f,
    heartScale: Float = 1f,
    lightTheme: Boolean = false,
    onClose: () -> Unit = {},
    onOpenOptions: () -> Unit = {},
    onSelectVideoMode: (Boolean) -> Unit = {},
    videoContent: @Composable () -> Unit = {},
    onSkipNext: () -> Unit = {},
    onSkipPrevious: () -> Unit = {},
    onTogglePlayPause: () -> Unit = {},
    onToggleShuffle: () -> Unit = {},
    onToggleRepeat: () -> Unit = {},
    onSeek: (Long) -> Unit = {},
    onToggleLike: () -> Unit = {},
    onDownload: () -> Unit = {},
    onNavigateToArtist: ((String) -> Unit)? = null,
    onExpandLyrics: () -> Unit = {},
    onOpenAudioEffects: () -> Unit = {},
    onShare: () -> Unit = {},
    onOpenQueue: () -> Unit = {},
    onPlaySimilarSong: (SongInfo) -> Unit = {},
    onPlayNextSimilar: (SongInfo) -> Unit = {},
    onSwipeDismiss: () -> Unit = {},
    onDragDelta: (Float) -> Unit = {},
    onSwipeEnd: (Float) -> Unit = {},
    scrollState: androidx.compose.foundation.ScrollState = rememberScrollState()
) {
    val handleDragState = rememberDraggableState { onDragDelta(it) }
    var horizontalDragArtwork by remember { mutableFloatStateOf(0f) }

    val primaryText = if (lightTheme) Color(0xFF0F172A) else Color.White
    val secondaryText = if (lightTheme) Color(0xFF475569) else Color(0xFFA0A0A0)
    val accentColor = if (lightTheme) Color(0xFF009965) else themeAccent
    val accentSecondary = if (lightTheme) Color(0xFF0284C7) else Color(0xFF00D2FF)
    val inactiveBarColor = if (lightTheme) Color(0x330F172A) else Color(0x45FFFFFF)
    val thumbColor = if (lightTheme) Color(0xFF0F172A) else Color.White
    val pillBg = if (lightTheme) Color(0x140F172A) else Color(0x33FFFFFF)
    val handleBg = if (lightTheme) Color(0x330F172A) else Color(0x66FFFFFF)
    val cardBg = if (lightTheme) Color(0xEFFFFFFF) else Color(0xFF141922)
    val cardBorder = if (lightTheme) Color(0x220F172A) else Color(0xFF232B3A)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
    ) {
        val horizontalPadding = if (maxWidth < 360.dp) 20.dp else 24.dp
        val maxContentWidth = (maxWidth - horizontalPadding * 2).coerceAtLeast(240.dp)
        // Reserve clear space above & below artwork so compact 640dp phones never clip controls
        // and tablets keep balanced proportions without artwork colliding into the top bar.
        val heightBudgetForArtwork = (maxHeight - 360.dp).coerceIn(196.dp, 360.dp)
        val stageWidth = minOf(maxContentWidth, 400.dp, heightBudgetForArtwork).coerceAtLeast(196.dp)
        val compactVertical = maxHeight < 700.dp
        val headerColumnWidth = minOf(maxContentWidth, 440.dp)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = horizontalPadding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .width(headerColumnWidth)
                    .padding(top = 6.dp, bottom = 2.dp)
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = handleDragState,
                        onDragStopped = { onSwipeEnd(it) }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 42.dp, height = 4.5.dp)
                        .clip(CircleShape)
                        .background(handleBg)
                )
            }

            Row(
                modifier = Modifier
                    .width(headerColumnWidth)
                    .padding(vertical = if (compactVertical) 0.dp else 4.dp)
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = handleDragState,
                        onDragStopped = { onSwipeEnd(it) }
                    ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Collapse",
                        tint = primaryText,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "PLAYING FROM PLAYLIST",
                        style = MaterialTheme.typography.labelSmall.copy(
                            letterSpacing = 1.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = onOpenOptions) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Options",
                        tint = primaryText,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(if (compactVertical) 4.dp else 10.dp))

            if (availableVideoId != null || isVideoMode) {
                Row(
                    Modifier
                        .width(headerColumnWidth)
                        .padding(bottom = if (compactVertical) 6.dp else 12.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(pillBg)
                            .padding(3.dp)
                    ) {
                        listOf(false to (if (song.isEpisode) "Audio" else "Song"), true to "Video").forEach { (isVideo, label) ->
                            val selected = isVideoMode == isVideo
                            val pillSelectedBg = if (lightTheme) primaryText else Color.White
                            val pillSelectedText = if (lightTheme) Color.White else Color.Black
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(17.dp))
                                    .background(if (selected) pillSelectedBg else Color.Transparent)
                                    .clickable { if (!selected) onSelectVideoMode(isVideo) }
                                    .padding(horizontal = 20.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    label,
                                    color = if (selected) pillSelectedText else primaryText,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // Artwork and seekbar share the exact same [stageWidth] so edges align cleanly on all screens
            if (isVideoMode) {
                Box(modifier = Modifier.width(stageWidth)) {
                    videoContent()
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(stageWidth)
                        .testTag("player_artwork")
                        .clip(RoundedCornerShape(18.dp))
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onHorizontalDrag = { change, dragAmount ->
                                    change.consume()
                                    horizontalDragArtwork += dragAmount
                                },
                                onDragEnd = {
                                    if (horizontalDragArtwork < -80f) onSkipNext()
                                    else if (horizontalDragArtwork > 80f) onSkipPrevious()
                                    horizontalDragArtwork = 0f
                                },
                                onDragCancel = { horizontalDragArtwork = 0f }
                            )
                        }
                ) {
                    TrackArtwork(
                        model = song.albumArtUrl,
                        contentDescription = song.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            val activeSingleLyric = lyrics.getOrNull(activeLyricIndex)?.text ?: lyrics.firstOrNull()?.text
            if (!activeSingleLyric.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(if (compactVertical) 8.dp else 12.dp))
                AnimatedContent(
                    targetState = activeSingleLyric,
                    transitionSpec = {
                        (slideInVertically(
                            animationSpec = tween(600, easing = FastOutSlowInEasing),
                            initialOffsetY = { fullHeight -> fullHeight / 2 }
                        ) + fadeIn(tween(600))).togetherWith(
                            slideOutVertically(
                                animationSpec = tween(500, easing = FastOutSlowInEasing),
                                targetOffsetY = { fullHeight -> -fullHeight / 2 }
                            ) + fadeOut(tween(400))
                        )
                    },
                    label = "SingleLineLyricPreview"
                ) { lyricText ->
                    Text(
                        text = lyricText,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = lyricStyle.fontFamily,
                            fontStyle = lyricStyle.fontStyle,
                            fontWeight = lyricStyle.activeWeight,
                            letterSpacing = lyricStyle.letterSpacing,
                            fontSize = 15.sp
                        ),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .width(stageWidth)
                            .clickable { onExpandLyrics() }
                    )
                }
            }

            Spacer(modifier = Modifier.height(if (compactVertical) 8.dp else 14.dp))

            Row(
                modifier = Modifier.width(stageWidth),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    com.example.musicapp.ui.components.ClickableArtistText(
                        artistText = song.artist,
                        onArtistClick = if (song.isEpisode || onNavigateToArtist == null) null else onNavigateToArtist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = secondaryText
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        enabled = canLike,
                        onClick = onToggleLike,
                        modifier = Modifier.scale(heartScale)
                    ) {
                        Icon(
                            imageVector = if (isLiked) Icons.Default.Favorite else Icons.Default.AddCircleOutline,
                            contentDescription = "Like",
                            tint = if (isLiked) Color(0xFFFF416C) else primaryText,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    IconButton(onClick = onDownload) {
                        when (downloadStatus) {
                            is DownloadStatus.Downloaded -> Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "Downloaded",
                                tint = accentColor,
                                modifier = Modifier.size(25.dp)
                            )
                            is DownloadStatus.Downloading -> CircularProgressIndicator(
                                progress = { downloadStatus.progress },
                                modifier = Modifier.size(22.dp),
                                color = accentColor,
                                strokeWidth = 2.dp
                            )
                            is DownloadStatus.NotDownloaded -> Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Download",
                                tint = primaryText,
                                modifier = Modifier.size(25.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(if (compactVertical) 8.dp else 14.dp))

            Box(
                modifier = Modifier
                    .width(stageWidth)
                    .testTag("player_seekbar")
            ) {
                if (useBarcodeSeekbar) {
                    SongBarcodeSlider(
                        songId = song.videoId,
                        currentPositionMs = currentPosition,
                        totalDurationMs = totalDuration,
                        onSeek = onSeek,
                        activeColor = accentColor,
                        secondaryActiveColor = accentSecondary,
                        inactiveColor = inactiveBarColor,
                        timeTextColor = secondaryText,
                        thumbColor = thumbColor,
                        compact = false
                    )
                } else {
                    WavyPlayerSlider(
                        currentPositionMs = currentPosition,
                        totalDurationMs = totalDuration,
                        isPlaying = isPlaying,
                        onSeek = onSeek,
                        activeColor = accentColor,
                        inactiveColor = inactiveBarColor,
                        timeTextColor = secondaryText,
                        thumbRingColor = Color.White
                    )
                }
            }

            Spacer(modifier = Modifier.height(if (compactVertical) 6.dp else 14.dp))

            Row(
                modifier = Modifier.width(stageWidth),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onToggleShuffle) {
                    Icon(
                        imageVector = Icons.Default.Shuffle,
                        contentDescription = "Shuffle",
                        tint = if (isShuffle) accentColor else secondaryText,
                        modifier = Modifier.size(24.dp)
                    )
                }
                IconButton(onClick = onSkipPrevious) {
                    Icon(
                        imageVector = Icons.Default.SkipPrevious,
                        contentDescription = "Previous",
                        tint = primaryText,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(if (compactVertical) 56.dp else 62.dp)
                        .scale(playButtonScale)
                        .clip(CircleShape)
                        .background(
                            Brush.sweepGradient(listOf(accentColor, accentSecondary, accentColor))
                        )
                        .clickable(onClick = onTogglePlayPause),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = if (lightTheme) Color.White else Color.Black,
                        modifier = Modifier.size(32.dp)
                    )
                }
                IconButton(onClick = onSkipNext) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Next",
                        tint = primaryText,
                        modifier = Modifier.size(32.dp)
                    )
                }
                IconButton(onClick = onToggleRepeat) {
                    Icon(
                        imageVector = if (repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                        contentDescription = "Repeat",
                        tint = if (isRepeat) accentColor else secondaryText,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(if (compactVertical) 8.dp else 14.dp))

            Row(
                modifier = Modifier.width(headerColumnWidth),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(16.dp))
                        .background(pillBg)
                        .clickable(onClick = onOpenAudioEffects)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    val deviceIcon = when (soundOutput.kind) {
                        com.example.musicapp.audio.OutputKind.EARBUDS,
                        com.example.musicapp.audio.OutputKind.HEADPHONES -> Icons.Default.Headphones
                        com.example.musicapp.audio.OutputKind.EXTERNAL_SPEAKER -> Icons.Default.Speaker
                        com.example.musicapp.audio.OutputKind.CAR -> Icons.Default.DirectionsCar
                        com.example.musicapp.audio.OutputKind.SPEAKER -> Icons.Default.PhoneAndroid
                    }
                    Icon(
                        imageVector = deviceIcon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${soundOutput.name} • ${soundSettings.mode.label}",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = accentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onShare) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = "Share",
                            tint = primaryText,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    IconButton(onClick = onOpenQueue) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                            contentDescription = "Queue",
                            tint = primaryText,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(if (compactVertical) 16.dp else 24.dp))

            Box(
                modifier = Modifier
                    .width(headerColumnWidth)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.verticalGradient(
                            if (lightTheme) {
                                listOf(Color(0xFFFFFFFF), Color(0xFFF1F5F9))
                            } else {
                                listOf(
                                    (gradientColors.firstOrNull() ?: Color(0xFF1B3B4B)).copy(alpha = 0.50f),
                                    Color(0xD9101622)
                                )
                            }
                        )
                    )
                    .border(1.dp, cardBorder, RoundedCornerShape(16.dp))
                    .clickable(onClick = onExpandLyrics)
                    .padding(20.dp)
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Lyrics",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp),
                                color = primaryText
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(accentColor.copy(alpha = 0.16f))
                                    .border(1.dp, accentColor.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = lyricStyle.genreLabel,
                                    color = accentColor,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = lyricStyle.fontFamily,
                                        fontStyle = lyricStyle.fontStyle,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = onShare, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Share, contentDescription = "Share", tint = primaryText, modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = onExpandLyrics, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.OpenInFull, contentDescription = "Expand", tint = primaryText, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    val activeText = if (activeLyricIndex >= 0) {
                        lyrics.getOrNull(activeLyricIndex)?.text ?: "Synced lyrics unavailable for this version"
                    } else {
                        lyrics.firstOrNull()?.text ?: "Lyrics unavailable for this version"
                    }
                    Text(
                        text = activeText,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = lyricStyle.fontFamily,
                            fontStyle = lyricStyle.fontStyle,
                            fontWeight = lyricStyle.activeWeight,
                            letterSpacing = lyricStyle.letterSpacing,
                            fontSize = 19.sp,
                            lineHeight = 27.sp
                        ),
                        color = primaryText
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            if (similarSongs.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .width(headerColumnWidth)
                        .clip(RoundedCornerShape(16.dp))
                        .background(cardBg)
                        .border(1.dp, cardBorder, RoundedCornerShape(16.dp))
                        .padding(20.dp)
                ) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Similar Songs",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = primaryText
                            )
                            Text(
                                text = "Based on this track",
                                style = MaterialTheme.typography.labelSmall,
                                color = secondaryText
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        similarSongs.forEach { simSong ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onPlaySimilarSong(simSong) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TrackArtwork(
                                    model = simSong.albumArtUrl,
                                    contentDescription = simSong.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(46.dp).clip(RoundedCornerShape(8.dp))
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(simSong.title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(simSong.artist, style = MaterialTheme.typography.bodySmall, color = secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(onClick = { onPlayNextSimilar(simSong) }, modifier = Modifier.size(32.dp)) {
                                    Icon(Icons.Default.PlaylistAdd, contentDescription = "Play Next", tint = accentColor, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(20.dp))
            }

            if (similarArtists.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .width(headerColumnWidth)
                        .clip(RoundedCornerShape(16.dp))
                        .background(cardBg)
                        .border(1.dp, cardBorder, RoundedCornerShape(16.dp))
                        .padding(20.dp)
                ) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Fans Also Like",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = primaryText
                            )
                            Text(
                                text = "Similar Artists",
                                style = MaterialTheme.typography.labelSmall,
                                color = secondaryText
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            items(similarArtists) { (simName, simImg) ->
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.width(90.dp).clickable {
                                        onClose()
                                        onNavigateToArtist?.invoke(simName)
                                    }
                                ) {
                                    Box(modifier = Modifier.size(80.dp).clip(CircleShape).border(2.dp, accentColor, CircleShape)) {
                                        TrackArtwork(model = simImg, contentDescription = simName, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().clip(CircleShape))
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(simName, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold), color = primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("Artist", style = MaterialTheme.typography.labelSmall, color = secondaryText)
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }
}

private fun formatMs(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format("%d:%02d", minutes, seconds)
}

@Composable
fun PlayerProgressBarSection(
    viewModel: MainScreenViewModel,
    songId: String,
    totalDuration: Long,
    useBarcode: Boolean,
    modifier: Modifier = Modifier,
    activeColor: Color = Color(0xFFB565F5)
) {
    val currentPosition by viewModel.currentPosition.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()

    if (useBarcode) {
        SongBarcodeSlider(
            songId = songId,
            currentPositionMs = currentPosition,
            totalDurationMs = totalDuration,
            onSeek = { targetMs -> viewModel.seekTo(targetMs) },
            modifier = modifier,
            activeColor = activeColor,
            compact = false
        )
    } else {
        WavyPlayerSlider(
            currentPositionMs = currentPosition,
            totalDurationMs = totalDuration,
            isPlaying = isPlaying,
            onSeek = { targetMs -> viewModel.seekTo(targetMs) },
            modifier = modifier,
            activeColor = activeColor
        )
    }
}
