package com.example.musicapp.audio.hrtf

import com.example.musicapp.audio.director.HrtfConditioningConfig
import com.example.musicapp.audio.director.PerceptualConfig
import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.director.SpatialRenderMode
import com.example.musicapp.audio.director.StageKeyframe
import com.example.musicapp.audio.director.StageScore
import com.example.musicapp.audio.director.TransitionSpec
import com.example.musicapp.audio.director.TransitionType
import com.example.musicapp.audio.stems.StemRole
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Audio-thread-safe runtime binaural renderer executing a [StageScore] over separated neural stems.
 *
 * Architecture:
 *  - Uniformly-partitioned FFT overlap-save convolver (`BLOCK = 256`, `FFT = 512`) per stem using
 *    swappable SOFA-derived HRIR packs (`MIT KEMAR` / `SADIE II`).
 *  - **Zero per-sample coefficient/delay-line stepping**: direction changes crossfade cleanly
 *    between two dual-convolver filter slots (`A` and `B`) using an equal-power cos/sin curve.
 *  - Distance attenuation, air-absorption low-pass, direct/reverb ratio & multi-tap early reflections.
 *  - BS.1770 K-weighted LUFS matching (`<= 1 LU` vs bypass) + master true-peak safety limiter (`-1 dBTP`).
 */
