package com.example.musicapp.theme

import androidx.compose.ui.graphics.Color
import com.example.musicapp.design.RivaraDesignTokens

data class ThemePreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val accentColor: Color,
    val gradientColors: List<Color>
)

object AppThemeHelper {

    val presets: List<ThemePreset> = RivaraDesignTokens.presets.map { token ->
        ThemePreset(
            id = token.id,
            name = token.name,
            subtitle = token.subtitle,
            accentColor = Color(token.accentHex),
            gradientColors = token.gradientHexes.map(::Color)
        )
    }

    fun getThemeAccent(themeId: String): Color =
        Color(RivaraDesignTokens.accentHexFor(themeId))

    fun getThemeGradient(themeId: String): List<Color> =
        RivaraDesignTokens.gradientHexesFor(themeId).map(::Color)

    fun getDynamicTimeGradient(): List<Color> =
        RivaraDesignTokens.gradientHexesFor("Dynamic Time").map(::Color)
}
