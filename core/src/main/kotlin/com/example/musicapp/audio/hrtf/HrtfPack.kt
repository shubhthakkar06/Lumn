package com.example.musicapp.audio.hrtf

import com.example.musicapp.audio.director.HrtfConditioningConfig
import com.example.musicapp.audio.director.PerceptualConfig
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Swappable loader interface for HRTF datasets (bundled `.hrir` packs now; `libmysofa` JNI later). */
interface HrtfProvider {
    fun availablePackIds(): List<String>
    fun load(packId: String): HrtfSet
}

data class HrirMeasurement(
    val azimuthDeg: Float,
    val elevationDeg: Float,
    val dirX: Float,
    val dirY: Float,
    val dirZ: Float,
    val irLeft: FloatArray,
    val irRight: FloatArray
)

/**
 * Measured binaural Head-Related Impulse Response sphere loaded from SOFA-converted `.hrir` packs.
 * Coordinates follow Rivara's convention: `azimuthDeg` in [-180, +180] (+90 = right ear),
 * `elevationDeg` in [-90, +90] (+90 = overhead).
 */
class HrtfSet(
    val packId: String,
    val sampleRate: Int,
    val taps: Int,
    val measurements: List<HrirMeasurement>
) {
    init {
        require(measurements.isNotEmpty()) { "HRTF set $packId is empty." }
    }

    /**
     * Returns an [HrtfSet] matched to [targetSampleRate] and shaped according to [conditioning]
     * (configurable ITD cap & duplex high-frequency phase rolloff, or raw/unclamped HRIRs when off).
     */
    fun preparedFor(
        targetSampleRate: Int,
        conditioning: HrtfConditioningConfig = HrtfConditioningConfig.DEFAULT
    ): HrtfSet {
        val maxItdSamples = max(1, (conditioning.maxItdSeconds * targetSampleRate).toInt())
        val ratio = sampleRate.toDouble() / targetSampleRate.toDouble()
        val resampledList = measurements.map { m ->
            val l0 = resampleArray(m.irLeft, ratio, taps)
            val r0 = resampleArray(m.irRight, ratio, taps)
            if (conditioning.itdClampEnabled) {
                clampItdPairInPlace(l0, r0, maxItdSamples)
            }
            if (conditioning.highFreqPhaseAlignEnabled) {
                rollOffHighFreqPhaseInPlace(l0, r0, targetSampleRate, conditioning.phaseRolloffHz)
            }
            HrirMeasurement(m.azimuthDeg, m.elevationDeg, m.dirX, m.dirY, m.dirZ, l0, r0)
        }
        return HrtfSet("${packId}@${targetSampleRate}", targetSampleRate, taps, resampledList)
    }

    /** Convenience overload preserving [maxItdSeconds] callers. */
    fun preparedFor(
        targetSampleRate: Int,
        maxItdSeconds: Float
    ): HrtfSet = preparedFor(targetSampleRate, HrtfConditioningConfig(maxItdSeconds = maxItdSeconds))

    /**
     * Prepares an [HrtfSet] specifically for mix-preserving delta rendering:
     * 1. Equalizes common binaural magnitude curvature across `100 Hz..10 kHz` so rendered stem
     *    power spectra match dry stems within +/- 1.5 dB while preserving L/R ILD & pinna contrast.
     * 2. Converts each ear's magnitude to minimum-phase (removing ~0.5-1.9 ms speaker travel pre-delay
     *    that would otherwise comb-filter when blended with dry `x_orig`).
     * 3. Re-applies clamped physical ITD and duplex >1.5 kHz phase roll-off.
     */
    fun preparedForDelta(
        targetSampleRate: Int,
        conditioning: HrtfConditioningConfig = HrtfConditioningConfig.DEFAULT
    ): HrtfSet {
        val maxItdSamples = max(1, (conditioning.maxItdSeconds * targetSampleRate).toInt()).toFloat()
        val ratio = sampleRate.toDouble() / targetSampleRate.toDouble()
        val deltaList = measurements.map { m ->
            val l0 = resampleArray(m.irLeft, ratio, taps)
            val r0 = resampleArray(m.irRight, ratio, taps)
            val outPair = equalizeAndMinPhaseDeltaPair(
                lSrc = l0,
                rSrc = r0,
                taps = taps,
                sampleRate = targetSampleRate,
                maxItdSamples = maxItdSamples,
                itdClampEnabled = conditioning.itdClampEnabled,
                highFreqPhaseAlign = conditioning.highFreqPhaseAlignEnabled,
                phaseRolloffHz = conditioning.phaseRolloffHz
            )
            HrirMeasurement(m.azimuthDeg, m.elevationDeg, m.dirX, m.dirY, m.dirZ, outPair.first, outPair.second)
        }
        return HrtfSet("${packId}_delta@${targetSampleRate}", targetSampleRate, taps, deltaList)
    }

    /**
     * Spherically interpolates a smooth HRIR pair at ([azimuthDeg], [elevationDeg]) using the
     * 3 closest unit-sphere directions (inverse angular distance weighting).
     */
    fun interpolatePair(azimuthDeg: Float, elevationDeg: Float, outL: FloatArray, outR: FloatArray) {
        val az = azimuthDeg * (PI / 180.0)
        val el = elevationDeg.coerceIn(-90f, 90f) * (PI / 180.0)
        val tx = (sin(az) * cos(el)).toFloat()
        val ty = (cos(az) * cos(el)).toFloat()
        val tz = sin(el).toFloat()

        var i0 = 0; var i1 = 0; var i2 = 0
        var d0 = -2f; var d1 = -2f; var d2 = -2f
        for (i in measurements.indices) {
            val m = measurements[i]
            val dot = tx * m.dirX + ty * m.dirY + tz * m.dirZ
            if (dot > d0) {
                d2 = d1; i2 = i1
                d1 = d0; i1 = i0
                d0 = dot; i0 = i
            } else if (dot > d1) {
                d2 = d1; i2 = i1
                d1 = dot; i1 = i
            } else if (dot > d2) {
                d2 = dot; i2 = i
            }
        }

        if (d0 > 0.99985f) {
            val m = measurements[i0]
            System.arraycopy(m.irLeft, 0, outL, 0, taps)
            System.arraycopy(m.irRight, 0, outR, 0, taps)
            return
        }

        val w0 = 1f / (1f - d0).coerceAtLeast(1e-5f)
        val w1 = 1f / (1f - d1).coerceAtLeast(1e-5f)
        val w2 = 1f / (1f - d2).coerceAtLeast(1e-5f)
        val invSum = 1f / (w0 + w1 + w2)
        val a0 = w0 * invSum
        val a1 = w1 * invSum
        val a2 = w2 * invSum

        val m0 = measurements[i0]
        val m1 = measurements[i1]
        val m2 = measurements[i2]
        for (t in 0 until taps) {
            outL[t] = m0.irLeft[t] * a0 + m1.irLeft[t] * a1 + m2.irLeft[t] * a2
            outR[t] = m0.irRight[t] * a0 + m1.irRight[t] * a1 + m2.irRight[t] * a2
        }
    }

    companion object {
        private const val MAGIC = 0x46524852 // "RHRF" little-endian

        private fun resampleArray(src: FloatArray, srcToDstStep: Double, outLen: Int): FloatArray {
            if (abs(srcToDstStep - 1.0) < 1e-4) return src.copyOf()
            val out = FloatArray(outLen)
            val last = src.lastIndex
            for (i in 0 until outLen) {
                val pos = i * srcToDstStep
                val idx = pos.toInt()
                if (idx >= last) break
                val t = (pos - idx).toFloat()
                // 4-point Catmull-Rom cubic interpolation preserves 4-8 kHz pinna definition when downsampling 48k -> 44.1k
                val p0 = src[(idx - 1).coerceAtLeast(0)]
                val p1 = src[idx]
                val p2 = src[(idx + 1).coerceAtMost(last)]
                val p3 = src[(idx + 2).coerceAtMost(last)]
                val t2 = t * t
                val t3 = t2 * t
                out[i] = 0.5f * (
                    (2f * p1) +
                        (-p0 + p2) * t +
                        (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 +
                        (-p0 + 3f * p1 - 3f * p2 + p3) * t3
                    )
            }
            val scale = sqrt(srcToDstStep.toFloat())
            for (i in 0 until outLen) out[i] *= scale
            return out
        }

        /** Shifts delayed contralateral HRIR closer when peak-to-peak ITD exceeds [maxItdSamples]. */
        private fun clampItdPairInPlace(l: FloatArray, r: FloatArray, maxItdSamples: Int) {
            val pkL = peakCentroidSample(l)
            val pkR = peakCentroidSample(r)
            val delta = pkL - pkR
            if (abs(delta) <= maxItdSamples) return
            val shift = abs(delta) - maxItdSamples
            if (delta > 0) {
                // Left arrives later -> advance Left leftwards by `shift` samples
                advanceInPlace(l, shift)
            } else {
                advanceInPlace(r, shift)
            }
        }

        private fun peakCentroidSample(ir: FloatArray): Int {
            var maxAbs = 0f
            var maxIdx = 0
            for (i in ir.indices) {
                val a = abs(ir[i])
                if (a > maxAbs) {
                    maxAbs = a
                    maxIdx = i
                }
            }
            return maxIdx
        }

        private fun advanceInPlace(ir: FloatArray, shift: Int) {
            if (shift <= 0 || shift >= ir.size) return
            for (i in 0 until ir.size - shift) {
                ir[i] = ir[i + shift]
            }
            for (i in ir.size - shift until ir.size) {
                ir[i] = 0f
            }
        }

        /**
         * Duplex-theory phase roll-off above [rolloffHz] (default 1.5 kHz):
         * keeps exact low-frequency HRTF ITD (<= 0.5 ms) and preserves 100% of left/right
         * magnitude spectra (ILD + pinna notches) across all frequencies while smoothly
         * removing carrier phase difference above ~1.5 kHz to eliminate mono-fold comb nulls.
         */
        private fun rollOffHighFreqPhaseInPlace(
            l: FloatArray,
            r: FloatArray,
            sampleRate: Int,
            rolloffHz: Float
        ) {
            val n = 512
            val lRe = FloatArray(n); val lIm = FloatArray(n)
            val rRe = FloatArray(n); val rIm = FloatArray(n)
            val copyLen = min(l.size, n)
            System.arraycopy(l, 0, lRe, 0, copyLen)
            System.arraycopy(r, 0, rRe, 0, copyLen)
            fft512(lRe, lIm, inverse = false)
            fft512(rRe, rIm, inverse = false)

            val binHz = sampleRate.toFloat() / n
            val startHz = (rolloffHz - 550f).coerceAtLeast(600f)
            val spanHz = 1200f
            for (k in 1 until n / 2) {
                val freq = k * binHz
                if (freq <= startHz) continue
                val lin = ((freq - startHz) / spanHz).coerceIn(0f, 1f)
                val w = (0.5f * (1f - cos(PI * lin))).toFloat()
                val ml = sqrt(lRe[k] * lRe[k] + lIm[k] * lIm[k])
                val mr = sqrt(rRe[k] * rRe[k] + rIm[k] * rIm[k])
                val phiL = atan2(lIm[k], lRe[k])
                val phiR = atan2(rIm[k], rRe[k])
                val dPhi = atan2(sin(phiR - phiL), cos(phiR - phiL))
                val newPhiL = phiL + 0.5f * w * dPhi
                val newPhiR = phiR - 0.5f * w * dPhi
                lRe[k] = ml * cos(newPhiL); lIm[k] = ml * sin(newPhiL)
                rRe[k] = mr * cos(newPhiR); rIm[k] = mr * sin(newPhiR)
                lRe[n - k] = lRe[k]; lIm[n - k] = -lIm[k]
                rRe[n - k] = rRe[k]; rIm[n - k] = -rIm[k]
            }

            fft512(lRe, lIm, inverse = true)
            fft512(rRe, rIm, inverse = true)
            System.arraycopy(lRe, 0, l, 0, l.size)
            System.arraycopy(rRe, 0, r, 0, r.size)
        }

        private fun equalizeAndMinPhaseDeltaPair(
            lSrc: FloatArray,
            rSrc: FloatArray,
            taps: Int,
            sampleRate: Int,
            maxItdSamples: Float,
            itdClampEnabled: Boolean,
            highFreqPhaseAlign: Boolean,
            phaseRolloffHz: Float
        ): Pair<FloatArray, FloatArray> {
            val n = 512
            val half = n / 2

            // Measure raw physical ITD (+ => Left delayed relative to Right)
            val pkL = peakCentroidSample(lSrc)
            val pkR = peakCentroidSample(rSrc)
            val rawItd = (pkL - pkR).toFloat()
            val effItd = if (itdClampEnabled) rawItd.coerceIn(-maxItdSamples, maxItdSamples) else rawItd
            val delayL = max(0f, effItd)
            val delayR = max(0f, -effItd)

            val lRe = FloatArray(n); val lIm = FloatArray(n)
            val rRe = FloatArray(n); val rIm = FloatArray(n)
            val copyLen = min(taps, n)
            System.arraycopy(lSrc, 0, lRe, 0, copyLen)
            System.arraycopy(rSrc, 0, rRe, 0, copyLen)
            fft512(lRe, lIm, inverse = false)
            fft512(rRe, rIm, inverse = false)

            val magL = FloatArray(half + 1)
            val magR = FloatArray(half + 1)
            val pAvg = FloatArray(half + 1)
            for (k in 0..half) {
                val ml = sqrt(lRe[k] * lRe[k] + lIm[k] * lIm[k])
                val mr = sqrt(rRe[k] * rRe[k] + rIm[k] * rIm[k])
                magL[k] = ml
                magR[k] = mr
                pAvg[k] = 0.5f * (ml * ml + mr * mr)
            }

            // Smooth power spectrum over +-1/5 octave and build common coloration compensation EQ
            // over 100 Hz..10 kHz (preserving L/R ILD & pinna spectral contrast).
            val binHz = sampleRate.toFloat() / n
            val eqL = FloatArray(half + 1)
            val eqR = FloatArray(half + 1)
            for (k in 0..half) {
                val f = k * binHz
                val smoothP = if (k == 0) {
                    max(pAvg[0], pAvg[1])
                } else {
                    val fLow = f * 0.87f
                    val fHigh = f * 1.15f
                    var wSum = 0f
                    var pSum = 0f
                    for (j in 1..half) {
                        val fj = j * binHz
                        if (fj < fLow || fj > fHigh) continue
                        val d = abs(ln((fj / f).toDouble())).toFloat()
                        val w = exp(-(d * d) * 110f)
                        wSum += w
                        pSum += w * pAvg[j]
                    }
                    if (wSum > 1e-6f) pSum / wSum else pAvg[k]
                }
                val rawComp = (1f / sqrt(smoothP.coerceAtLeast(1e-5f))).coerceIn(0.25f, 4.2f)
                val bandWeight = when {
                    f < 60f -> 0f
                    f < 90f -> ((f - 60f) / 30f).coerceIn(0f, 1f)
                    f <= 11_000f -> 1f
                    f < 13_500f -> (1f - (f - 11_000f) / 2_500f).coerceIn(0f, 1f)
                    else -> 0.35f
                }
                val gain = 1f + (rawComp - 1f) * bandWeight
                eqL[k] = (magL[k] * gain).coerceIn(1e-4f, 6.0f)
                eqR[k] = (magR[k] * gain).coerceIn(1e-4f, 6.0f)
            }

            val startHz = (phaseRolloffHz - 550f).coerceAtLeast(600f)
            val spanHz = 1200f
            val hMinL = minPhaseWithItd(eqL, delayL, binHz, startHz, spanHz, highFreqPhaseAlign, n)
            val hMinR = minPhaseWithItd(eqR, delayR, binHz, startHz, spanHz, highFreqPhaseAlign, n)

            val outL = FloatArray(taps)
            val outR = FloatArray(taps)
            for (i in 0 until taps) {
                val tail = if (i >= taps - 20) {
                    val u = (i - (taps - 20)) / 20f
                    0.5f * (1f + cos(PI * u).toFloat())
                } else 1f
                outL[i] = hMinL[i] * tail
                outR[i] = hMinR[i] * tail
            }

            // Second-pass polish + 100 Hz..10 kHz power normalization so rendered stereo power matches dry within <= +/-1.2 dB
            val pLRe = FloatArray(n); val pLIm = FloatArray(n)
            val pRRe = FloatArray(n); val pRIm = FloatArray(n)
            System.arraycopy(outL, 0, pLRe, 0, taps)
            System.arraycopy(outR, 0, pRRe, 0, taps)
            fft512(pLRe, pLIm, inverse = false)
            fft512(pRRe, pRIm, inverse = false)
            val pOut = FloatArray(half + 1)
            for (k in 0..half) {
                pOut[k] = 0.5f * (pLRe[k] * pLRe[k] + pLIm[k] * pLIm[k] + pRRe[k] * pRRe[k] + pRIm[k] * pRIm[k])
            }
            for (k in 1 until half) {
                val f = k * binHz
                if (f < 80f || f > 10_800f) continue
                val fLow = f * 0.89f
                val fHigh = f * 1.12f
                var wSum = 0f; var pSum = 0f
                for (j in 1..half) {
                    val fj = j * binHz
                    if (fj in fLow..fHigh) {
                        val d = abs(ln((fj / f).toDouble())).toFloat()
                        val w = exp(-(d * d) * 160f)
                        wSum += w; pSum += w * pOut[j]
                    }
                }
                val smP = if (wSum > 1e-6f) pSum / wSum else pOut[k]
                val trim = (1f / sqrt(smP.coerceAtLeast(1e-5f))).coerceIn(0.6f, 1.6f)
                pLRe[k] *= trim; pLIm[k] *= trim
                pRRe[k] *= trim; pRIm[k] *= trim
                pLRe[n - k] = pLRe[k]; pLIm[n - k] = -pLIm[k]
                pRRe[n - k] = pRRe[k]; pRIm[n - k] = -pRIm[k]
            }
            fft512(pLRe, pLIm, inverse = true)
            fft512(pRRe, pRIm, inverse = true)
            for (i in 0 until taps) {
                val tail = if (i >= taps - 20) {
                    val u = (i - (taps - 20)) / 20f
                    0.5f * (1f + cos(PI * u).toFloat())
                } else 1f
                outL[i] = pLRe[i] * tail
                outR[i] = pRRe[i] * tail
            }

            // Normalize specifically against average L+R transfer power across 100 Hz..10 kHz
            pLRe.fill(0f); pLIm.fill(0f); pRRe.fill(0f); pRIm.fill(0f)
            System.arraycopy(outL, 0, pLRe, 0, taps)
            System.arraycopy(outR, 0, pRRe, 0, taps)
            fft512(pLRe, pLIm, inverse = false)
            fft512(pRRe, pRIm, inverse = false)
            var bandPowerSum = 0.0
            var bandBins = 0
            for (k in 1..half) {
                val f = k * binHz
                if (f in 100f..10_000f) {
                    bandPowerSum += 0.5 * (pLRe[k] * pLRe[k] + pLIm[k] * pLIm[k] + pRRe[k] * pRRe[k] + pRIm[k] * pRIm[k])
                    bandBins++
                }
            }
            val rmsScale = if (bandBins > 0 && bandPowerSum > 1e-8) {
                sqrt(bandBins.toDouble() / bandPowerSum).toFloat()
            } else 1f
            for (i in 0 until taps) {
                outL[i] *= rmsScale
                outR[i] *= rmsScale
            }
            return outL to outR
        }

        private fun minPhaseWithItd(
            magHalf: FloatArray,
            delaySamples: Float,
            binHz: Float,
            rolloffStartHz: Float,
            rolloffSpanHz: Float,
            highFreqPhaseAlign: Boolean,
            n: Int
        ): FloatArray {
            val half = n / 2
            val re = FloatArray(n)
            val im = FloatArray(n)
            re[0] = ln(magHalf[0].coerceAtLeast(1e-4f).toDouble()).toFloat()
            re[half] = ln(magHalf[half].coerceAtLeast(1e-4f).toDouble()).toFloat()
            for (k in 1 until half) {
                val lm = ln(magHalf[k].coerceAtLeast(1e-4f).toDouble()).toFloat()
                re[k] = lm
                re[n - k] = lm
            }
            fft512(re, im, inverse = true)
            // Real-cepstrum minimum-phase causal lifting
            for (i in 1 until half) re[i] *= 2f
            for (i in half + 1 until n) re[i] = 0f
            im.fill(0f)
            fft512(re, im, inverse = false)

            // Reconstruct H_min[k] * exp(-j * 2*pi*k * effDelay / n)
            val outRe = FloatArray(n)
            val outIm = FloatArray(n)
            outRe[0] = exp(re[0].coerceIn(-10f, 10f))
            outRe[half] = exp(re[half].coerceIn(-10f, 10f))
            for (k in 1 until half) {
                val freq = k * binHz
                val itdWeight = if (!highFreqPhaseAlign || freq <= rolloffStartHz) {
                    1f
                } else {
                    val lin = ((freq - rolloffStartHz) / rolloffSpanHz).coerceIn(0f, 1f)
                    (0.5f * (1f + cos(PI * lin))).toFloat()
                }
                val mag = exp(re[k].coerceIn(-10f, 10f))
                val minPhase = im[k] * (1f - 0.15f * (1f - itdWeight))
                val delayPhase = (-2.0 * PI * k * (delaySamples * itdWeight) / n).toFloat()
                val phi = minPhase + delayPhase
                val xRe = mag * cos(phi)
                val xIm = mag * sin(phi)
                outRe[k] = xRe; outIm[k] = xIm
                outRe[n - k] = xRe; outIm[n - k] = -xIm
            }
            fft512(outRe, outIm, inverse = true)
            return outRe
        }

        private fun fft512(re: FloatArray, im: FloatArray, inverse: Boolean) {
            val n = 512
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val half = len shr 1
                val ang = (if (inverse) 2.0 else -2.0) * PI / len
                val wStepRe = cos(ang).toFloat()
                val wStepIm = sin(ang).toFloat()
                var start = 0
                while (start < n) {
                    var wRe = 1f; var wIm = 0f
                    for (k in 0 until half) {
                        val uIdx = start + k
                        val vIdx = uIdx + half
                        val vRe = re[vIdx] * wRe - im[vIdx] * wIm
                        val vIm = re[vIdx] * wIm + im[vIdx] * wRe
                        re[vIdx] = re[uIdx] - vRe
                        im[vIdx] = im[uIdx] - vIm
                        re[uIdx] += vRe
                        im[uIdx] += vIm
                        val nxtRe = wRe * wStepRe - wIm * wStepIm
                        wIm = wRe * wStepIm + wIm * wStepRe
                        wRe = nxtRe
                    }
                    start += len
                }
                len = len shl 1
            }
            if (inverse) {
                val invN = 1f / n
                for (i in 0 until n) { re[i] *= invN; im[i] *= invN }
            }
        }

        fun fromBinaryStream(packId: String, stream: InputStream): HrtfSet {
            DataInputStream(BufferedInputStream(stream, 32_768)).use { dis ->
                val hdr = ByteArray(20)
                dis.readFully(hdr)
                val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val magic = hb.getInt(0)
                require(magic == MAGIC) { "Invalid HRIR binary header for $packId" }
                val version = hb.getInt(4)
                require(version == 1) { "Unsupported HRIR version $version" }
                val sampleRate = hb.getInt(8)
                val taps = hb.getInt(12)
                val count = hb.getInt(16)

                val recSize = 8 + taps * 8
                val recBuf = ByteArray(recSize)
                val rb = ByteBuffer.wrap(recBuf).order(ByteOrder.LITTLE_ENDIAN)
                val list = ArrayList<HrirMeasurement>(count)

                for (m in 0 until count) {
                    dis.readFully(recBuf)
                    rb.rewind()
                    val az = rb.float
                    val el = rb.float
                    val l = FloatArray(taps) { rb.float }
                    val r = FloatArray(taps) { rb.float }

                    val azRad = az * (PI / 180.0)
                    val elRad = el * (PI / 180.0)
                    val dx = (sin(azRad) * cos(elRad)).toFloat()
                    val dy = (cos(azRad) * cos(elRad)).toFloat()
                    val dz = sin(elRad).toFloat()
                    list.add(HrirMeasurement(az, el, dx, dy, dz, l, r))
                }
                return HrtfSet(packId, sampleRate, taps, list)
            }
        }
    }
}

/** Built-in JVM/Android resource-backed provider supporting MIT KEMAR & SADIE II packs. */
object BundledResourceHrtfProvider : HrtfProvider {
    const val PACK_MIT_KEMAR = "mit_kemar_256"
    const val PACK_SADIE_D1 = "sadie_d1_256"

    private val cache = HashMap<String, HrtfSet>()

    override fun availablePackIds(): List<String> = listOf(PACK_MIT_KEMAR, PACK_SADIE_D1)

    @Synchronized
    override fun load(packId: String): HrtfSet {
        val resolvedId = if (packId in availablePackIds()) packId else PACK_MIT_KEMAR
        cache[resolvedId]?.let { return it }
        val resPath = "/hrtf/$resolvedId.hrir"
        val stream = BundledResourceHrtfProvider::class.java.getResourceAsStream(resPath)
            ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(resPath.removePrefix("/"))
            ?: throw IllegalStateException("Bundled HRTF resource missing: $resPath")
        return stream.use { HrtfSet.fromBinaryStream(resolvedId, it) }.also { cache[resolvedId] = it }
    }
}
