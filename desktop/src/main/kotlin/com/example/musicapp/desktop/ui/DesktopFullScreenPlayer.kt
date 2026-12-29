package com.example.musicapp.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.design.SeekbarStyle
import com.example.musicapp.desktop.data.DesktopDownloadManager
import com.example.musicapp.desktop.data.SyncedLyricLine
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.theme.RivaraDesktopPalette
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

enum class FullScreenMode { PLAYER, LYRICS, QUEUE }

@Composable
fun DesktopFullScreenPlayer(
    song: DesktopSong,
    isPlaying: Boolean,
    progressMs: Long,
    volume: Float,
    isMuted: Boolean,
    isShuffle: Boolean,
    repeatMode: RepeatMode,
    isLiked: Boolean,
    seekbarStyle: SeekbarStyle,
    palette: RivaraDesktopPalette,
    lyrics: List<SyncedLyricLine>,
    queue: List<DesktopSong>,
    downloadManager: DesktopDownloadManager,
    playbackSpeed: Float,
    onSpeedChange: (Float) -> Unit,
    sleepTimerRemainingSeconds: Long?,
    sleepTimerLabel: String?,
    onSetSleepTimerMinutes: (Int, String) -> Unit,
    onSetSleepTimerEndOfTrack: () -> Unit,
    onCancelSleepTimer: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrev: () -> Unit,
    onSeek: (Long) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleDownload: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDeviceSelector: () -> Unit,
    onShareSong: () -> Unit,
    onArtistClick: (String) -> Unit,
    onSongSelectedFromQueue: (DesktopSong) -> Unit,
    onReorderQueue: (Int, Int) -> Unit,
    onRemoveFromQueue: (Int) -> Unit,
    onClose: () -> Unit
) {
    var mode by remember { mutableStateOf(FullScreenMode.PLAYER) }
    var showSpeedMenu by remember { mutableStateOf(false) }
    var showSleepTimerMenu by remember { mutableStateOf(false) }
    val themeAccent = palette.accent

    val totalMs = (song.durationSeconds.coerceAtLeast(1L)) * 1000L
    val isDownloaded = downloadManager.isDownloaded(song.id)
    val isDownloading = downloadManager.isDownloading(song.id)

    val lyricsListState = rememberLazyListState()
    val activeLyricIndex = remember(progressMs, lyrics) {
        lyrics.indexOfLast { it.timestampMs <= progressMs }.takeIf { it >= 0 } ?: 0
    }
    LaunchedEffect(activeLyricIndex, mode) {
        if (mode == FullScreenMode.LYRICS && lyrics.isNotEmpty() && activeLyricIndex in lyrics.indices) {
            lyricsListState.animateScrollToItem((activeLyricIndex - 3).coerceAtLeast(0))
        }
    }

    val backgroundBrush = Brush.verticalGradient(
        if (palette.isDark) {
            listOf(themeAccent.copy(alpha = 0.2f), Color(0xFF0E141F), Color(0xFF080A0F))
        } else {
            listOf(themeAccent.copy(alpha = 0.14f), palette.background, palette.surface)
        }
    )

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(backgroundBrush).padding(horizontal = 32.dp, vertical = 20.dp)
    ) {
        val artworkSize = minOf(maxWidth * 0.34f, maxHeight * 0.44f, 400.dp).coerceAtLeast(180.dp)
        val stageWidth = minOf(maxWidth - 64.dp, 860.dp)

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Collapse", tint = palette.textPrimary, modifier = Modifier.size(30.dp))
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (song.isEpisode) "PLAYING PODCAST" else "NOW PLAYING",
                        fontSize = 10.sp,
                        letterSpacing = 2.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textMuted
                    )
                    Text(
                        text = song.album.ifBlank { "Rivara Music" },
                        color = palette.textPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(
                        FullScreenMode.PLAYER to "Player",
                        FullScreenMode.LYRICS to "Lyrics",
                        FullScreenMode.QUEUE to "Queue"
                    ).forEach { (m, label) ->
                        val sel = mode == m
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (sel) themeAccent else palette.surfaceRaised)
                                .clickable { mode = m }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(label, color = if (sel) Color.Black else palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    Box {
                        TextButton(onClick = { showSpeedMenu = true }) {
                            Text(if (playbackSpeed == 1.0f) "1x" else "${playbackSpeed}x", color = themeAccent, fontWeight = FontWeight.Bold)
                        }
                        DropdownMenu(expanded = showSpeedMenu, onDismissRequest = { showSpeedMenu = false }) {
                            listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { spd ->
                                DropdownMenuItem(
                                    text = { Text("${spd}x") },
                                    onClick = { showSpeedMenu = false; onSpeedChange(spd) }
                                )
                            }
                        }
                    }

                    Box {
                        IconButton(onClick = { showSleepTimerMenu = true }) {
                            Icon(Icons.Default.Bedtime, contentDescription = "Sleep Timer", tint = if (sleepTimerLabel != null) themeAccent else palette.textSecondary)
                        }
                        DropdownMenu(expanded = showSleepTimerMenu, onDismissRequest = { showSleepTimerMenu = false }) {
                            listOf(15 to "15 min", 30 to "30 min", 60 to "1 hour").forEach { (m, lbl) ->
                                DropdownMenuItem(text = { Text(lbl) }, onClick = { showSleepTimerMenu = false; onSetSleepTimerMinutes(m, lbl) })
                            }
                            DropdownMenuItem(text = { Text("End of track") }, onClick = { showSleepTimerMenu = false; onSetSleepTimerEndOfTrack() })
                            if (sleepTimerLabel != null) {
                                DropdownMenuItem(
                                    text = { Text("Cancel (${sleepTimerRemainingSeconds?.let { "${it / 60}m" } ?: sleepTimerLabel})", color = palette.error) },
                                    onClick = { showSleepTimerMenu = false; onCancelSleepTimer() }
                                )
                            }
                        }
                    }

                    IconButton(onClick = onShareSong) {
                        Icon(Icons.Default.Share, contentDescription = "Share", tint = palette.textSecondary)
                    }
                }
            }

            // Middle Body
            Box(
                modifier = Modifier.weight(1f).widthIn(max = stageWidth).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                when (mode) {
                    FullScreenMode.PLAYER -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(44.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(artworkSize)
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(palette.surfaceRaised)
                                    .border(1.dp, palette.outline, RoundedCornerShape(22.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                val art = song.albumArtUrl
                                if (art.startsWith("assets/")) {
                                    Image(painterResource(art), song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                } else if (art.isNotBlank()) {
                                    AsyncImage(model = art, contentDescription = song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                } else {
                                    Icon(Icons.Default.MusicNote, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(64.dp))
                                }
                            }

                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                                Text(
                                    text = song.title,
                                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                                    color = palette.textPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = song.artist,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = themeAccent,
                                    modifier = Modifier.clickable {
                                        onClose()
                                        onArtistClick(song.artist.split(",").first().trim())
                                    }
                                )
                                Spacer(Modifier.height(18.dp))

                                // Phone-parity aligned seekbar + timestamps inside player stage
                                DesktopAdaptiveSeekbar(
                                    style = seekbarStyle,
                                    trackSeed = song.id,
                                    progressMs = progressMs,
                                    durationMs = totalMs,
                                    isPlaying = isPlaying,
                                    activeColor = themeAccent,
                                    inactiveColor = palette.outline,
                                    thumbColor = palette.textPrimary,
                                    timeColor = palette.textSecondary,
                                    onSeek = onSeek,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                Spacer(Modifier.height(16.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(onClick = onToggleShuffle) {
                                        Icon(Icons.Default.Shuffle, contentDescription = "Shuffle", tint = if (isShuffle) themeAccent else palette.textMuted)
                                    }
                                    IconButton(onClick = onSkipPrev, modifier = Modifier.size(44.dp)) {
                                        Icon(Icons.Default.SkipPrevious, contentDescription = "Prev", tint = palette.textPrimary, modifier = Modifier.size(32.dp))
                                    }
                                    IconButton(
                                        onClick = onTogglePlayPause,
                                        modifier = Modifier.size(62.dp).clip(CircleShape).background(themeAccent)
                                    ) {
                                        Icon(
                                            if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            contentDescription = "Play/Pause",
                                            tint = Color.Black,
                                            modifier = Modifier.size(34.dp)
                                        )
                                    }
                                    IconButton(onClick = onSkipNext, modifier = Modifier.size(44.dp)) {
                                        Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = palette.textPrimary, modifier = Modifier.size(32.dp))
                                    }
                                    IconButton(onClick = onCycleRepeat) {
                                        Icon(
                                            if (repeatMode == RepeatMode.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                            contentDescription = "Repeat",
                                            tint = if (repeatMode != RepeatMode.OFF) themeAccent else palette.textMuted
                                        )
                                    }
                                }

                                Spacer(Modifier.height(14.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        IconButton(onClick = onToggleLike) {
                                            Icon(if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder, contentDescription = "Like", tint = if (isLiked) palette.liked else palette.textSecondary)
                                        }
                                        IconButton(onClick = onToggleDownload) {
                                            if (isDownloading) CircularProgressIndicator(Modifier.size(18.dp), color = themeAccent, strokeWidth = 2.dp)
                                            else Icon(if (isDownloaded) Icons.Default.CheckCircle else Icons.Default.ArrowCircleDown, contentDescription = "Download", tint = if (isDownloaded) themeAccent else palette.textSecondary)
                                        }
                                        IconButton(onClick = onOpenEqualizer) {
                                            Icon(Icons.Default.Equalizer, contentDescription = "Sound", tint = palette.textSecondary)
                                        }
                                        IconButton(onClick = onOpenDeviceSelector) {
                                            Icon(Icons.Default.SpeakerGroup, contentDescription = "Device", tint = palette.textSecondary)
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(onClick = onToggleMute, modifier = Modifier.size(28.dp)) {
                                            Icon(
                                                if (isMuted || volume <= 0.01f) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                                                contentDescription = "Mute",
                                                tint = palette.textSecondary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        Slider(
                                            value = if (isMuted) 0f else volume,
                                            onValueChange = onVolumeChange,
                                            modifier = Modifier.width(120.dp),
                                            colors = SliderDefaults.colors(thumbColor = palette.textPrimary, activeTrackColor = themeAccent, inactiveTrackColor = palette.outline)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    FullScreenMode.LYRICS -> {
                        if (lyrics.isEmpty()) {
                            Text("No synced lyrics available for this song.", color = palette.textMuted, fontSize = 15.sp)
                        } else {
                            LazyColumn(
                                state = lyricsListState,
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                contentPadding = PaddingValues(vertical = 32.dp)
                            ) {
                                itemsIndexed(lyrics) { idx, line ->
                                    val active = idx == activeLyricIndex
                                    Text(
                                        text = line.text,
                                        textAlign = TextAlign.Center,
                                        color = if (active) themeAccent else palette.textSecondary,
                                        fontSize = if (active) 24.sp else 18.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.clickable { onSeek(line.timestampMs) }.padding(horizontal = 24.dp)
                                    )
                                }
                            }
                        }
                    }

                    FullScreenMode.QUEUE -> {
                        val listState = rememberLazyListState()
                        val reorderState = rememberReorderableLazyListState(listState) { from, to ->
                            onReorderQueue(from.index, to.index)
                        }
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(queue, key = { idx, s -> "${s.id}#fs#$idx" }) { idx, qSong ->
                                ReorderableItem(reorderState, key = "${qSong.id}#fs#$idx") { isDragging ->
                                    val current = qSong.id == song.id
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(
                                                when {
                                                    isDragging -> palette.outline.copy(alpha = 0.4f)
                                                    current -> themeAccent.copy(alpha = 0.16f)
                                                    else -> palette.surfaceRaised
                                                }
                                            )
                                            .clickable { onSongSelectedFromQueue(qSong) }
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Default.DragHandle, contentDescription = "Drag", tint = palette.textMuted, modifier = Modifier.size(18.dp).draggableHandle())
                                        Spacer(Modifier.width(12.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(qSong.title, color = if (current) themeAccent else palette.textPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                            Text(qSong.artist, color = palette.textSecondary, fontSize = 12.sp, maxLines = 1)
                                        }
                                        IconButton(onClick = { onRemoveFromQueue(idx) }) {
                                            Icon(Icons.Default.Close, contentDescription = "Remove", tint = palette.textMuted)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
        }
    }
}
