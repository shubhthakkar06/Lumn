package com.example.musicapp.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.design.SeekbarStyle
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.theme.RivaraDesktopPalette

@Composable
fun DesktopPlayerBar(
    currentSong: DesktopSong?,
    isPlaying: Boolean,
    progressMs: Long,
    volume: Float,
    isMuted: Boolean,
    isShuffle: Boolean,
    repeatMode: RepeatMode,
    isLyricsOpen: Boolean,
    isQueueOpen: Boolean,
    isLiked: Boolean,
    isDownloaded: Boolean,
    isDownloading: Boolean,
    seekbarStyle: SeekbarStyle,
    palette: RivaraDesktopPalette,
    onTogglePlayPause: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrev: () -> Unit,
    onSeek: (Long) -> Unit,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleQueue: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleDownload: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDeviceSelector: () -> Unit,
    onOpenFullscreen: () -> Unit,
    onOpenMiniPlayer: () -> Unit,
    onArtistClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val durationMs = ((currentSong?.durationSeconds ?: 0L) * 1000L).coerceAtLeast(1000L)
    val themeAccent = palette.accent

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .height(96.dp)
            .drawBehind {
                drawLine(
                    color = palette.outline,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = 1f
                )
            },
        color = palette.playerBarBg
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp)) {
            val compactControls = maxWidth < 1020.dp

            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Left: Track Info + Like + Download
                Row(
                    modifier = Modifier.weight(0.28f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surfaceRaised)
                            .clickable(enabled = currentSong != null, onClick = onOpenFullscreen),
                        contentAlignment = Alignment.Center
                    ) {
                        val art = currentSong?.albumArtUrl.orEmpty()
                        if (art.startsWith("assets/")) {
                            Image(painterResource(art), currentSong?.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        } else if (art.isNotBlank()) {
                            AsyncImage(model = art, contentDescription = currentSong?.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        } else {
                            Icon(Icons.Default.MusicNote, contentDescription = null, tint = palette.textMuted, modifier = Modifier.size(22.dp))
                        }
                    }

                    Spacer(Modifier.width(10.dp))

                    Column(Modifier.weight(1f)) {
                        Text(
                            text = currentSong?.title ?: "Select a track",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable(enabled = currentSong != null, onClick = onOpenFullscreen)
                        )
                        val artistName = currentSong?.artist ?: "Rivara Desktop"
                        Text(
                            text = artistName,
                            color = palette.textSecondary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable(enabled = currentSong != null && artistName.isNotBlank()) {
                                onArtistClick(artistName.split(",").first().trim())
                            }
                        )
                    }

                    if (currentSong != null) {
                        IconButton(onClick = onToggleLike, modifier = Modifier.size(30.dp)) {
                            Icon(
                                if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = "Like",
                                tint = if (isLiked) palette.liked else palette.textMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        if (!compactControls) {
                            IconButton(onClick = onToggleDownload, modifier = Modifier.size(30.dp)) {
                                if (isDownloading) {
                                    CircularProgressIndicator(Modifier.size(16.dp), color = themeAccent, strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        if (isDownloaded) Icons.Default.CheckCircle else Icons.Default.ArrowCircleDown,
                                        contentDescription = "Download",
                                        tint = if (isDownloaded) themeAccent else palette.textMuted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Center: Transport + Adaptive Wavy/Barcode Seekbar
                Column(
                    modifier = Modifier.weight(0.44f).padding(horizontal = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        IconButton(onClick = onToggleShuffle, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Shuffle, contentDescription = "Shuffle", tint = if (isShuffle) themeAccent else palette.textMuted, modifier = Modifier.size(17.dp))
                        }
                        IconButton(onClick = onSkipPrev, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", tint = palette.textPrimary, modifier = Modifier.size(24.dp))
                        }
                        IconButton(
                            onClick = onTogglePlayPause,
                            modifier = Modifier.size(38.dp).clip(CircleShape).background(palette.textPrimary)
                        ) {
                            Icon(
                                if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = "Play/Pause",
                                tint = palette.playerBarBg,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        IconButton(onClick = onSkipNext, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = palette.textPrimary, modifier = Modifier.size(24.dp))
                        }
                        IconButton(onClick = onCycleRepeat, modifier = Modifier.size(28.dp)) {
                            Icon(
                                if (repeatMode == RepeatMode.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                                contentDescription = "Repeat",
                                tint = if (repeatMode != RepeatMode.OFF) themeAccent else palette.textMuted,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }

                    DesktopAdaptiveSeekbar(
                        style = seekbarStyle,
                        trackSeed = currentSong?.id ?: "rivara",
                        progressMs = progressMs,
                        durationMs = durationMs,
                        isPlaying = isPlaying,
                        activeColor = themeAccent,
                        inactiveColor = palette.outline,
                        thumbColor = palette.textPrimary,
                        timeColor = palette.textMuted,
                        onSeek = onSeek,
                        compact = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Right: EQ, Lyrics, Queue, Device, Mute/Volume, Mini-Player, Fullscreen
                Row(
                    modifier = Modifier.weight(0.28f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End
                ) {
                    IconButton(onClick = onOpenEqualizer, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.Equalizer, contentDescription = "Equalizer", tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onToggleLyrics, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.Lyrics, contentDescription = "Lyrics", tint = if (isLyricsOpen) themeAccent else palette.textSecondary, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onToggleQueue, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = "Queue", tint = if (isQueueOpen) themeAccent else palette.textSecondary, modifier = Modifier.size(18.dp))
                    }
                    if (!compactControls) {
                        IconButton(onClick = onOpenDeviceSelector, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.SpeakerGroup, contentDescription = "Devices", tint = palette.textSecondary, modifier = Modifier.size(17.dp))
                        }
                    }
                    IconButton(onClick = onToggleMute, modifier = Modifier.size(30.dp)) {
                        Icon(
                            if (isMuted || volume <= 0.01f) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = "Mute",
                            tint = if (isMuted) palette.error else palette.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Slider(
                        value = if (isMuted) 0f else volume,
                        onValueChange = onVolumeChange,
                        modifier = Modifier.width(if (compactControls) 64.dp else 86.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = palette.textPrimary,
                            activeTrackColor = themeAccent,
                            inactiveTrackColor = palette.outline
                        )
                    )
                    IconButton(onClick = onOpenMiniPlayer, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.PictureInPictureAlt, contentDescription = "Mini Player", tint = palette.textSecondary, modifier = Modifier.size(17.dp))
                    }
                    IconButton(onClick = onOpenFullscreen, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.Fullscreen, contentDescription = "Fullscreen", tint = palette.textPrimary, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}
