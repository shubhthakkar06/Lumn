package com.example.musicapp.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rivara's studio-grade mastering DSP chain running in 32-bit floating-point PCM inside
 * ExoPlayer's audio pipeline with 64-bit Double IIR filter accumulators and an STFT lookahead
 * 5-stem 3D trajectory spatializer ([SpatialStemEngine]):
 *
 *  1. Tone + De-Mud: 68 Hz sub-bass shelf, 260 Hz low-mid mud cleanup, 3 kHz vocal presence, 10.5 kHz air.
 *  2. Clarity: phase-coherent > 2.8 kHz micro-transient detail & clean harmonic sheen.
 *  3. Pre-Processed 5-Stem 3D Trajectory Engine (when [DspParams.room3d] > 0):
 *     - Separates Bass, Drums, Lead Vocals, Instruments L, and Instruments R over a 7-frame lookahead spectrogram.
 *     - Spawns vocal lines & instrument phrases at rear room corners (e.g. back-right) and glides them forward
 *       toward you using exact frequency-domain ITD, ILD, Blauert pinna front/back cues, and distance air absorption.
 *  4. Width & Bauer Binaural Crossfeed: bass-locked M/S spread + 0.26 ms / 1.8 kHz headphone out-of-head cue.
 *  5. Space: multi-tap early reflections (fed by distance-weighted stems when 3D room is active) + hall reverb.
 *  6. Punch, Sound Check & -1.0 dBTP True-Peak Limiter + soft clip.
 */
