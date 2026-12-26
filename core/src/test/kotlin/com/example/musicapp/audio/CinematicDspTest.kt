package com.example.musicapp.audio

import com.example.musicapp.data.provider.StreamQuality
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class CinematicDspTest {
    private fun sine(frames: Int, rate: Int, freq: Float, amp: Float, phaseR: Float = 0f) = FloatArray(frames * 2).also { b ->
        for (i in 0 until frames) {
            b[2 * i] = amp * sin(2 * PI * freq * i / rate).toFloat()
            b[2 * i + 1] = amp * sin(2 * PI * freq * i / rate + phaseR).toFloat()
        }
    }

    @Test
    fun studioModeIsBitTransparent() {
        val dsp = CinematicDsp(48000)
        dsp.setParams(SoundSettings.preset(SoundMode.STUDIO).effective(OutputKind.HEADPHONES))
        val input = sine(4800, 48000, 440f, 0.5f)
        val out = input.copyOf()
        dsp.process(out, 4800)
        assertArrayEquals(input, out, 0f)
    }

    @Test
    fun everyModeStaysBelowFullScaleOnLoudInput() {
        for (mode in SoundMode.entries) for (output in OutputKind.entries) {
            val dsp = CinematicDsp(44100)
            dsp.setParams(SoundSettings.preset(mode).copy(bassDb = 12f, loudnessDb = 8f).effective(output))
            // Full-scale bass with opposite phase on the right: worst case for width + bass boost.
            val buf = sine(44100, 44100, 60f, 0.99f, PI.toFloat())
            dsp.process(buf, 44100)
            assertTrue("$mode/$output produced NaN", buf.none { it.isNaN() })
            assertTrue("$mode/$output clipped: ${buf.maxOf { abs(it) }}", buf.all { abs(it) <= 1f })
        }
    }

    @Test
    fun cinematicAddsSpaceAfterTheSoundStops() {
        val dsp = CinematicDsp(48000)
        dsp.setParams(SoundSettings.preset(SoundMode.CONCERT).effective(OutputKind.HEADPHONES))
        val buf = FloatArray(48000 * 2)
        for (i in 0 until 2400) { buf[2 * i] = 0.5f * sin(i * 0.1f); buf[2 * i + 1] = buf[2 * i] }
        dsp.process(buf, 48000)
        // Reverb tail: energy remains 200-400 ms after a 50 ms burst ended.
        var tail = 0f
        for (i in 9600 until 19200) tail += abs(buf[2 * i])
        assertTrue("no reverb tail ($tail)", tail > 1f)
    }

    @Test
    fun losslessMasterLevelsQuietSignalsAndMapsQualityTier() {
        assertEquals(StreamQuality.LOSSLESS, StreamQuality.fromLabel("Very high"))
        assertEquals(StreamQuality.LOSSLESS, StreamQuality.fromLabel("Lossless"))
        assertEquals(StreamQuality.HIGH, StreamQuality.fromLabel("High"))

        val dsp = CinematicDsp(48000)
        dsp.setParams(SoundSettings.preset(SoundMode.LOSSLESS_MASTER).effective(OutputKind.HEADPHONES))
        // Process ~2 seconds of a quiet (-28 dBFS) 1 kHz tone; Sound Check should gently lift gain without clipping.
        val quiet = sine(96000, 48000, 1000f, 0.04f)
        dsp.process(quiet, 96000)
        val tailPeak = quiet.drop(96000).maxOf { abs(it) }
        assertTrue("Expected Sound Check lift above 0.04, was $tailPeak", tailPeak > 0.045f && tailPeak <= 1f)
    }

    @Test
    fun soundModesMatchSixPresetsAndRoomStageAdaptsSafely() {
        assertEquals(
            listOf(
                SoundMode.LOSSLESS_MASTER,
                SoundMode.CINEMATIC,
                SoundMode.CONCERT,
                SoundMode.DEEP_BASS,
                SoundMode.STUDIO,
                SoundMode.CUSTOM
            ),
            SoundMode.entries.toList()
        )
        fun runSong(seed: String): List<SpatialStageSnapshot> {
            val snaps = mutableListOf<SpatialStageSnapshot>()
            val dsp = CinematicDsp(48000) { snaps.add(it) }
            dsp.setTrackSeed(seed)
            dsp.setParams(
                SoundSettings.preset(SoundMode.CINEMATIC)
                    .copy(room3d = 0.78f)
                    .effective(OutputKind.HEADPHONES)
            )

            // 2.0s calm verse followed by 1.5s energetic peak chorus with punchy beat transients
            val frames = 48000 * 3 + 24000
            val buf = FloatArray(frames * 2)
            for (i in 0 until frames) {
                val isPeak = i >= 48000 * 2
                val amp = if (isPeak) 0.45f else 0.16f
                val sub = amp * sin(2 * PI * 75.0 * i / 48000).toFloat()
                val vocal = (amp * 0.85f) * sin(2 * PI * 850.0 * i / 48000).toFloat()
                val beatBurst = if (isPeak && (i % 12000) < 900) 0.35f * sin(2 * PI * 1900.0 * i / 48000).toFloat() else 0f
                val sideL = (amp * 0.45f) * sin(2 * PI * 3200.0 * i / 48000).toFloat()
                val sideR = -(amp * 0.45f) * sin(2 * PI * 3500.0 * i / 48000).toFloat()
                buf[2 * i] = sub + vocal + beatBurst + sideL
                buf[2 * i + 1] = sub + vocal + beatBurst + sideR
            }
            dsp.process(buf, frames)
            assertTrue("SPATIAL_3D produced NaN", buf.none { it.isNaN() })
            assertTrue("SPATIAL_3D clipped: ${buf.maxOf { abs(it) }}", buf.all { abs(it) <= 1f })
            return snaps
        }

        val songA = runSong("track_alpha_calm_indie")
        val songB = runSong("track_beta_edm_anthem")
        assertTrue(songA.isNotEmpty() && songB.isNotEmpty())

        // 1. Unique layout per song (different drum/instrument coordinates)
        val aDrums = songA.first().stems.find { it.id == "drums" }!!
        val bDrums = songB.first().stems.find { it.id == "drums" }!!
        val aInst = songA.first().stems.find { it.id == "instA" }!!
        val bInst = songB.first().stems.find { it.id == "instA" }!!
        assertTrue(
            "Expected distinct initial 3D placement per song",
            aDrums.azimuthDeg != bDrums.azimuthDeg || aDrums.elevationDeg != bDrums.elevationDeg ||
                aInst.azimuthDeg != bInst.azimuthDeg || aInst.elevationDeg != bInst.elevationDeg
        )

        // 2. Comfort vocal motion cap: vocals stay gentle & centered without harsh ping-pong
        val vocalAzimuths = songA.mapNotNull { it.stems.find { s -> s.id == "vocal" }?.azimuthDeg }
        assertTrue("Vocal swung too wide (${vocalAzimuths.maxOf { abs(it) }})", vocalAzimuths.all { abs(it) <= 75f })

        // 3. Peak section increases peakIntensity and drum intensityGain compared to calm verse
        val earlyDrumGain = songA.take(10).maxOf { it.stems.find { s -> s.id == "drums" }!!.intensityGain }
        val peakDrumGain = songA.takeLast(12).maxOf { it.stems.find { s -> s.id == "drums" }!!.intensityGain }
        val peakMetric = songA.takeLast(12).maxOf { it.peakIntensity }
        assertTrue("Expected higher peakIntensity ($peakMetric) and drum boost ($peakDrumGain vs $earlyDrumGain) at chorus peak",
            peakMetric > 0.35f && peakDrumGain >= earlyDrumGain)
    }
}
