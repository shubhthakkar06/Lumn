package com.example.musicapp.data.download

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MusicDownloadManagerTest {

    @Test
    fun sniffExtensionDetectsAudioContainers() {
        val dir = Files.createTempDirectory("rivara-dl-test").toFile()
        try {
            val webm = File(dir, "track1.tmp").apply { writeBytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0, 0, 0, 0)) }
            val ogg = File(dir, "track2.tmp").apply { writeBytes("OggS\u0000\u0002\u0000\u0000".toByteArray()) }
            val mp3Id3 = File(dir, "track3.tmp").apply { writeBytes("ID3\u0003\u0000\u0000".toByteArray()) }
            val mp3Sync = File(dir, "track4.tmp").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)) }
            val mp4 = File(dir, "track5.tmp").apply { writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())) }

            assertEquals("webm", MusicDownloadManager.sniffExtension(webm))
            assertEquals("ogg", MusicDownloadManager.sniffExtension(ogg))
            assertEquals("mp3", MusicDownloadManager.sniffExtension(mp3Id3))
            assertEquals("mp3", MusicDownloadManager.sniffExtension(mp3Sync))
            assertEquals("m4a", MusicDownloadManager.sniffExtension(mp4))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extensionForMapsMimeTypesCorrectly() {
        assertEquals("mp3", MusicDownloadManager.extensionFor("audio/mpeg"))
        assertEquals("webm", MusicDownloadManager.extensionFor("audio/webm"))
        assertEquals("ogg", MusicDownloadManager.extensionFor("audio/opus"))
        assertEquals("aac", MusicDownloadManager.extensionFor("audio/aac"))
        assertEquals("m4a", MusicDownloadManager.extensionFor("audio/mp4"))
        assertEquals("m4a", MusicDownloadManager.extensionFor(""))
    }
}