class CinematicDsp(
    sampleRate: Int,
    onSpatialTelemetry: ((SpatialStageSnapshot) -> Unit)? = null
) {
    var sampleRate: Int = sampleRate
        private set

    @Volatile
    private var target: DspParams = DspParams.BYPASS
    private var current: DspParams = DspParams.BYPASS
    private var appliedVersion = -1
    @Volatile
    private var targetVersion = 0

    // 64-bit Double precision filters per channel.
    private val bassL = Biquad(); private val bassR = Biquad()
    private val mudL = Biquad(); private val mudR = Biquad()
    private val presL = Biquad(); private val presR = Biquad()
    private val trebL = Biquad(); private val trebR = Biquad()
    private val airHpL = Biquad(); private val airHpR = Biquad()
    // Pre-processed STFT 5-stem separator & dynamic 3D room trajectory engine.
    private val stemEngine = SpatialStemEngine(sampleRate).apply { telemetryListener = onSpatialTelemetry }
    private val stemOut = FloatArray(3)
    private var wasStemActive = false
    // Side-channel high-pass for bass-safe widening.
    private val sideHp = Biquad()
    // Bauer binaural crossfeed: ITD delay + ILD head-shadow low-pass.
    private val xfDelayL = DelayLine(128); private val xfDelayR = DelayLine(128)
    private val xfLpL = OnePole(); private val xfLpR = OnePole()
    // Early reflections.
    private val erLine = DelayLine(16384)
    private val erTapsL = intArrayOf(0, 0, 0, 0, 0, 0)
    private val erTapsR = intArrayOf(0, 0, 0, 0, 0, 0)
    private val erGains = floatArrayOf(0.62f, 0.5f, 0.41f, 0.33f, 0.26f, 0.2f)
    private val erLpL = OnePole(); private val erLpR = OnePole()
    // Hall reverb (Freeverb-style), fed through a band-pass so it never gets muddy or hissy.
    private val revInHp = Biquad(); private val revInLp = Biquad()
    private val preDelay = DelayLine(8192)
    private var combsL = emptyArray<Comb>(); private var combsR = emptyArray<Comb>()
    private var allpassL = emptyArray<Allpass>(); private var allpassR = emptyArray<Allpass>()

    // Dynamics & Sound Check loudness follower.
    private var envelope = 0f
    private var rmsSquare = 0.04
    private var soundCheckGain = 1f
    private var limiterGain = 1f
    // Last 3 pre-limited samples per channel for causal 4x Catmull-Rom inter-sample true-peak detection
    private var tpL2 = 0f; private var tpL1 = 0f; private var tpL0 = 0f
    private var tpR2 = 0f; private var tpR1 = 0f; private var tpR0 = 0f

    // Smoothed scalar parameters.
    private var gWidth = 0f; private var gCross = 0f; private var gEr = 0f; private var gRev = 0f
    private var gPunch = 0f; private var gMakeup = 1f; private var gWet = 0f; private var gClarity = 0f
    private var gRoom3d = 0f
    private var xfDelaySamples = 1

    init { configure(sampleRate) }

    fun configure(rate: Int) {
        sampleRate = rate.coerceAtLeast(8000)
        val scale = sampleRate / 44100f
        val tapsMsL = floatArrayOf(11.3f, 19.7f, 29.1f, 37.9f, 47.3f, 61.1f)
        val tapsMsR = floatArrayOf(13.1f, 23.3f, 31.7f, 41.9f, 53.9f, 67.3f)
        for (i in tapsMsL.indices) {
            erTapsL[i] = max(1, (tapsMsL[i] * sampleRate / 1000f).toInt())
            erTapsR[i] = max(1, (tapsMsR[i] * sampleRate / 1000f).toInt())
        }
        val combTunings = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491)
        val allpassTunings = intArrayOf(556, 441, 341)
        val spread = 23
        combsL = Array(combTunings.size) { Comb((combTunings[it] * scale).toInt()) }
        combsR = Array(combTunings.size) { Comb(((combTunings[it] + spread) * scale).toInt()) }
        allpassL = Array(allpassTunings.size) { Allpass((allpassTunings[it] * scale).toInt()) }
        allpassR = Array(allpassTunings.size) { Allpass(((allpassTunings[it] + spread) * scale).toInt()) }
        xfDelaySamples = max(1, (0.26f * sampleRate / 1000f).toInt())
        stemEngine.configure(sampleRate)

        sideHp.highPass(sampleRate, 160f, 0.707f)
        airHpL.highPass(sampleRate, 2800f, 0.707f)
        airHpR.copyFrom(airHpL)
        revInHp.highPass(sampleRate, 220f, 0.707f)
        revInLp.lowPass(sampleRate, 6800f, 0.707f)
        xfLpL.lowPass(sampleRate, 1800f); xfLpR.lowPass(sampleRate, 1800f)
        erLpL.lowPass(sampleRate, 5400f); erLpR.lowPass(sampleRate, 4800f)
        appliedVersion = -1
        reset()
    }

    fun setParams(params: DspParams) {
        target = params
        targetVersion++
    }

    fun reset() {
        listOf(
            bassL, bassR, mudL, mudR, presL, presR, trebL, trebR,
            airHpL, airHpR, sideHp, revInHp, revInLp
        ).forEach { it.clear() }
        stemEngine.reset()
        wasStemActive = false
        xfDelayL.clear(); xfDelayR.clear(); erLine.clear(); preDelay.clear()
        xfLpL.clear(); xfLpR.clear(); erLpL.clear(); erLpR.clear()
        combsL.forEach { it.clear() }; combsR.forEach { it.clear() }
        allpassL.forEach { it.clear() }; allpassR.forEach { it.clear() }
        envelope = 0f
        rmsSquare = 0.04
        soundCheckGain = 1f
        limiterGain = 1f
        tpL2 = 0f; tpL1 = 0f; tpL0 = 0f
        tpR2 = 0f; tpR1 = 0f; tpR0 = 0f
    }

    /** Seeds the 3D stage director uniquely per track so every song plans its own geometry. */
    fun setTrackSeed(trackKey: String) {
        stemEngine.setTrackSeed(trackKey)
    }

    private fun applyTone(p: DspParams) {
        val rate = sampleRate
        bassL.lowShelf(rate, 68f, p.bassDb); bassR.copyFrom(bassL)
        val mudCut = if (p.bassDb > 1.5f) -(p.bassDb - 1.5f) * 0.22f else 0f
        mudL.peaking(rate, 260f, 1.1f, mudCut.coerceAtLeast(-2.5f)); mudR.copyFrom(mudL)
        presL.peaking(rate, 3000f, 0.85f, p.presenceDb); presR.copyFrom(presL)
        trebL.highShelf(rate, 10500f, p.trebleDb); trebR.copyFrom(trebL)
        current = p
    }

    /**
     * Processes [frames] interleaved stereo frames in place.
     * When [externalSpatialActive] is true (6-stem binaural / delta stage already ran upstream),
     * internal STFT spatialization, artificial M/S spread, Bauer crossfeed, and hall reverb are
     * suppressed so HRTF cues stay uncolored while mastering EQ, clarity, punch, Sound Check,
     * and the -1.0 dBTP true-peak limiter still process the spatial signal.
     */
    fun process(buffer: FloatArray, frames: Int, externalSpatialActive: Boolean = false) {
        val p = target
        if (appliedVersion != targetVersion) {
            appliedVersion = targetVersion
            applyTone(p)
        }
        val active = p.enabled
        val tWidth = if (active && !externalSpatialActive) p.width * 0.85f else 0f
        val tCross = if (active && !externalSpatialActive) p.crossfeed * 0.40f else 0f
        val tEr = if (active && !externalSpatialActive) p.space * 0.20f else 0f
        val tRev = if (active && !externalSpatialActive) p.space * 0.16f else 0f
        val tPunch = if (active) p.punch else 0f
        val tClarity = if (active) p.clarity else 0f
        val tRoom3d = if (active && !externalSpatialActive) p.room3d else 0f
        val boost = if (active) max(0f, max(p.bassDb, max(p.trebleDb, p.presenceDb))) else 0f
        val tMakeup = if (active) dbToGain(p.loudnessDb - boost * 0.50f) else 1f
        val tWet = if (active && !externalSpatialActive && (p.space > 0f || p.crossfeed > 0f || p.room3d > 0f)) 1f else 0f

        val glide = 1f - exp(-1f / (0.03f * sampleRate))
        val roomFeedback = 0.78f + 0.14f * p.space
        val damp = 0.34f

        val attack = exp(-1f / (0.012f * sampleRate))
        val release = exp(-1f / (0.20f * sampleRate))
        val rmsWindow = exp(-1f / (1.5f * sampleRate)).toDouble()
        val scSmooth = 1f - exp(-1f / (0.8f * sampleRate))
        val limAttack = exp(-1f / (0.0012f * sampleRate))
        val limRelease = exp(-1f / (0.085f * sampleRate))
        val thresholdDb = -20f
        val ratio = 1f + 2.4f * tPunch

        var i = 0
        for (f in 0 until frames) {
            gWidth += (tWidth - gWidth) * glide
            gCross += (tCross - gCross) * glide
            gEr += (tEr - gEr) * glide
            gRev += (tRev - gRev) * glide
            gPunch += (tPunch - gPunch) * glide
            gMakeup += (tMakeup - gMakeup) * glide
            gWet += (tWet - gWet) * glide
            gClarity += (tClarity - gClarity) * glide
            gRoom3d += (tRoom3d - gRoom3d) * glide

            var l = buffer[i]
            var r = buffer[i + 1]
            val dryL = l
            val dryR = r

            if (active || gMakeup != 1f) {
                // 1. 4-band double-precision mastering EQ
                l = trebL.process(presL.process(mudL.process(bassL.process(l))))
                r = trebR.process(presR.process(mudR.process(bassR.process(r))))

                // 2. Micro-detail air & harmonic clarity (> 2.8 kHz)
                if (gClarity > 0.001f) {
                    val airL = airHpL.process(l)
                    val airR = airHpR.process(r)
                    val sheenL = airL + 0.04f * airL * abs(airL)
                    val sheenR = airR + 0.04f * airR * abs(airR)
                    l += sheenL * (0.28f * gClarity)
                    r += sheenR * (0.28f * gClarity)
                }
            }

            // 3. Pre-processed STFT 5-stem separation & phrase-trajectory 3D placement
            val stemActive = active && tRoom3d > 0.001f
            var distanceReverbFeed = 0f
            if (stemActive) {
                if (!wasStemActive) {
                    stemEngine.reset()
                    wasStemActive = true
                }
                stemEngine.processSample(l, r, gRoom3d.coerceIn(0f, 1f), stemOut)
                l = stemOut[0]
                r = stemOut[1]
                distanceReverbFeed = stemOut[2]
            } else if (wasStemActive) {
                stemEngine.reset()
                wasStemActive = false
                stemEngine.telemetryListener?.invoke(SpatialStageSnapshot(active = false))
            }

            // 4. Width (reduced cleanly when 3D stems are already placed via HRTF so spatial cues stay crisp)
            val widthMix = gWidth * (1f - 0.55f * gRoom3d)
            val mid = (l + r) * 0.5f
            val side = (l - r) * 0.5f
            val sideWide = side + sideHp.process(side) * widthMix
            l = mid + sideWide
            r = mid - sideWide

            // 5. Bauer binaural crossfeed (scaled down when 3D HRTF already provides ear cues)
            val crossMix = gCross * (1f - 0.85f * gRoom3d)
            val fromR = xfLpL.process(xfDelayL.readWrite(r, xfDelaySamples))
            val fromL = xfLpR.process(xfDelayR.readWrite(l, xfDelaySamples))
            val norm = 1f / (1f + crossMix * 0.55f)
            l = (l + fromR * crossMix) * norm
            r = (r + fromL * crossMix) * norm

            // 6. Space: early reflections + hall (receives distance-scaled stems when 3D Room is active)
            val effectiveEr = max(gEr, gRoom3d * 0.16f)
            val effectiveRev = max(gRev, gRoom3d * 0.24f)
            if (gWet > 0.0005f && (effectiveEr > 0.0005f || effectiveRev > 0.0005f)) {
                val spaceSrc = if (stemActive) (l + r) * 0.20f + distanceReverbFeed * 0.80f else (l + r) * 0.5f
                erLine.write(spaceSrc)
                var erL = 0f
                var erR = 0f
                for (t in erTapsL.indices) {
                    erL += erLine.read(erTapsL[t]) * erGains[t]
                    erR += erLine.read(erTapsR[t]) * erGains[t]
                }
                erL = erLpL.process(erL)
                erR = erLpR.process(erR)

                var revL = 0f
                var revR = 0f
                if (effectiveRev > 0.0005f) {
                    val revIn = revInLp.process(revInHp.process(preDelay.readWrite(spaceSrc, (0.018f * sampleRate).toInt()))) * 0.5f
                    for (c in combsL.indices) {
                        revL += combsL[c].process(revIn, roomFeedback, damp)
                        revR += combsR[c].process(revIn, roomFeedback, damp)
                    }
                    for (a in allpassL.indices) {
                        revL = allpassL[a].process(revL)
                        revR = allpassR[a].process(revR)
                    }
                }
                l += (erL * effectiveEr + revL * effectiveRev * 0.25f) * gWet
                r += (erR * effectiveEr + revR * effectiveRev * 0.25f) * gWet
            }

            // 7. Glue compression (stereo linked)
            val level = max(abs(l), abs(r))
            envelope = if (level > envelope) attack * envelope + (1f - attack) * level else release * envelope + (1f - release) * level
            var gain = 1f
            if (gPunch > 0.001f) {
                val levelDb = gainToDb(envelope + 1e-9f)
                if (levelDb > thresholdDb) {
                    val reduced = thresholdDb + (levelDb - thresholdDb) / ratio
                    gain = dbToGain((reduced - levelDb) * gPunch)
                }
                gain *= dbToGain(2.6f * gPunch)
            }

            // 8. Sound Check slow loudness leveling (~-15 dBFS RMS target)
            val targetScGain = if (active && p.soundCheck) {
                val energy = 0.5 * (l * l + r * r)
                rmsSquare = rmsWindow * rmsSquare + (1.0 - rmsWindow) * energy
                val rms = sqrt(rmsSquare.coerceAtLeast(1e-7)).toFloat()
                if (rms > 0.01f) (0.18f / rms).coerceIn(0.68f, 1.55f) else 1f
            } else 1f
            soundCheckGain += (targetScGain - soundCheckGain) * scSmooth

            l *= gain * gMakeup * soundCheckGain
            r *= gain * gMakeup * soundCheckGain

            // 9. 4x Oversampled True-Peak Limiter at <= -1.0 dBTP (0.872f ceiling gives causal margin below 0.89125f = -1.0 dBTP)
            val estPeakL = truePeakCubic4x(tpL2, tpL1, tpL0, l)
            val estPeakR = truePeakCubic4x(tpR2, tpR1, tpR0, r)
            tpL2 = tpL1; tpL1 = tpL0; tpL0 = l
            tpR2 = tpR1; tpR1 = tpR0; tpR0 = r
            val peak = max(estPeakL, estPeakR)
            val ceiling = 0.872f
            val wanted = if (peak > 1e-6f && peak * limiterGain > ceiling) ceiling / peak else 1f
            limiterGain = if (wanted < limiterGain) {
                // Fast brickwall clamp on overshoots so inter-sample peaks never breach -1.0 dBTP
                min(wanted, limAttack * limiterGain + (1f - limAttack) * wanted)
            } else {
                limRelease * limiterGain + (1f - limRelease) * wanted
            }
            l = softClip(l * limiterGain)
            r = softClip(r * limiterGain)

            if (!active && !externalSpatialActive && gWet < 0.0005f && abs(gMakeup - 1f) < 0.0005f && gWidth < 0.0005f && gCross < 0.0005f && gClarity < 0.0005f && gRoom3d < 0.0005f) {
                l = dryL
                r = dryR
            }
            buffer[i] = l
            buffer[i + 1] = r
            i += 2
        }
    }

    /** Estimates 4x oversampled Catmull-Rom inter-sample true peak over 4 consecutive samples. */
    private fun truePeakCubic4x(xm1: Float, x0: Float, x1: Float, x2: Float): Float {
        var pk = max(abs(x0), abs(x1))
        pk = max(pk, abs(x2))
        for (sub in 1..3) {
            val t = sub * 0.25f
            val t2 = t * t
            val t3 = t2 * t
            val y = 0.5f * (
                2f * x0 +
                    (-xm1 + x1) * t +
                    (2f * xm1 - 5f * x0 + 4f * x1 - x2) * t2 +
                    (-xm1 + 3f * x0 - 3f * x1 + x2) * t3
                )
            val ay = abs(y)
            if (ay > pk) pk = ay
        }
        return pk
    }

    private fun softClip(x: Float): Float {
        val a = abs(x)
        if (a <= 0.835f) return x
        // Soft knee asymptotic to 0.875f (-1.16 dBTP)
        val span = 0.040f
        val over = (a - 0.835f) / span
        val shaped = 0.835f + span * (over / (1f + over))
        return if (x < 0f) -shaped else shaped
    }

    // ------------------------------------------------------------------ 64-bit Double IIR blocks

    private class Biquad {
        private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
        private var z1 = 0.0; private var z2 = 0.0

        fun process(x: Float): Float {
            val xd = x.toDouble()
            val y = b0 * xd + z1
            z1 = b1 * xd - a1 * y + z2
            z2 = b2 * xd - a2 * y
            return y.toFloat()
        }

        fun clear() { z1 = 0.0; z2 = 0.0 }

        fun copyFrom(o: Biquad) { b0 = o.b0; b1 = o.b1; b2 = o.b2; a1 = o.a1; a2 = o.a2 }

        private fun set(nb0: Double, nb1: Double, nb2: Double, na0: Double, na1: Double, na2: Double) {
            b0 = nb0 / na0; b1 = nb1 / na0; b2 = nb2 / na0
            a1 = na1 / na0; a2 = na2 / na0
        }

        private fun safeFreq(rate: Int, freq: Float): Double = min(freq.toDouble(), rate * 0.42)

        fun lowShelf(rate: Int, freq: Float, gainDb: Float) {
            val a = 10.0.pow(gainDb / 40.0)
            val w = 2.0 * PI * safeFreq(rate, freq) / rate
            val cw = cos(w); val sw = sin(w)
            val alpha = sw / 2.0 * sqrt((a + 1.0 / a) * (1.0 / 0.8 - 1.0) + 2.0)
            val sa = 2.0 * sqrt(a) * alpha
            set(
                a * ((a + 1.0) - (a - 1.0) * cw + sa),
                2.0 * a * ((a - 1.0) - (a + 1.0) * cw),
                a * ((a + 1.0) - (a - 1.0) * cw - sa),
                (a + 1.0) + (a - 1.0) * cw + sa,
                -2.0 * ((a - 1.0) + (a + 1.0) * cw),
                (a + 1.0) + (a - 1.0) * cw - sa
            )
        }

        fun highShelf(rate: Int, freq: Float, gainDb: Float) {
            val a = 10.0.pow(gainDb / 40.0)
            val w = 2.0 * PI * safeFreq(rate, freq) / rate
            val cw = cos(w); val sw = sin(w)
            val alpha = sw / 2.0 * sqrt((a + 1.0 / a) * (1.0 / 0.8 - 1.0) + 2.0)
            val sa = 2.0 * sqrt(a) * alpha
            set(
                a * ((a + 1.0) + (a - 1.0) * cw + sa),
                -2.0 * a * ((a - 1.0) + (a + 1.0) * cw),
                a * ((a + 1.0) + (a - 1.0) * cw - sa),
                (a + 1.0) - (a - 1.0) * cw + sa,
                2.0 * ((a - 1.0) - (a + 1.0) * cw),
                (a + 1.0) - (a - 1.0) * cw - sa
            )
        }

        fun peaking(rate: Int, freq: Float, q: Float, gainDb: Float) {
            val a = 10.0.pow(gainDb / 40.0)
            val w = 2.0 * PI * safeFreq(rate, freq) / rate
            val alpha = sin(w) / (2.0 * q)
            val cw = cos(w)
            set(1.0 + alpha * a, -2.0 * cw, 1.0 - alpha * a, 1.0 + alpha / a, -2.0 * cw, 1.0 - alpha / a)
        }

        fun highPass(rate: Int, freq: Float, q: Float) {
            val w = 2.0 * PI * safeFreq(rate, freq) / rate
            val alpha = sin(w) / (2.0 * q)
            val cw = cos(w)
            set((1.0 + cw) / 2.0, -(1.0 + cw), (1.0 + cw) / 2.0, 1.0 + alpha, -2.0 * cw, 1.0 - alpha)
        }

        fun lowPass(rate: Int, freq: Float, q: Float) {
            val w = 2.0 * PI * safeFreq(rate, freq) / rate
            val alpha = sin(w) / (2.0 * q)
            val cw = cos(w)
            set((1.0 - cw) / 2.0, 1.0 - cw, (1.0 - cw) / 2.0, 1.0 + alpha, -2.0 * cw, 1.0 - alpha)
        }
    }

    private class OnePole {
        private var a = 0.0
        private var z = 0.0
        fun lowPass(rate: Int, freq: Float) { a = exp(-2.0 * PI * min(freq.toDouble(), rate * 0.42) / rate) }
        fun process(x: Float): Float { z = x.toDouble() * (1.0 - a) + z * a; return z.toFloat() }
        fun clear() { z = 0.0 }
    }

    private class DelayLine(size: Int) {
        private val data = FloatArray(Integer.highestOneBit(max(2, size) - 1) shl 1)
        private val mask = data.size - 1
        private var pos = 0
        fun write(x: Float) { data[pos] = x; pos = (pos + 1) and mask }
        fun read(delay: Int): Float = data[(pos - delay) and mask]
        fun readWrite(x: Float, delay: Int): Float { val out = read(delay); write(x); return out }
        fun readFractionalWrite(x: Float, delaySamples: Float): Float {
            write(x)
            val d = delaySamples.coerceIn(0f, (data.size - 2).toFloat())
            val i0 = d.toInt()
            val frac = d - i0
            val s0 = read(i0)
            val s1 = read(i0 + 1)
            return s0 + (s1 - s0) * frac
        }
        fun clear() { data.fill(0f); pos = 0 }
    }

    private class Comb(size: Int) {
        private val buf = FloatArray(max(1, size))
        private var idx = 0
        private var store = 0f
        fun process(x: Float, feedback: Float, damp: Float): Float {
            val out = buf[idx]
            store = out * (1f - damp) + store * damp
            buf[idx] = x + store * feedback
            idx = if (idx + 1 >= buf.size) 0 else idx + 1
            return out
        }
        fun clear() { buf.fill(0f); store = 0f; idx = 0 }
    }

    private class Allpass(size: Int) {
        private val buf = FloatArray(max(1, size))
        private var idx = 0
        fun process(x: Float): Float {
            val delayed = buf[idx]
            val out = -x + delayed
            buf[idx] = x + delayed * 0.5f
            idx = if (idx + 1 >= buf.size) 0 else idx + 1
            return out
        }
        fun clear() { buf.fill(0f); idx = 0 }
    }

    companion object {
        fun dbToGain(db: Float): Float = 10f.pow(db / 20f)
        fun gainToDb(g: Float): Float = 20f * kotlin.math.log10(g)
    }
}
