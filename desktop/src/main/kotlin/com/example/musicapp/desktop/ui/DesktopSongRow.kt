package com.example.musicapp.desktop.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.example.musicapp.desktop.model.DesktopPlaylist
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.theme.RivaraDesktopPalette

@Composable
fun DesktopEqualizerBars(color: Color, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "eqBars")
    val h1 by transition.animateFloat(0.25f, 0.95f, infiniteRepeatable(tween(420), RepeatMode.Reverse), label = "h1")
    val h2 by transition.animateFloat(0.85f, 0.2f, infiniteRepeatable(tween(330), RepeatMode.Reverse), label = "h2")
    val h3 by transition.animateFloat(0.4f, 1f, infiniteRepeatable(tween(510), RepeatMode.Reverse), label = "h3")

    Row(modifier = modifier.height(16.dp), horizontalArrangement = Arrangement.spacedBy(2.5.dp), verticalAlignment = Alignment.Bottom) {
        Box(Modifier.width(3.dp).fillMaxHeight(h1).clip(RoundedCornerShape(1.5.dp)).background(color))
        Box(Modifier.width(3.dp).fillMaxHeight(h2).clip(RoundedCornerShape(1.5.dp)).background(color))
        Box(Modifier.width(3.dp).fillMaxHeight(h3).clip(RoundedCornerShape(1.5.dp)).background(color))
    }
}

