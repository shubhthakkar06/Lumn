package com.example.musicapp

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.example.musicapp.theme.MusicAppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.data.playlist.UserPlaylist
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.delay

// Read from GitHub's public raw content endpoint first. Streamlit may show a public
// sharing setting while its edge/auth layer still redirects anonymous app requests.
private val LUMN_UPDATE_MANIFESTS = listOf(
  "https://raw.githubusercontent.com/shubhthakkar06/Lumn/main/static/update.json",
  "https://cdn.jsdelivr.net/gh/shubhthakkar06/Lumn@main/static/update.json",
  "https://lumnmusic.streamlit.app/app/static/update.json"
)

private data class AvailableUpdate(val versionName: String, val versionCode: Long, val apkUrl: String, val notes: String)

class MainActivity : ComponentActivity() {
  companion object {
    @Volatile
    private var hasShownLaunchSplashThisProcess = false
  }

  private val availableUpdate = MutableStateFlow<AvailableUpdate?>(null)
  private val pendingSharedSong = MutableStateFlow<SongInfo?>(null)
  private val pendingSharedPlaylist = MutableStateFlow<UserPlaylist?>(null)
  private var updateCheckJob: Job? = null
  private var hasShownUpdateThisLaunch = false
  private var openingUpdateLink = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    acceptSharedSongIntent(intent)

