package com.example.musicapp.wear

import com.example.musicapp.data.cloud.CloudPlaylist
import com.example.musicapp.data.cloud.WatchLibraryPayload
import com.example.musicapp.data.network.SongInfo
import com.example.musicapp.wear.data.WatchDownloadedTrack
import com.example.musicapp.wear.data.WatchDownloads
import com.example.musicapp.wear.data.WatchLibrary
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WatchContractsTest {

    @Test
    fun `watchDownloadedTrack roundtrips special videoIds cleanly`() {
        val song = SongInfo(
            videoId = "pod_rss:https://feeds.example.com/ep1",
            title = "Deep Tech Episode 1",
            artist = "Host",
            albumArtUrl = "https://img.example.com/cover.jpg",
            durationSeconds = 1800L,
            isEpisode = true
        )
        val record = WatchDownloadedTrack(
            song = song,
            localFilePath = "/data/user/0/com.example.musicapp/files/downloads/pod_rss_ep1.mp3",
            sizeBytes = 2_450_000L,
            downloadedAtMs = 1_700_000_000_000L
        )
        val encoded = WatchLibrary.json.encodeToString(record)
        val decoded = WatchLibrary.json.decodeFromString<WatchDownloadedTrack>(encoded)
        assertEquals(song.videoId, decoded.song.videoId)
        assertEquals(song.title, decoded.song.title)
        assertEquals(record.localFilePath, decoded.localFilePath)
        assertTrue(decoded.song.isEpisode)
    }

    @Test
    fun `findLocalAudioFile resolves recorded path and safe extension fallbacks`() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "watch_dl_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val songId = "saavn_AbC123/xyz"
            val base = WatchDownloads.safeFileName(songId)
            assertEquals("saavn_AbC123_xyz", base)

            assertNull(WatchDownloads.findLocalAudioFile(tmpDir, songId, null))

            val audioFile = File(tmpDir, "$base.m4a")
            audioFile.writeBytes(ByteArray(20_000) { 1 })
            val found = WatchDownloads.findLocalAudioFile(tmpDir, songId, null)
            assertNotNull(found)
            assertEquals(audioFile.absolutePath, found?.absolutePath)

            // Reject tiny stub/corrupt HTML files <= 10 KB
            val tinyFile = File(tmpDir, "tiny_track.mp3")
            tinyFile.writeBytes(ByteArray(500) { 2 })
            assertNull(WatchDownloads.findLocalAudioFile(tmpDir, "tiny_track", tinyFile.absolutePath))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `watchLibraryPayload decodes phone WatchBridge format cleanly`() {
        val payload = WatchLibraryPayload(
            name = "Shubh",
            email = "shubh@example.com",
            playlists = listOf(
                CloudPlaylist(
                    id = "pl_watch",
                    name = "Running Mix",
                    songs = listOf(
                        SongInfo("saavn_123", "Counting Stars", "OneRepublic", "https://art", durationSeconds = 257L)
                    )
                )
            ),
            liked = listOf(
                SongInfo("dQw4w9WgXcQ", "Test Song", "Test Artist", "", durationSeconds = 212L)
            ),
            updatedAtMs = 1_750_000_000_000L
        )
        val json = WatchLibrary.json.encodeToString(WatchLibraryPayload.serializer(), payload)
        val decoded = WatchLibrary.json.decodeFromString(WatchLibraryPayload.serializer(), json)
        assertEquals("shubh@example.com", decoded.email)
        assertEquals(1, decoded.playlists.size)
        assertEquals(1, decoded.liked.size)
        assertEquals("Running Mix", decoded.playlists[0].name)
    }
}
