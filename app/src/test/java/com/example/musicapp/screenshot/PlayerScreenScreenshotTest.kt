package com.example.musicapp.screenshot

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.SoundEngine
import com.example.musicapp.audio.SoundMode
import com.example.musicapp.audio.SoundSettings
import com.example.musicapp.data.download.DownloadStatus
import com.example.musicapp.data.lyrics.LyricLine
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.ui.player.FullScreenPlayerBody
import com.example.musicapp.ui.player.LyricsTypographyHelper
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerScreenScreenshotTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val sampleSong = SongInfo(
        videoId = "yt_kJQP7kiw5Fk",
        title = "Counting Stars",
        artist = "OneRepublic",
        albumArtUrl = "",
        albumName = "Native",
        durationSeconds = 257L
    )

    private val stageTag: String
        get() = System.getenv("RIVARA_PLAYER_STAGE") ?: "after"

    private fun assertPlayerLayoutAndSeek(onSeekCalls: MutableList<Long>) {
        val artBounds = composeTestRule.onNodeWithTag("player_artwork").getBoundsInRoot()
        val barBounds = composeTestRule.onNodeWithTag("player_seekbar").getBoundsInRoot()
        // Bar width matches artwork width within 1dp rounding across phones and tablets.
        val widthDiffDp = kotlin.math.abs((artBounds.right - artBounds.left - (barBounds.right - barBounds.left)).value)
        assertTrue("Expected bar width == artwork width, diff=$widthDiffDp dp", widthDiffDp <= 1.0f)
        composeTestRule.onNodeWithTag("seekbar_touch_area").assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithTag("seekbar_touch_area").performTouchInput { swipeRight() }
        assertTrue("Expected drag-to-seek callback", onSeekCalls.isNotEmpty())
        assertTrue("Expected seek target > half duration, got ${onSeekCalls.last()}", onSeekCalls.last() > 128_000L)
    }

    @Composable
    private fun RenderPlayer(
        fontScale: Float = 1.0f,
        lightTheme: Boolean = false,
        onSeek: (Long) -> Unit = {}
    ) {
        val baseDensity = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, fontScale = fontScale)) {
            MaterialTheme(colorScheme = if (lightTheme) lightColorScheme() else darkColorScheme()) {
                val bgColors = if (lightTheme) {
                    listOf(Color(0xFFF3F6FA), Color(0xFFE7EDF5), Color(0xFFDCE4EF))
                } else {
                    listOf(Color(0xFF1A2938), Color(0xFF111824), Color(0xEE080B10))
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Brush.verticalGradient(bgColors))
                ) {
                    FullScreenPlayerBody(
                        song = sampleSong,
                        totalDuration = 257_000L,
                        currentPosition = 98_000L,
                        isPlaying = true,
                        isShuffle = true,
                        isRepeat = false,
                        repeatMode = 0,
                        isLiked = true,
                        canLike = true,
                        downloadStatus = DownloadStatus.Downloaded("/tmp/song.m4a"),
                        useBarcodeSeekbar = true,
                        themeAccent = Color(0xFF00F59B),
                        gradientColors = listOf(Color(0xFF1A2938), Color(0xFF101622)),
                        soundOutput = SoundEngine.Output(OutputKind.EARBUDS, "AirPods Pro"),
                        soundSettings = SoundSettings.preset(SoundMode.LOSSLESS_MASTER),
                        availableVideoId = "hT_nvWreIhg",
                        isVideoMode = false,
                        lyrics = listOf(LyricLine(90_000L, "Lately, I've been, I've been losing sleep")),
                        activeLyricIndex = 0,
                        lyricStyle = LyricsTypographyHelper.getFontStyle(sampleSong),
                        similarSongs = emptyList(),
                        similarArtists = emptyList(),
                        lightTheme = lightTheme,
                        onSeek = onSeek
                    )
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi", sdk = [34])
    fun player_smallPhone_dark() {
        val seeks = mutableListOf<Long>()
        composeTestRule.setContent { RenderPlayer(fontScale = 1.0f, lightTheme = false, onSeek = { seeks += it }) }
        assertPlayerLayoutAndSeek(seeks)
        composeTestRule.onRoot().captureRoboImage("build/outputs/roborazzi/player_${stageTag}_small_dark.png")
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi", sdk = [34])
    fun player_largePhone_dark() {
        val seeks = mutableListOf<Long>()
        composeTestRule.setContent { RenderPlayer(fontScale = 1.0f, lightTheme = false, onSeek = { seeks += it }) }
        assertPlayerLayoutAndSeek(seeks)
        composeTestRule.onRoot().captureRoboImage("build/outputs/roborazzi/player_${stageTag}_large_dark.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-xhdpi", sdk = [34])
    fun player_tablet_dark() {
        val seeks = mutableListOf<Long>()
        composeTestRule.setContent { RenderPlayer(fontScale = 1.0f, lightTheme = false, onSeek = { seeks += it }) }
        assertPlayerLayoutAndSeek(seeks)
        composeTestRule.onRoot().captureRoboImage("build/outputs/roborazzi/player_${stageTag}_tablet_dark.png")
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi", sdk = [34])
    fun player_largePhone_font13() {
        val seeks = mutableListOf<Long>()
        composeTestRule.setContent { RenderPlayer(fontScale = 1.3f, lightTheme = false, onSeek = { seeks += it }) }
        assertPlayerLayoutAndSeek(seeks)
        composeTestRule.onRoot().captureRoboImage("build/outputs/roborazzi/player_${stageTag}_font13_dark.png")
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-xxhdpi", sdk = [34])
    fun player_largePhone_light() {
        val seeks = mutableListOf<Long>()
        composeTestRule.setContent { RenderPlayer(fontScale = 1.0f, lightTheme = true, onSeek = { seeks += it }) }
        assertPlayerLayoutAndSeek(seeks)
        composeTestRule.onRoot().captureRoboImage("build/outputs/roborazzi/player_${stageTag}_large_light.png")
    }
}
