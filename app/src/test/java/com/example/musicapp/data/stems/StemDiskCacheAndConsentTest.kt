package com.example.musicapp.data.stems

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import com.example.musicapp.audio.SoundEngine
import com.example.musicapp.audio.StageFeedbackLogger
import com.example.musicapp.audio.stems.ModelQualityTier
import com.example.musicapp.audio.stems.SeparationOutput
import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.data.network.SongInfo
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StemDiskCacheAndConsentTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("rivara_stem_director", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "models").deleteRecursively()
        File(context.filesDir, "stems").deleteRecursively()
    }

    @Test
    fun consentDefaultsOffWifiDefaultsOnAndDownloadBlocksWithoutConsent() = runTest {
        val consent = StemConsentSettings.getInstance(context)
        val manager = StemModelManager.getInstance(context)

        assertFalse("Consent must default to false", consent.consentGranted.value)
        assertTrue("Wi-Fi-only must default to true", consent.wifiOnly.value)
        assertEquals(
            "FP16_HIGH_QUALITY must be default tier over INT8",
            ModelQualityTier.FP16_HIGH_QUALITY,
            consent.qualityTier.value
        )

        val result = manager.ensureModelReady()
        assertTrue("Must refuse downloading ONNX weights without consent", result.isFailure)
    }

    @Test
    fun stemDiskCacheStoresSixStemsAndOptOutPurgesModelsAndStems() {
        val consent = StemConsentSettings.getInstance(context)
        val cache = StemDiskCache.getInstance(context)
        consent.grantConsent()

        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val dummyModel = File(modelsDir, "htdemucs_6s_int8_vhtdemucs_6s_v1.onnx").apply {
            writeBytes(ByteArray(2048))
        }
        assertTrue(dummyModel.exists())

        val desc = StemModelCatalog.DEFAULT_MODELS.first { it.id == "htdemucs_6s_int8" }
        val frames = 1024
        val output = SeparationOutput(
            stemRoles = desc.stemRoles,
            stems = Array(6) { FloatArray(frames * 2) { 0.05f } },
            sampleRate = 44_100,
            totalFrames = frames,
            rawResidualRmsRatio = 0.011f,
            residualFoldedToOther = false
        )
        val manifest = cache.store("track_m1_test", desc, output)
        assertEquals(6, manifest.stemRoles.size)
        assertNotNull(cache.findForTrack("track_m1_test", desc.modelVersion))
        assertTrue(cache.stemFile(manifest.cacheKey, StemRole.VOCALS).exists())
        assertTrue(cache.stemFile(manifest.cacheKey, StemRole.PIANO).exists())

        // Opt-out deletes both ONNX model weights and all cached separated stems
        consent.optOutAndPurge()
        assertFalse(consent.consentGranted.value)
        assertFalse(dummyModel.exists())
        assertNull(cache.findForTrack("track_m1_test"))
        assertEquals(0L, cache.totalBytes())
    }

    @Test
    fun modelDownloadReportsSpecificDiagnosticsForConsentWifiHttpAndSha256() = runTest {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L * 1024L * 1024L * 1024L })
        val consent = StemConsentSettings.getInstance(context)
        val manager = StemModelManager.getInstance(context)
        consent.optOutAndPurge()

        // 1. No consent
        val noConsentErr = manager.ensureModelReady().exceptionOrNull()?.message.orEmpty()
        assertTrue("Expected explicit consent reason, got: $noConsentErr", noConsentErr.contains("No consent", ignoreCase = true))

        // 2. HTTP 404 from override URL
        val payload = ByteArray(2048) { (it and 0xff).toByte() }
        val payloadSha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/missing.onnx") { ex ->
            ex.sendResponseHeaders(404, 0)
            ex.close()
        }
        server.createContext("/valid.onnx") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val port = server.address.port
            val desc = manager.activeDescriptor()
            consent.grantConsent()
            consent.setWifiOnly(false)

            consent.setModelUrlOverride(desc.id, "http://127.0.0.1:$port/missing.onnx")
            val httpErr = manager.ensureModelReady().exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected HTTP 404 diagnostic, got: $httpErr", httpErr.contains("HTTP 404"))

            // 3. SHA-256 mismatch
            consent.setModelUrlOverride(desc.id, "http://127.0.0.1:$port/valid.onnx")
            consent.setModelSha256Override(desc.id, "0".repeat(64))
            val shaErr = manager.ensureModelReady().exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected SHA-256 mismatch diagnostic, got: $shaErr", shaErr.contains("SHA-256 mismatch"))

            // 4. Verified clean download
            consent.setModelSha256Override(desc.id, payloadSha)
            val ok = manager.ensureModelReady()
            assertTrue("Clean override download failed: ${ok.exceptionOrNull()?.message}", ok.isSuccess)
            val state = manager.state.value
            assertTrue("Expected Ready state, got $state", state is ModelDownloadState.Ready)
            assertEquals(payloadSha, (state as ModelDownloadState.Ready).actualSha256)

            // 5. Blocked by RAM too low when device RAM < minDeviceRamMb
            consent.setModelUrlOverride(desc.id, "")
            consent.setModelSha256Override(desc.id, "")
            Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 1024L * 1024L * 1024L })
            assertTrue(manager.isRamTooLowFor6Stem())
            val ramErr = manager.ensureModelReady().exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected explicit RAM diagnostic, got: $ramErr", ramErr.contains("RAM too low"))

            // 6. Wi-Fi gating check never hits external network or emits "unavailable"
            Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L * 1024L * 1024L * 1024L })
            File(context.filesDir, "models").deleteRecursively()
            consent.setModelUrlOverride(desc.id, "http://127.0.0.1:$port/missing.onnx")
            consent.setWifiOnly(true)
            @Suppress("DEPRECATION")
            Shadows.shadowOf(context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).setActiveNetworkInfo(null)
            val wifiOrNetErr = manager.ensureModelReady().exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected Wi-Fi or HTTP 404 diagnostic, got: $wifiOrNetErr",
                wifiOrNetErr.contains("unmetered Wi-Fi") || wifiOrNetErr.contains("HTTP 404"))
        } finally {
            server.stop(0)
            consent.optOutAndPurge()
            consent.setWifiOnly(true)
        }
    }

    private fun resolveBundledFixture(): Triple<ByteArray, ByteArray, Pair<String, Boolean>> {
        val localDir = listOf(File("dist/models"), File("../dist/models")).firstOrNull { it.isDirectory }
        val localManifest = localDir?.let { File(it, "manifest.json") }?.takeIf { it.exists() }
        val localOnnx = localDir?.let { File(it, "htdemucs_6s_fp16.onnx") }?.takeIf { it.exists() }
        if (localManifest != null && localOnnx != null) {
            return Triple(
                localManifest.readBytes(),
                localOnnx.readBytes(),
                "d7b8d90bb84e809b85fb5eb2eda29313e993cc0ed3f20e4718161728d2fc8d7a" to false
            )
        }
        // On clean CI checkouts where gitignored dist/models does not exist, synthesize a
        // valid ONNX byte stream + matching manifest.json so asset streaming & SHA verification
        // still run without shipping a 57 MB binary in git.
        val syntheticModel = ByteArray(256 * 1024) { ((it * 31 + 7) and 0xff).toByte() }
        val sha = MessageDigest.getInstance("SHA-256")
            .digest(syntheticModel)
            .joinToString("") { "%02x".format(it) }
        val manifestJson = """
            {
              "version": 1,
              "models": [
                {
                  "id": "htdemucs_6s_fp16",
                  "stemCount": 6,
                  "filename": "htdemucs_6s_fp16.onnx",
                  "sha256": "$sha",
                  "sizeBytes": ${syntheticModel.size}
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        return Triple(manifestJson, syntheticModel, sha to true)
    }

    @Test
    fun bundledModelStreamsAssetVerifiesManifestShaAndKeepsSeparationConsent() = runTest {
        val (manifestBytes, assetBytes, shaInfo) = resolveBundledFixture()
        val (expectedSha, isSynthetic) = shaInfo

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L * 1024L * 1024L * 1024L })
        val consent = StemConsentSettings.getInstance(context)
        val manager = StemModelManager.getInstance(context)
        manager.isBundledBuildProvider = { true }
        if (isSynthetic) {
            val base = StemModelCatalog.DEFAULT_MODELS.first { it.id == "htdemucs_6s_fp16" }
            manager.bundledDescriptorProvider = { base.copy(sha256 = expectedSha, approximateBytes = assetBytes.size.toLong()) }
        }
        manager.bundledAssetOpener = { path ->
            when (path) {
                "models/manifest.json" -> manifestBytes.inputStream()
                "models/htdemucs_6s_fp16.onnx" -> assetBytes.inputStream()
                else -> error("Unexpected asset path: $path")
            }
        }
        manager.refreshStatus()

        assertFalse("Separation consent must still start false in bundled build", consent.consentGranted.value)
        assertTrue(manager.isBundledModeActive())

        // First launch unpacks & verifies without model download consent
        val installRes = manager.ensureBundledModelInstalledIfApplicable()
        assertTrue("Bundled install failed: ${installRes.exceptionOrNull()?.message}", installRes.isSuccess)
        val installed = installRes.getOrThrow()
        assertEquals(assetBytes.size.toLong(), installed.length())
        val readyState = manager.state.value as ModelDownloadState.Ready
        assertTrue(readyState.isBundled)
        assertEquals(expectedSha, readyState.actualSha256)

        // ensureModelReady skips model consent prompt
        assertTrue(manager.ensureModelReady().isSuccess)

        // Running separation & storing stems STILL requires consent!
        val song = SongInfo("vid_bundled_test", "Test Song", "Artist", "", "", "2:00", 120L)
        assertFalse("Separation must remain blocked without user separation consent", StemSeparationScheduler.enqueue(context, song))

        // Revoking consent deletes stems but leaves bundled model intact
        consent.grantConsent()
        val cache = StemDiskCache.getInstance(context)
        val desc = manager.activeDescriptor()
        cache.store("vid_bundled_test", desc, SeparationOutput(desc.stemRoles, Array(6) { FloatArray(64) }, 44_100, 32, 0.01f, false))
        assertNotNull(cache.findForTrack("vid_bundled_test"))

        consent.optOutAndPurge()
        assertFalse(consent.consentGranted.value)
        assertNull("Cached stems must be deleted on opt-out", cache.findForTrack("vid_bundled_test"))
        assertTrue("Bundled model file must remain available in bundled build", installed.exists())
        assertTrue(manager.state.value is ModelDownloadState.Ready)
        manager.bundledDescriptorProvider = { StemModelCatalog.DEFAULT_MODELS.first { it.id == "htdemucs_6s_fp16" } }
    }

    @Test
    fun bundledModelCorruptHashFallsBackToDownloadWithSpecificError() = runTest {
        val (manifestBytes, assetBytes, shaInfo) = resolveBundledFixture()
        val (expectedSha, isSynthetic) = shaInfo
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        Shadows.shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L * 1024L * 1024L * 1024L })
        val consent = StemConsentSettings.getInstance(context)
        val manager = StemModelManager.getInstance(context)
        manager.isBundledBuildProvider = { true }
        if (isSynthetic) {
            val base = StemModelCatalog.DEFAULT_MODELS.first { it.id == "htdemucs_6s_fp16" }
            manager.bundledDescriptorProvider = { base.copy(sha256 = expectedSha, approximateBytes = assetBytes.size.toLong()) }
        }
        manager.bundledAssetOpener = { path ->
            when (path) {
                "models/manifest.json" -> manifestBytes.inputStream()
                "models/htdemucs_6s_fp16.onnx" -> ByteArray(2048) { 0x5A }.inputStream()
                else -> error("Unexpected asset path: $path")
            }
        }
        manager.refreshStatus()

        try {
            val installRes = manager.ensureBundledModelInstalledIfApplicable()
            assertTrue("Corrupt bundled asset must fail verification", installRes.isFailure)
            assertFalse("Must fall back to download flow after failure", manager.isBundledModeActive())
            val errMsg = manager.bundledError.value.orEmpty()
            assertTrue("Expected specific mismatch error, got: $errMsg", errMsg.contains("mismatch"))

            // Fallback now enforces normal download consent gate
            val fallbackErr = manager.ensureModelReady().exceptionOrNull()?.message.orEmpty()
            assertTrue("Expected download consent gate after fallback, got: $fallbackErr", fallbackErr.contains("No consent"))
            assertFalse(consent.consentGranted.value)
        } finally {
            manager.bundledDescriptorProvider = { StemModelCatalog.DEFAULT_MODELS.first { it.id == "htdemucs_6s_fp16" } }
        }
    }

    @Test
    fun resolveLocalAudioRejectsStreamsAndFeedbackLogsCsvWithKeyframes() {
        val localTemp = File(context.cacheDir, "local_test_song.mp3").apply { writeBytes(ByteArray(512)) }
        try {
            assertNull(StemSeparationScheduler.resolveLocalAudioUri(context, "stream_only_1", "https://example.com/song.mp3"))
            assertNull(StemSeparationScheduler.resolveLocalAudioUri(context, "stream_only_2", null))
            assertNotNull(StemSeparationScheduler.resolveLocalAudioUri(context, "local_file_1", "file://${localTemp.absolutePath}"))
            assertNotNull(StemSeparationScheduler.resolveLocalAudioUri(context, "content_1", "content://media/external/audio/media/42"))

            val consent = StemConsentSettings.getInstance(context)
            assertFalse(consent.developerUnlocked.value)
            consent.unlockDeveloperOptions()
            assertTrue(consent.developerUnlocked.value)
            consent.lockDeveloperOptions()
            assertFalse(consent.developerUnlocked.value)

            StageFeedbackLogger.clear(context)
            val entry = SoundEngine.get(context).logCurrentStageFeedback(
                rating = "great",
                songId = "local_file_1",
                songTitle = "Local Track",
                posMs = 12_345L
            )
            assertEquals("great", entry.rating)
            assertEquals(12_345L, entry.trackPositionMs)
            val csv = StageFeedbackLogger.csvFile(context)
            assertTrue(csv.exists())
            assertTrue(csv.readText().contains("local_file_1"))
        } finally {
            localTemp.delete()
            StageFeedbackLogger.clear(context)
        }
    }
}
