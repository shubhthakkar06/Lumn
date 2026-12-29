package com.example.musicapp.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.musicapp.desktop.data.DesktopInsightsStore
import com.example.musicapp.desktop.data.DesktopUser
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.theme.RivaraDesktopPalette

/**
 * Embedded Stats / Sound Capsule view backed by real play history and listening duration events.
 */
@Composable
fun DesktopStatsView(
    currentUser: DesktopUser?,
    palette: RivaraDesktopPalette,
    onPlaySong: (DesktopSong) -> Unit,
    onArtistClick: (String) -> Unit
) {
    val userId = currentUser?.id ?: "guest_default"
    val history by DesktopInsightsStore.history.collectAsState()
    val events by DesktopInsightsStore.events.collectAsState()
    var monthOffset by remember { mutableStateOf(0) }

    val stats = remember(history, events, userId, monthOffset) {
        DesktopInsightsStore.monthlyStats(userId, monthOffset)
    }
    val recent = remember(history, userId) {
        DesktopInsightsStore.recentSongs(userId, 12)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(bottom = 100.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Sound Capsule • ${stats.monthName} ${stats.year}",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = palette.textPrimary
                    )
                    Text(
                        text = "Real listening telemetry for ${currentUser?.name ?: "Guest Listener"}",
                        color = palette.textSecondary,
                        fontSize = 13.sp
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { monthOffset-- }) {
                        Text("Prev Month", color = palette.textPrimary, fontSize = 12.sp)
                    }
                    if (monthOffset < 0) {
                        Button(
                            onClick = { monthOffset = 0 },
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
                        ) {
                            Text("This Month", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                StatCard(
                    title = "MINUTES LISTENED",
                    value = "${stats.totalMinutes} min",
                    subtitle = "${stats.playCount} tracks played",
                    palette = palette,
                    modifier = Modifier.weight(1f)
                )
                StatCard(
                    title = "TOP ARTIST",
                    value = if (stats.playCount > 0) stats.topArtist else "No plays yet",
                    subtitle = "${stats.uniqueArtistsCount} unique artists explored",
                    palette = palette,
                    modifier = Modifier.weight(1f),
                    onClick = if (stats.playCount > 0) { { onArtistClick(stats.topArtist) } } else null
                )
                StatCard(
                    title = "TOP TRACK",
                    value = if (stats.playCount > 0) stats.topSongTitle else "No plays yet",
                    subtitle = if (stats.playCount > 0) stats.topSongArtist else "Play a song to start tracking",
                    palette = palette,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        if (stats.topArtistsList.isNotEmpty()) {
            item {
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("TOP ARTISTS THIS MONTH", color = palette.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        stats.topArtistsList.forEachIndexed { idx, (artist, count) ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onArtistClick(artist) }
                                    .padding(vertical = 6.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("#${idx + 1}", color = palette.accent, fontWeight = FontWeight.Bold, modifier = Modifier.width(34.dp))
                                Text(artist, color = palette.textPrimary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Text("$count plays", color = palette.textSecondary, fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }
        }

        if (recent.isNotEmpty()) {
            item {
                Text("Recently Played", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
            items(recent) { s ->
                Card(
                    onClick = { onPlaySong(s) },
                    colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(34.dp).clip(CircleShape).background(palette.accent.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(s.title, color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1)
                            Text(s.artist, color = palette.textSecondary, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatCard(
    title: String,
    value: String,
    subtitle: String,
    palette: RivaraDesktopPalette,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
        modifier = modifier.then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, color = palette.accent, fontSize = 10.5.sp, letterSpacing = 1.sp, fontWeight = FontWeight.Bold)
            Text(value, color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 18.sp, maxLines = 1)
            Text(subtitle, color = palette.textSecondary, fontSize = 12.sp, maxLines = 1)
        }
    }
}