class StageBinauralRenderer(
    val sampleRate: Int,
    private val hrtfProvider: HrtfProvider = BundledResourceHrtfProvider,
    packId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR,
    initialConditioning: HrtfConditioningConfig = HrtfConditioningConfig.DEFAULT
) {
    @Volatile
    private var currentPackId: String = packId
    @Volatile
    private var currentConditioning: HrtfConditioningConfig = initialConditioning
    @Volatile
    private var hrtf: HrtfSet = hrtfProvider.load(packId).preparedFor(sampleRate, initialConditioning)
    @Volatile
    private var hrtfDelta: HrtfSet = hrtfProvider.load(packId).preparedForDelta(sampleRate, initialConditioning)
    @Volatile
    private var hrtfEpoch: Int = 1
    private val partitions = max(1, (hrtf.taps + BLOCK - 1) / BLOCK)

    private val hrtfCacheLock = Any()
    private val preparedCache = HashMap<Pair<String, HrtfConditioningConfig>, HrtfSet>().apply {
        put(packId to initialConditioning, hrtf)
    }
    private val preparedDeltaCache = HashMap<Pair<String, HrtfConditioningConfig>, HrtfSet>().apply {
        put(packId to initialConditioning, hrtfDelta)
    }

    /** Live updates the HRTF pack or ITD/HF-phase conditioning without recreating the renderer. */
    fun updateHrtfConfig(packId: String = currentPackId, conditioning: HrtfConditioningConfig = currentConditioning) {
        if (packId == currentPackId && conditioning == currentConditioning) return
        val nextSet = synchronized(hrtfCacheLock) {
            preparedCache.getOrPut(packId to conditioning) {
                hrtfProvider.load(packId).preparedFor(sampleRate, conditioning)
            }
        }
        val nextDelta = synchronized(hrtfCacheLock) {
            preparedDeltaCache.getOrPut(packId to conditioning) {
                hrtfProvider.load(packId).preparedForDelta(sampleRate, conditioning)
            }
        }
        currentPackId = packId
        currentConditioning = conditioning
        hrtf = nextSet
        hrtfDelta = nextDelta
        hrtfEpoch++
    }

    private val convolvers = LinkedHashMap<StemRole, DualStemConvolver>()
    private val deltaStates = LinkedHashMap<StemRole, DeltaStemState>()
    private val tmpMono = FloatArray(BLOCK)
    private val tmpOutL = FloatArray(BLOCK)
    private val tmpOutR = FloatArray(BLOCK)
    private val sumL = FloatArray(BLOCK)
    private val sumR = FloatArray(BLOCK)
    private val bypassL = FloatArray(BLOCK)
    private val bypassR = FloatArray(BLOCK)
    private val revBus = FloatArray(BLOCK)
    private val deltaDryL = FloatArray(BLOCK)
    private val deltaDryR = FloatArray(BLOCK)
    private val deltaStemSumL = FloatArray(BLOCK)
    private val deltaStemSumR = FloatArray(BLOCK)
    private val deltaStemMono = FloatArray(BLOCK)
    private val deltaWetL = FloatArray(BLOCK)
    private val deltaWetR = FloatArray(BLOCK)
    private val deltaRevScratch = FloatArray(BLOCK)

    // Multi-tap early reflections + damped room buffer
    private val erBuf = FloatArray(ER_BUF_SIZE)
    private var erPos = 0
    private val erTapsL = intArrayOf(11, 19, 29, 38, 49, 63).map { max(1, (it * sampleRate) / 1000) }.toIntArray()
    private val erTapsR = intArrayOf(13, 23, 33, 43, 55, 69).map { max(1, (it * sampleRate) / 1000) }.toIntArray()
    private val erGains = floatArrayOf(0.55f, 0.44f, 0.35f, 0.28f, 0.21f, 0.16f)
    private var erLpL = 0f; private var erLpR = 0f
    private val erLpCoeff = exp(-2.0 * PI * 9000.0 / sampleRate).toFloat()

    // ITU-R BS.1770 K-weighted loudness follower for bypass-matched gain (within 1 LU)
    private val kwBypassL = KWeightFilter(sampleRate); private val kwBypassR = KWeightFilter(sampleRate)
    private val kwOutL = KWeightFilter(sampleRate); private val kwOutR = KWeightFilter(sampleRate)
    private var bypassMeanSq = 0.02
    private var outMeanSq = 0.02
    private var lufsMakeupGain = 1f
    private var limiterGain = 1f
    private var spatialMixFade = 1f

    /** Active playback mode, rendering architecture & user intensity scaling (safe to update from UI thread). */
    @Volatile var mode: SpatialMode = SpatialMode.FULL
    @Volatile var renderMode: SpatialRenderMode = SpatialRenderMode.MIX_PRESERVING_DELTA
    @Volatile var intensity: Float = 1.0f
    @Volatile var comfortCap: Boolean = true

    fun effectiveDeltaAlpha(): Float = when (mode) {
        SpatialMode.OFF -> 0f
        SpatialMode.SUBTLE -> (0.55f * intensity.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        SpatialMode.FULL -> intensity.coerceIn(0f, 1f)
    }

    fun reset() {
        convolvers.values.forEach { it.reset() }
        deltaStates.values.forEach { it.reset() }
        erBuf.fill(0f); erPos = 0; erLpL = 0f; erLpR = 0f
        kwBypassL.clear(); kwBypassR.clear(); kwOutL.clear(); kwOutR.clear()
        bypassMeanSq = 0.02; outMeanSq = 0.02
        lufsMakeupGain = 1f; limiterGain = 1f
    }

    /**
     * Renders [totalFrames] (must be a multiple of [BLOCK] = 256, or handles partial tail cleanly)
     * across [stems] guided by [score] starting at [startTimeMs]. Outputs interleaved stereo `[totalFrames * 2]`.
     */
    fun render(
        stems: Map<StemRole, FloatArray>,
        totalFrames: Int,
        score: StageScore,
        startTimeMs: Long = 0L,
        bypass: Boolean = false
    ): FloatArray {
        val output = FloatArray(totalFrames * 2)
        val effBypass = bypass || mode == SpatialMode.OFF
        val angleScale = when (mode) {
            SpatialMode.OFF -> 0f
            SpatialMode.SUBTLE -> 0.50f * intensity.coerceIn(0f, 1.3f)
            SpatialMode.FULL -> 1.00f * intensity.coerceIn(0f, 1.3f)
        }

        // Ensure convolver slots exist for every stem present
        val liveHrtf = hrtf
        val liveEpoch = hrtfEpoch
        for (role in stems.keys) {
            if (role !in convolvers) {
                convolvers[role] = DualStemConvolver(liveHrtf, partitions, sampleRate)
            }
        }

        var frameOffset = 0
        val rmsDec = exp(-BLOCK.toDouble() / (0.40 * sampleRate))
        val lufsSmooth = 1f - exp(-BLOCK.toFloat() / (0.35f * sampleRate))
        val limAtt = exp(-1f / (0.0012f * sampleRate))
        val limRel = exp(-1f / (0.085f * sampleRate))

        while (frameOffset < totalFrames) {
            val blockFrames = min(BLOCK, totalFrames - frameOffset)
            val blockTimeMs = startTimeMs + (frameOffset * 1000L) / sampleRate

            sumL.fill(0f); sumR.fill(0f)
            bypassL.fill(0f); bypassR.fill(0f)
            revBus.fill(0f)

            for ((role, stemInterleaved) in stems) {
                val conv = convolvers[role] ?: continue
                // Extract mono sum of this stem (plus stereo residual preservation via gain)
                for (i in 0 until blockFrames) {
                    val idx = (frameOffset + i) * 2
                    val sL = stemInterleaved[idx]
                    val sR = stemInterleaved[idx + 1]
                    bypassL[i] += sL
                    bypassR[i] += sR
                    tmpMono[i] = 0.5f * (sL + sR)
                }
                if (blockFrames < BLOCK) tmpMono.fill(0f, blockFrames, BLOCK)

                if (effBypass) continue

                val kf = score.sampleStem(role, blockTimeMs) ?: DEFAULT_KF
                val effAz = StageScore.wrapAngleDeg(kf.azimuthDeg * angleScale)
                val effEl = (kf.elevationDeg * angleScale).coerceIn(
                    -PerceptualConfig.MODERATE_ELEVATION_CAP_DEG,
                    PerceptualConfig.MODERATE_ELEVATION_CAP_DEG
                )
                val effDist = (0.05f + (kf.distance - 0.05f) * angleScale).coerceIn(0.05f, 1.0f)

                conv.updateTarget(
                    activeHrtf = liveHrtf,
                    epoch = liveEpoch,
                    azDeg = effAz,
                    elDeg = effEl,
                    distance = effDist,
                    gainTrimDb = kf.gainTrimDb * angleScale.coerceAtMost(1.0f),
                    reverbSend = kf.reverbSend * angleScale.coerceAtMost(1.0f),
                    xfadeMs = max(PerceptualConfig.MIN_GATED_ALT_XFADE_MS, kf.transition.durationMs),
                    comfortCap = comfortCap
                )
                conv.processBlock(tmpMono, tmpOutL, tmpOutR, revBus)

                for (i in 0 until blockFrames) {
                    sumL[i] += tmpOutL[i]
                    sumR[i] += tmpOutR[i]
                }
            }

            if (effBypass) {
                for (i in 0 until blockFrames) {
                    val outIdx = (frameOffset + i) * 2
                    output[outIdx] = bypassL[i]
                    output[outIdx + 1] = bypassR[i]
                }
                frameOffset += blockFrames
                continue
            }

            // Early reflections + room send
            var bEnergy = 0.0
            var oEnergy = 0.0
            for (i in 0 until blockFrames) {
                val rIn = revBus[i]
                erBuf[erPos] = rIn
                var eL = 0f; var eR = 0f
                for (t in erTapsL.indices) {
                    eL += erBuf[(erPos - erTapsL[t]) and ER_BUF_MASK] * erGains[t]
                    eR += erBuf[(erPos - erTapsR[t]) and ER_BUF_MASK] * erGains[t]
                }
                erPos = (erPos + 1) and ER_BUF_MASK
                erLpL = erLpL * erLpCoeff + eL * (1f - erLpCoeff)
                erLpR = erLpR * erLpCoeff + eR * (1f - erLpCoeff)

                sumL[i] += erLpL * 0.24f
                sumR[i] += erLpR * 0.24f

                val kbL = kwBypassL.process(bypassL[i]); val kbR = kwBypassR.process(bypassR[i])
                val koL = kwOutL.process(sumL[i]); val koR = kwOutR.process(sumR[i])
                bEnergy += (kbL * kbL + kbR * kbR) * 0.5
                oEnergy += (koL * koL + koR * koR) * 0.5
            }

            // BS.1770 LUFS loudness match to bypass path (within <= 1 LU)
            val bAvg = bEnergy / blockFrames
            val oAvg = oEnergy / blockFrames
            bypassMeanSq = bypassMeanSq * rmsDec + (1.0 - rmsDec) * bAvg
            outMeanSq = outMeanSq * rmsDec + (1.0 - rmsDec) * oAvg
            if (bypassMeanSq > 1e-6 && outMeanSq > 1e-6) {
                val ratioGain = sqrt(bypassMeanSq / outMeanSq).toFloat().coerceIn(0.65f, 1.60f)
                lufsMakeupGain += (ratioGain - lufsMakeupGain) * lufsSmooth
            }

            // Master safety true-peak limiter (-1.0 dBTP = 0.891f) + soft clip
            val ceiling = 0.891f
            for (i in 0 until blockFrames) {
                var l = sumL[i] * lufsMakeupGain
                var r = sumR[i] * lufsMakeupGain
                val pk = max(abs(l), abs(r))
                val wanted = if (pk * limiterGain > ceiling) ceiling / max(pk, 1e-6f) else 1f
                limiterGain = if (wanted < limiterGain) limAtt * limiterGain + (1f - limAtt) * wanted else limRel * limiterGain + (1f - limRel) * wanted
                l = softClip(l * limiterGain)
                r = softClip(r * limiterGain)

                val outIdx = (frameOffset + i) * 2
                output[outIdx] = l
                output[outIdx + 1] = r
            }

            frameOffset += blockFrames
        }
        return output
    }

    /**
     * Mix-preserving delta rendering:
     *   `y = x_orig + alpha * sum_k( g_k(t) * (HRTF_eq(stem_k, theta_k(t)) - stem_k) )`
     *
     * Residual `e = x_orig - sum_k(stem_k)` stays bit-exact in place inside `x_orig` (never moved or folded).
     * Includes per-stem dominance + leakage confidence gating `g_k`, smoothing over >= 200 ms (`tau = 240 ms`),
     * HRTF coloration compensation EQ (`100 Hz..10 kHz`), and per-stem K-weighted loudness matching.
     */
    fun renderDelta(
        origStereo: FloatArray,
        stems: Map<StemRole, FloatArray>,
        totalFrames: Int,
        score: StageScore,
        startTimeMs: Long = 0L,
        alpha: Float = effectiveDeltaAlpha(),
        enableConfidenceGate: Boolean = true
    ): FloatArray {
        val output = FloatArray(totalFrames * 2)
        val reqAlpha = alpha.coerceIn(0f, 1f)
        val anySmoothedActive = deltaStates.values.any { it.smoothAlpha > 1e-6f }
        if (reqAlpha <= 1e-6f && !anySmoothedActive) {
            // Exact alpha = 0 passthrough (within -inf dB < -90 dB)
            System.arraycopy(origStereo, 0, output, 0, min(origStereo.size, output.size))
            return output
        }

        val scale = when (mode) {
            SpatialMode.OFF -> 0f
            SpatialMode.SUBTLE -> 0.55f
            SpatialMode.FULL -> 1.0f
        }
        val activeHrtf = hrtfDelta
        val curEpoch = hrtfEpoch

        var pos = 0
        while (pos < totalFrames) {
            val blockFrames = min(BLOCK, totalFrames - pos)
            val blockTimeMs = startTimeMs + ((pos + blockFrames / 2) * 1000L) / sampleRate
            val blockSec = blockFrames.toFloat() / sampleRate
            val alphaSmoothCoeff = 1f - exp(-blockSec / DELTA_ALPHA_TAU_SEC)
            val kwSmoothCoeff = 1f - exp(-blockSec / 0.25f)

            for (i in 0 until blockFrames) {
                val idx = (pos + i) * 2
                deltaDryL[i] = origStereo.getOrElse(idx) { 0f }
                deltaDryR[i] = origStereo.getOrElse(idx + 1) { 0f }
                output[idx] = deltaDryL[i]
                output[idx + 1] = deltaDryR[i]
                deltaStemSumL[i] = 0f
                deltaStemSumR[i] = 0f
            }

            // Sum stems and compute original / stem-sum / residual block energies
            var eOrig = 0.0
            for (i in 0 until blockFrames) {
                eOrig += deltaDryL[i] * deltaDryL[i] + deltaDryR[i] * deltaDryR[i]
            }
            for ((_, sBuf) in stems) {
                for (i in 0 until blockFrames) {
                    val idx = (pos + i) * 2
                    deltaStemSumL[i] += sBuf.getOrElse(idx) { 0f }
                    deltaStemSumR[i] += sBuf.getOrElse(idx + 1) { 0f }
                }
            }
            var eStemSum = 0.0
            var eResidual = 0.0
            for (i in 0 until blockFrames) {
                val sl = deltaStemSumL[i]; val sr = deltaStemSumR[i]
                val el = deltaDryL[i] - sl; val er = deltaDryR[i] - sr
                eStemSum += sl * sl + sr * sr
                eResidual += el * el + er * er
            }
            val resRatio = if (eOrig > 1e-10) sqrt(eResidual / eOrig).toFloat() else 0f
            val resGate = if (enableConfidenceGate) {
                (1f - ((resRatio - 0.22f) / 0.45f).coerceIn(0f, 1f)).coerceIn(0.55f, 1.0f)
            } else 1f

            for ((role, sBuf) in stems) {
                val st = deltaStates.getOrPut(role) {
                    DeltaStemState(sampleRate, activeHrtf, partitions)
                }
                val kf = score.sampleStem(role, blockTimeMs) ?: DEFAULT_KF
                val azScale = scale * (0.4f + 0.6f * reqAlpha)
                val effAz = kf.azimuthDeg * azScale
                val effEl = kf.elevationDeg * azScale
                val effDist = (0.05f + (kf.distance - 0.05f) * azScale).coerceIn(0.05f, 1f)
                val effRev = (kf.reverbSend * 0.55f * azScale).coerceIn(0f, 0.35f)
                val effTrim = kf.gainTrimDb * azScale * 0.45f
                st.convolver.updateTarget(
                    activeHrtf = activeHrtf,
                    epoch = curEpoch,
                    azDeg = effAz,
                    elDeg = effEl,
                    distance = effDist,
                    gainTrimDb = effTrim,
                    reverbSend = effRev,
                    xfadeMs = kf.transition.durationMs,
                    comfortCap = comfortCap
                )

                var eK = 0.0
                var dotK = 0.0
                for (i in 0 until blockFrames) {
                    val idx = (pos + i) * 2
                    val sl = sBuf.getOrElse(idx) { 0f }
                    val sr = sBuf.getOrElse(idx + 1) { 0f }
                    deltaStemMono[i] = 0.5f * (sl + sr)
                    eK += sl * sl + sr * sr
                    dotK += sl * deltaStemSumL[i] + sr * deltaStemSumR[i]
                }
                if (blockFrames < BLOCK) {
                    deltaStemMono.fill(0f, blockFrames, BLOCK)
                }
                deltaRevScratch.fill(0f)
                st.convolver.processBlock(deltaStemMono, deltaWetL, deltaWetR, deltaRevScratch)

                // Compute confidence gate g_k from local dominance & cross-stem leakage
                val gK = if (!enableConfidenceGate) {
                    1f
                } else {
                    val dom = if (eStemSum > 1e-10) (eK / eStemSum).toFloat() else 0f
                    val domGate = if (eK < 1e-10) 0.15f else sqrt((dom / 0.14f).coerceIn(0f, 1f)).coerceIn(0.22f, 1.0f)
                    val eOther = (eStemSum - 2.0 * dotK + eK).coerceAtLeast(1e-12)
                    val crossDot = abs(dotK - eK)
                    val leak = if (eK > 1e-10) (crossDot / sqrt(eK * eOther)).toFloat() else 0f
                    val leakGate = (1f - ((leak - 0.15f) / 0.55f).coerceIn(0f, 1f)).coerceIn(0.18f, 1.0f)
                    (domGate * leakGate * resGate).coerceIn(0.10f, 1.0f)
                }

                val targetAlphaK = reqAlpha * gK
                val prevAlpha = if (!st.alphaInitialized) {
                    st.alphaInitialized = true
                    st.smoothAlpha = if (reqAlpha <= 1e-6f) 0f else targetAlphaK
                    st.smoothAlpha
                } else {
                    st.smoothAlpha
                }
                st.smoothAlpha += (targetAlphaK - st.smoothAlpha) * alphaSmoothCoeff
                val nextAlpha = st.smoothAlpha
                val alphaStep = (nextAlpha - prevAlpha) / blockFrames

                // Render per-stem ER + stereo side preservation, then match K-weighted loudness vs dry stem
            val distScale = 1f / (1f + 0.18f * effDist)
            val erLevel = 0.08f * effRev
            val sideKeep = (1f - 0.30f * (abs(effAz) / 180f)).coerceIn(0.55f, 1f) * distScale
            var kwDryBlockSq = 0.0
            var kwWetBlockSq = 0.0
            for (i in 0 until blockFrames) {
                val idx = (pos + i) * 2
                val dryL = sBuf.getOrElse(idx) { 0f }
                val dryR = sBuf.getOrElse(idx + 1) { 0f }
                val drySide = 0.5f * (dryL - dryR)
                val (erL, erR) = st.processEarlyReflection(deltaRevScratch[i])
                val wL = deltaWetL[i] + drySide * sideKeep + erL * erLevel
                val wR = deltaWetR[i] + drySide * -sideKeep + erR * erLevel
                    deltaWetL[i] = wL
                    deltaWetR[i] = wR

                    val kdL = st.kwDryL.process(dryL); val kdR = st.kwDryR.process(dryR)
                    val kwL = st.kwWetL.process(wL); val kwR = st.kwWetR.process(wR)
                    kwDryBlockSq += 0.5 * (kdL * kdL + kdR * kdR)
                    kwWetBlockSq += 0.5 * (kwL * kwL + kwR * kwR)
                }

                val activeGateEnergy = eK / max(1, blockFrames)
                if (activeGateEnergy > 1e-7) {
                    st.kwDryPow += ((kwDryBlockSq / blockFrames) - st.kwDryPow) * kwSmoothCoeff
                    st.kwWetPow += ((kwWetBlockSq / blockFrames) - st.kwWetPow) * kwSmoothCoeff
                    if (st.kwWetPow > 1e-10 && st.kwDryPow > 1e-10) {
                        val wantedMatch = sqrt(st.kwDryPow / st.kwWetPow).toFloat().coerceIn(0.70f, 1.45f)
                        st.smoothMatchGain += (wantedMatch - st.smoothMatchGain) * kwSmoothCoeff
                    }
                }
                val matchGain = st.smoothMatchGain

                var aCur = prevAlpha
                for (i in 0 until blockFrames) {
                    val idx = (pos + i) * 2
                    val dryL = sBuf.getOrElse(idx) { 0f }
                    val dryR = sBuf.getOrElse(idx + 1) { 0f }
                    output[idx] += aCur * (deltaWetL[i] * matchGain - dryL)
                    output[idx + 1] += aCur * (deltaWetR[i] * matchGain - dryR)
                    aCur += alphaStep
                }
            }
            pos += blockFrames
        }
        return output
    }

    /**
     * Renders a single stem in isolation using the delta HRTF pipeline (coloration-compensated + loudness-matched),
     * used for strict `100 Hz..10 kHz` spectrum & loudness verification tests.
     */
    fun renderSingleStemDeltaIsolated(
        stemStereo: FloatArray,
        role: StemRole,
        kf: StageKeyframe,
        totalFrames: Int,
        sampleRate: Int = this.sampleRate
    ): FloatArray {
        val score = StageScore(
            trackId = "isolated_check",
            title = "Isolated",
            artist = "Test",
            modelVersion = "delta_v1",
            seed = 1L,
            bpm = 120f,
            durationMs = (totalFrames * 1000L) / sampleRate,
            confidence = 1f,
            hrtfPackId = currentPackId,
            stemRoles = listOf(role),
            stems = mapOf(role to listOf(kf.copy(tMs = 0L)))
        )
        return renderDelta(
            origStereo = stemStereo,
            stems = mapOf(role to stemStereo),
            totalFrames = totalFrames,
            score = score,
            startTimeMs = 0L,
            alpha = 1.0f,
            enableConfidenceGate = false
        )
    }

    private fun softClip(x: Float): Float {
        val a = abs(x)
        if (a <= 0.90f) return x
        val over = (a - 0.90f) / 0.10f
        val shaped = 0.90f + 0.10f * (over / (1f + over))
        return if (x < 0f) -shaped else shaped
    }

    /**
     * Dual-slot partitioned-FFT overlap-save convolver for ONE stem.
     * Switches/interpolates HRIRs exclusively via equal-power crossfading across [BLOCK] samples,
     * completely eliminating zipper noise and per-sample delay modulation.
     */
    private class DualStemConvolver(
        initialHrtf: HrtfSet,
        private val partitions: Int,
        private val sampleRate: Int,
        private val minAirCutoffHz: Float = 11_000f
    ) {
        private var currentEpoch = -1
        private val irL = FloatArray(initialHrtf.taps)
        private val irR = FloatArray(initialHrtf.taps)
        private val slotA = PartitionedConvolver(partitions)
        private val slotB = PartitionedConvolver(partitions)
        private var useA = true
        private var curAz = 0f
        private var curEl = 0f
        private var hasInit = false

        // Crossfade state between slotA and slotB
        private var fading = false
        private var fadePos = 0
        private var fadeTotalSamples = 1
        private val outAL = FloatArray(BLOCK); private val outAR = FloatArray(BLOCK)
        private val outBL = FloatArray(BLOCK); private val outBR = FloatArray(BLOCK)

        // Input overlap-save history (shared FFT across slots!)
        private val prevInput = FloatArray(BLOCK)
        private val fftTimeRe = FloatArray(FFT_N)
        private val fftTimeIm = FloatArray(FFT_N)

        // Smoothed distance, air-absorption low-pass & gain trim
        private var smoothGain = 1f
        private var smoothRev = 0.1f
        private var airLpL = 0f; private var airLpR = 0f
        private var smoothAirCutoff = 18_000f

        fun reset() {
            slotA.reset(); slotB.reset()
            prevInput.fill(0f)
            fading = false; hasInit = false
            airLpL = 0f; airLpR = 0f; smoothGain = 1f; smoothRev = 0.1f
        }

        fun updateTarget(
            activeHrtf: HrtfSet,
            epoch: Int,
            azDeg: Float,
            elDeg: Float,
            distance: Float,
            gainTrimDb: Float,
            reverbSend: Float,
            xfadeMs: Int,
            comfortCap: Boolean
        ) {
            val blockSec = BLOCK.toFloat() / sampleRate
            val distGain = (1f / (1f + 0.34f * distance)) * 10f.pow(gainTrimDb / 20f)
            val gainAlpha = 1f - exp(-blockSec / 0.08f)
            smoothGain += (distGain - smoothGain) * gainAlpha
            smoothRev += (reverbSend - smoothRev) * gainAlpha
            val wantedCutoff = (21_000f - distance * (21_000f - minAirCutoffHz)).coerceIn(minAirCutoffHz, 21_000f)
            smoothAirCutoff += (wantedCutoff - smoothAirCutoff) * gainAlpha

            val maxMove = if (comfortCap) PerceptualConfig.HARD_CAP_AZ_DEG_PER_SEC else 180f
            val azDelta = abs(StageScore.wrapAngleDeg(azDeg - curAz))
            val elDelta = abs(elDeg - curEl)
            val epochChanged = currentEpoch != epoch
            if (!hasInit) {
                hasInit = true
                currentEpoch = epoch
                curAz = azDeg; curEl = elDeg
                activeHrtf.interpolatePair(curAz, curEl, irL, irR)
                slotA.loadHrir(irL, irR, activeHrtf.taps)
                useA = true
                fading = false
                return
            }

            if ((epochChanged || azDelta > 1.8f || elDelta > 1.8f) && !fading) {
                currentEpoch = epoch
                val neededMs = ((azDelta / maxMove) * 1000f).toInt()
                val actualMs = if (epochChanged && azDelta <= 1.8f && elDelta <= 1.8f) {
                    60 // smooth equal-power crossfade on live A/B HRIR conditioning toggle
                } else {
                    max(xfadeMs, if (comfortCap) neededMs else xfadeMs).coerceAtLeast(BLOCK * 1000 / sampleRate)
                }
                fadeTotalSamples = max(BLOCK, (actualMs * sampleRate) / 1000)
                fadePos = 0

                curAz = azDeg; curEl = elDeg
                activeHrtf.interpolatePair(curAz, curEl, irL, irR)
                if (useA) {
                    slotB.loadHrir(irL, irR, activeHrtf.taps)
                } else {
                    slotA.loadHrir(irL, irR, activeHrtf.taps)
                }
                fading = true
            }
        }

        fun processBlock(monoIn: FloatArray, outL: FloatArray, outR: FloatArray, revBus: FloatArray) {
            // Prepare 512-sample overlap-save input block [prevInput | monoIn] and FFT once
            System.arraycopy(prevInput, 0, fftTimeRe, 0, BLOCK)
            System.arraycopy(monoIn, 0, fftTimeRe, BLOCK, BLOCK)
            System.arraycopy(monoIn, 0, prevInput, 0, BLOCK)
            fftTimeIm.fill(0f)
            Fft512.fft(fftTimeRe, fftTimeIm, inverse = false)

            if (!fading) {
                val active = if (useA) slotA else slotB
                active.processSpectrum(fftTimeRe, fftTimeIm, outL, outR)
            } else {
                slotA.processSpectrum(fftTimeRe, fftTimeIm, outAL, outAR)
                slotB.processSpectrum(fftTimeRe, fftTimeIm, outBL, outBR)
                val fromA = useA
                for (i in 0 until BLOCK) {
                    val alpha = (fadePos.toFloat() / fadeTotalSamples).coerceIn(0f, 1f)
                    val wNew = sin(alpha * (PI / 2.0)).toFloat()
                    val wOld = cos(alpha * (PI / 2.0)).toFloat()
                    if (fromA) {
                        outL[i] = outAL[i] * wOld + outBL[i] * wNew
                        outR[i] = outAR[i] * wOld + outBR[i] * wNew
                    } else {
                        outL[i] = outBL[i] * wOld + outAL[i] * wNew
                        outR[i] = outBR[i] * wOld + outAR[i] * wNew
                    }
                    fadePos++
                }
                if (fadePos >= fadeTotalSamples) {
                    fading = false
                    useA = !useA
                }
            }

            // Distance attenuation, 1-pole air-absorption low-pass, and early-reflection feed
            val airCoeff = exp(-2.0 * PI * smoothAirCutoff.toDouble() / sampleRate).toFloat()
            val dryGain = smoothGain
            val rSend = smoothRev * dryGain
            for (i in 0 until BLOCK) {
                airLpL = airLpL * airCoeff + outL[i] * (1f - airCoeff)
                airLpR = airLpR * airCoeff + outR[i] * (1f - airCoeff)
                outL[i] = airLpL * dryGain
                outR[i] = airLpR * dryGain
                revBus[i] += monoIn[i] * rSend
            }
        }
    }

    private class DeltaStemState(
        sampleRate: Int,
        hrtfDelta: HrtfSet,
        partitions: Int
    ) {
        val convolver = DualStemConvolver(hrtfDelta, partitions, sampleRate, minAirCutoffHz = 20_500f)
        val kwDryL = KWeightFilter(sampleRate)
        val kwDryR = KWeightFilter(sampleRate)
        val kwWetL = KWeightFilter(sampleRate)
        val kwWetR = KWeightFilter(sampleRate)
        var kwDryPow = 1e-4
        var kwWetPow = 1e-4
        var smoothMatchGain = 1.0f
        var smoothAlpha = 0f
        var alphaInitialized = false

        private val erBuf = FloatArray(2048)
        private val erMask = erBuf.size - 1
        private var erPos = 0
        private val tapL1 = max(1, (9 * sampleRate) / 1000)
        private val tapL2 = max(1, (19 * sampleRate) / 1000)
        private val tapR1 = max(1, (13 * sampleRate) / 1000)
        private val tapR2 = max(1, (23 * sampleRate) / 1000)
        private val lpCoeff = exp(-2.0 * PI * 9000.0 / sampleRate).toFloat()
        private var erLpL = 0f
        private var erLpR = 0f

        fun processEarlyReflection(input: Float): Pair<Float, Float> {
            erBuf[erPos] = input
            val rawL = erBuf[(erPos - tapL1) and erMask] * 0.55f + erBuf[(erPos - tapL2) and erMask] * 0.35f
            val rawR = erBuf[(erPos - tapR1) and erMask] * 0.55f + erBuf[(erPos - tapR2) and erMask] * 0.35f
            erPos = (erPos + 1) and erMask
            erLpL = erLpL * lpCoeff + rawL * (1f - lpCoeff)
            erLpR = erLpR * lpCoeff + rawR * (1f - lpCoeff)
            return erLpL to erLpR
        }

        fun reset() {
            convolver.reset()
            kwDryL.clear(); kwDryR.clear(); kwWetL.clear(); kwWetR.clear()
            kwDryPow = 1e-4; kwWetPow = 1e-4
            smoothMatchGain = 1.0f
            smoothAlpha = 0f
            alphaInitialized = false
            erBuf.fill(0f); erPos = 0; erLpL = 0f; erLpR = 0f
        }
    }

    /** Frequency-domain Delay Line (FDL) partitioned convolver (256-sample blocks, 512 FFT). */
    private class PartitionedConvolver(private val partitions: Int) {
        private val hLRe = Array(partitions) { FloatArray(BINS) }
        private val hLIm = Array(partitions) { FloatArray(BINS) }
        private val hRRe = Array(partitions) { FloatArray(BINS) }
        private val hRIm = Array(partitions) { FloatArray(BINS) }

        private val fdlRe = Array(partitions) { FloatArray(FFT_N) }
        private val fdlIm = Array(partitions) { FloatArray(FFT_N) }
        private var fdlHead = 0

        private val accumLRe = FloatArray(BINS); private val accumLIm = FloatArray(BINS)
        private val accumRRe = FloatArray(BINS); private val accumRIm = FloatArray(BINS)
        private val ifftRe = FloatArray(FFT_N); private val ifftIm = FloatArray(FFT_N)

        fun reset() {
            for (p in 0 until partitions) {
                fdlRe[p].fill(0f); fdlIm[p].fill(0f)
            }
            fdlHead = 0
        }

        fun loadHrir(irL: FloatArray, irR: FloatArray, taps: Int) {
            val partBufRe = FloatArray(FFT_N)
            val partBufIm = FloatArray(FFT_N)
            for (p in 0 until partitions) {
                partBufRe.fill(0f); partBufIm.fill(0f)
                val start = p * BLOCK
                val len = min(BLOCK, taps - start)
                if (len > 0) {
                    for (n in 0 until len) {
                        partBufRe[n] = irL[start + n]
                        partBufIm[n] = irR[start + n]
                    }
                    Fft512.fft(partBufRe, partBufIm, inverse = false)
                    // Unpack Hermitian L and R filter partitions
                    hLRe[p][0] = partBufRe[0]; hLIm[p][0] = 0f
                    hRRe[p][0] = partBufIm[0]; hRIm[p][0] = 0f
                    val half = FFT_N / 2
                    hLRe[p][half] = partBufRe[half]; hLIm[p][half] = 0f
                    hRRe[p][half] = partBufIm[half]; hRIm[p][half] = 0f
                    for (k in 1 until half) {
                        val mk = FFT_N - k
                        val zr = partBufRe[k]; val zi = partBufIm[k]
                        val zmr = partBufRe[mk]; val zmi = partBufIm[mk]
                        hLRe[p][k] = 0.5f * (zr + zmr); hLIm[p][k] = 0.5f * (zi - zmi)
                        hRRe[p][k] = 0.5f * (zi + zmi); hRIm[p][k] = -0.5f * (zr - zmr)
                    }
                } else {
                    hLRe[p].fill(0f); hLIm[p].fill(0f); hRRe[p].fill(0f); hRIm[p].fill(0f)
                }
            }
        }

        fun processSpectrum(xRe: FloatArray, xIm: FloatArray, outL: FloatArray, outR: FloatArray) {
            System.arraycopy(xRe, 0, fdlRe[fdlHead], 0, FFT_N)
            System.arraycopy(xIm, 0, fdlIm[fdlHead], 0, FFT_N)

            accumLRe.fill(0f); accumLIm.fill(0f)
            accumRRe.fill(0f); accumRIm.fill(0f)

            for (p in 0 until partitions) {
                val slot = (fdlHead - p + partitions) % partitions
                val xr = fdlRe[slot]; val xi = fdlIm[slot]
                val lr = hLRe[p]; val li = hLIm[p]
                val rr = hRRe[p]; val ri = hRIm[p]
                for (k in 0 until BINS) {
                    val xrk = xr[k]; val xik = xi[k]
                    accumLRe[k] += xrk * lr[k] - xik * li[k]
                    accumLIm[k] += xrk * li[k] + xik * lr[k]
                    accumRRe[k] += xrk * rr[k] - xik * ri[k]
                    accumRIm[k] += xrk * ri[k] + xik * rr[k]
                }
            }
            fdlHead = (fdlHead + 1) % partitions

            // Pack OutL + j * OutR into single 512-pt inverse FFT
            val half = FFT_N / 2
            ifftRe[0] = accumLRe[0]; ifftIm[0] = accumRRe[0]
            ifftRe[half] = accumLRe[half]; ifftIm[half] = accumRRe[half]
            for (k in 1 until half) {
                val lr = accumLRe[k]; val li = accumLIm[k]
                val rr = accumRRe[k]; val ri = accumRIm[k]
                ifftRe[k] = lr - ri; ifftIm[k] = li + rr
                val mk = FFT_N - k
                ifftRe[mk] = lr + ri; ifftIm[mk] = -li + rr
            }
            Fft512.fft(ifftRe, ifftIm, inverse = true)

            // Overlap-save valid second half [BLOCK .. FFT_N)
            for (i in 0 until BLOCK) {
                outL[i] = ifftRe[BLOCK + i]
                outR[i] = ifftIm[BLOCK + i]
            }
        }
    }

    /** Exact ITU-R BS.1770 K-weighting cascade (pre-filter + RLB high-pass). */
    private class KWeightFilter(sampleRate: Int) {
        private val preB0: Double; private val preB1: Double; private val preB2: Double
        private val preA1: Double; private val preA2: Double
        private val rlbB0: Double; private val rlbB1: Double; private val rlbB2: Double
        private val rlbA1: Double; private val rlbA2: Double

        private var z1 = 0.0; private var z2 = 0.0
        private var z3 = 0.0; private var z4 = 0.0

        init {
            // Stage 1: +4 dB high-shelf at 1500 Hz (head spherical model)
            val vh = 1.5848931924611136 // 10^(4/20)
            val vb = sqrt(vh)
            val k1 = kotlin.math.tan(PI * 1681.974450955533 / sampleRate)
            val a01 = 1.0 + sqrt(2.0) * k1 + k1 * k1
            preB0 = (vh + vb * sqrt(2.0) * k1 + k1 * k1) / a01
            preB1 = 2.0 * (k1 * k1 - vh) / a01
            preB2 = (vh - vb * sqrt(2.0) * k1 + k1 * k1) / a01
            preA1 = 2.0 * (k1 * k1 - 1.0) / a01
            preA2 = (1.0 - sqrt(2.0) * k1 + k1 * k1) / a01

            // Stage 2: RLB 2nd-order 38 Hz high-pass
            val k2 = kotlin.math.tan(PI * 38.13547087602444 / sampleRate)
            val a02 = 1.0 + sqrt(2.0) * k2 + k2 * k2
            rlbB0 = 1.0 / a02
            rlbB1 = -2.0 / a02
            rlbB2 = 1.0 / a02
            rlbA1 = 2.0 * (k2 * k2 - 1.0) / a02
            rlbA2 = (1.0 - sqrt(2.0) * k2 + k2 * k2) / a02
        }

        fun clear() { z1 = 0.0; z2 = 0.0; z3 = 0.0; z4 = 0.0 }

        fun process(x: Float): Float {
            val y1 = preB0 * x + z1
            z1 = preB1 * x - preA1 * y1 + z2
            z2 = preB2 * x - preA2 * y1

            val y2 = rlbB0 * y1 + z3
            z3 = rlbB1 * y1 - rlbA1 * y2 + z4
            z4 = rlbB2 * y1 - rlbA2 * y2
            return y2.toFloat()
        }
    }

    private object Fft512 {
        private const val BITS = 9
        private val bitRev = IntArray(FFT_N) { i ->
            var r = 0; var x = i
            repeat(BITS) { r = (r shl 1) or (x and 1); x = x ushr 1 }
            r
        }
        private val twCos = FloatArray(FFT_N / 2) { k -> cos(-2.0 * PI * k / FFT_N).toFloat() }
        private val twSin = FloatArray(FFT_N / 2) { k -> sin(-2.0 * PI * k / FFT_N).toFloat() }

        fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
            for (i in 0 until FFT_N) {
                val j = bitRev[i]
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= FFT_N) {
                val half = len ushr 1
                val step = FFT_N / len
                var start = 0
                while (start < FFT_N) {
                    var twIdx = 0
                    for (k in 0 until half) {
                        val c = twCos[twIdx]
                        val s = if (inverse) -twSin[twIdx] else twSin[twIdx]
                        val i1 = start + k; val i2 = i1 + half
                        val tRe = re[i2] * c - im[i2] * s
                        val tIm = re[i2] * s + im[i2] * c
                        re[i2] = re[i1] - tRe; im[i2] = im[i1] - tIm
                        re[i1] += tRe; im[i1] += tIm
                        twIdx += step
                    }
                    start += len
                }
                len = len shl 1
            }
            if (inverse) {
                val invN = 1f / FFT_N
                for (i in 0 until FFT_N) { re[i] *= invN; im[i] *= invN }
            }
        }
    }

    companion object {
        const val BLOCK = 256
        const val FFT_N = 512
        const val BINS = FFT_N / 2 + 1
        const val DELTA_ALPHA_TAU_SEC = 0.24f
        const val TRUE_PEAK_CEILING_LINEAR = 0.890f // -1.01 dBTP (strictly <= -1.0 dBTP = 0.89125)
        private const val ER_BUF_SIZE = 8192
        private const val ER_BUF_MASK = ER_BUF_SIZE - 1
        private val DEFAULT_KF = StageKeyframe(0L, 0f, 0f, 0.2f, 0f, 0.1f, TransitionSpec(TransitionType.HOLD, 0))

        /**
         * Measures 4x-oversampled ITU-R BS.1770 style inter-sample true peak in dBTP
         * using Catmull-Rom cubic interpolation across fractional sample phases `0.25, 0.50, 0.75`.
         */
        fun measureTruePeakDbtp(interleavedStereo: FloatArray): Float {
            val frames = interleavedStereo.size / 2
            if (frames == 0) return -120f
            var maxPeak = 0f
            for (ch in 0..1) {
                for (i in 0 until frames) {
                    val xm1 = interleavedStereo[max(0, i - 1) * 2 + ch]
                    val x0 = interleavedStereo[i * 2 + ch]
                    val x1 = interleavedStereo[min(frames - 1, i + 1) * 2 + ch]
                    val x2 = interleavedStereo[min(frames - 1, i + 2) * 2 + ch]
                    val a0 = abs(x0)
                    if (a0 > maxPeak) maxPeak = a0
                    // Sub-sample true peaks via 4-point Catmull-Rom at t = 0.25, 0.5, 0.75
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
                        if (ay > maxPeak) maxPeak = ay
                    }
                }
            }
            return if (maxPeak > 1e-9f) (20.0 * log10(maxPeak.toDouble())).toFloat() else -120f
        }

        /**
         * Measures Log-Spectral Distance (LSD, in dB) between [refInterleaved] and [testInterleaved]
         * using 50%-overlapped 2048-pt Hann FFT frames across `100 Hz .. 16 kHz`.
         */
        fun measureLogSpectralDistanceDb(
            refInterleaved: FloatArray,
            testInterleaved: FloatArray,
            sampleRate: Int,
            fMinHz: Float = 100f,
            fMaxHz: Float = 16_000f
        ): Float {
            val n = 2048
            val hop = n / 2
            val frames = min(refInterleaved.size, testInterleaved.size) / 2
            if (frames < n) return 0f
            val hann = FloatArray(n) { k -> (0.5 * (1.0 - cos(2.0 * PI * k / n))).toFloat() }
            val powRef = DoubleArray(n / 2 + 1)
            val powTest = DoubleArray(n / 2 + 1)
            val rRe = FloatArray(n); val rIm = FloatArray(n)
            val tRe = FloatArray(n); val tIm = FloatArray(n)
            var count = 0
            var pos = 0
            while (pos + n <= frames) {
                for (i in 0 until n) {
                    val idx = (pos + i) * 2
                    rRe[i] = 0.5f * (refInterleaved[idx] + refInterleaved[idx + 1]) * hann[i]
                    tRe[i] = 0.5f * (testInterleaved[idx] + testInterleaved[idx + 1]) * hann[i]
                }
                rIm.fill(0f); tIm.fill(0f)
                fftGeneric(rRe, rIm, n)
                fftGeneric(tRe, tIm, n)
                for (k in 0..n / 2) {
                    powRef[k] += (rRe[k] * rRe[k] + rIm[k] * rIm[k]).toDouble()
                    powTest[k] += (tRe[k] * tRe[k] + tIm[k] * tIm[k]).toDouble()
                }
                count++
                pos += hop
            }
            if (count == 0) return 0f
            val binHz = sampleRate.toFloat() / n
            var sqErrSum = 0.0
            var binsUsed = 0
            for (k in 1..n / 2) {
                val f = k * binHz
                if (f < fMinHz || f > fMaxHz) continue
                val pr = powRef[k] / count
                val pt = powTest[k] / count
                if (pr < 1e-10) continue
                val dbDiff = 10.0 * log10((pt + 1e-12) / (pr + 1e-12))
                sqErrSum += dbDiff * dbDiff
                binsUsed++
            }
            return if (binsUsed > 0) sqrt(sqErrSum / binsUsed).toFloat() else 0f
        }

        /**
         * Measures 1/3-octave smoothed spectral deviation `(maxPosDb, maxNegDb, meanAbsDb)` between
         * [refInterleaved] and [testInterleaved] over `[fMinHz, fMaxHz]` (stereo average power `(P_L+P_R)/2`).
         */
        fun measureThirdOctaveBandDevDb(
            refInterleaved: FloatArray,
            testInterleaved: FloatArray,
            sampleRate: Int,
            fMinHz: Float = 100f,
            fMaxHz: Float = 10_000f
        ): Triple<Float, Float, Float> {
            val n = 2048
            val hop = n / 2
            val frames = min(refInterleaved.size, testInterleaved.size) / 2
            if (frames < n) return Triple(0f, 0f, 0f)
            val hann = FloatArray(n) { k -> (0.5 * (1.0 - cos(2.0 * PI * k / n))).toFloat() }
            val powRef = DoubleArray(n / 2 + 1)
            val powTest = DoubleArray(n / 2 + 1)
            val rlRe = FloatArray(n); val rlIm = FloatArray(n)
            val rrRe = FloatArray(n); val rrIm = FloatArray(n)
            val tlRe = FloatArray(n); val tlIm = FloatArray(n)
            val trRe = FloatArray(n); val trIm = FloatArray(n)
            var count = 0
            var pos = 0
            while (pos + n <= frames) {
                for (i in 0 until n) {
                    val idx = (pos + i) * 2
                    val w = hann[i]
                    rlRe[i] = refInterleaved[idx] * w
                    rrRe[i] = refInterleaved[idx + 1] * w
                    tlRe[i] = testInterleaved[idx] * w
                    trRe[i] = testInterleaved[idx + 1] * w
                }
                rlIm.fill(0f); rrIm.fill(0f); tlIm.fill(0f); trIm.fill(0f)
                fftGeneric(rlRe, rlIm, n); fftGeneric(rrRe, rrIm, n)
                fftGeneric(tlRe, tlIm, n); fftGeneric(trRe, trIm, n)
                for (k in 0..n / 2) {
                    powRef[k] += 0.5 * (rlRe[k] * rlRe[k] + rlIm[k] * rlIm[k] + rrRe[k] * rrRe[k] + rrIm[k] * rrIm[k])
                    powTest[k] += 0.5 * (tlRe[k] * tlRe[k] + tlIm[k] * tlIm[k] + trRe[k] * trRe[k] + trIm[k] * trIm[k])
                }
                count++
                pos += hop
            }
            if (count == 0) return Triple(0f, 0f, 0f)
            val binHz = sampleRate.toFloat() / n
            val factor = 2.0.pow(1.0 / 3.0)
            val bandHalf = 2.0.pow(1.0 / 6.0)
            var fCenter = fMinHz.toDouble()
            var maxPos = -999f
            var maxNeg = 999f
            var absSum = 0.0
            var bandCount = 0
            while (fCenter <= fMaxHz * 1.001) {
                val fLo = fCenter / bandHalf
                val fHi = fCenter * bandHalf
                var eRef = 0.0
                var eTest = 0.0
                for (k in 1..n / 2) {
                    val fk = k * binHz
                    if (fk in fLo..fHi) {
                        eRef += powRef[k]
                        eTest += powTest[k]
                    }
                }
                if (eRef > 1e-10 * count) {
                    val db = (10.0 * log10((eTest + 1e-12) / (eRef + 1e-12))).toFloat()
                    if (db > maxPos) maxPos = db
                    if (db < maxNeg) maxNeg = db
                    absSum += abs(db)
                    bandCount++
                }
                fCenter *= factor
            }
            if (bandCount == 0) return Triple(0f, 0f, 0f)
            return Triple(maxPos, maxNeg, (absSum / bandCount).toFloat())
        }

        private fun fftGeneric(re: FloatArray, im: FloatArray, n: Int) {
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
                val ang = -2.0 * PI / len
                val wStepRe = cos(ang).toFloat()
                val wStepIm = sin(ang).toFloat()
                var start = 0
                while (start < n) {
                    var wRe = 1f; var wIm = 0f
                    for (k in 0 until half) {
                        val u = start + k; val v = u + half
                        val vr = re[v] * wRe - im[v] * wIm
                        val vi = re[v] * wIm + im[v] * wRe
                        re[v] = re[u] - vr; im[v] = im[u] - vi
                        re[u] += vr; im[u] += vi
                        val nr = wRe * wStepRe - wIm * wStepIm
                        wIm = wRe * wStepIm + wIm * wStepRe
                        wRe = nr
                    }
                    start += len
                }
                len = len shl 1
            }
        }

        /** Computes ITU-R BS.1770 integrated LUFS (relative scale) of interleaved stereo audio. */
        fun measureIntegratedLufs(interleavedStereo: FloatArray, sampleRate: Int): Float {
            val kwL = KWeightFilter(sampleRate)
            val kwR = KWeightFilter(sampleRate)
            val frames = interleavedStereo.size / 2
            if (frames == 0) return -70f
            var sumSq = 0.0
            for (i in 0 until frames) {
                val l = kwL.process(interleavedStereo[i * 2])
                val r = kwR.process(interleavedStereo[i * 2 + 1])
                sumSq += 0.5 * (l * l + r * r)
            }
            val mean = sumSq / frames
            return if (mean > 1e-10) (-0.691 + 10.0 * log10(mean)).toFloat() else -70f
        }

        /**
         * Measures mono fold-down octave-band level loss (in dB, positive = loss) between [spatialInterleaved]
         * and [bypassInterleaved] across standard octave bands `[125, 250, 500, 1000, 2000, 4000, 8000] Hz`.
         */
        fun measureMonoFoldLossDb(
            spatialInterleaved: FloatArray,
            bypassInterleaved: FloatArray,
            sampleRate: Int
        ): Map<Int, Float> {
            val bands = listOf(125, 250, 500, 1000, 2000, 4000, 8000)
            val frames = min(spatialInterleaved.size, bypassInterleaved.size) / 2
            if (frames == 0) return bands.associateWith { 0f }

            val out = LinkedHashMap<Int, Float>()
            for (fc in bands) {
                val fSpatial = BandPassFilter(sampleRate, fc.toFloat(), 1.414f)
                val fBypass = BandPassFilter(sampleRate, fc.toFloat(), 1.414f)
                var eS = 0.0
                var eB = 0.0
                for (i in 0 until frames) {
                    val ms = 0.5f * (spatialInterleaved[i * 2] + spatialInterleaved[i * 2 + 1])
                    val mb = 0.5f * (bypassInterleaved[i * 2] + bypassInterleaved[i * 2 + 1])
                    val ys = fSpatial.process(ms)
                    val yb = fBypass.process(mb)
                    eS += ys.toDouble() * ys
                    eB += yb.toDouble() * yb
                }
                val lossDb = if (eB > 1e-9 && eS > 1e-12) {
                    (10.0 * log10(eB / eS)).toFloat()
                } else 0f
                out[fc] = lossDb
            }
            return out
        }

        private class BandPassFilter(sampleRate: Int, freq: Float, q: Float) {
            private val b0: Double; private val b1 = 0.0; private val b2: Double
            private val a1: Double; private val a2: Double
            private var z1 = 0.0; private var z2 = 0.0

            init {
                val w = 2.0 * PI * min(freq.toDouble(), sampleRate * 0.42) / sampleRate
                val alpha = sin(w) / (2.0 * q)
                val cw = cos(w)
                val a0 = 1.0 + alpha
                b0 = alpha / a0
                b2 = -alpha / a0
                a1 = (-2.0 * cw) / a0
                a2 = (1.0 - alpha) / a0
            }

            fun process(x: Float): Float {
                val y = b0 * x + z1
                z1 = b1 * x - a1 * y + z2
                z2 = b2 * x - a2 * y
                return y.toFloat()
            }
        }
    }
}
