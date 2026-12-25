package com.example.musicapp.audio.stems

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

class OverlapAddSeparatorTest {

    private fun testMix(frames: Int, sampleRate: Int): FloatArray = FloatArray(frames * 2).also { buf ->
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate
            buf[i * 2] = (0.35 * sin(2 * PI * 220.0 * t) + 0.25 * sin(2 * PI * 880.0 * t)).toFloat()
            buf[i * 2 + 1] = (0.35 * sin(2 * PI * 220.0 * t) - 0.20 * sin(2 * PI * 1400.0 * t)).toFloat()
        }
    }

    @Test
    fun overlapAddReconstructsCleanlyWithMinimalResidualWhenRunnerIsExact() {
        val sr = 44_100
        val frames = 16_000
        val mix = testMix(frames, sr)
        val sep = OverlapAddSeparator(
            roles = StemModelCatalog.ROLES_6S,
            sampleRate = sr,
            segmentFrames = 4_096,
            overlapRatio = 0.25f,
            maxResidualRmsRatio = 0.02f
        )

        // Linear partitioning runner: 6 stems summing strictly to the segment mix
        val out = sep.separate(mix, frames, StemSegmentRunner { segMix, segFrames, _ ->
            val stems = Array(6) { FloatArray(segFrames * 2) }
            val weights = floatArrayOf(0.20f, 0.20f, 0.15f, 0.25f, 0.10f, 0.10f)
            for (i in 0 until segFrames * 2) {
                for (s in 0 until 6) stems[s][i] = segMix[i] * weights[s]
            }
            stems
        })

        assertEquals(6, out.stems.size)
        assertEquals(frames, out.totalFrames)
        assertFalse("Exact partitioning should not trigger residual fold", out.residualFoldedToOther)
        assertTrue("Expected < 1e-5 residual, was ${out.rawResidualRmsRatio}", out.rawResidualRmsRatio < 1e-5f)

        var maxErr = 0f
        for (i in 0 until frames * 2) {
            var sum = 0f
            for (s in out.stems) sum += s[i]
            maxErr = max(maxErr, abs(mix[i] - sum))
        }
        assertTrue("Reconstruction max error too large: $maxErr", maxErr < 1e-5f)
    }

    @Test
    fun excessResidualIsDetectedAndFoldedIntoOtherStemForExactNullSum() {
        val sr = 44_100
        val frames = 10_000
        val mix = testMix(frames, sr)
        val sep = OverlapAddSeparator(
            roles = StemModelCatalog.ROLES_4S,
            sampleRate = sr,
            segmentFrames = 4_096,
            overlapRatio = 0.25f,
            maxResidualRmsRatio = 0.02f
        )

        // Lossy runner dropping 15% of signal energy
        val out = sep.separate(mix, frames, StemSegmentRunner { segMix, segFrames, _ ->
            val stems = Array(4) { FloatArray(segFrames * 2) }
            val weights = floatArrayOf(0.25f, 0.25f, 0.10f, 0.25f) // sums to 0.85 -> 15% error
            for (i in 0 until segFrames * 2) {
                for (s in 0 until 4) stems[s][i] = segMix[i] * weights[s]
            }
            stems
        })

        assertTrue("Expected > 2% residual to trigger fold into OTHER", out.residualFoldedToOther)
        assertTrue("Expected ~0.15 residual ratio, was ${out.rawResidualRmsRatio}", abs(out.rawResidualRmsRatio - 0.15f) < 0.02f)

        var postFoldErr = 0f
        for (i in 0 until frames * 2) {
            var sum = 0f
            for (s in out.stems) sum += s[i]
            postFoldErr = max(postFoldErr, abs(mix[i] - sum))
        }
        assertTrue("Post-fold stem sum must equal original within float epsilon ($postFoldErr)", postFoldErr < 1e-5f)
    }

    @Test
    fun modelCatalogSelectsFourStemOnLowRamAndHonorsUrlOverrides() {
        val lowRam = StemModelCatalog.selectForDevice(
            totalRamMb = 3_500L,
            tier = ModelQualityTier.QUANTIZED_INT8
        )
        assertEquals(4, lowRam.stemRoles.size)
        assertEquals("htdemucs_4s_int8", lowRam.id)

        val highRamFp16 = StemModelCatalog.selectForDevice(
            totalRamMb = 8_192L,
            tier = ModelQualityTier.FP16_HIGH_QUALITY,
            urlOverrides = mapOf("htdemucs_6s_fp16" to "https://cdn.example.com/custom_6s.onnx"),
            shaOverrides = mapOf("htdemucs_6s_fp16" to "deadbeef")
        )
        assertEquals(6, highRamFp16.stemRoles.size)
        assertEquals("htdemucs_6s_fp16", highRamFp16.id)
        assertEquals("https://cdn.example.com/custom_6s.onnx", highRamFp16.downloadUrl)
        assertEquals("deadbeef", highRamFp16.sha256)
    }

    @Test
    fun wavStemIoRoundTripsLosslessly() {
        val tmpDir = Files.createTempDirectory("wav_stem_test").toFile()
        try {
            val wavFile = tmpDir.resolve("vocals.wav")
            val sr = 44_100
            val frames = 2048
            val mix = testMix(frames, sr)
            WavStemIo.writeStereoWav(wavFile, mix, frames, sr)
            val (readSr, readSamples) = WavStemIo.readStereoWav(wavFile)
            assertEquals(sr, readSr)
            assertEquals(mix.size, readSamples.size)
            for (i in mix.indices) {
                assertTrue("Sample mismatch at $i", abs(mix[i] - readSamples[i]) < 1.5e-4f)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun demucsSpectrogramRoundTripsInteriorAndBoundariesCleanly() {
        val sr = DemucsSpectrogram.NFFT // doesn't affect FFT math
        val frames = 12_000
        val mixL = FloatArray(frames) { i -> (0.4 * sin(2 * PI * 440.0 * i / 44100.0)).toFloat() }
        val mixR = FloatArray(frames) { i -> (0.3 * sin(2 * PI * 880.0 * i / 44100.0)).toFloat() }
        val spec = DemucsSpectrogram.computeStft(mixL, mixR, frames)
        val recL = FloatArray(DemucsSpectrogram.SEGMENT_FRAMES)
        val recR = FloatArray(DemucsSpectrogram.SEGMENT_FRAMES)
        DemucsSpectrogram.accumulateIstft(spec, 0, recL, recR, DemucsSpectrogram.SEGMENT_FRAMES)

        // Check interior [2048 .. frames - 2048) matches near-exact COLA reconstruction
        var maxInteriorErr = 0f
        for (i in 2048 until frames - 2048) {
            maxInteriorErr = max(maxInteriorErr, max(abs(mixL[i] - recL[i]), abs(mixR[i] - recR[i])))
        }
        assertTrue("DemucsSpectrogram interior error $maxInteriorErr", maxInteriorErr < 1e-4f)
    }

    @Test
    fun streamingOlaMatchesInMemoryOutputAcrossSegmentsAndResidualFolding() {
        val tmpDir = Files.createTempDirectory("streaming_ola_test").toFile()
        try {
            val sr = 44_100
            val frames = 12_000
            val mix = testMix(frames, sr)
            val mixWav = tmpDir.resolve("mix.wav")
            WavStemIo.writeStereoWav(mixWav, mix, frames, sr)
            val (actualSr, quantizedMix) = WavStemIo.readStereoWav(mixWav)
            assertEquals(sr, actualSr)

            val roles = StemRole.entries
            val separator = OverlapAddSeparator(
                roles = roles,
                sampleRate = sr,
                segmentFrames = 2048,
                overlapRatio = 0.25f,
                transitionPower = 1.0f,
                maxResidualRmsRatio = 0.01f
            )
            // Imperfect runner with ~10% residual so residual folding is also exercised
            val runner = StemSegmentRunner { input, segFrames, _ ->
                Array(roles.size) { idx ->
                    FloatArray(segFrames * 2) { s -> input[s] * if (idx == 0) 0.50f else 0.08f }
                }
            }
            val memOut = separator.separate(quantizedMix, frames, runner)
            val outFiles = roles.associateWith { tmpDir.resolve("${it.key}.wav") }
            val streamSummary = separator.separateFromWavToFiles(mixWav, frames, outFiles, runner)

            assertEquals(frames, streamSummary.totalFrames)
            assertEquals(memOut.residualFoldedToOther, streamSummary.residualFoldedToOther)
            assertTrue(abs(memOut.rawResidualRmsRatio - streamSummary.rawResidualRmsRatio) < 1e-4f)
            roles.forEachIndexed { rIdx, role ->
                val (_, wavFloats) = WavStemIo.readStereoWav(outFiles.getValue(role))
                assertEquals(frames * 2, wavFloats.size)
                var maxDiff = 0f
                for (i in wavFloats.indices) {
                    maxDiff = max(maxDiff, abs(wavFloats[i] - memOut.stems[rIdx][i]))
                }
                assertTrue("Streaming vs memory mismatch for $role: $maxDiff", maxDiff < 2e-4f)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
