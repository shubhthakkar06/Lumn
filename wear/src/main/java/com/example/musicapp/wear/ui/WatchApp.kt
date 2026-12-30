package com.example.musicapp.wear.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Text
import coil3.compose.AsyncImage
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.provider.ProviderRouter
import com.example.musicapp.wear.audio.WatchAudioDevice
import com.example.musicapp.wear.audio.WatchAudioDeviceManager
import com.example.musicapp.wear.audio.WatchAudioType
import com.example.musicapp.wear.data.WatchDownloads
import com.example.musicapp.wear.data.WatchLibrary
import com.example.musicapp.wear.data.WatchSyncService
import com.example.musicapp.wear.playback.WatchPlayer
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Accent = Color(0xFF1ED760)

/**
 * Screen hierarchy:
 * Horizontal: Search (0) → Playlists (1) → Player (2). Starts on Player.
 * Vertical on Player: Clock (0, above) → Player (1, middle) → Queue (2, below).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WatchApp(player: WatchPlayer) {
    // Search is left (0), Playlists is middle (1), Player is right (2).
    // Initial page = 2 opens right into the Player.
    val pages = rememberPagerState(initialPage = 2, pageCount = { 3 })
    var opened by remember { mutableStateOf<Pair<String, List<SongInfo>>?>(null) }
    val context = LocalContext.current
    val downloads = remember { WatchDownloads.get(context) }
    val statusMsg by downloads.statusMessage.collectAsStateWithLifecycle()

    LaunchedEffect(statusMsg) {
        if (statusMsg != null) {
            delay(2_600)
            downloads.clearStatus()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(state = pages, modifier = Modifier.fillMaxSize()) { page ->
            when (page) {
                0 -> SearchPage(player)
                1 -> PlaylistsPage(onOpen = { title, songs -> opened = title to songs })
                else -> PlayerArea(player)
            }
        }
        opened?.let { (title, songs) ->
            BackHandler { opened = null }
            val liveSongs = if (title == "Downloads") {
                val dlSongs by downloads.downloadedSongs.collectAsStateWithLifecycle()
                dlSongs
            } else songs
            PlaylistDetail(title, liveSongs, player, onClose = { opened = null }) { opened = null }
        }
        statusMsg?.let { msg ->
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp, start = 20.dp, end = 20.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xEE18202B))
                    .border(1.dp, Accent.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    msg,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

// ---------------------------------------------------------------------- player

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlayerArea(player: WatchPlayer) {
    // Clock is above (0), Player is middle (1), Queue is below (2).
    val pages = rememberPagerState(initialPage = 1, pageCount = { 3 })
    VerticalPager(state = pages, modifier = Modifier.fillMaxSize()) { page ->
        when (page) {
            0 -> ClockPage(player)
            1 -> PlayerPage(player)
            else -> QueuePage(player)
        }
    }
}

@Composable
private fun PlayerPage(player: WatchPlayer) {
    val context = LocalContext.current
    val song by player.current.collectAsStateWithLifecycle()
    val playing by player.isPlaying.collectAsStateWithLifecycle()
    val progress by player.progress.collectAsStateWithLifecycle()
    val library by WatchLibrary.get(context).payload.collectAsStateWithLifecycle()
    val ring by animateFloatAsState(progress, label = "ring")
    val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val audioDeviceManager = remember { WatchAudioDeviceManager.get(context) }
    val devices by audioDeviceManager.devices.collectAsStateWithLifecycle()
    val activeDevice = remember(devices) { audioDeviceManager.getActiveDevice() }
    var showOutputDialog by remember { mutableStateOf(false) }

    var volumeShownAt by remember { mutableLongStateOf(0L) }
    var volume by remember { mutableFloatStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    fun changeVolume(up: Boolean) {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
        volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        volumeShownAt = System.currentTimeMillis()
    }

    Box(
        Modifier
            .fillMaxSize()
            // Inverted rotary direction so rotating bezel changes volume in the expected direction.
            .onRotaryScrollEvent { changeVolume(it.verticalScrollPixels < 0); true }
            .focusRequester(focus)
            .focusable(),
        contentAlignment = Alignment.Center
    ) {
        // Darkened background thumbnail with deep radial vignette
        AsyncImage(song?.albumArtUrl, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color.Black.copy(alpha = 0.72f),
                            Color.Black.copy(alpha = 0.94f)
                        )
                    )
                )
        )
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))

        if (song == null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(20.dp)) {
                Text("Rivara", color = Accent, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, letterSpacing = (-0.5).sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (library.email.isBlank()) "Open Rivara on phone to sync library" else "Swipe left for playlists",
                    color = Color(0xFFCBD5E1), fontSize = 11.sp, textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(10.dp))
                // Output badge
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                        .clickable { showOutputDialog = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(Modifier.size(5.dp).clip(CircleShape).background(Accent))
                    Icon(activeDevice.icon, "Output", Color.White, 11.dp)
                    Text(
                        if (activeDevice.type == WatchAudioType.WATCH_SPEAKER) "Speaker" else activeDevice.name,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            ) {
                // Top Output Pill
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                        .clickable { showOutputDialog = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(Modifier.size(5.dp).clip(CircleShape).background(Accent))
                    Icon(activeDevice.icon, "Output", Color.White, 11.dp)
                    Text(
                        if (activeDevice.type == WatchAudioType.WATCH_SPEAKER) "Speaker" else activeDevice.name,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    song!!.title,
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 15.sp,
                    letterSpacing = (-0.3).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp)
                )
                Text(
                    song!!.artist,
                    color = Color(0xFF94A3B8),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp)
                )
                Spacer(Modifier.height(8.dp))
                // Primary Playback Controls: Perfectly centered horizontally
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    RoundIcon(Icons.Default.SkipPrevious, "Previous", 38.dp) { player.previous() }
                    Spacer(Modifier.width(14.dp))
                    // Play / pause with glowing circular progress ring
                    Box(Modifier.size(58.dp).clip(CircleShape).clickable { player.toggle() }, contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize()) {
                            val stroke = 3.5.dp.toPx()
                            val inset = stroke / 2
                            drawArc(Color.White.copy(alpha = 0.18f), 0f, 360f, false, Offset(inset, inset), Size(size.width - stroke, size.height - stroke), style = Stroke(stroke))
                            drawArc(Accent, -90f, 360f * ring, false, Offset(inset, inset), Size(size.width - stroke, size.height - stroke), style = Stroke(stroke, cap = StrokeCap.Round))
                        }
                        Box(Modifier.size(46.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
                            Icon(
                                if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                if (playing) "Pause" else "Play",
                                Color.Black,
                                26.dp,
                                modifier = if (!playing) Modifier.offset(x = 1.2.dp) else Modifier
                            )
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    RoundIcon(Icons.Default.SkipNext, "Next", 38.dp) { player.next() }
                }
                Spacer(Modifier.height(8.dp))
                // Secondary Controls: Like, Output Picker, Volume Down, Volume Up
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val liked = library.liked.any { it.videoId == song!!.videoId }
                    RoundIcon(
                        if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        "Like",
                        28.dp,
                        tint = if (liked) Accent else Color.White
                    ) {
                        WatchSyncService.sendLike(context, WatchLibrary.json.encodeToString(SongInfo.serializer(), song!!))
                    }
                    Spacer(Modifier.width(10.dp))
                    RoundIcon(
                        activeDevice.icon,
                        "Audio output",
                        28.dp,
                        tint = if (activeDevice.type == WatchAudioType.BLUETOOTH) Accent else Color.White
                    ) {
                        showOutputDialog = true
                    }
                    Spacer(Modifier.width(10.dp))
                    RoundIcon(Icons.Default.VolumeDown, "Volume down", 28.dp) { changeVolume(false) }
                    Spacer(Modifier.width(10.dp))
                    RoundIcon(Icons.Default.VolumeUp, "Volume up", 28.dp) { changeVolume(true) }
                }
            }
        }

        // Volume arc along the right edge while it's being changed.
        var showVolume by remember { mutableStateOf(false) }
        LaunchedEffect(volumeShownAt) {
            if (volumeShownAt == 0L) return@LaunchedEffect
            showVolume = true
            delay(1_500)
            showVolume = false
        }
        if (showVolume) {
            Canvas(Modifier.fillMaxSize().padding(4.dp)) {
                val stroke = 5.dp.toPx()
                drawArc(Color.White.copy(alpha = 0.2f), -40f, 80f, false, style = Stroke(stroke, cap = StrokeCap.Round))
                drawArc(Accent, 40f - 80f * volume, 80f * volume, false, style = Stroke(stroke, cap = StrokeCap.Round))
            }
        }

        // Output Selection Modal
        if (showOutputDialog) {
            AudioOutputDialog(audioDeviceManager, onClose = { showOutputDialog = false })
        }
    }
}

@Composable
private fun AudioOutputDialog(
    manager: WatchAudioDeviceManager,
    onClose: () -> Unit
) {
    val devices by manager.devices.collectAsStateWithLifecycle()
    BackHandler(onBack = onClose)
    LazyColumn(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0F14)),
        contentPadding = PaddingValues(top = 22.dp, bottom = 32.dp, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Audio Output", color = Accent, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Choose where to play", color = Color.Gray, fontSize = 10.sp)
                Spacer(Modifier.height(4.dp))
            }
        }
        items(devices, key = { it.id }) { dev ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (dev.isSelected) Accent.copy(alpha = 0.22f) else Color(0xFF161C26))
                    .border(
                        1.dp,
                        if (dev.isSelected) Accent.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.08f),
                        RoundedCornerShape(18.dp)
                    )
                    .clickable {
                        manager.selectDevice(dev.id)
                        onClose()
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(dev.icon, dev.name, if (dev.isSelected) Accent else Color.White, 20.dp)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        dev.name,
                        color = Color.White,
                        fontWeight = if (dev.isSelected) FontWeight.Bold else FontWeight.Medium,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (dev.type == WatchAudioType.WATCH_SPEAKER) "Internal speaker" else "Bluetooth audio",
                        color = Color.Gray,
                        fontSize = 9.sp
                    )
                }
                if (dev.isSelected) {
                    Icon(Icons.Default.Check, "Selected", Accent, 16.dp)
                }
            }
        }
        item {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF161C26))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(18.dp))
                    .clickable {
                        manager.openBluetoothSettings()
                        onClose()
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.BluetoothSearching, "Pair Bluetooth", Accent, 20.dp)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("Pair New Bluetooth", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    Text("Open watch Bluetooth settings", color = Color.Gray, fontSize = 9.sp)
                }
            }
        }
        item {
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                RoundIcon(Icons.Default.Close, "Close", 34.dp, Color.White, Color.White.copy(alpha = 0.15f)) {
                    onClose()
                }
            }
        }
    }
}

@Composable
private fun QueuePage(player: WatchPlayer) {
    val queue by player.queue.collectAsStateWithLifecycle()
    val index by player.index.collectAsStateWithLifecycle()
    LazyColumn(Modifier.fillMaxSize().background(Color(0xFF0B0F14)), contentPadding = PaddingValues(top = 28.dp, bottom = 40.dp, start = 18.dp, end = 18.dp)) {
        item { Text("Queue", color = Accent, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        if (queue.isEmpty()) item { Text("Nothing queued", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(top = 16.dp), textAlign = TextAlign.Center) }
        itemsIndexed(queue) { i, s -> SongChip(s, highlighted = i == index, dimmed = i < index) { player.jumpTo(i) } }
    }
}

@Composable
private fun ClockPage(player: WatchPlayer) {
    val song by player.current.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(Unit) { while (true) { now = Date(); delay(1_000) } }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AsyncImage(song?.albumArtUrl, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(Color.Black.copy(alpha = 0.65f), Color.Black.copy(alpha = 0.95f)))))
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(
                SimpleDateFormat("h:mm", Locale.getDefault()).format(now),
                style = TextStyle(
                    fontSize = 58.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-2).sp,
                    brush = Brush.verticalGradient(listOf(Color.White, Accent.copy(alpha = 0.95f))),
                    shadow = Shadow(Color.Black.copy(alpha = 0.8f), Offset(0f, 4f), 18f)
                )
            )
            Text(SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(now).uppercase(), color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            song?.let {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(Modifier.size(5.dp).clip(CircleShape).background(Accent))
                    Text(
                        "${it.title} • ${it.artist}",
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- library

@Composable
private fun PlaylistsPage(onOpen: (String, List<SongInfo>) -> Unit) {
    val context = LocalContext.current
    val library by WatchLibrary.get(context).payload.collectAsStateWithLifecycle()
    val downloads = remember { WatchDownloads.get(context) }
    val downloadedSongs by downloads.downloadedSongs.collectAsStateWithLifecycle()
    LazyColumn(
        Modifier.fillMaxSize().background(Color(0xFF0B0F14)),
        contentPadding = PaddingValues(top = 26.dp, bottom = 40.dp, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Your Library", color = Accent, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.clickable { WatchSyncService.refresh(context) }.padding(vertical = 2.dp)
                ) {
                    Text(
                        if (library.email.isBlank()) "Tap to sync from phone" else library.email,
                        color = Color.Gray,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(Icons.Default.Refresh, "Sync", Accent, 12.dp)
                }
            }
        }
        item { LibraryChip(Icons.Default.Favorite, "Liked Songs", "${library.liked.size} songs") { onOpen("Liked Songs", library.liked) } }
        item {
            LibraryChip(Icons.Default.DownloadDone, "Downloads", "${downloadedSongs.size} offline on watch") {
                onOpen("Downloads", downloadedSongs)
            }
        }
        items(library.playlists, key = { it.id }) { p ->
            LibraryChip(Icons.Default.QueueMusic, p.name, "${p.songs.size} songs", p.coverUrl.ifBlank { p.songs.firstOrNull()?.albumArtUrl.orEmpty() }) { onOpen(p.name, p.songs) }
        }
    }
}

@Composable
private fun PlaylistDetail(title: String, songs: List<SongInfo>, player: WatchPlayer, onClose: () -> Unit, onPlayed: () -> Unit) {
    val context = LocalContext.current
    val downloads = remember { WatchDownloads.get(context) }
    val downloaded by downloads.downloaded.collectAsStateWithLifecycle()
    val pending by downloads.pending.collectAsStateWithLifecycle()
    val progressMap by downloads.progress.collectAsStateWithLifecycle()
    val saved = songs.count { it.videoId in downloaded }
    LazyColumn(
        Modifier.fillMaxSize().background(Color(0xFF0B0F14)),
        contentPadding = PaddingValues(top = 24.dp, bottom = 40.dp, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 2, textAlign = TextAlign.Center)
                Text("${songs.size} songs • $saved on watch", color = Color.Gray, fontSize = 10.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    RoundIcon(Icons.Default.PlayArrow, "Play", 40.dp, Color.Black, Accent) { if (songs.isNotEmpty()) { player.play(songs); onPlayed() } }
                    RoundIcon(Icons.Default.Shuffle, "Shuffle", 40.dp) { if (songs.isNotEmpty()) { player.play(songs.shuffled()); onPlayed() } }
                    if (title != "Downloads") {
                        RoundIcon(
                            if (saved == songs.size && songs.isNotEmpty()) Icons.Default.DownloadDone else Icons.Default.Download,
                            "Download all", 40.dp, if (pending.isNotEmpty() || saved == songs.size) Accent else Color.White
                        ) { downloads.enqueue(songs) }
                    }
                    RoundIcon(Icons.Default.Close, "Close", 40.dp) { onClose() }
                }
            }
        }
        itemsIndexed(songs, key = { i, s -> "${s.videoId}#$i" }) { i, s ->
            val isSaved = s.videoId in downloaded
            val isPending = s.videoId in pending
            val pct = progressMap[s.videoId]
            SongChip(
                song = s,
                isDownloaded = isSaved,
                isDownloading = isPending,
                downloadProgress = pct,
                onDownloadClick = { downloads.toggle(s) },
                onLongClick = { downloads.toggle(s) }
            ) {
                player.play(songs, i)
                onPlayed()
            }
        }
    }
}

// ---------------------------------------------------------------------- search

@Composable
private fun SearchPage(player: WatchPlayer) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SongInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    val downloads = remember { WatchDownloads.get(context) }
    val downloaded by downloads.downloaded.collectAsStateWithLifecycle()
    val downloadedSongs by downloads.downloadedSongs.collectAsStateWithLifecycle()
    val pending by downloads.pending.collectAsStateWithLifecycle()
    val progressMap by downloads.progress.collectAsStateWithLifecycle()

    LaunchedEffect(submitted) {
        if (submitted.isBlank()) {
            results = emptyList()
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val localMatches = downloadedSongs.filter {
            it.title.contains(submitted, ignoreCase = true) || it.artist.contains(submitted, ignoreCase = true)
        }
        results = localMatches
        runCatching {
            ProviderRouter.shared.searchStream(submitted).collect { remote ->
                val merged = (localMatches + remote).distinctBy { it.videoId }.take(24)
                results = merged
            }
        }
        loading = false
    }
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { query = it; submitted = it }
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().background(Color(0xFF0B0F14)),
        contentPadding = PaddingValues(top = 26.dp, bottom = 46.dp, start = 16.dp, end = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item { Text("Search", color = Accent, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF1C2330))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(20.dp))
                    .padding(start = 12.dp, end = 4.dp)
            ) {
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                    cursorBrush = SolidColor(Accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submitted = query.trim() }),
                    modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                    decorationBox = { inner -> if (query.isEmpty()) Text("Songs, artists", color = Color.Gray, fontSize = 13.sp); inner() }
                )
                if (query.isNotBlank()) {
                    RoundIcon(Icons.Default.Search, "Search", 30.dp, Color.Black, Accent) {
                        submitted = query.trim()
                    }
                    Spacer(Modifier.width(4.dp))
                }
                RoundIcon(Icons.Default.Mic, "Voice search", 32.dp) {
                    runCatching {
                        voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
                    }
                }
            }
        }
        if (loading && results.isEmpty()) item { Text("Searching…", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        if (!loading && submitted.isNotBlank() && results.isEmpty()) item { Text("No results", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) }
        itemsIndexed(results, key = { i, s -> "${s.videoId}#$i" }) { i, s ->
            val isSaved = s.videoId in downloaded
            val isPending = s.videoId in pending
            val pct = progressMap[s.videoId]
            SongChip(
                song = s,
                isDownloaded = isSaved,
                isDownloading = isPending,
                downloadProgress = pct,
                onDownloadClick = { downloads.toggle(s) },
                onLongClick = { downloads.toggle(s) }
            ) { player.play(results, i) }
        }
    }
}

// ---------------------------------------------------------------------- pieces

@Composable
private fun Icon(
    vector: ImageVector,
    description: String,
    tint: Color,
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    Image(vector, description, colorFilter = ColorFilter.tint(tint), modifier = modifier.size(size))
}

@Composable
private fun RoundIcon(
    vector: ImageVector,
    description: String,
    size: androidx.compose.ui.unit.Dp,
    tint: Color = Color.White,
    background: Color = Color.White.copy(alpha = 0.14f),
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(background)
            .border(1.dp, Color.White.copy(alpha = 0.16f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(vector, description, tint, size * 0.54f)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongChip(
    song: SongInfo,
    highlighted: Boolean = false,
    dimmed: Boolean = false,
    badge: String? = null,
    isDownloaded: Boolean = false,
    isDownloading: Boolean = false,
    downloadProgress: Float? = null,
    onDownloadClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(if (highlighted) Accent.copy(alpha = 0.22f) else Color(0xFF161C26))
            .border(1.dp, if (highlighted) Accent.copy(alpha = 0.5f) else Color.White.copy(alpha = 0.08f), RoundedCornerShape(22.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AsyncImage(song.albumArtUrl, null, contentScale = ContentScale.Crop, modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(song.title, color = if (dimmed) Color.Gray else Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(song.artist, color = Color.Gray, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onDownloadClick != null) {
            Spacer(Modifier.width(4.dp))
            if (isDownloading) {
                Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                    val pct = (downloadProgress ?: 0.2f).coerceIn(0.05f, 1f)
                    Canvas(Modifier.fillMaxSize()) {
                        val stroke = 2.5.dp.toPx()
                        drawArc(Color.White.copy(alpha = 0.2f), 0f, 360f, false, style = Stroke(stroke))
                        drawArc(Accent, -90f, 360f * pct, false, style = Stroke(stroke, cap = StrokeCap.Round))
                    }
                    Text("${(pct * 100).toInt()}", color = Accent, fontSize = 7.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                RoundIcon(
                    vector = if (isDownloaded) Icons.Default.DownloadDone else Icons.Default.Download,
                    description = if (isDownloaded) "Remove download" else "Download",
                    size = 26.dp,
                    tint = if (isDownloaded) Accent else Color.White,
                    background = if (isDownloaded) Accent.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.10f),
                    onClick = onDownloadClick
                )
            }
        } else {
            badge?.let { Text(it, color = Accent, fontSize = 12.sp, modifier = Modifier.padding(end = 4.dp)) }
        }
    }
}

@Composable
private fun LibraryChip(icon: ImageVector, title: String, subtitle: String, coverUrl: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Color(0xFF161C26)).border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(22.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!coverUrl.isNullOrBlank()) {
            AsyncImage(coverUrl, null, contentScale = ContentScale.Crop, modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)))
        } else {
            Box(Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(Accent.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
                Icon(icon, title, Accent, 18.dp)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = Color.Gray, fontSize = 10.sp, maxLines = 1)
        }
    }
}
