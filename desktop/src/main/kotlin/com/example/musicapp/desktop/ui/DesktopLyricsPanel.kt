package com.example.musicapp.desktop.ui

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.example.musicapp.desktop.data.SyncedLyricLine
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.theme.RivaraDesktopPalette
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
fun DesktopLyricsPanel(
    currentSong: DesktopSong?,
    lyrics: List<SyncedLyricLine>,
    progressMs: Long,
    isQueueMode: Boolean,
    queue: List<DesktopSong>,
    palette: RivaraDesktopPalette,
    onClose: () -> Unit,
    onOpenFullscreen: () -> Unit,
    onShareSong: () -> Unit,
    onSongSelected: (DesktopSong) -> Unit,
    onReorderQueue: (Int, Int) -> Unit,
    onRemoveFromQueue: (Int) -> Unit,
    onSeek: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val lyricsListState = rememberLazyListState()
    val themeAccent = palette.accent

    val activeIndex = remember(progressMs, lyrics) {
        val idx = lyrics.indexOfLast { it.timestampMs <= progressMs }
        if (idx != -1) idx else 0
    }

    LaunchedEffect(activeIndex, isQueueMode) {
        if (!isQueueMode && lyrics.isNotEmpty() && activeIndex in lyrics.indices) {
            lyricsListState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0))
        }
    }

    val isRomantic = remember(currentSong) {
        val text = "${currentSong?.title} ${currentSong?.artist}".lowercase()
        listOf("tum hi ho", "dil", "love", "romantic", "lover", "acoustic", "lo-fi", "sufi").any { text.contains(it) }
    }

    Surface(
        modifier = modifier.fillMaxHeight().width(340.dp),
        color = palette.surface.copy(alpha = 0.96f),
        border = androidx.compose.foundation.BorderStroke(1.dp, palette.outline)
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(themeAccent))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (isQueueMode) "Queue (${queue.size})" else "Live Lyrics",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = palette.textPrimary
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onShareSong, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Share, contentDescription = "Share", tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                    }
                    IconButton(onClick = onOpenFullscreen, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Fullscreen, contentDescription = "Fullscreen", tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            if (isQueueMode) {
                val queueListState = rememberLazyListState()
                val reorderState = rememberReorderableLazyListState(queueListState) { from, to ->
                    onReorderQueue(from.index, to.index)
                }
                LazyColumn(
                    state = queueListState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(queue, key = { idx, s -> "${s.id}#$idx" }) { index, song ->
                        ReorderableItem(reorderState, key = "${song.id}#$index") { isDragging ->
                            val isCurrent = song.id == currentSong?.id
                            ContextMenuArea(
                                items = {
                                    listOf(
                                        ContextMenuItem("Play Now") { onSongSelected(song) },
                                        ContextMenuItem("Remove from Queue") { onRemoveFromQueue(index) }
                                    )
                                }
                            ) {
                                Card(
                                    onClick = { onSongSelected(song) },
                                    colors = CardDefaults.cardColors(
                                        containerColor = when {
                                            isDragging -> palette.outline.copy(alpha = 0.4f)
                                            isCurrent -> themeAccent.copy(alpha = 0.16f)
                                            else -> palette.surfaceRaised
                                        }
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.DragHandle,
                                            contentDescription = "Reorder",
                                            tint = palette.textMuted,
                                            modifier = Modifier.size(18.dp).draggableHandle()
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Box(
                                            modifier = Modifier.size(38.dp).clip(RoundedCornerShape(6.dp)).background(palette.surface),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (song.albumArtUrl.startsWith("assets/")) {
                                                Image(painterResource(song.albumArtUrl), song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                            } else if (song.albumArtUrl.isNotBlank()) {
                                                AsyncImage(model = song.albumArtUrl, contentDescription = song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                            } else {
                                                Icon(Icons.Default.MusicNote, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = song.title,
                                                color = if (isCurrent) themeAccent else palette.textPrimary,
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                                fontSize = 13.sp,
                                                maxLines = 1
                                            )
                                            Text(song.artist, color = palette.textSecondary, fontSize = 11.5.sp, maxLines = 1)
                                        }
                                        IconButton(onClick = { onRemoveFromQueue(index) }, modifier = Modifier.size(26.dp)) {
                                            Icon(Icons.Default.Close, contentDescription = "Remove", tint = palette.textMuted, modifier = Modifier.size(15.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (lyrics.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No synced lyrics found for this track.", color = palette.textMuted, fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    state = lyricsListState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(lyrics) { index, line ->
                        val active = index == activeIndex
                        Text(
                            text = line.text,
                            color = if (active) themeAccent else palette.textSecondary,
                            fontFamily = if (isRomantic) FontFamily.Serif else FontFamily.SansSerif,
                            fontStyle = if (isRomantic) FontStyle.Italic else FontStyle.Normal,
                            fontSize = if (active) 18.sp else 14.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSeek?.invoke(line.timestampMs) }
                                .padding(vertical = 4.dp, horizontal = 6.dp)
                        )
                    }
                }
            }
        }
    }
}
