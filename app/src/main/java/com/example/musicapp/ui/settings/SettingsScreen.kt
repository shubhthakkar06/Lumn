package com.example.musicapp.ui.settings

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.musicapp.data.auth.UserManager
import com.example.musicapp.data.settings.SettingsManager
import com.example.musicapp.data.stems.StemConsentSettings
import com.example.musicapp.data.stems.StemDiskCache
import com.example.musicapp.audio.stems.ModelQualityTier
import com.example.musicapp.theme.AppThemeHelper
import com.example.musicapp.ui.auth.AuthDialog

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenDirectorDebug: () -> Unit = {}
) {
    val context = LocalContext.current
    val settingsManager = remember { SettingsManager.getInstance(context) }
    val userManager = remember { UserManager.getInstance(context) }

    val dataSaver by settingsManager.dataSaverMode.collectAsStateWithLifecycle()
    val isOffline by settingsManager.offlineMode.collectAsStateWithLifecycle()
    val appTheme by settingsManager.appTheme.collectAsStateWithLifecycle()
    val themeGradientColors = remember(appTheme) { AppThemeHelper.getThemeGradient(appTheme) }
    val themeAccent = remember(appTheme) { AppThemeHelper.getThemeAccent(appTheme) }

    val autoplay by settingsManager.autoplay.collectAsStateWithLifecycle()
    val discovery by settingsManager.discoveryLevel.collectAsStateWithLifecycle()
    val crossfade by settingsManager.crossfadeSeconds.collectAsStateWithLifecycle()
    val streamingQuality by settingsManager.streamingQuality.collectAsStateWithLifecycle()
    val downloadQuality by settingsManager.downloadQuality.collectAsStateWithLifecycle()

    val currentUser by userManager.currentUser.collectAsStateWithLifecycle()

    var isSearchActive by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    // Dialog & Sheet States
    var activeCategorySheet by remember { mutableStateOf<String?>(null) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var showAuthDialog by remember { mutableStateOf(false) }
    var showStemDirectorDialog by remember { mutableStateOf(false) }
    val stemConsent = remember { StemConsentSettings.getInstance(context) }
    val developerUnlocked by stemConsent.developerUnlocked.collectAsStateWithLifecycle()
    var versionTapCount by remember { mutableIntStateOf(0) }
    var cacheSizeMb by remember {
        mutableStateOf(String.format("%.1f MB", settingsManager.getCacheSizeBytes() / (1024.0 * 1024.0)))
    }

    if (showAuthDialog) {
        AuthDialog(onDismiss = { showAuthDialog = false })
    }
    if (showStemDirectorDialog) {
        StemSeparationSettingsDialog(onDismiss = { showStemDirectorDialog = false })
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = themeGradientColors
                )
            )
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 44.dp, bottom = 120.dp)
        ) {
            // Header
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    IconButton(onClick = { isSearchActive = !isSearchActive }) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search",
                            tint = if (isSearchActive) Color(0xFF1ED760) else Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }

            // In-Settings Search
            item {
                AnimatedVisibility(visible = isSearchActive) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Search settings", color = Color(0xFFA0A0A0)) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF00F59B),
                            unfocusedBorderColor = Color(0xFF2E384D),
                            focusedContainerColor = Color(0xFF131A26),
                            unfocusedContainerColor = Color(0xFF131A26)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            // TOP 3 QUICK TOGGLE CARDS
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Card 1: Data Saver mode
                    val isDataSaverActive = dataSaver != "Off"
                    SettingQuickCard(
                        icon = Icons.Default.BarChart,
                        title = "Data Saver mode",
                        status = dataSaver,
                        isActive = isDataSaverActive,
                        onClick = {
                            val next = settingsManager.cycleDataSaverMode()
                            Toast.makeText(context, "Data Saver set to $next", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f)
                    )

                    // Card 2: Offline mode
                    SettingQuickCard(
                        icon = Icons.Default.CloudOff,
                        title = "Offline mode",
                        status = if (isOffline) "On" else "Off",
                        isActive = isOffline,
                        onClick = {
                            val next = settingsManager.toggleOfflineMode()
                            Toast.makeText(context, if (next) "Offline mode on — downloaded songs work with mobile data still on" else "Offline mode disabled", Toast.LENGTH_LONG).show()
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // THEME & ATMOSPHERE SECTION
            item {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Theme & Atmosphere",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White
                        )
                        Text(
                            text = appTheme,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = Color(0xFF00F59B)
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(AppThemeHelper.presets) { preset ->
                            val isSelected = appTheme.equals(preset.id, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .width(150.dp)
                                    .height(96.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        Brush.verticalGradient(preset.gradientColors)
                                    )
                                    .border(
                                        width = if (isSelected) 2.dp else 1.dp,
                                        color = if (isSelected) Color(0xFF00F59B) else Color(0x33FFFFFF),
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .clickable {
                                        settingsManager.setAppTheme(preset.id)
                                        Toast.makeText(context, "Theme set: ${preset.name}", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(12.dp)
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    verticalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(14.dp)
                                                .clip(CircleShape)
                                                .background(preset.accentColor)
                                        )
                                        if (isSelected) {
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = "Selected",
                                                tint = Color(0xFF00F59B),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    Column {
                                        Text(
                                            text = preset.name,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = preset.subtitle,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = Color(0xFFA0AEC0),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // 8 SETTINGS CATEGORIES
            item {
                SettingRow(
                    icon = Icons.Default.Person,
                    title = "Account",
                    subtitle = "${currentUser.name} • Active Session",
                    onClick = { activeCategorySheet = "Account" }
                )
                SettingRow(
                    icon = Icons.Default.VolumeUp,
                    title = "Playback",
                    subtitle = "Autoplay • Discovery • Fade between songs",
                    onClick = { activeCategorySheet = "Playback" }
                )
                SettingRow(
                    icon = Icons.Default.Devices,
                    title = "Apps and devices",
                    subtitle = "Audio routing • Buds & Speaker Switcher",
                    onClick = { activeCategorySheet = "Apps" }
                )
                SettingRow(
                    icon = Icons.Default.ArrowCircleDown,
                    title = "Data-saving and offline",
                    subtitle = "Data Saver mode • Offline mode • $cacheSizeMb cache",
                    onClick = { activeCategorySheet = "Storage" }
                )
                SettingRow(
                    icon = Icons.Default.GraphicEq,
                    title = "Media quality",
                    subtitle = "Streaming: ${com.example.musicapp.data.provider.StreamQuality.fromLabel(streamingQuality).displayLabel} • Download: ${com.example.musicapp.data.provider.StreamQuality.fromLabel(downloadQuality).displayLabel}",
                    onClick = { activeCategorySheet = "Quality" }
                )
                SettingRow(
                    icon = Icons.Default.SurroundSound,
                    title = "3D Audio (Beta)",
                    subtitle = if (com.example.musicapp.data.stems.StemModelManager.getInstance(context).isBundledModeActive()) {
                        "Automatic 3D stage • Model: bundled"
                    } else {
                        "Automatic 3D stage for offline/local tracks"
                    },
                    onClick = { activeCategorySheet = "StageDirector" }
                )
                if (developerUnlocked) {
                    SettingRow(
                        icon = Icons.Default.Build,
                        title = "Developer Options",
                        subtitle = "Model downloads, tiers, benchmark, cache & A/B CSV logs",
                        onClick = { activeCategorySheet = "Developer" }
                    )
                }

                Spacer(modifier = Modifier.height(36.dp))

                // Log out button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 72.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1E293B))
                        .clickable { showLogoutConfirm = true }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Log out",
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = "Rivara v${com.example.musicapp.BuildConfig.VERSION_NAME}",
                    color = Color(0xFF64748B),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (developerUnlocked) {
                                Toast.makeText(context, "Developer Options already unlocked", Toast.LENGTH_SHORT).show()
                            } else {
                                versionTapCount++
                                if (versionTapCount >= 7) {
                                    stemConsent.unlockDeveloperOptions()
                                    versionTapCount = 0
                                    Toast.makeText(context, "Developer Options unlocked", Toast.LENGTH_SHORT).show()
                                } else if (versionTapCount >= 4) {
                                    Toast.makeText(context, "${7 - versionTapCount} taps to Developer Options", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        .padding(vertical = 10.dp)
                )
            }
        }

        // Logout Confirmation Dialog
        if (showLogoutConfirm) {
            AlertDialog(
                onDismissRequest = { showLogoutConfirm = false },
                containerColor = Color(0xFF131A26),
                title = { Text("Log out?", color = Color.White, fontWeight = FontWeight.Bold) },
                text = {
                    Text(
                        text = "You will need to log back in to access your downloaded songs and personalized recommendations.",
                        color = Color(0xFFA0A0A0)
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showLogoutConfirm = false
                        val currentName = userManager.currentUser.value.name
                        userManager.logout()
                        val newCurrent = userManager.currentUser.value
                        if (userManager.isLoggedIn.value && !newCurrent.isGuest) {
                            Toast.makeText(context, "Logged out of $currentName. Switched to ${newCurrent.name}", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Logged out successfully", Toast.LENGTH_SHORT).show()
                            onBack()
                        }
                    }) {
                        Text("Log out", color = Color(0xFFFF5252), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showLogoutConfirm = false }) {
                        Text("Cancel", color = Color(0xFFA0A0A0))
                    }
                }
            )
        }

        // Dynamic Category Bottom Sheet
        if (activeCategorySheet != null) {
            ModalBottomSheet(
                onDismissRequest = { activeCategorySheet = null },
                containerColor = Color(0xFF131A26),
                contentColor = Color.White,
                dragHandle = {
                    Box(
                        modifier = Modifier
                            .padding(top = 10.dp, bottom = 12.dp)
                            .width(36.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF2E384D))
                    )
                }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .padding(bottom = 36.dp)
                ) {
                    when (activeCategorySheet) {
                        "Account" -> {
                            Text("Account Details", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(16.dp))
                            Text("Username: ${currentUser.name}", color = Color.White, fontSize = 16.sp)
                            Text("Email: ${currentUser.email.ifBlank { "Not provided" }}", color = Color(0xFFA0A0A0), fontSize = 14.sp)
                            Text("Tier: Personal Edition (100% Free & Uncapped)", color = themeAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.height(24.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Button(
                                    onClick = {
                                        activeCategorySheet = null
                                        showAuthDialog = true
                                    },
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B))
                                ) {
                                    Text("Switch account", color = Color.White)
                                }
                                Button(
                                    onClick = {
                                        activeCategorySheet = null
                                        showLogoutConfirm = true
                                    },
                                    modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3B1E22))
                                ) {
                                    Text("Log out", color = Color(0xFFFF5252), fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                        "Playback" -> {
                            Text("Playback Preferences", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(16.dp))
                            SwitchRow("Autoplay similar songs when your music ends", autoplay) { settingsManager.setAutoplay(it) }
                            Text(
                                "Discovery: " + when {
                                    discovery < 25 -> "Stick to what I know"
                                    discovery < 60 -> "Balanced"
                                    discovery < 85 -> "Show me new music"
                                    else -> "Surprise me"
                                },
                                color = Color.White,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                            Slider(
                                value = discovery.toFloat(),
                                onValueChange = { settingsManager.setDiscoveryLevel(it.toInt()) },
                                valueRange = 0f..100f,
                                colors = SliderDefaults.colors(thumbColor = Color(0xFF00F59B), activeTrackColor = Color(0xFF00F59B))
                            )
                            Text(
                                "Shapes Daily Mixes, radio and autoplay: familiar favourites on the left, new artists on the right.",
                                color = Color(0xFFA0A0A0),
                                fontSize = 13.sp
                            )
                            Text("Fade between songs: ${if (crossfade == 0) "Off" else "${crossfade}s"}", color = Color.White, modifier = Modifier.padding(top = 12.dp))
                            Slider(
                                value = crossfade.toFloat(),
                                onValueChange = { settingsManager.setCrossfadeSeconds(it.toInt()) },
                                valueRange = 0f..12f,
                                steps = 11,
                                colors = SliderDefaults.colors(thumbColor = Color(0xFF00F59B), activeTrackColor = Color(0xFF00F59B))
                            )
                            Text(
                                "Songs already play back-to-back with no gap; the next one is loaded before the current one ends.",
                                color = Color(0xFFA0A0A0),
                                fontSize = 13.sp
                            )
                        }
                        "Storage" -> {
                            Text("Data-saving & Offline Storage", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(16.dp))
                            Text("Current Cache: $cacheSizeMb", color = Color(0xFFA0A0A0), fontSize = 16.sp)
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(
                                onClick = {
                                    val freed = settingsManager.clearCache()
                                    cacheSizeMb = "0.0 MB"
                                    Toast.makeText(context, "Cleared ${String.format("%.1f MB", freed / (1024.0 * 1024.0))} of cache!", Toast.LENGTH_SHORT).show()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00F59B), contentColor = Color(0xFF0A0E14))
                            ) {
                                Text("Clear cache", fontWeight = FontWeight.Bold)
                            }
                        }
                        "StageDirector" -> {
                            val soundEngine = remember { com.example.musicapp.audio.SoundEngine.get(context) }
                            val soundCfg by soundEngine.settings.collectAsStateWithLifecycle()
                            val modelManager = remember { com.example.musicapp.data.stems.StemModelManager.getInstance(context) }
                            val isBundled = remember { modelManager.isBundledModeActive() }

                            Text("3D Audio (Beta)", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(8.dp))
                            SwitchRow("Enable automatic 3D audio", soundCfg.experimentalStageBetaEnabled) { enabled ->
                                if (enabled && !isBundled) {
                                    stemConsent.grantConsent()
                                }
                                soundEngine.tweak {
                                    it.copy(
                                        experimentalStageBetaEnabled = enabled,
                                        spatialMode = if (enabled && it.spatialMode == com.example.musicapp.audio.director.SpatialMode.OFF) {
                                            com.example.musicapp.audio.director.SpatialMode.FULL
                                        } else if (!enabled) {
                                            com.example.musicapp.audio.director.SpatialMode.OFF
                                        } else it.spatialMode
                                    )
                                }
                            }
                            if (soundCfg.experimentalStageBetaEnabled && soundCfg.spatialMode != com.example.musicapp.audio.director.SpatialMode.OFF) {
                                OutlinedButton(
                                    onClick = { soundEngine.tweak { it.copy(spatialMode = com.example.musicapp.audio.director.SpatialMode.OFF) } },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Bypass 3D Stage Now", color = Color(0xFFF59E0B), fontWeight = FontWeight.Bold)
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                if (isBundled) {
                                    "Model: bundled. Downloaded/local tracks automatically prepare 3D stems in the background and crossfade cleanly."
                                } else {
                                    "Downloaded and local tracks automatically prepare 3D stems in the background (Wi-Fi only model download) and crossfade cleanly."
                                },
                                color = Color(0xFF94A3B8),
                                fontSize = 12.sp
                            )
                        }
                        "Developer" -> {
                            val stemModelManager = remember { com.example.musicapp.data.stems.StemModelManager.getInstance(context) }
                            val isBundledMode = remember { stemModelManager.isBundledModeActive() }
                            val consentGranted by stemConsent.consentGranted.collectAsStateWithLifecycle()
                            val wifiOnly by stemConsent.wifiOnly.collectAsStateWithLifecycle()
                            val requireCharging by stemConsent.requireCharging.collectAsStateWithLifecycle()
                            val qualityTier by stemConsent.qualityTier.collectAsStateWithLifecycle()
                            val stemCacheBytes = remember(consentGranted) { StemDiskCache.getInstance(context).totalBytes() / (1024 * 1024) }

                            Text("Developer Options", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                if (isBundledMode) "Model: bundled • Stem Cache: ${stemCacheBytes} MB" else "${qualityTier.label} • Stem Cache: ${stemCacheBytes} MB",
                                color = Color(0xFF94A3B8),
                                fontSize = 12.sp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = {
                                    activeCategorySheet = null
                                    showStemDirectorDialog = true
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B), contentColor = Color.White)
                            ) {
                                Text("3D Stems, Model, Benchmark & Cache", fontWeight = FontWeight.SemiBold)
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Button(
                                onClick = {
                                    activeCategorySheet = null
                                    onOpenDirectorDebug()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00F59B), contentColor = Color.Black)
                            ) {
                                Text("Open M2 A/B Harness & CSV Logs", fontWeight = FontWeight.Bold)
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            SwitchRow("Enable offline separation consent", consentGranted) { enabled ->
                                if (enabled) stemConsent.grantConsent() else stemConsent.optOutAndPurge()
                            }
                            SwitchRow("Download model on Wi-Fi only", wifiOnly) { stemConsent.setWifiOnly(it) }
                            SwitchRow("Separate while charging only", requireCharging) { stemConsent.setRequireCharging(it) }
                            Spacer(modifier = Modifier.height(8.dp))
                            TextButton(
                                onClick = {
                                    stemConsent.lockDeveloperOptions()
                                    activeCategorySheet = null
                                    Toast.makeText(context, "Developer Options hidden", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Hide Developer Options", color = Color(0xFF94A3B8), fontSize = 12.sp)
                            }
                        }
                        "Quality" -> {
                            Text("Media Quality", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(16.dp))
                            QualityGroup("Streaming", streamingQuality) { settingsManager.setStreamingQuality(it) }
                            Text(
                                "Data Saver lowers streaming quality automatically on mobile data.",
                                color = Color(0xFFA0A0A0),
                                fontSize = 13.sp,
                                modifier = Modifier.padding(bottom = 12.dp)
                            )
                            QualityGroup("Downloads", downloadQuality) { settingsManager.setDownloadQuality(it) }
                        }
                        else -> {
                            Text("Connected Audio Devices", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                            Spacer(modifier = Modifier.height(12.dp))
                            Text("Adaptive Sound Enhancer: Active", color = Color(0xFF00F59B))
                            Text("Hardware Audio Device Routing: Enabled", color = Color(0xFFA0A0A0))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QualityGroup(title: String, selectedLabel: String, onSelect: (String) -> Unit) {
    val selected = com.example.musicapp.data.provider.StreamQuality.fromLabel(selectedLabel)
    Text(title, color = Color.White, fontWeight = FontWeight.SemiBold)
    listOf(
        "Low" to "Low • 96 kbps",
        "Normal" to "Normal • 160 kbps",
        "High" to "High • 320 kbps AAC",
        "Very high" to "Lossless • FLAC / Hi-Res Master"
    ).forEach { (label, description) ->
        val isSelected = com.example.musicapp.data.provider.StreamQuality.fromLabel(label) == selected
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onSelect(label) }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = isSelected,
                onClick = { onSelect(label) },
                colors = RadioButtonDefaults.colors(selectedColor = Color(0xFF00F59B))
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(description, color = Color.White)
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Color.White, style = MaterialTheme.typography.bodyLarge)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF0A0E14), checkedTrackColor = Color(0xFF00F59B))
        )
    }
}

@Composable
private fun SettingQuickCard(
    icon: ImageVector,
    title: String,
    status: String,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeColor = Color(0xFF00F59B)
    val inactiveColor = Color(0xFFA0A0A0)
    val tint = if (isActive) activeColor else inactiveColor

    Box(
        modifier = modifier
            .height(100.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF131A26))
            .clickable(onClick = onClick)
            .padding(12.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(text = title, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Text(text = status, style = MaterialTheme.typography.labelSmall, color = if (isActive) Color(0xFF00D2FF) else Color(0xFFA0A0A0), fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
        Spacer(modifier = Modifier.width(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = Color.White)
            Spacer(modifier = Modifier.height(2.dp))
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = Color(0xFFA0A0A0))
        }
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = Color(0xFF666666), modifier = Modifier.size(16.dp))
    }
}
