package com.example.musicapp.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.design.SeekbarStyle
import com.example.musicapp.desktop.data.DesktopDownloadManager
import com.example.musicapp.desktop.model.DesktopPlaylist
import com.example.musicapp.desktop.model.DesktopSong
import com.example.musicapp.desktop.theme.DesktopThemeManager
import com.example.musicapp.desktop.theme.RivaraDesktopPalette
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DesktopUiRenderTest {

    private val sampleSong = DesktopSong(
        id = "test_song_1",
        title = "Counting Stars",
        artist = "OneRepublic",
        album = "Native",
        durationSeconds = 257L,
        albumArtUrl = "",
        isLiked = true
    )

    private val samplePlaylists = listOf(
        DesktopPlaylist("pl_1", "Late Night Drives", songCount = 14),
        DesktopPlaylist("pl_2", "Lossless Favorites", songCount = 22)
    )

    @Composable
    private fun SampleShell(
        palette: RivaraDesktopPalette,
        seekbarStyle: SeekbarStyle,
        compactWidth: Boolean
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.background)
        ) {
            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                DesktopSidebar(
                    selectedTab = "Home",
                    onTabSelected = {},
                    playlists = samplePlaylists,
                    palette = palette,
                    compactWidth = compactWidth,
                    onCreatePlaylist = {},
                    onOpenImportPlaylist = {},
                    onOpenSync = {}
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(palette.background)
                        .padding(24.dp)
                ) {
                    Text(
                        "Good Evening",
                        color = palette.textPrimary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Shared Core Catalog • Resumable Downloads • Lossless DSP",
                        color = palette.textSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 6.dp, bottom = 18.dp)
                    )
                    DesktopSongRow(
                        index = 0,
                        song = sampleSong,
                        isCurrent = true,
                        isLiked = true,
                        isDownloaded = true,
                        isDownloading = false,
                        palette = palette,
                        playlists = samplePlaylists,
                        onPlay = {},
                        onToggleLike = {},
                        onToggleDownload = {},
                        onShareSong = {},
                        onPlayNext = {},
                        onAddToQueue = {},
                        onAddToPlaylist = {},
                        onArtistClick = {}
                    )
                }
            }
            DesktopPlayerBar(
                currentSong = sampleSong,
                isPlaying = true,
                progressMs = 96_000L,
                volume = 0.85f,
                isMuted = false,
                isShuffle = false,
                repeatMode = RepeatMode.ALL,
                isLyricsOpen = false,
                isQueueOpen = false,
                isLiked = true,
                isDownloaded = true,
                isDownloading = false,
                seekbarStyle = seekbarStyle,
                palette = palette,
                onTogglePlayPause = {},
                onSkipNext = {},
                onSkipPrev = {},
                onSeek = {},
                onVolumeChange = {},
                onToggleMute = {},
                onToggleShuffle = {},
                onCycleRepeat = {},
                onToggleLyrics = {},
                onToggleQueue = {},
                onToggleLike = {},
                onToggleDownload = {},
                onOpenEqualizer = {},
                onOpenDeviceSelector = {},
                onOpenFullscreen = {},
                onOpenMiniPlayer = {},
                onArtistClick = {}
            )
        }
    }

    private fun renderPng(
        fileName: String,
        widthPx: Int,
        heightPx: Int,
        density: Float = 1f,
        content: @Composable () -> Unit
    ): File {
        val outDir = File("build/outputs/screenshots").apply { mkdirs() }
        val outFile = File(outDir, fileName)
        val scene = ImageComposeScene(
            width = widthPx,
            height = heightPx,
            density = Density(density)
        ) {
            content()
        }
        try {
            scene.render(nanoTime = 16_000_000L).use { skiaImage ->
                val pngData = skiaImage.encodeToData(EncodedImageFormat.PNG)
                    ?: error("Failed to encode PNG for $fileName")
                val bytes = pngData.bytes
                assertTrue("PNG for $fileName too small (${bytes.size} bytes)", bytes.size > 5_000)
                outFile.writeBytes(bytes)
            }
        } finally {
            scene.close()
        }
        return outFile
    }

    @Test
    fun `renders desktop shell across dark light compact hidpi and fullscreen viewports`() {
        val obsidian = DesktopThemeManager.resolveTheme("Obsidian Mint")
        val aurora = DesktopThemeManager.resolveTheme("Ocean Aurora")
        val darkPalette = DesktopThemeManager.paletteFor(obsidian, isDark = true)
        val lightPalette = DesktopThemeManager.paletteFor(aurora, isDark = false)

        val darkFile = renderPng("desktop_dark_1280x800.png", 1280, 800, 1f) {
            SampleShell(palette = darkPalette, seekbarStyle = SeekbarStyle.WAVY, compactWidth = false)
        }
        val lightFile = renderPng("desktop_light_barcode_1280x800.png", 1280, 800, 1f) {
            SampleShell(palette = lightPalette, seekbarStyle = SeekbarStyle.BARCODE, compactWidth = false)
        }
        val compactFile = renderPng("desktop_compact_900x600.png", 900, 600, 1f) {
            SampleShell(palette = darkPalette, seekbarStyle = SeekbarStyle.WAVY, compactWidth = true)
        }
        val hidpiFile = renderPng("desktop_hidpi_200pct.png", 2560, 1600, 2.0f) {
            SampleShell(palette = darkPalette, seekbarStyle = SeekbarStyle.BARCODE, compactWidth = false)
        }
        val dlManager = DesktopDownloadManager()
        val fullFile = renderPng("desktop_fullscreen_player_1280x800.png", 1280, 800, 1f) {
            Box(modifier = Modifier.fillMaxSize()) {
                DesktopFullScreenPlayer(
                    song = sampleSong,
                    isPlaying = true,
                    progressMs = 110_000L,
                    volume = 0.8f,
                    isMuted = false,
                    isShuffle = false,
                    repeatMode = RepeatMode.OFF,
                    isLiked = true,
                    seekbarStyle = SeekbarStyle.BARCODE,
                    palette = darkPalette,
                    lyrics = emptyList(),
                    queue = listOf(sampleSong),
                    downloadManager = dlManager,
                    playbackSpeed = 1.0f,
                    onSpeedChange = {},
                    sleepTimerRemainingSeconds = null,
                    sleepTimerLabel = null,
                    onSetSleepTimerMinutes = { _, _ -> },
                    onSetSleepTimerEndOfTrack = {},
                    onCancelSleepTimer = {},
                    onTogglePlayPause = {},
                    onSkipNext = {},
                    onSkipPrev = {},
                    onSeek = {},
                    onVolumeChange = {},
                    onToggleMute = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onToggleLike = {},
                    onToggleDownload = {},
                    onOpenEqualizer = {},
                    onOpenDeviceSelector = {},
                    onShareSong = {},
                    onArtistClick = {},
                    onSongSelectedFromQueue = {},
                    onReorderQueue = { _, _ -> },
                    onRemoveFromQueue = {},
                    onClose = {}
                )
            }
        }

        listOf(darkFile, lightFile, compactFile, hidpiFile, fullFile).forEach {
            assertTrue("Missing rendered screenshot: ${it.absolutePath}", it.exists() && it.length() > 5_000)
        }
    }
}
