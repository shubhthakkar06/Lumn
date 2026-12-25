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
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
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
    val spatialStage by viewModel.spatialStage.collectAsStateWithLifecycle()
    val stemStatuses by viewModel.stemJobStatuses.collectAsStateWithLifecycle()
    val modelDownloadState by viewModel.modelDownloadState.collectAsStateWithLifecycle()
    val bundledError by viewModel.bundledModelError.collectAsStateWithLifecycle()
    var lastThumbRating by remember(song.videoId) { mutableStateOf<String?>(null) }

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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { androidx.compose.ui.unit.IntOffset(0, animatedOffsetY.toInt()) }
            .nestedScroll(nestedScrollConnection)
            .background(Color(0xFF090D14))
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
                        alpha = 0.42f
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
                        colors = listOf(
                            gradientColors.first().copy(alpha = 0.72f),
                            gradientColors.last().copy(alpha = 0.84f),
                            Color(0xEE080B10)
                        ),
                        startY = 0f,
                        endY = 1700f
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 24.dp)
                .verticalScroll(scrollState)
        ) {
            // Drag Handle for intuitive swipe down minimize
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 4.dp)
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = handleDragState,
                        onDragStopped = { velocity ->
                            if (swipeOffsetY > dismissThresholdPx || velocity > 900f) onClose()
                            else swipeOffsetY = 0f
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 42.dp, height = 4.5.dp)
                        .clip(CircleShape)
                        .background(Color(0x66FFFFFF))
                )
            }

            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .draggable(
                        orientation = Orientation.Vertical,
                        state = handleDragState,
                        onDragStopped = { velocity ->
                            if (swipeOffsetY > dismissThresholdPx || velocity > 900f) onClose()
                            else swipeOffsetY = 0f
                        }
                    ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Collapse",
                        tint = Color.White,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "PLAYING FROM PLAYLIST",
                        style = MaterialTheme.typography.labelSmall.copy(
                            letterSpacing = 1.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = Color(0xFFA0A0A0)
                    )
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { showOptionsDialog = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Options",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Song / Video switch, shown when this song has a music video (or is a video episode).
            val availableVideo by viewModel.availableVideoId.collectAsStateWithLifecycle()
            val videoMode by viewModel.isVideoMode.collectAsStateWithLifecycle()
            if (availableVideo != null || videoMode) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    Row(
                        Modifier.clip(RoundedCornerShape(20.dp)).background(Color(0x33FFFFFF)).padding(3.dp)
                    ) {
                        listOf(false to (if (song.isEpisode) "Audio" else "Song"), true to "Video").forEach { (isVideo, label) ->
                            val selected = videoMode == isVideo
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(17.dp))
                                    .background(if (selected) Color.White else Color.Transparent)
                                    .clickable { if (!selected) viewModel.setVideoMode(isVideo) }
                                    .padding(horizontal = 22.dp, vertical = 7.dp)
                            ) {
                                Text(label, color = if (selected) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            }
                        }
                    }
                }
            }

            if (videoMode) {
                // The music video, rendered from the playback service's player.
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
            } else
            // Album Artwork with horizontal swipe to skip next / prev
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                horizontalDragArtwork += dragAmount
                            },
                            onDragEnd = {
                                if (horizontalDragArtwork < -80f) {
                                    viewModel.skipToNext()
                                } else if (horizontalDragArtwork > 80f) {
                                    viewModel.skipToPrevious()
                                }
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

            // Dynamic Single-Line Live Lyric Preview beneath Artwork (Matching Screenshot 133831 & 133902)
            val activeSingleLyric = lyrics.getOrNull(activeLyricIndex)?.text ?: lyrics.firstOrNull()?.text
            if (!activeSingleLyric.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(18.dp))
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
                            fontSize = 17.sp
                        ),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { isLyricsExpanded = true }
                    )
                }
            } else {
                Spacer(modifier = Modifier.height(20.dp))
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Title, Artist, Like & Download Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = song.title,
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    com.example.musicapp.ui.components.ClickableArtistText(
                        artistText = song.artist,
                        onArtistClick = if (song.isEpisode || onNavigateToArtist == null) null else { artist ->
                            onNavigateToArtist(artist)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFA0A0A0)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Like button with bouncy micro-interaction
                    IconButton(
                        enabled = !currentUser.isGuest,
                        onClick = {
                            heartBounced = true
                            playlistManager.toggleLike(song)
                        },
                        modifier = Modifier.scale(heartScale)
                    ) {
                        Icon(
                            imageVector = if (isLiked) Icons.Default.Favorite else Icons.Default.AddCircleOutline,
                            contentDescription = "Like",
                            tint = if (isLiked) Color(0xFFFF416C) else Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }

                    // Download button with live state
                    IconButton(
                        onClick = {
                            if (downloadStatus is DownloadStatus.NotDownloaded) {
                                downloadManager.downloadSong(song)
                            }
                        }
                    ) {
                        when (downloadStatus) {
                            is DownloadStatus.Downloaded -> {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = "Downloaded",
                                    tint = Color(0xFF00F59B),
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            is DownloadStatus.Downloading -> {
                                CircularProgressIndicator(
                                    progress = { downloadStatus.progress },
                                    modifier = Modifier.size(22.dp),
                                    color = Color(0xFF00F59B),
                                    strokeWidth = 2.dp
                                )
                            }
                            is DownloadStatus.NotDownloaded -> {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = "Download",
                                    tint = Color.White,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Seekbar Slider & Timestamps hoisted to avoid root recomposition
            PlayerProgressBarSection(
                viewModel = viewModel,
                totalDuration = totalDuration,
                activeColor = themeAccent
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Playback Controls Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { viewModel.toggleShuffle() }) {
                    Icon(
                        imageVector = Icons.Default.Shuffle,
                        contentDescription = "Shuffle",
                        tint = if (isShuffle) Color(0xFF00F59B) else Color(0xFFA0A0A0),
                        modifier = Modifier.size(28.dp)
                    )
                }
                IconButton(onClick = { viewModel.skipToPrevious() }) {
                    Icon(
                        imageVector = Icons.Default.SkipPrevious,
                        contentDescription = "Previous",
                        tint = Color.White,
                        modifier = Modifier.size(36.dp)
                    )
                }
                // Play / Pause Circle with spring bounce
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .scale(playButtonScale)
                        .clip(CircleShape)
                        .background(
                            Brush.sweepGradient(listOf(Color(0xFF00F59B), Color(0xFF00D2FF), Color(0xFF00F59B)))
                        )
                        .clickable {
                            playButtonBounced = true
                            viewModel.togglePlayPause()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = Color.Black,
                        modifier = Modifier.size(36.dp)
                    )
                }
                IconButton(onClick = { viewModel.skipToNext() }) {
                    Icon(
                        imageVector = Icons.Default.SkipNext,
                        contentDescription = "Next",
                        tint = Color.White,
                        modifier = Modifier.size(36.dp)
                    )
                }
                IconButton(onClick = { viewModel.toggleRepeat() }) {
                    Icon(
                        imageVector = if (repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                        contentDescription = "Repeat",
                        tint = if (isRepeat) Color(0xFF00F59B) else Color(0xFFA0A0A0),
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            if (soundSettings.experimentalStageBetaEnabled && soundSettings.mode != com.example.musicapp.audio.SoundMode.STUDIO) {
                Spacer(modifier = Modifier.height(10.dp))
                val isBypassed = soundSettings.spatialMode == com.example.musicapp.audio.director.SpatialMode.OFF
                val job = stemStatuses[song.videoId]
                val hasLocal = downloadStatus is DownloadStatus.Downloaded ||
                    song.audioStreamUrl?.startsWith("file://") == true ||
                    song.audioStreamUrl?.startsWith("content://") == true
                val modState = modelDownloadState
                val (statusLabel, statusTint) = when {
                    modState is com.example.musicapp.data.stems.ModelDownloadState.Failed ->
                        "3D unavailable: ${modState.message}" to Color(0xFFFF6B81)
                    !bundledError.isNullOrBlank() && modState is com.example.musicapp.data.stems.ModelDownloadState.NeedsConsent ->
                        "3D unavailable: $bundledError" to Color(0xFFFF6B81)
                    modState is com.example.musicapp.data.stems.ModelDownloadState.NeedsConsent ->
                        "3D unavailable: consent needed in Settings" to Color(0xFFF59E0B)
                    spatialStage.usingCachedStems || job is com.example.musicapp.data.stems.SeparationJobStatus.Ready ->
                        "3D ready" to if (isBypassed) Color(0xFFF59E0B) else Color(0xFF00F59B)
                    job is com.example.musicapp.data.stems.SeparationJobStatus.Unsupported ->
                        "3D unavailable: ${job.reason}" to Color(0xFF94A3B8)
                    job is com.example.musicapp.data.stems.SeparationJobStatus.Failed ->
                        "3D unavailable: ${job.reason}" to Color(0xFFF59E0B)
                    job is com.example.musicapp.data.stems.SeparationJobStatus.Queued ||
                        job is com.example.musicapp.data.stems.SeparationJobStatus.DownloadingModel ||
                        job is com.example.musicapp.data.stems.SeparationJobStatus.Separating ||
                        modState is com.example.musicapp.data.stems.ModelDownloadState.Downloading ||
                        modState is com.example.musicapp.data.stems.ModelDownloadState.Verifying ->
                        "3D preparing..." to Color(0xFF38BDF8)
                    !hasLocal ->
                        "3D unavailable: download song for 3D" to Color(0xFF94A3B8)
                    else ->
                        "3D preparing..." to Color(0xFF38BDF8)
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0x22FFFFFF))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = statusLabel,
                        color = statusTint,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isBypassed) Color(0x33F59E0B) else Color(0x2600F59B))
                            .border(
                                1.dp,
                                if (isBypassed) Color(0x99F59E0B) else Color(0x6600F59B),
                                RoundedCornerShape(10.dp)
                            )
                            .clickable { viewModel.toggleSpatialBypass() }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (isBypassed) "Bypassed" else "Bypass",
                            color = if (isBypassed) Color(0xFFFBBF24) else Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    IconButton(
                        onClick = {
                            viewModel.logStageFeedback(song, isThumbsUp = true)
                            lastThumbRating = "great"
                            Toast.makeText(context, "Logged 3D feedback 👍", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = if (lastThumbRating == "great") Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp,
                            contentDescription = "Thumbs up 3D stage",
                            tint = if (lastThumbRating == "great") Color(0xFF00F59B) else Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            viewModel.logStageFeedback(song, isThumbsUp = false)
                            lastThumbRating = "hurt"
                            Toast.makeText(context, "Logged 3D feedback 👎", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = if (lastThumbRating == "hurt") Icons.Filled.ThumbDown else Icons.Outlined.ThumbDown,
                            contentDescription = "Thumbs down 3D stage",
                            tint = if (lastThumbRating == "hurt") Color(0xFFFF6B81) else Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Bottom Device Connect, Share & Queue Row (Matching Screenshot 133831)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0x33FFFFFF))
                        .clickable { showAudioEffectsSheet = true }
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
                        tint = Color(0xFF00F59B),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = soundOutput.name,
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                        color = Color(0xFF00F59B),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "• ${soundSettings.mode.label}",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Color(0xFF00D2FF)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { shareCurrentSong() }) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = "Share",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    IconButton(onClick = { showQueueDialog = true }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                            contentDescription = "Queue",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Translucent Frosted Glass Lyrics Card Preview with Genre Typography
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                (gradientColors.firstOrNull() ?: Color(0xFF1B3B4B)).copy(alpha = 0.50f),
                                Color(0xD9101622)
                            )
                        )
                    )
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(16.dp))
                    .clickable { isLyricsExpanded = true }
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
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0x3300F59B))
                                    .border(1.dp, Color(0x6600F59B), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = lyricStyle.genreLabel,
                                    color = Color(0xFF00F59B),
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
                            IconButton(
                                onClick = { shareCurrentSong() },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Default.Share, contentDescription = "Share", tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                            IconButton(
                                onClick = { isLyricsExpanded = true },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(Icons.Default.OpenInFull, contentDescription = "Expand", tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))

                    AnimatedContent(
                        targetState = activeLyricIndex,
                        transitionSpec = {
                            (slideInVertically(
                                animationSpec = tween(600, easing = FastOutSlowInEasing),
                                initialOffsetY = { fullHeight -> fullHeight / 3 }
                            ) + fadeIn(tween(550))).togetherWith(
                                slideOutVertically(
                                    animationSpec = tween(450, easing = FastOutSlowInEasing),
                                    targetOffsetY = { fullHeight -> -fullHeight / 3 }
                                ) + fadeOut(tween(350))
                            )
                        },
                        label = "PreviewCardLyricFlow"
                    ) { targetIdx ->
                        val activeText = if (targetIdx >= 0) {
                            lyrics.getOrNull(targetIdx)?.text ?: "Synced lyrics unavailable for this version"
                        } else {
                            lyrics.firstOrNull()?.text ?: "Lyrics unavailable for this version"
                        }
                        val nextText = if (targetIdx >= 0) {
                            lyrics.getOrNull(targetIdx + 1)?.text ?: ""
                        } else {
                            if (hasSyncedLyrics) lyrics.firstOrNull()?.text.orEmpty() else lyrics.getOrNull(1)?.text.orEmpty()
                        }

                        Column {
                            Text(
                                text = activeText,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontFamily = lyricStyle.fontFamily,
                                    fontStyle = lyricStyle.fontStyle,
                                    fontWeight = lyricStyle.activeWeight,
                                    letterSpacing = lyricStyle.letterSpacing,
                                    fontSize = 20.sp,
                                    lineHeight = 28.sp
                                ),
                                color = Color.White
                            )
                            if (nextText.isNotBlank()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = nextText,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = lyricStyle.fontFamily,
                                        fontStyle = lyricStyle.fontStyle,
                                        fontWeight = lyricStyle.inactiveWeight,
                                        fontSize = 16.sp,
                                        lineHeight = 24.sp
                                    ),
                                    color = Color(0x88FFFFFF)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Similar Songs Section
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF141922))
                    .border(1.dp, Color(0xFF232B3A), RoundedCornerShape(16.dp))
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
                            color = Color.White
                        )
                        Text(
                            text = "Based on this track",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF8793A2)
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))

                    similarSongs.forEach { simSong ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { viewModel.playSong(simSong) }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TrackArtwork(
                                model = simSong.albumArtUrl,
                                contentDescription = simSong.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = simSong.title,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = simSong.artist,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFA0A0A0),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(
                                onClick = {
                                    viewModel.playNext(simSong)
                                    Toast.makeText(context, "Playing next: ${simSong.title}", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlaylistAdd,
                                    contentDescription = "Play Next",
                                    tint = Color(0xFF00F59B),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Fans Also Like Section (Similar Artists Carousel)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF141922))
                    .border(1.dp, Color(0xFF232B3A), RoundedCornerShape(16.dp))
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
                            color = Color.White
                        )
                        Text(
                            text = "Similar Artists",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF8793A2)
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        items(similarArtists) { (simName, simImg) ->
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .width(90.dp)
                                    .clickable {
                                        onClose()
                                        onNavigateToArtist?.invoke(simName)
                                    }
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(80.dp)
                                        .clip(CircleShape)
                                        .border(2.dp, Color(0xFF00F59B), CircleShape)
                                ) {
                                    TrackArtwork(
                                        model = simImg,
                                        contentDescription = simName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize().clip(CircleShape)
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = simName,
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Artist",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF8793A2)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(48.dp))
        }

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
                        totalDuration = totalDuration,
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

private fun formatMs(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format("%d:%02d", minutes, seconds)
}

@Composable
fun PlayerProgressBarSection(
    viewModel: MainScreenViewModel,
    totalDuration: Long,
    modifier: Modifier = Modifier,
    activeColor: Color = Color(0xFFB565F5)
) {
    val currentPosition by viewModel.currentPosition.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()

    WavyPlayerSlider(
        currentPositionMs = currentPosition,
        totalDurationMs = totalDuration,
        isPlaying = isPlaying,
        onSeek = { targetMs -> viewModel.seekTo(targetMs) },
        modifier = modifier,
        activeColor = activeColor
    )
}
