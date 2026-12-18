package com.example.musicapp.data.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppUpdaterTest {

    @Test
    fun validatesApkHeaderAndMinimumSize() {
        val dir = Files.createTempDirectory("rivara-upd-test").toFile()
        try {
            val tooSmall = File(dir, "small.apk").apply { writeBytes("PK\u0003\u0004".toByteArray()) }
            val htmlError = File(dir, "error.apk").apply { writeBytes(("<html>" + "a".repeat(1_050_000)).toByteArray()) }
            val validApk = File(dir, "valid.apk").apply {
                val payload = ByteArray(1_050_000)
                payload[0] = 'P'.code.toByte()
                payload[1] = 'K'.code.toByte()
                writeBytes(payload)
            }

            assertFalse(AppUpdater.isValidApkFile(tooSmall))
            assertFalse(AppUpdater.isValidApkFile(htmlError))
            assertTrue(AppUpdater.isValidApkFile(validApk))
        } finally {
            dir.deleteRecursively()
        }
    }
}
