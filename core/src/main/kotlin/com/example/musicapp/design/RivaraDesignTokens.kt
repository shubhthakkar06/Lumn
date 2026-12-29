package com.example.musicapp.design

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Calendar

enum class SeekbarStyle(val label: String) {
    WAVY("Wavy"),
    BARCODE("Barcode")
}

@Serializable
data class ThemePresetToken(
    val id: String,
    val name: String,
    val subtitle: String,
    val accentHex: Long,
    val secondaryAccentHex: Long,
    val gradientHexes: List<Long>
)

@Serializable
data class SharedPlaybackPreferences(
    val themeId: String = "Dynamic Time",
    val isDarkMode: Boolean = true,
    val seekbarStyle: SeekbarStyle = SeekbarStyle.WAVY,
    val streamingQuality: String = "Very high",
    val downloadQuality: String = "Very high",
    val gaplessPlayback: Boolean = true,
    val automix: Boolean = true,
    val autoplay: Boolean = true,
    val crossfadeSeconds: Int = 0,
    val discoveryLevel: Int = 50,
    val launchAtLogin: Boolean = false
)

/** Phone app design tokens & 6 official theme presets shared across Android and Desktop. */
object RivaraDesignTokens {
    const val DARK_BG = 0xFF0A0E14L
    const val DARK_SURFACE = 0xFF161F2EL
    const val DARK_SURFACE_RAISED = 0xFF1A2130L
    const val DARK_OUTLINE = 0xFF2E384DL
    const val DARK_TEXT_PRIMARY = 0xFFFFFFFFL
    const val DARK_TEXT_SECONDARY = 0xFFA0AEC0L
    const val DARK_TEXT_MUTED = 0xFF94A3B8L

    const val LIGHT_BG = 0xFFF4F6FAL
    const val LIGHT_SURFACE = 0xFFFFFFFFL
    const val LIGHT_SURFACE_RAISED = 0xFFEAEFF7L
    const val LIGHT_OUTLINE = 0xFFD0D8E6L
    const val LIGHT_TEXT_PRIMARY = 0xFF0F172AL
    const val LIGHT_TEXT_SECONDARY = 0xFF475569L
    const val LIGHT_TEXT_MUTED = 0xFF64748BL

    const val ACCENT_LIKED = 0xFFFF416CL
    const val ACCENT_ERROR = 0xFFFF8A9AL
    const val ACCENT_CYAN = 0xFF00D2FFL
    const val ACCENT_AMBER = 0xFFFF7A00L

    val presets: List<ThemePresetToken> = listOf(
        ThemePresetToken(
            id = "Dynamic Time",
            name = "Dynamic Time of Day",
            subtitle = "Shifts smoothly from Dawn Amber to Midnight Aurora",
            accentHex = 0xFF00F59BL,
            secondaryAccentHex = 0xFF00D2FFL,
            gradientHexes = listOf(0xFF142436L, 0xFF131726L, 0xFF070A0FL)
        ),
        ThemePresetToken(
            id = "Obsidian Mint",
            name = "Obsidian Mint",
            subtitle = "Cyberpunk deep dark with vivid mint neon glow",
            accentHex = 0xFF00F59BL,
            secondaryAccentHex = 0xFF00C77BL,
            gradientHexes = listOf(0xFF0D251DL, 0xFF0F1722L, 0xFF06090DL)
        ),
        ThemePresetToken(
            id = "Midnight Violet",
            name = "Midnight Violet",
            subtitle = "Celestial nebula purple with deep space indigo",
            accentHex = 0xFFB56BFFL,
            secondaryAccentHex = 0xFF7B3FF2L,
            gradientHexes = listOf(0xFF221334L, 0xFF161225L, 0xFF07060EL)
        ),
        ThemePresetToken(
            id = "Sunset Ember",
            name = "Sunset Ember",
            subtitle = "Twilight copper, warm bronze, and dusk obsidian",
            accentHex = 0xFFFF7A50L,
            secondaryAccentHex = 0xFFCC4D39L,
            gradientHexes = listOf(0xFF2E1612L, 0xFF1C131DL, 0xFF09060AL)
        ),
        ThemePresetToken(
            id = "Nordic Frost",
            name = "Nordic Frost",
            subtitle = "Crisp arctic sapphire, steel cyan, and midnight sea",
            accentHex = 0xFF00D2FFL,
            secondaryAccentHex = 0xFF008BB3L,
            gradientHexes = listOf(0xFF0E273CL, 0xFF111D2AL, 0xFF05080EL)
        ),
        ThemePresetToken(
            id = "Cyber Monochrome",
            name = "Cyber Monochrome",
            subtitle = "Stealth titanium and obsidian minimalist",
            accentHex = 0xFFE2E8F0L,
            secondaryAccentHex = 0xFF94A3B8L,
            gradientHexes = listOf(0xFF1C2028L, 0xFF12151BL, 0xFF07080AL)
        )
    )

    fun accentHexFor(themeId: String, hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Long {
        if (themeId == "Dynamic Time") {
            return when (hourOfDay) {
                in 5..10 -> 0xFFFFB347L
                in 11..16 -> 0xFF00D2FFL
                in 17..20 -> 0xFFFF7A50L
                else -> 0xFF00F59BL
            }
        }
        return presets.find { it.id.equals(themeId, ignoreCase = true) }?.accentHex ?: 0xFF00F59BL
    }

    fun gradientHexesFor(themeId: String, hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): List<Long> {
        if (themeId == "Dynamic Time") {
            return when (hourOfDay) {
                in 5..10 -> listOf(0xFF241C16L, 0xFF161720L, 0xFF08090DL)
                in 11..16 -> listOf(0xFF0E2436L, 0xFF131A26L, 0xFF06080EL)
                in 17..20 -> listOf(0xFF281424L, 0xFF1A1322L, 0xFF09070DL)
                else -> listOf(0xFF0C1D24L, 0xFF0F141FL, 0xFF05070BL)
            }
        }
        return presets.find { it.id.equals(themeId, ignoreCase = true) }?.gradientHexes
            ?: listOf(0xFF142436L, 0xFF131726L, 0xFF070A0FL)
    }
}

data class DesktopUpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val downloadUrl: String,
    val releaseNotes: String = ""
)

object DesktopUpdateParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseDesktopUpdate(jsonText: String, isWindows: Boolean, currentVersionCode: Int): DesktopUpdateInfo? {
        val obj = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull() ?: return null
        val desktopCode = obj["desktopVersionCode"]?.jsonPrimitive?.intOrNull ?: return null
        if (desktopCode <= currentVersionCode) return null
        val versionName = obj["desktopVersionName"]?.jsonPrimitive?.content.orEmpty().ifBlank { return null }
        val url = if (isWindows) {
            obj["desktopWindowsUrl"]?.jsonPrimitive?.content.orEmpty()
        } else {
            obj["desktopMacUrl"]?.jsonPrimitive?.content.orEmpty()
        }.ifBlank {
            obj["desktopReleaseUrl"]?.jsonPrimitive?.content.orEmpty()
        }.ifBlank { return null }
        val notes = obj["desktopReleaseNotes"]?.jsonPrimitive?.content.orEmpty()
        return DesktopUpdateInfo(versionName, desktopCode, url, notes)
    }
}
