package com.example.musicapp.desktop

import com.example.musicapp.audio.PlaybackEngine
import com.example.musicapp.audio.PlaybackQueueController
import com.example.musicapp.audio.RepeatMode
import com.example.musicapp.data.lyrics.parseCoreLrcContent
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.design.SeekbarStyle
import com.example.musicapp.desktop.audio.DesktopAudioPlayer
import com.example.musicapp.desktop.data.DesktopPreferences
import com.example.musicapp.desktop.model.toDesktopSong
import com.example.musicapp.desktop.theme.DesktopThemeManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DesktopContractsTest {

    private fun sampleSongs(): List<SongInfo> = listOf(
        SongInfo(videoId = "track_1", title = "Blinding Lights", artist = "The Weeknd", albumArtUrl = "", albumName = "After Hours", durationSeconds = 200L),
        SongInfo(videoId = "track_2", title = "Counting Stars", artist = "OneRepublic", albumArtUrl = "", albumName = "Native", durationSeconds = 257L),
        SongInfo(videoId = "track_3", title = "Kun Faya Kun", artist = "A.R. Rahman, Javed Ali", albumArtUrl = "", albumName = "Rockstar", durationSeconds = 472L)
    )

    @Test
    fun `playbackEngine queue and transport controls obey contract`() {
        val player: PlaybackEngine = DesktopAudioPlayer()
        try {
            val songs = sampleSongs()
            player.setQueue(songs, startIndex = 0)
            assertEquals(3, player.snapshot.value.queue.size)
            assertEquals("track_1", player.snapshot.value.queue[0].videoId)

            val extra = SongInfo(videoId = "track_4", title = "Peaches", artist = "Justin Bieber", albumArtUrl = "", durationSeconds = 198L)
            player.playNextInQueue(extra)
            assertTrue(player.snapshot.value.queue.any { it.videoId == "track_4" })

            player.addToQueue(SongInfo(videoId = "track_5", title = "Believer", artist = "Imagine Dragons", albumArtUrl = "", durationSeconds = 204L))
            assertTrue(player.snapshot.value.queue.any { it.videoId == "track_5" })

            val sizeBeforeReorder = player.snapshot.value.queue.size
            player.reorderQueue(0, sizeBeforeReorder - 1)
            assertEquals(sizeBeforeReorder, player.snapshot.value.queue.size)

            player.setVolume(0.42f)
            assertEquals(0.42f, player.snapshot.value.volume, 0.01f)
            player.setVolume(9f)
            assertEquals(1.0f, player.snapshot.value.volume, 0.01f)
            player.setVolume(-2f)
            assertEquals(0.0f, player.snapshot.value.volume, 0.01f)

            player.toggleMute()
            assertTrue(player.snapshot.value.isMuted)
            player.toggleMute()
            assertFalse(player.snapshot.value.isMuted)

            player.setPlaybackSpeed(1.5f)
            assertEquals(1.5f, player.snapshot.value.playbackSpeed, 0.01f)
            player.setPlaybackSpeed(4.0f)
            assertEquals(2.0f, player.snapshot.value.playbackSpeed, 0.01f)

            player.setRepeatMode(RepeatMode.OFF)
            player.cycleRepeatMode()
            assertEquals(RepeatMode.ALL, player.snapshot.value.repeatMode)
            player.cycleRepeatMode()
            assertEquals(RepeatMode.ONE, player.snapshot.value.repeatMode)
            player.cycleRepeatMode()
            assertEquals(RepeatMode.OFF, player.snapshot.value.repeatMode)

            player.toggleShuffle()
            assertTrue(player.snapshot.value.shuffleEnabled)
            player.refreshOutputDevices()
            assertTrue(player.outputDevices.value.isNotEmpty())
        } finally {
            player.release()
        }
    }

    @Test
    fun `queueController maintains active track across reorder and removal`() {
        val ctrl = PlaybackQueueController()
        val songs = sampleSongs()
        ctrl.setQueue(songs, activeSongId = "track_2")
        assertEquals(1, ctrl.currentIndex)
        assertEquals("track_2", ctrl.currentSong?.videoId)

        assertTrue(ctrl.reorder(1, 0))
        assertEquals(0, ctrl.currentIndex)
        assertEquals("track_2", ctrl.currentSong?.videoId)

        val removed = ctrl.removeAt(2)
        assertEquals("track_3", removed?.videoId)
        assertEquals(2, ctrl.queue.size)
        assertEquals("track_2", ctrl.currentSong?.videoId)
    }

    @Test
    fun `desktopSong roundtrip preserves metadata and source flags`() {
        val original = SongInfo(
            videoId = "yt_abc123",
            title = "Midnight City",
            artist = "M83",
            albumArtUrl = "https://example.com/art.jpg",
            durationSeconds = 243L,
            albumName = "Hurry Up, We're Dreaming"
        )
        val roundtrip = original.toDesktopSong().toCoreSongInfo()
        assertEquals(original.videoId, roundtrip.videoId)
        assertEquals(original.title, roundtrip.title)
        assertEquals(original.artist, roundtrip.artist)
        assertEquals(original.albumArtUrl, roundtrip.albumArtUrl)
        assertEquals(original.durationSeconds, roundtrip.durationSeconds)
        assertEquals(original.albumName, roundtrip.albumName)
    }

    @Test
    fun `theme presets support dark and light modes with distinct surfaces`() {
        assertEquals(6, DesktopThemeManager.presets.size)
        DesktopThemeManager.presets.forEach { preset ->
            val dark = DesktopThemeManager.paletteFor(preset, isDark = true)
            val light = DesktopThemeManager.paletteFor(preset, isDark = false)
            assertNotEquals("Preset ${preset.id} dark/light background should differ", dark.background, light.background)
            assertNotEquals("Preset ${preset.id} dark/light text should differ", dark.textPrimary, light.textPrimary)
        }
    }

    @Test
    fun `desktopPreferences updates seekbar style and custom downloads folder cleanly and restores`() {
        val snapshotBefore = DesktopPreferences.config.value
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "rivara_dl_test_${System.nanoTime()}")
        try {
            DesktopPreferences.setSeekbarStyle(SeekbarStyle.BARCODE)
            assertEquals(SeekbarStyle.BARCODE, DesktopPreferences.config.value.playback.seekbarStyle)

            DesktopPreferences.setDownloadsDir(tmpDir.absolutePath)
            assertEquals(tmpDir.absolutePath, DesktopPreferences.effectiveDownloadsDir().absolutePath)
            assertTrue(tmpDir.exists())
        } finally {
            DesktopPreferences.update { snapshotBefore }
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `core LRC parser extracts timestamps and text for desktop lyrics`() {
        val lines = parseCoreLrcContent("[00:12.50]First line\n[01:05.00]Second line\n[invalid]Skip")
        assertEquals(2, lines.size)
        assertEquals(12_500L, lines[0].timestampMs)
        assertEquals("First line", lines[0].text)
        assertEquals(65_000L, lines[1].timestampMs)
    }
}
