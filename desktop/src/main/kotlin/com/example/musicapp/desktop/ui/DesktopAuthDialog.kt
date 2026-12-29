package com.example.musicapp.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.musicapp.desktop.data.DesktopUserManager
import com.example.musicapp.desktop.sync.DesktopCloudSync
import com.example.musicapp.desktop.theme.RivaraDesktopPalette

/**
 * Desktop authentication supporting:
 * 1) Email/Password Firebase REST Sign In & Account Creation
 * 2) 6-digit Phone Link Code (syncs Google-signed-in library from mobile app)
 * 3) Saved local accounts switcher
 * 4) Guest / Local-only mode
 */
@Composable
fun DesktopAuthDialog(
    userManager: DesktopUserManager,
    cloudSync: DesktopCloudSync,
    palette: RivaraDesktopPalette,
    onDismiss: () -> Unit,
    onSignInWithPhone: () -> Unit
) {
    val currentUser by userManager.currentUser.collectAsState()
    val savedAccounts by userManager.savedAccounts.collectAsState()
    val cloudState by cloudSync.state.collectAsState()

    var modeTab by remember { mutableStateOf(0) } // 0=Sign In, 1=Create Account, 2=Profiles
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var localName by remember { mutableStateOf("") }
    var isEditingName by remember { mutableStateOf(false) }
    var editedName by remember(currentUser?.name) { mutableStateOf(currentUser?.name ?: "") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(cloudState) {
        when (val st = cloudState) {
            is DesktopCloudSync.State.Error -> statusMessage = st.message
            is DesktopCloudSync.State.Live -> if (modeTab != 2 && email.isNotBlank()) onDismiss()
            else -> Unit
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.width(480.dp).wrapContentHeight(),
            shape = RoundedCornerShape(20.dp),
            color = palette.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, palette.outline)
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(24.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (currentUser == null) "Sign In to Rivara" else "Account & Cloud Sync",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = palette.textPrimary
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = palette.textSecondary)
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Mode Tabs
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Email Sign In", "Create Account", "Local Profiles").forEachIndexed { idx, label ->
                        val sel = modeTab == idx
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (sel) palette.accent else palette.surfaceRaised)
                                .clickable { modeTab = idx; statusMessage = null }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (sel) Color.Black else palette.textPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                if (modeTab == 0 || modeTab == 1) {
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it },
                        label = { Text("Email") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (!statusMessage.isNullOrBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(statusMessage!!, color = palette.error, fontSize = 12.sp)
                    }

                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = {
                            if (email.isBlank() || password.length < 6) {
                                statusMessage = "Enter a valid email and a password of at least 6 characters."
                            } else {
                                statusMessage = null
                                cloudSync.signInWithEmailPassword(email, password, isSignUp = modeTab == 1)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) {
                        Text(if (modeTab == 1) "Create Cloud Account" else "Sign In", fontWeight = FontWeight.Bold)
                    }

                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = onSignInWithPhone,
                        shape = RoundedCornerShape(24.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, palette.accent.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth().height(42.dp)
                    ) {
                        Icon(Icons.Default.QrCode2, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Link with Phone Google Account (6-digit code)", color = palette.accent, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Phone linking bridges your mobile Google Sign-In over Firebase REST without browser OAuth redirects.",
                        color = palette.textMuted,
                        fontSize = 11.sp
                    )
                } else {
                    val user = currentUser
                    if (user != null) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = palette.surfaceRaised),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                Text("ACTIVE PROFILE", color = palette.textMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(6.dp))
                                if (isEditingName) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedTextField(
                                            value = editedName,
                                            onValueChange = { editedName = it },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Button(
                                            onClick = {
                                                if (editedName.isNotBlank()) userManager.updateProfileName(editedName)
                                                isEditingName = false
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
                                        ) { Text("Save") }
                                    }
                                } else {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            Modifier.size(36.dp).clip(CircleShape).background(palette.accent),
                                            contentAlignment = Alignment.Center
                                        ) { Text(user.avatarLetter, color = Color.Black, fontWeight = FontWeight.Bold) }
                                        Spacer(Modifier.width(10.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(user.name, color = palette.textPrimary, fontWeight = FontWeight.Bold)
                                            if (user.email.isNotBlank()) Text(user.email, color = palette.textSecondary, fontSize = 11.5.sp)
                                        }
                                        IconButton(onClick = { editedName = user.name; isEditingName = true }) {
                                            Icon(Icons.Default.Edit, contentDescription = "Rename", tint = palette.accent, modifier = Modifier.size(18.dp))
                                        }
                                        IconButton(onClick = {
                                            cloudSync.unlink()
                                            userManager.signOut(user)
                                        }) {
                                            Icon(Icons.Default.Logout, contentDescription = "Sign out", tint = palette.error, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = localName,
                            onValueChange = { localName = it },
                            placeholder = { Text("New local profile name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val trimmed = localName.trim()
                                if (trimmed.isNotEmpty()) {
                                    userManager.signIn(trimmed, isGuest = false)
                                    localName = ""
                                    onDismiss()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
                        ) { Text("Create", fontWeight = FontWeight.Bold) }
                    }

                    if (savedAccounts.size > 1) {
                        Spacer(Modifier.height(10.dp))
                        Text("SWITCH PROFILE", color = palette.textMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        savedAccounts.filter { it.id != currentUser?.id }.take(4).forEach { acc ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { userManager.switchAccount(acc); onDismiss() }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(acc.name, color = palette.textPrimary, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                                Text(if (acc.isGuest) "Guest" else acc.email.ifBlank { "Local" }, color = palette.textMuted, fontSize = 11.5.sp)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                        userManager.signIn("Guest Listener", isGuest = true)
                        onDismiss()
                    }) {
                        Text("Continue in Guest / Local Mode", color = palette.textSecondary, fontSize = 12.5.sp)
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = palette.textSecondary)
                    }
                }
            }
        }
    }
}
