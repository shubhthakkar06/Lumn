package com.example.musicapp.desktop.ui

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.musicapp.desktop.data.DesktopPreferences
import com.example.musicapp.desktop.data.DesktopUser
import com.example.musicapp.desktop.model.DesktopPlaylist
import com.example.musicapp.desktop.theme.RivaraDesktopPalette

@Composable
fun DesktopSidebar(
    selectedTab: String,
    onTabSelected: (String) -> Unit,
    playlists: List<DesktopPlaylist>,
    palette: RivaraDesktopPalette,
    compactWidth: Boolean = false,
    currentUser: DesktopUser? = null,
    isCloudLive: Boolean = false,
    onOpenAuth: () -> Unit = {},
    onCreatePlaylist: (String) -> Unit,
    onRenamePlaylist: (String, String) -> Unit = { _, _ -> },
    onDeletePlaylist: (String) -> Unit = {},
    onPlayPlaylist: (String) -> Unit = {},
    onOpenImportPlaylist: () -> Unit,
    onOpenSync: () -> Unit,
    onDialogStateChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var newPlaylistName by remember { mutableStateOf("") }
    var renamingPlaylist by remember { mutableStateOf<DesktopPlaylist?>(null) }
    var renameText by remember { mutableStateOf("") }
    val themeAccent = palette.accent

    LaunchedEffect(showCreateDialog, renamingPlaylist) {
        onDialogStateChanged(showCreateDialog || renamingPlaylist != null)
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("Create New Playlist", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = newPlaylistName,
                    onValueChange = { newPlaylistName = it },
                    placeholder = { Text("My Playlist #1") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newPlaylistName.isNotBlank()) {
                            onCreatePlaylist(newPlaylistName.trim())
                            newPlaylistName = ""
                            showCreateDialog = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = themeAccent, contentColor = Color.Black)
                ) { Text("Create", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Cancel", color = palette.textSecondary) }
            },
            containerColor = palette.surface
        )
    }

    renamingPlaylist?.let { target ->
        AlertDialog(
            onDismissRequest = { renamingPlaylist = null },
            title = { Text("Rename Playlist", color = palette.textPrimary, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (renameText.isNotBlank()) onRenamePlaylist(target.id, renameText.trim())
                        renamingPlaylist = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = themeAccent, contentColor = Color.Black)
                ) { Text("Save", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { renamingPlaylist = null }) { Text("Cancel", color = palette.textSecondary) }
            },
            containerColor = palette.surface
        )
    }

    Surface(
        modifier = modifier
            .fillMaxHeight()
            .width(if (compactWidth) 196.dp else 248.dp)
            .drawBehind {
                drawLine(
                    color = palette.outline.copy(alpha = 0.7f),
                    start = Offset(size.width, 0f),
                    end = Offset(size.width, size.height),
                    strokeWidth = 1f
                )
            },
        color = palette.sidebarBg
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)
                ) {
                    Image(
                        painter = painterResource("assets/rivara_launcher_icon.png"),
                        contentDescription = "Rivara Logo",
                        modifier = Modifier.size(34.dp).clip(RoundedCornerShape(10.dp))
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("RIVARA", fontWeight = FontWeight.Black, letterSpacing = 2.sp, fontSize = 15.sp, color = palette.textPrimary)
                            Spacer(Modifier.width(6.dp))
                            Box(
                                Modifier.clip(RoundedCornerShape(4.dp))
                                    .background(themeAccent.copy(alpha = 0.2f))
                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = if (DesktopPreferences.isWindows) "WIN" else "MAC",
                                    fontSize = 8.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = themeAccent
                                )
                            }
                        }
                        Text("STUDIO AUDIO", fontSize = 8.5.sp, letterSpacing = 1.1.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                    }
                }

                Spacer(Modifier.height(14.dp))

                SidebarPillItem(Icons.Default.Home, "Home", selectedTab == "Home", palette) { onTabSelected("Home") }
                SidebarPillItem(Icons.Default.Search, "Search", selectedTab == "Search", palette) { onTabSelected("Search") }
                SidebarPillItem(Icons.Default.LibraryMusic, "Library", selectedTab == "Library" || selectedTab == "Liked", palette) { onTabSelected("Library") }
                SidebarPillItem(Icons.AutoMirrored.Filled.QueueMusic, "Playlists", selectedTab == "Playlists", palette) { onTabSelected("Playlists") }
                SidebarPillItem(Icons.Default.ArrowCircleDown, "Downloads", selectedTab == "Downloads", palette) { onTabSelected("Downloads") }
                SidebarPillItem(Icons.Default.AutoAwesome, "Stats", selectedTab == "Stats", palette) { onTabSelected("Stats") }
                SidebarPillItem(Icons.Default.Settings, "Settings", selectedTab == "Settings", palette) { onTabSelected("Settings") }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "PLAYLISTS",
                        fontSize = 10.sp,
                        letterSpacing = 1.3.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.textMuted
                    )
                    Row {
                        IconButton(onClick = onOpenImportPlaylist, modifier = Modifier.size(24.dp)) {
                            Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = "Import", tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                        }
                        IconButton(onClick = { showCreateDialog = true }, modifier = Modifier.size(24.dp)) {
                            Icon(Icons.Default.Add, contentDescription = "Create", tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))

                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(playlists, key = { it.id }) { pl ->
                        val isSelected = selectedTab == "Playlist_${pl.id}"
                        ContextMenuArea(
                            items = {
                                listOf(
                                    ContextMenuItem("Open Playlist") { onTabSelected("Playlist_${pl.id}") },
                                    ContextMenuItem("Play All") { onPlayPlaylist(pl.id) },
                                    ContextMenuItem("Rename Playlist") { renameText = pl.name; renamingPlaylist = pl },
                                    ContextMenuItem("Delete Playlist") { onDeletePlaylist(pl.id) }
                                )
                            }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSelected) themeAccent.copy(alpha = 0.16f) else Color.Transparent)
                                    .clickable { onTabSelected("Playlist_${pl.id}") }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.QueueMusic,
                                    contentDescription = null,
                                    tint = if (isSelected) themeAccent else palette.textMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = pl.name,
                                    color = if (isSelected) palette.textPrimary else palette.textSecondary,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            Column {
                HorizontalDivider(color = palette.outline.copy(alpha = 0.6f))
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.surfaceRaised)
                        .clickable(onClick = onOpenAuth)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier.size(32.dp).clip(CircleShape).background(themeAccent),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(currentUser?.avatarLetter ?: "G", color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = currentUser?.name ?: "Sign In",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(6.dp).clip(CircleShape)
                                    .background(if (isCloudLive) Color(0xFF1ED760) else palette.textMuted)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = if (isCloudLive) "Cloud Synced" else "Local / Sync",
                                color = palette.textMuted,
                                fontSize = 10.5.sp
                            )
                        }
                    }
                    IconButton(onClick = onOpenSync, modifier = Modifier.size(26.dp)) {
                        Icon(Icons.Default.Sync, contentDescription = "Sync Hub", tint = themeAccent, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarPillItem(
    icon: ImageVector,
    label: String,
    isSelected: Boolean,
    palette: RivaraDesktopPalette,
    onClick: () -> Unit
) {
    val themeAccent = palette.accent
    val bgModifier = if (isSelected) {
        Modifier
            .background(Brush.horizontalGradient(listOf(themeAccent.copy(alpha = 0.2f), themeAccent.copy(alpha = 0.04f))))
            .border(0.75.dp, themeAccent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
    } else Modifier

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .then(bgModifier)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = label, tint = if (isSelected) themeAccent else palette.textSecondary, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            color = if (isSelected) palette.textPrimary else palette.textSecondary,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.5.sp
        )
    }
}