    enableEdgeToEdge()
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }
    setContent {
      MusicAppTheme {
        // Only play the launch intro once on cold app launch, never on rotation or activity recreation.
        var showLaunchSplash by rememberSaveable { mutableStateOf(!hasShownLaunchSplashThisProcess) }
        LaunchedEffect(showLaunchSplash) {
          if (showLaunchSplash) {
            hasShownLaunchSplashThisProcess = true
            delay(1_050)
            showLaunchSplash = false
          }
        }
        val update by availableUpdate.collectAsState()
        val sharedSong by pendingSharedSong.collectAsState()
        val sharedPlaylist by pendingSharedPlaylist.collectAsState()
        Box(modifier = Modifier.fillMaxSize()) {
          Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            MainNavigation(
              sharedSong = sharedSong,
              onSharedSongHandled = { pendingSharedSong.value = null },
              sharedPlaylist = sharedPlaylist,
              onSharedPlaylistHandled = { pendingSharedPlaylist.value = null }
            )
            update?.let { available ->
              OptionalUpdateDialog(
                update = available,
                onLater = { availableUpdate.value = null },
                onDownload = {
                  availableUpdate.value = null
                  runCatching {
                    openingUpdateLink = true
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(available.apkUrl)))
                  }.onFailure {
                    openingUpdateLink = false
                  }
                }
              )
            }
          }
          AnimatedVisibility(
            visible = showLaunchSplash,
            enter = fadeIn(animationSpec = tween(180)),
            exit = fadeOut(animationSpec = tween(420))
          ) {
            RivaraLaunchSplash(modifier = Modifier.fillMaxSize())
          }
        }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    acceptSharedSongIntent(intent)
  }

  private fun acceptSharedSongIntent(intent: Intent?) {
    val uri = intent?.data ?: return
    if (uri.scheme !in setOf("lumn", "rivara")) return
    if (uri.host == "playlist") {
      val payload = uri.getQueryParameter("data") ?: return
      val playlist = runCatching {
        val bytes = android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        Json { ignoreUnknownKeys = true }.decodeFromString<UserPlaylist>(String(bytes, Charsets.UTF_8))
      }.getOrNull() ?: return
      pendingSharedPlaylist.value = playlist
      pendingSharedSong.value = null
      return
    }
    if (uri.host != "song") return
    val id = uri.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: return
    pendingSharedSong.value = SongInfo(
      videoId = id,
      title = uri.getQueryParameter("title").orEmpty().ifBlank { "Shared song" },
      artist = uri.getQueryParameter("artist").orEmpty().ifBlank { "Unknown artist" },
      albumArtUrl = uri.getQueryParameter("art").orEmpty(),
      albumName = uri.getQueryParameter("album").orEmpty(),
      durationSeconds = uri.getQueryParameter("duration")?.toLongOrNull() ?: 0L
    )
    pendingSharedPlaylist.value = null
  }

  override fun onResume() {
    super.onResume()
    com.example.musicapp.data.sync.DeviceSyncManager.triggerSilentSync(this)
    openingUpdateLink = false
    // Recheck after returning from a browser or APK installer, but only show one prompt
    // during this app launch. Dismissing the prompt never blocks the music app.
    updateCheckJob?.cancel()
    updateCheckJob = lifecycleScope.launch {
      val update = withContext(Dispatchers.IO) { fetchAvailableUpdate() }
      if (update == null) {
        availableUpdate.value = null
      } else if (!hasShownUpdateThisLaunch) {
        hasShownUpdateThisLaunch = true
        availableUpdate.value = update
      }
    }
  }

  override fun onStop() {
    if (!openingUpdateLink) hasShownUpdateThisLaunch = false
    super.onStop()
  }

  private fun fetchAvailableUpdate(): AvailableUpdate? {
    val installedVersion = try {
      if (android.os.Build.VERSION.SDK_INT >= P) {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
      } else @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, 0).versionCode.toLong()
    } catch (_: Exception) {
      return null
    }

    var newestUpdate: AvailableUpdate? = null
    for (manifestUrl in LUMN_UPDATE_MANIFESTS) {
      val connection = try {
        (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
          connectTimeout = 3500
          readTimeout = 3500
          requestMethod = "GET"
          useCaches = false
          setRequestProperty("Accept", "application/json")
          setRequestProperty("Cache-Control", "no-cache")
        }
      } catch (_: Exception) {
        continue
      }
      try {
        if (connection.responseCode !in 200..299) continue
        val manifest = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        val latestVersionCode = manifest.optLong("versionCode", 0L)
        val apkUrl = manifest.optString("apkUrl", "")
        if (latestVersionCode <= installedVersion || latestVersionCode <= 0L || !apkUrl.startsWith("https://")) continue
        val candidate = AvailableUpdate(
          versionName = manifest.optString("versionName", "Latest"),
          versionCode = latestVersionCode,
          apkUrl = apkUrl,
          notes = manifest.optString("releaseNotes", "A new Rivara version is ready when you are.")
        )
        if (newestUpdate == null || candidate.versionCode > newestUpdate.versionCode) newestUpdate = candidate
      } catch (_: Exception) {
        // Fall through to the next public manifest host.
      } finally {
        connection.disconnect()
      }
    }
    // The updater is best effort unless a valid manifest confirms a required update.
    return newestUpdate
  }

  @Composable
  private fun OptionalUpdateDialog(update: AvailableUpdate, onLater: () -> Unit, onDownload: () -> Unit) {
    AlertDialog(
      onDismissRequest = onLater,
      title = { Text("Rivara ${update.versionName} is available") },
      text = {
        Column {
          Text(update.notes)
          Text(
            "You can update now or keep listening and do it later.",
            modifier = Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      },
      confirmButton = { Button(onClick = onDownload) { Text("Update") } },
      dismissButton = { TextButton(onClick = onLater) { Text("Later") } }
    )
  }
}

@Composable
private fun RivaraLaunchSplash(modifier: Modifier = Modifier) {
  val motion = rememberInfiniteTransition(label = "rivaraLaunchMotion")
  val logoScale by motion.animateFloat(
    initialValue = 0.94f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(tween(900), repeatMode = RepeatMode.Reverse),
    label = "rivaraLogoPulse"
  )
  Box(
    modifier = modifier.background(
      Brush.linearGradient(listOf(Color(0xFF111B5B), Color(0xFF171038), Color(0xFF31104A)))
    ),
    contentAlignment = Alignment.Center
  ) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
      androidx.compose.foundation.Image(
        painter = painterResource(com.example.musicapp.R.drawable.rivara_launcher_icon),
        contentDescription = null,
        modifier = Modifier.size(132.dp).scale(logoScale).clip(androidx.compose.foundation.shape.RoundedCornerShape(30.dp))
      )
      Spacer(Modifier.height(26.dp))
      Text(
        text = "RIVARA",
        color = Color.White,
        fontSize = 23.sp,
        letterSpacing = 7.sp,
        fontWeight = FontWeight.Bold
      )
      Spacer(Modifier.height(16.dp))
      Row(
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        listOf(Color(0xFF55C7FF), Color(0xFF9A62F6), Color(0xFFE34DAC), Color(0xFFFF806C), Color(0xFF56D8BF))
          .forEachIndexed { index, color ->
            SplashBeatBar(index = index, color = color, motion = motion)
          }
      }
    }
  }
}

@Composable
private fun SplashBeatBar(
  index: Int,
  color: Color,
  motion: androidx.compose.animation.core.InfiniteTransition
) {
  val height by motion.animateFloat(
    initialValue = 7f,
    targetValue = 19f + (index % 3) * 5f,
    animationSpec = infiniteRepeatable(
      tween(durationMillis = 460 + index * 55, delayMillis = index * 70),
      repeatMode = RepeatMode.Reverse
    ),
    label = "splashBeat$index"
  )
  Box(Modifier.width(4.dp).height(height.dp).clip(CircleShape).background(color))
}

private const val P = android.os.Build.VERSION_CODES.P
