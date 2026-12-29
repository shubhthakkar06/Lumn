package com.example.musicapp.desktop.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.example.musicapp.design.RivaraDesignTokens
import com.example.musicapp.desktop.data.DesktopPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class DesktopAppTheme(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val primaryColor: Color,
    val secondaryColor: Color,
    val gradientColors: List<Color>
)

@Immutable
data class RivaraDesktopPalette(
    val isDark: Boolean,
    val background: Color,
    val sidebarBg: Color,
    val playerBarBg: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val outline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val liked: Color,
    val error: Color,
    val accent: Color
)

val RivaraDesktopTypography = Typography(
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.2.sp
    )
)

object DesktopThemeManager {
    private val legacyThemeFile = File(System.getProperty("user.home"), ".rivara/theme.json")

    val presets: List<DesktopAppTheme> = RivaraDesignTokens.presets.map { token ->
        DesktopAppTheme(
            id = token.id,
            displayName = token.name,
            subtitle = token.subtitle,
            primaryColor = Color(token.accentHex),
            secondaryColor = Color(token.secondaryAccentHex),
            gradientColors = token.gradientHexes.map(::Color)
        )
    }

    private val _currentTheme = MutableStateFlow(resolveTheme(loadInitialId()))
    val currentTheme: StateFlow<DesktopAppTheme> = _currentTheme.asStateFlow()

    private val _isDarkMode = MutableStateFlow(DesktopPreferences.config.value.playback.isDarkMode)
    val isDarkMode: StateFlow<Boolean> = _isDarkMode.asStateFlow()

    private fun loadInitialId(): String {
        val prefId = DesktopPreferences.config.value.playback.themeId
        if (prefId.isNotBlank()) return prefId
        return runCatching {
            if (legacyThemeFile.exists()) legacyThemeFile.readText().trim() else "Dynamic Time"
        }.getOrDefault("Dynamic Time")
    }

    fun resolveTheme(id: String): DesktopAppTheme {
        val matched = presets.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: presets.first()
        val liveAccent = Color(RivaraDesignTokens.accentHexFor(matched.id))
        val liveGrad = RivaraDesignTokens.gradientHexesFor(matched.id).map(::Color)
        return matched.copy(primaryColor = liveAccent, gradientColors = liveGrad)
    }

    fun setTheme(theme: DesktopAppTheme) {
        _currentTheme.value = resolveTheme(theme.id)
        DesktopPreferences.setThemeId(theme.id)
    }

    fun setThemeById(id: String) {
        _currentTheme.value = resolveTheme(id)
        DesktopPreferences.setThemeId(id)
    }

    fun setDarkMode(dark: Boolean) {
        _isDarkMode.value = dark
        DesktopPreferences.setDarkMode(dark)
    }

    fun paletteFor(theme: DesktopAppTheme, isDark: Boolean): RivaraDesktopPalette = if (isDark) {
        RivaraDesktopPalette(
            isDark = true,
            background = Color(RivaraDesignTokens.DARK_BG),
            sidebarBg = Color(0xFF090D14),
            playerBarBg = Color(0xFF0C1018),
            surface = Color(RivaraDesignTokens.DARK_SURFACE),
            surfaceRaised = Color(RivaraDesignTokens.DARK_SURFACE_RAISED),
            outline = Color(RivaraDesignTokens.DARK_OUTLINE),
            textPrimary = Color(RivaraDesignTokens.DARK_TEXT_PRIMARY),
            textSecondary = Color(RivaraDesignTokens.DARK_TEXT_SECONDARY),
            textMuted = Color(RivaraDesignTokens.DARK_TEXT_MUTED),
            liked = Color(RivaraDesignTokens.ACCENT_LIKED),
            error = Color(RivaraDesignTokens.ACCENT_ERROR),
            accent = theme.primaryColor
        )
    } else {
        RivaraDesktopPalette(
            isDark = false,
            background = Color(RivaraDesignTokens.LIGHT_BG),
            sidebarBg = Color(0xFFEDF1F7),
            playerBarBg = Color(0xFFFFFFFF),
            surface = Color(RivaraDesignTokens.LIGHT_SURFACE),
            surfaceRaised = Color(RivaraDesignTokens.LIGHT_SURFACE_RAISED),
            outline = Color(RivaraDesignTokens.LIGHT_OUTLINE),
            textPrimary = Color(RivaraDesignTokens.LIGHT_TEXT_PRIMARY),
            textSecondary = Color(RivaraDesignTokens.LIGHT_TEXT_SECONDARY),
            textMuted = Color(RivaraDesignTokens.LIGHT_TEXT_MUTED),
            liked = Color(RivaraDesignTokens.ACCENT_LIKED),
            error = Color(0xFFD32F2F),
            accent = theme.primaryColor
        )
    }
}
