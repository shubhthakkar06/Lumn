package com.example.musicapp.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.window.Dialog
import com.example.musicapp.design.SeekbarStyle
import com.example.musicapp.desktop.data.DesktopDownloadManager
import com.example.musicapp.desktop.data.DesktopPreferences
import com.example.musicapp.desktop.data.DesktopUpdater
import com.example.musicapp.desktop.data.DesktopUser
import com.example.musicapp.desktop.platform.DesktopPlatformIntegration
import com.example.musicapp.desktop.theme.DesktopThemeManager
import com.example.musicapp.desktop.theme.RivaraDesktopPalette
import kotlinx.coroutines.launch

@Composable
fun DesktopSettingsContent(
    palette: RivaraDesktopPalette,
    currentUser: DesktopUser?,
    downloadManager: DesktopDownloadManager,
    onOpenEqualizer: () -> Unit,
    onOpenDeviceSelector: () -> Unit,
    onOpenAuth: () -> Unit,
    onOpenSync: () -> Unit,
    onToast: (String) -> Unit,
    onCloseDialog: (() -> Unit)? = null
) {
    val currentTheme by DesktopThemeManager.currentTheme.collectAsState()
    val isDarkMode by DesktopThemeManager.isDarkMode.collectAsState()
    val prefs by DesktopPreferences.config.collectAsState()
    val isOfflineOnly by downloadManager.isOfflineOnly.collectAsState()
    val scope = rememberCoroutineScope()

    var updateStatus by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Account & Sync card
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(palette.accent),
                    contentAlignment = Alignment.Center
                ) {
                    Text(currentUser?.avatarLetter ?: "G", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(currentUser?.name ?: "Guest Listener", color = palette.textPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    val email = currentUser?.email.orEmpty()
                    Text(
                        text = if (email.isNotBlank()) "$email • Cloud Sync Ready" else "Local profile • Sign in for Cloud Sync",
                        color = if (email.isNotBlank()) palette.accent else palette.textSecondary,
                        fontSize = 12.sp
                    )
                }
                OutlinedButton(onClick = { onCloseDialog?.invoke(); onOpenSync() }) {
                    Text("Sync Hub", color = palette.accent, fontSize = 12.sp)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onCloseDialog?.invoke(); onOpenAuth() },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
                ) {
                    Text("Account", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        // Appearance: Light/Dark + 6 Phone Presets + Seekbar Style
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("APPEARANCE & THEME PRESETS", color = palette.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Dark Theme", color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("Switch between Dark Obsidian and crisp Light canvas", color = palette.textSecondary, fontSize = 12.sp)
                    }
                    Switch(checked = isDarkMode, onCheckedChange = { DesktopThemeManager.setDarkMode(it) })
                }

                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DesktopThemeManager.presets.forEach { preset ->
                        val selected = currentTheme.id.equals(preset.id, ignoreCase = true)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(18.dp))
                                .background(if (selected) preset.primaryColor.copy(alpha = 0.2f) else palette.surface)
                                .border(1.dp, if (selected) preset.primaryColor else palette.outline, RoundedCornerShape(18.dp))
                                .clickable { DesktopThemeManager.setTheme(preset) }
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                        ) {
                            Box(Modifier.size(12.dp).clip(CircleShape).background(preset.primaryColor))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = preset.id,
                                color = palette.textPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }

                HorizontalDivider(color = palette.outline.copy(alpha = 0.5f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Player Seekbar Style", color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("Choose animated wave or song-barcode progress bar", color = palette.textSecondary, fontSize = 12.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SeekbarStyle.entries.forEach { st ->
                            val sel = prefs.playback.seekbarStyle == st
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (sel) palette.accent else palette.surface)
                                    .border(1.dp, if (sel) palette.accent else palette.outline, RoundedCornerShape(14.dp))
                                    .clickable { DesktopPreferences.setSeekbarStyle(st) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(st.label, color = if (sel) Color.Black else palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // Playback & Audio Quality
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("AUDIO & PLAYBACK", color = palette.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Streaming Quality", color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text("Preferred bitrate tier when resolving streams", color = palette.textSecondary, fontSize = 12.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("Normal", "High", "Very high").forEach { tier ->
                            val sel = prefs.playback.streamingQuality.equals(tier, ignoreCase = true)
                            Box(
                                Modifier.clip(RoundedCornerShape(12.dp))
                                    .background(if (sel) palette.accent else palette.surface)
                                    .clickable { DesktopPreferences.updatePlayback { it.copy(streamingQuality = tier) } }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) { Text(tier, color = if (sel) Color.Black else palette.textPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }

                SettingsToggleRow(
                    title = "Gapless Playback",
                    subtitle = "Pre-open next track and maintain hardware stream continuity",
                    checked = prefs.playback.gaplessPlayback,
                    palette = palette,
                    onCheckedChange = { v -> DesktopPreferences.updatePlayback { it.copy(gaplessPlayback = v) } }
                )

                SettingsToggleRow(
                    title = "Autoplay Smart Radio",
                    subtitle = "Queue taste-matched tracks automatically when the queue runs low",
                    checked = prefs.playback.autoplay,
                    palette = palette,
                    onCheckedChange = { v -> DesktopPreferences.updatePlayback { it.copy(autoplay = v) } }
                )

                SettingsToggleRow(
                    title = "Offline Mode",
                    subtitle = "Play only downloaded or local files without network requests",
                    checked = isOfflineOnly,
                    palette = palette,
                    onCheckedChange = { downloadManager.setOfflineOnly(it) }
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { onCloseDialog?.invoke(); onOpenEqualizer() }) {
                        Icon(Icons.Default.Equalizer, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Rivara Sound & EQ", color = palette.textPrimary)
                    }
                    OutlinedButton(onClick = { onCloseDialog?.invoke(); onOpenDeviceSelector() }) {
                        Icon(Icons.Default.Speaker, contentDescription = null, tint = palette.accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Audio Output Device", color = palette.textPrimary)
                    }
                }
            }
        }

        // Desktop System & Storage
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("DESKTOP, STORAGE & UPDATES", color = palette.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Downloads Folder", color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(downloadManager.downloadDir.absolutePath, color = palette.textSecondary, fontSize = 11.5.sp)
                    }
                    OutlinedButton(onClick = {
                        DesktopPlatformIntegration.chooseDownloadsFolder(downloadManager.downloadDir) { chosen ->
                            DesktopPreferences.setDownloadsDir(chosen)
                            onToast("Downloads folder updated")
                        }
                    }) {
                        Text("Change Folder", color = palette.accent, fontSize = 12.sp)
                    }
                }

                SettingsToggleRow(
                    title = "Launch at Login",
                    subtitle = "Start Rivara automatically when you log into your computer",
                    checked = prefs.playback.launchAtLogin,
                    palette = palette,
                    onCheckedChange = { enabled ->
                        val ok = DesktopPreferences.setLaunchAtLogin(enabled)
                        onToast(if (ok) "Login startup updated" else "Preference saved (apply manually if blocked by OS)")
                    }
                )

                SettingsToggleRow(
                    title = "Track Change Notifications",
                    subtitle = "Show native desktop banner notifications on new tracks",
                    checked = prefs.showNotifications,
                    palette = palette,
                    onCheckedChange = { v -> DesktopPreferences.update { it.copy(showNotifications = v) } }
                )

                SettingsToggleRow(
                    title = "Minimize to Tray on Close",
                    subtitle = "Keep playback alive in menu bar / system tray when closing window",
                    checked = prefs.minimizeToTrayOnClose,
                    palette = palette,
                    onCheckedChange = { v -> DesktopPreferences.update { it.copy(minimizeToTrayOnClose = v) } }
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("Rivara Desktop v${DesktopPreferences.APP_VERSION_NAME}", color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                        Text(updateStatus ?: "Check GitHub manifest for desktop updates", color = palette.textSecondary, fontSize = 11.5.sp)
                    }
                    Button(
                        onClick = {
                            updateStatus = "Checking..."
                            scope.launch {
                                val upd = DesktopUpdater.checkForUpdate()
                                if (upd != null) {
                                    updateStatus = "Update v${upd.versionName} available!"
                                    DesktopUpdater.openDownloadPage(upd.downloadUrl)
                                } else {
                                    updateStatus = "You are on the latest desktop release."
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
                    ) {
                        Text("Check Updates", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    palette: RivaraDesktopPalette,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(subtitle, color = palette.textSecondary, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
fun DesktopSettingsDialog(
    palette: RivaraDesktopPalette,
    currentUser: DesktopUser?,
    downloadManager: DesktopDownloadManager,
    onOpenEqualizer: () -> Unit,
    onOpenDeviceSelector: () -> Unit,
    onOpenAuth: () -> Unit,
    onOpenSync: () -> Unit,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.width(640.dp).heightIn(max = 760.dp),
            shape = RoundedCornerShape(20.dp),
            color = palette.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, palette.outline)
        ) {
            Column(Modifier.padding(24.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Settings", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), color = palette.textPrimary)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = palette.textSecondary)
                    }
                }
                Spacer(Modifier.height(12.dp))
                DesktopSettingsContent(
                    palette = palette,
                    currentUser = currentUser,
                    downloadManager = downloadManager,
                    onOpenEqualizer = onOpenEqualizer,
                    onOpenDeviceSelector = onOpenDeviceSelector,
                    onOpenAuth = onOpenAuth,
                    onOpenSync = onOpenSync,
                    onToast = onToast,
                    onCloseDialog = onDismiss
                )
            }
        }
    }
}
