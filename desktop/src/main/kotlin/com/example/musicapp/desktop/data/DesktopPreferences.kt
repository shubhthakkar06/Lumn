package com.example.musicapp.desktop.data

import com.example.musicapp.design.SeekbarStyle
import com.example.musicapp.design.SharedPlaybackPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class WindowGeometry(
    val widthDp: Float = 1280f,
    val heightDp: Float = 860f,
    val xDp: Float? = null,
    val yDp: Float? = null,
    val isMaximized: Boolean = false
)

@Serializable
data class DesktopConfigState(
    val playback: SharedPlaybackPreferences = SharedPlaybackPreferences(),
    val downloadsDirPath: String = "",
    val offlineMode: Boolean = false,
    val showNotifications: Boolean = true,
    val minimizeToTrayOnClose: Boolean = true,
    val window: WindowGeometry = WindowGeometry()
)

object DesktopPreferences {
    const val APP_VERSION_NAME = "3.1.5"
    const val APP_VERSION_CODE = 59

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    val appHomeDir = File(System.getProperty("user.home"), ".rivara").apply { mkdirs() }
    private val prefsFile = File(appHomeDir, "desktop_prefs.json")

    private val _config = MutableStateFlow(load())
    val config: StateFlow<DesktopConfigState> = _config.asStateFlow()

    val isWindows: Boolean = System.getProperty("os.name").lowercase().contains("win")
    val isMac: Boolean = System.getProperty("os.name").lowercase().let { it.contains("mac") || it.contains("darwin") }

    fun effectiveDownloadsDir(): File {
        val custom = _config.value.downloadsDirPath.trim()
        val target = if (custom.isNotBlank()) File(custom) else File(appHomeDir, "downloads")
        return target.apply { mkdirs() }
    }

    fun update(transform: (DesktopConfigState) -> DesktopConfigState) {
        val updated = transform(_config.value)
        _config.value = updated
        save(updated)
    }

    fun updatePlayback(transform: (SharedPlaybackPreferences) -> SharedPlaybackPreferences) {
        update { it.copy(playback = transform(it.playback)) }
    }

    fun setSeekbarStyle(style: SeekbarStyle) {
        updatePlayback { it.copy(seekbarStyle = style) }
    }

    fun setThemeId(themeId: String) {
        updatePlayback { it.copy(themeId = themeId) }
    }

    fun setDarkMode(dark: Boolean) {
        updatePlayback { it.copy(isDarkMode = dark) }
    }

    fun setDownloadsDir(path: String) {
        val clean = path.trim()
        if (clean.isNotBlank()) File(clean).mkdirs()
        update { it.copy(downloadsDirPath = clean) }
    }

    fun saveWindowGeometry(widthDp: Float, heightDp: Float, xDp: Float?, yDp: Float?, maximized: Boolean) {
        val safeW = widthDp.coerceIn(900f, 3840f)
        val safeH = heightDp.coerceIn(600f, 2160f)
        update {
            it.copy(window = WindowGeometry(safeW, safeH, xDp, yDp, maximized))
        }
    }

    /** Configures OS startup entry for Rivara (macOS LaunchAgent plist or Windows HKCU Run registry key). */
    fun setLaunchAtLogin(enabled: Boolean): Boolean {
        val ok = runCatching {
            when {
                isMac -> applyMacLaunchAgent(enabled)
                isWindows -> applyWindowsRunRegistry(enabled)
                else -> false
            }
        }.getOrDefault(false)
        updatePlayback { it.copy(launchAtLogin = enabled) }
        return ok
    }

    private fun applyMacLaunchAgent(enabled: Boolean): Boolean {
        val agentsDir = File(System.getProperty("user.home"), "Library/LaunchAgents")
        val plist = File(agentsDir, "com.rivara.music.plist")
        if (!enabled) {
            return !plist.exists() || plist.delete()
        }
        val appPath = "/Applications/Rivara.app/Contents/MacOS/Rivara"
        val javaCmd = File(System.getProperty("java.home"), "bin/java").absolutePath
        val execProgram = if (File(appPath).exists()) appPath else javaCmd
        agentsDir.mkdirs()
        plist.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>Label</key><string>com.rivara.music</string>
                <key>ProgramArguments</key><array><string>$execProgram</string></array>
                <key>RunAtLoad</key><true/>
            </dict>
            </plist>
            """.trimIndent()
        )
        return true
    }

    private fun applyWindowsRunRegistry(enabled: Boolean): Boolean {
        val key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        val exeCandidate = File(System.getenv("LOCALAPPDATA").orEmpty(), "Rivara\\Rivara.exe")
        val cmd = if (enabled) {
            val target = if (exeCandidate.exists()) "\"${exeCandidate.absolutePath}\"" else "\"${System.getProperty("java.home")}\\bin\\javaw.exe\""
            listOf("reg", "add", key, "/v", "RivaraMusic", "/t", "REG_SZ", "/d", target, "/f")
        } else {
            listOf("reg", "delete", key, "/v", "RivaraMusic", "/f")
        }
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        return p.waitFor() == 0 || !enabled
    }

    private fun load(): DesktopConfigState = runCatching {
        if (prefsFile.exists()) json.decodeFromString(DesktopConfigState.serializer(), prefsFile.readText())
        else DesktopConfigState()
    }.getOrDefault(DesktopConfigState())

    private fun save(state: DesktopConfigState) {
        runCatching {
            prefsFile.parentFile?.mkdirs()
            prefsFile.writeText(json.encodeToString(state))
        }
    }
}