@Composable
fun DesktopSongRow(
    index: Int,
    song: DesktopSong,
    isCurrent: Boolean,
    isLiked: Boolean,
    isDownloaded: Boolean,
    isDownloading: Boolean,
    palette: RivaraDesktopPalette,
    playlists: List<DesktopPlaylist>,
    onPlay: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleDownload: () -> Unit,
    onShareSong: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: (String) -> Unit,
    onArtistClick: ((String) -> Unit)? = null,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var showMenu by remember { mutableStateOf(false) }
    var showPlaylistSubmenu by remember { mutableStateOf(false) }
    val themeAccent = palette.accent

    val contextItems = remember(song.id, isLiked, isDownloaded, onRemoveFromPlaylist) {
        buildList {
            add(ContextMenuItem("Play Now") { onPlay() })
            add(ContextMenuItem("Play Next") { onPlayNext() })
            add(ContextMenuItem("Add to Queue") { onAddToQueue() })
            add(ContextMenuItem(if (isLiked) "Remove from Liked" else "Save to Liked") { onToggleLike() })
            add(ContextMenuItem(if (isDownloaded) "Remove Download" else "Download Offline") { onToggleDownload() })
            if (onArtistClick != null && song.artist.isNotBlank()) {
                add(ContextMenuItem("Go to Artist (${song.artist.split(",").first().trim()})") {
                    onArtistClick(song.artist.split(",").first().trim())
                })
            }
            add(ContextMenuItem("Copy Share Link") { onShareSong() })
            if (onRemoveFromPlaylist != null) {
                add(ContextMenuItem("Remove from Playlist") { onRemoveFromPlaylist() })
            }
        }
    }

    val rowBg = if (isCurrent) {
        Modifier
            .background(Brush.horizontalGradient(listOf(themeAccent.copy(alpha = 0.16f), themeAccent.copy(alpha = 0.03f))))
            .border(0.75.dp, themeAccent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
    } else {
        Modifier.background(Color.Transparent)
    }

    ContextMenuArea(items = { contextItems }) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .then(rowBg)
                .clickable(onClick = onPlay)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                if (isCurrent) {
                    DesktopEqualizerBars(color = themeAccent)
                } else {
                    Text(
                        text = "${index + 1}",
                        color = palette.textMuted,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surfaceRaised),
                contentAlignment = Alignment.Center
            ) {
                val localAsset = when {
                    song.id == "baps_ep_aksharatitdas" -> "assets/aksharatitdas_episode.png"
                    song.id == "baps_ep_uttamcharan" -> "assets/uttamyogidas_episode.png"
                    song.id == "baps_ep_atmatruptdas" -> "assets/atmatruptdas_episode.png"
                    song.id == "baps_ep_1" -> "assets/somprakashdas_episode.png"
                    song.albumArtUrl.startsWith("assets/") -> song.albumArtUrl
                    else -> null
                }
                if (localAsset != null) {
                    Image(painter = painterResource(localAsset), contentDescription = song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else if (song.albumArtUrl.isNotBlank()) {
                    AsyncImage(model = song.albumArtUrl, contentDescription = song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Icon(Icons.Default.MusicNote, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(20.dp))
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold, fontSize = 14.sp),
                    color = if (isCurrent) themeAccent else palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (song.album.isNotBlank()) "${song.artist} • ${song.album}" else song.artist,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (onArtistClick != null && song.artist.isNotBlank()) {
                        Modifier.clickable { onArtistClick(song.artist.split(",").first().trim()) }
                    } else Modifier
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            IconButton(onClick = onToggleLike, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    contentDescription = "Like",
                    tint = if (isLiked) palette.liked else palette.textMuted,
                    modifier = Modifier.size(18.dp)
                )
            }

            IconButton(onClick = onToggleDownload, modifier = Modifier.size(32.dp)) {
                if (isDownloading) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), color = themeAccent, strokeWidth = 2.dp)
                } else if (isDownloaded) {
                    Icon(Icons.Default.CheckCircle, contentDescription = "Downloaded", tint = themeAccent, modifier = Modifier.size(18.dp))
                } else {
                    Icon(Icons.Default.ArrowCircleDown, contentDescription = "Download", tint = palette.textMuted, modifier = Modifier.size(18.dp))
                }
            }

            if (song.durationSeconds > 0L) {
                Text(
                    text = formatSeekTime(song.durationSeconds),
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.width(46.dp).padding(start = 6.dp)
                )
            }

            Box {
                IconButton(onClick = { showMenu = true }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Options", tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false; showPlaylistSubmenu = false },
                    modifier = Modifier.background(palette.surface).width(220.dp)
                ) {
                    if (!showPlaylistSubmenu) {
                        DropdownMenuItem(
                            text = { Text("Play Next", color = palette.textPrimary) },
                            leadingIcon = { Icon(Icons.Default.PlaylistPlay, contentDescription = null, tint = themeAccent) },
                            onClick = { showMenu = false; onPlayNext() }
                        )
                        DropdownMenuItem(
                            text = { Text("Add to Queue", color = palette.textPrimary) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = palette.textSecondary) },
                            onClick = { showMenu = false; onAddToQueue() }
                        )
                        DropdownMenuItem(
                            text = { Text("Add to Playlist", color = palette.textPrimary) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, tint = palette.textSecondary) },
                            trailingIcon = { Icon(Icons.Default.ChevronRight, contentDescription = null, tint = palette.textMuted) },
                            onClick = { showPlaylistSubmenu = true }
                        )
                        if (onArtistClick != null && song.artist.isNotBlank()) {
                            DropdownMenuItem(
                                text = { Text("Go to Artist", color = palette.textPrimary) },
                                leadingIcon = { Icon(Icons.Default.Person, contentDescription = null, tint = themeAccent) },
                                onClick = { showMenu = false; onArtistClick(song.artist.split(",").first().trim()) }
                            )
                        }
                        if (onMoveUp != null) {
                            DropdownMenuItem(
                                text = { Text("Move Up", color = palette.textPrimary) },
                                leadingIcon = { Icon(Icons.Default.ArrowUpward, contentDescription = null, tint = palette.textSecondary) },
                                onClick = { showMenu = false; onMoveUp() }
                            )
                        }
                        if (onMoveDown != null) {
                            DropdownMenuItem(
                                text = { Text("Move Down", color = palette.textPrimary) },
                                leadingIcon = { Icon(Icons.Default.ArrowDownward, contentDescription = null, tint = palette.textSecondary) },
                                onClick = { showMenu = false; onMoveDown() }
                            )
                        }
                        if (onRemoveFromPlaylist != null) {
                            DropdownMenuItem(
                                text = { Text("Remove from Playlist", color = palette.error) },
                                leadingIcon = { Icon(Icons.Default.DeleteOutline, contentDescription = null, tint = palette.error) },
                                onClick = { showMenu = false; onRemoveFromPlaylist() }
                            )
                        }
                        HorizontalDivider(color = palette.outline)
                        DropdownMenuItem(
                            text = { Text("Share Song Link", color = palette.textPrimary) },
                            leadingIcon = { Icon(Icons.Default.Share, contentDescription = null, tint = palette.textSecondary) },
                            onClick = { showMenu = false; onShareSong() }
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text("Back", color = themeAccent, fontWeight = FontWeight.Bold) },
                            leadingIcon = { Icon(Icons.Default.ArrowBack, contentDescription = null, tint = themeAccent) },
                            onClick = { showPlaylistSubmenu = false }
                        )
                        HorizontalDivider(color = palette.outline)
                        playlists.forEach { pl ->
                            DropdownMenuItem(
                                text = { Text(pl.name, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = { showMenu = false; showPlaylistSubmenu = false; onAddToPlaylist(pl.id) }
                            )
                        }
                    }
                }
            }
        }
    }
}
