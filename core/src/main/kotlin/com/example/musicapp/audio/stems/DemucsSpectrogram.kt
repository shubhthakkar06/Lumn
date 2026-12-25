package com.example.musicapp.audio.stems

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin implementation of Meta HT-Demucs' external STFT / iSTFT boundary
 * (`nfft = 4096`, `hopLength = 1024`, `pad = 1536`, `normalized = true`, periodic Hann window).
 *
 * Matches `compute_demucs_stft` / `compute_demucs_istft` in `tools/export_htdemucs_onnx.py`
 * so exported real-valued ONNX graphs run cleanly on Android ONNX Runtime without complex-tensor ops.
 */
object DemucsSpectrogram {
    const val NFFT = 4096
    const val HOP = 1024
    const val PAD = 1536 // HOP / 2 * 3
    const val SPEC_BINS = 2048 // NFFT / 2 (Nyquist dropped inside Demucs)
    const val SPEC_FRAMES = 336 // ceil(343980 / 1024)
    const val SEGMENT_FRAMES = 343_980
    private const val PADDED_LEN = PAD + SPEC_FRAMES * HOP + PAD // 347136

    private val hann = FloatArray(NFFT) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / NFFT))).toFloat()
    }
    private val hannSq = FloatArray(NFFT) { n -> hann[n] * hann[n] }
    private val bitRev = IntArray(NFFT).also { table ->
        val bits = 12 // 2^12 = 4096
        for (i in 0 until NFFT) {
            var rev = 0
            var x = i
            for (b in 0 until bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            table[i] = rev
        }
    }
    private val twCos = FloatArray(NFFT / 2) { k -> cos(-2.0 * PI * k / NFFT).toFloat() }
    private val twSin = FloatArray(NFFT / 2) { k -> sin(-2.0 * PI * k / NFFT).toFloat() }
    private val invSqrtN = (1.0 / sqrt(NFFT.toDouble())).toFloat() // 1 / 64f
    private val sqrtN = sqrt(NFFT.toDouble()).toFloat() // 64f

    /**
     * Reflect-pads `[L, R]` segments (`length <= SEGMENT_FRAMES`, padded with trailing zeros to [SEGMENT_FRAMES]
     * if shorter) and returns planar `[4, 2048, 336]` float array matching ONNX input `spec`:
     *   ch 0 = L_re, ch 1 = L_im, ch 2 = R_re, ch 3 = R_im.
     */
    fun computeStft(mixL: FloatArray, mixR: FloatArray, validFrames: Int = SEGMENT_FRAMES): FloatArray {
        val len = validFrames.coerceIn(1, SEGMENT_FRAMES)
        val padL = FloatArray(PADDED_LEN)
        val padR = FloatArray(PADDED_LEN)

        // Reflect pad matching PyTorch `pad1d(x, (pad, pad + le*hop - x_len), mode="reflect")`
        val total = SEGMENT_FRAMES
        val srcL = FloatArray(total)
        val srcR = FloatArray(total)
        System.arraycopy(mixL, 0, srcL, 0, minOf(len, mixL.size))
        System.arraycopy(mixR, 0, srcR, 0, minOf(len, mixR.size))

        System.arraycopy(srcL, 0, padL, PAD, total)
        System.arraycopy(srcR, 0, padR, PAD, total)
        for (i in 0 until PAD) {
            val refl = reflectIndex(-PAD + i, total)
            padL[i] = srcL[refl]
            padR[i] = srcR[refl]
        }
        val rightPadCount = PADDED_LEN - PAD - total // 1620
        for (i in 0 until rightPadCount) {
            val refl = reflectIndex(total + i, total)
            padL[PAD + total + i] = srcL[refl]
            padR[PAD + total + i] = srcR[refl]
        }

        val chStride = SPEC_BINS * SPEC_FRAMES
        val out = FloatArray(4 * chStride)
        val re = FloatArray(NFFT)
        val im = FloatArray(NFFT)
        val half = NFFT / 2

        for (t in 0 until SPEC_FRAMES) {
            val base = t * HOP
            for (n in 0 until NFFT) {
                val w = hann[n]
                re[n] = padL[base + n] * w
                im[n] = padR[base + n] * w
            }
            fft4096(re, im, inverse = false)

            // Unpack L and R normalized by 1 / sqrt(4096)
            out[0 * chStride + 0 * SPEC_FRAMES + t] = re[0] * invSqrtN
            out[1 * chStride + 0 * SPEC_FRAMES + t] = 0f
            out[2 * chStride + 0 * SPEC_FRAMES + t] = im[0] * invSqrtN
            out[3 * chStride + 0 * SPEC_FRAMES + t] = 0f

            for (k in 1 until SPEC_BINS) {
                val mk = NFFT - k
                val zrK = re[k]; val ziK = im[k]
                val zrMk = re[mk]; val ziMk = im[mk]
                val lr = 0.5f * (zrK + zrMk) * invSqrtN
                val li = 0.5f * (ziK - ziMk) * invSqrtN
                val rr = 0.5f * (ziK + ziMk) * invSqrtN
                val ri = -0.5f * (zrK - zrMk) * invSqrtN

                val idx = k * SPEC_FRAMES + t
                out[0 * chStride + idx] = lr
                out[1 * chStride + idx] = li
                out[2 * chStride + idx] = rr
                out[3 * chStride + idx] = ri
            }
        }
        return out
    }

    /**
     * Converts `[4, 2048, 336]` frequency-branch output spectrum of ONE stem back into stereo
     * time-domain arrays (`outL[0 until SEGMENT_FRAMES]`, `outR[0 until SEGMENT_FRAMES]`),
     * adding directly onto any existing [outL]/[outR] (so you can initialize `outL/R` with `out_time`).
     */
    fun accumulateIstft(
        stemSpec4: FloatArray,
        stemOffset: Int,
        outL: FloatArray,
        outR: FloatArray,
        length: Int = SEGMENT_FRAMES
    ) {
        val chStride = SPEC_BINS * SPEC_FRAMES
        val bufLen = PADDED_LEN
        val olaL = FloatArray(bufLen)
        val olaR = FloatArray(bufLen)
        val re = FloatArray(NFFT)
        val im = FloatArray(NFFT)
        val half = NFFT / 2

        for (t in 0 until SPEC_FRAMES) {
            val base = t * HOP
            val l0 = stemSpec4[stemOffset + 0 * chStride + t]
            val r0 = stemSpec4[stemOffset + 2 * chStride + t]
            re[0] = l0 * sqrtN; im[0] = r0 * sqrtN
            re[half] = 0f; im[half] = 0f

            for (k in 1 until SPEC_BINS) {
                val idx = k * SPEC_FRAMES + t
                val lRe = stemSpec4[stemOffset + 0 * chStride + idx] * sqrtN
                val lIm = stemSpec4[stemOffset + 1 * chStride + idx] * sqrtN
                val rRe = stemSpec4[stemOffset + 2 * chStride + idx] * sqrtN
                val rIm = stemSpec4[stemOffset + 3 * chStride + idx] * sqrtN

                re[k] = lRe - rIm
                im[k] = lIm + rRe
                val mk = NFFT - k
                re[mk] = lRe + rIm
                im[mk] = -lIm + rRe
            }
            fft4096(re, im, inverse = true)

            for (n in 0 until NFFT) {
                val pos = base + n
                val w = hann[n]
                olaL[pos] += re[n] * w
                olaR[pos] += im[n] * w
            }
        }

        // Exact 4x periodic Hann^2 overlap denominator = 1.5 across [PAD .. PAD + length).
        val copyLen = minOf(length, outL.size, outR.size)
        val invOla = 1f / 1.5f
        for (i in 0 until copyLen) {
            val pos = PAD + i
            outL[i] += olaL[pos] * invOla
            outR[i] += olaR[pos] * invOla
        }
    }

    private fun reflectIndex(idx: Int, len: Int): Int {
        if (len <= 1) return 0
        var i = idx
        while (i < 0 || i >= len) {
            if (i < 0) i = -i
            if (i >= len) i = 2 * len - 2 - i
        }
        return i
    }

    private fun fft4096(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until NFFT) {
            val j = bitRev[i]
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= NFFT) {
            val half = len ushr 1
            val step = NFFT / len
            var start = 0
            while (start < NFFT) {
                var twIdx = 0
                for (k in 0 until half) {
                    val c = twCos[twIdx]
                    val s = if (inverse) -twSin[twIdx] else twSin[twIdx]
                    val i1 = start + k
                    val i2 = i1 + half
                    val tRe = re[i2] * c - im[i2] * s
                    val tIm = re[i2] * s + im[i2] * c
                    re[i2] = re[i1] - tRe
                    im[i2] = im[i1] - tIm
                    re[i1] += tRe
                    im[i1] += tIm
                    twIdx += step
                }
                start += len
            }
            len = len shl 1
        }
        if (inverse) {
            val invN = 1f / NFFT
            for (i in 0 until NFFT) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }
}
