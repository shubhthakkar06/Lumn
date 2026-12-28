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
    fun soundModesMatchSixPresetsAndStereoStageAdaptsSafely() {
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
        val dsp = CinematicDsp(48000)
        dsp.setTrackSeed("track_alpha_calm_indie")
        dsp.setParams(SoundSettings.preset(SoundMode.CINEMATIC).effective(OutputKind.HEADPHONES))

        val frames = 48000 * 3
        val buf = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val amp = if (i >= 48000 * 2) 0.45f else 0.16f
            val sub = amp * sin(2 * PI * 75.0 * i / 48000).toFloat()
            val vocal = (amp * 0.85f) * sin(2 * PI * 850.0 * i / 48000).toFloat()
            val sideL = (amp * 0.45f) * sin(2 * PI * 3200.0 * i / 48000).toFloat()
            val sideR = -(amp * 0.45f) * sin(2 * PI * 3500.0 * i / 48000).toFloat()
            buf[2 * i] = sub + vocal + sideL
            buf[2 * i + 1] = sub + vocal + sideR
        }
        dsp.process(buf, frames)
        assertTrue("CINEMATIC produced NaN", buf.none { it.isNaN() })
        assertTrue("CINEMATIC clipped: ${buf.maxOf { abs(it) }}", buf.all { abs(it) <= 1f })
    }
}
