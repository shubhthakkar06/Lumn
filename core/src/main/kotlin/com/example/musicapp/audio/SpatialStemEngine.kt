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

/** Live 3D spherical position, dynamic intensity boost, and energy telemetry for one stem. */
data class StemSpatialState(
    val id: String,
    val label: String,
    /** Horizontal angle in degrees: 0 = front, +90 = right, -90 = left, +/-180 = rear. */
    val azimuthDeg: Float,
    /** Vertical angle in degrees: +65 = overhead/top, 0 = ear-level, -55 = lower/bottom. */
    val elevationDeg: Float,
    /** Radial distance in room: 0.05 = intimate front, 1.0 = far edge. */
    val distance: Float,
    /** Normalized instantaneous stem energy 0..1. */
    val energy: Float,
    /** Dynamic intensity gain multiplier decided for this moment (e.g. >1 on beat peak drops). */
    val intensityGain: Float = 1.0f
)

/** Live 3D soundstage telemetry for the UI radar. */
data class SpatialStageSnapshot(
    val active: Boolean = false,
    /** Dynamic musical intensity 0..1 (quiet verse vs peak chorus/drop). */
    val peakIntensity: Float = 0f,
    /** Current dynamic director state label (e.g. "Intimate", "CHORUS 2", "Peak Drop"). */
    val stageMood: String = "Balanced",
    val stems: List<StemSpatialState> = DEFAULT_STEMS,
    val usingCachedStems: Boolean = false,
    val movingStemCount: Int = 0,
    val movingBudgetMax: Int = 2,
    val crossfadeProgress: Float = 0f,
    val confidence: Float = 0f,
    val lowConfidenceReason: String? = null,
    val latencyReport: String = ""
) {
    companion object {
        val DEFAULT_STEMS = listOf(
            StemSpatialState("vocal", "Vocals", 0f, 6f, 0.14f, 0f, 1f),
            StemSpatialState("instA", "Inst A", -52f, 22f, 0.44f, 0f, 1f),
            StemSpatialState("instB", "Inst B", 54f, -18f, 0.48f, 0f, 1f),
            StemSpatialState("drums", "Drums", -115f, 34f, 0.42f, 0f, 1f),
            StemSpatialState("bass", "Bass", 0f, -18f, 0.08f, 0f, 1f)
        )
    }
}

/**
 * Song-adaptive STFT lookahead 5-stem separator and comfortable 3D spherical spatializer.
 *
 * Key design principles:
 *  1. **Zero-Fatigue Headphone Comfort**: Frequency-weighted ITD (<= 0.34 ms rolled off gently above
 *     1.6 kHz) eliminates interaural pressure/suction. Angular speeds are velocity-clamped, and stems
 *     rest calmly in place rather than endlessly sweeping L <-> R.
 *  2. **Dynamic Song-Unique Director**: Every song builds its own acoustic fingerprint (track seed +
 *     spectral centroid + harmonic/percussive ratio + stereo spread) and picks non-colliding 3D entry
 *     zones dynamically—there is no fixed "drums = right" rule.
 *  3. **Full 3D Space (Left, Right, Front, Back, Top, Bottom)**: Spherical HRTF applies Blauert pinna
 *     overhead resonances (+el) vs chest/floor warmth (-el), ILD head shadow, and distance absorption.
 *  4. **Musical Peak & Beat Intelligence**: Tracks short/phrase/long energy envelopes to detect build-ups
 *     and chorus drops, dynamically boosting drum punch and opening/tightening the 3D soundstage at peaks.
 */
class SpatialStemEngine(sampleRate: Int) {
    var sampleRate: Int = sampleRate.coerceAtLeast(8000)
        private set

    private val anaWin = FloatArray(N)
    private val synWin = FloatArray(N)

    private val winInL = FloatArray(N)
    private val winInR = FloatArray(N)
    private val hopInL = FloatArray(HOP)
    private val hopInR = FloatArray(HOP)
    private val olaL = FloatArray(N)
    private val olaR = FloatArray(N)
    private val olaRev = FloatArray(N)
    private val fifoL = FloatArray(HOP)
    private val fifoR = FloatArray(HOP)
    private val fifoRev = FloatArray(HOP)
    private var inFill = 0
    private var fifoIdx = HOP

    private val ringLRe = Array(FRAMES) { FloatArray(BINS) }
    private val ringLIm = Array(FRAMES) { FloatArray(BINS) }
    private val ringRRe = Array(FRAMES) { FloatArray(BINS) }
    private val ringRIm = Array(FRAMES) { FloatArray(BINS) }
    private val ringMag = Array(FRAMES) { FloatArray(BINS) }
    private var ringWrite = 0
    private var framesSeen = 0

    private val workFftRe = FloatArray(N)
    private val workFftIm = FloatArray(N)
    private val outLRe = FloatArray(BINS)
    private val outLIm = FloatArray(BINS)
    private val outRRe = FloatArray(BINS)
    private val outRIm = FloatArray(BINS)
    private val revRe = FloatArray(BINS)
    private val revIm = FloatArray(BINS)

    private val harmEst = FloatArray(BINS)
    private val percEst = FloatArray(BINS)
    private val rawBass = FloatArray(BINS)
    private val rawDrums = FloatArray(BINS)
    private val rawVocal = FloatArray(BINS)
    private val rawInstA = FloatArray(BINS)
    private val rawInstB = FloatArray(BINS)
    private val smoothVocal = FloatArray(BINS)
    private val smoothDrums = FloatArray(BINS)
    private val smoothInstA = FloatArray(BINS)
    private val smoothInstB = FloatArray(BINS)
    private val medBuf = FloatArray(MED_LEN)

    private val bitRev = IntArray(N)
    private val twCos = FloatArray(N / 2)
    private val twSin = FloatArray(N / 2)
    private val binFreq = FloatArray(BINS)
    private val bassRoll = FloatArray(BINS)
    private val vocalBandRoll = FloatArray(BINS)
    private val combBiasA = FloatArray(BINS)
    private val itdFreqFade = FloatArray(BINS)

    // Song-unique fingerprint state
    @Volatile
    private var externalTrackSeed: Long = 0L
    private var fingerprintReady = false
    private var fpSamples = 0
    private var fpCentroidAccum = 0f
    private var fpHarmRatioAccum = 0f
    private var fpStereoAccum = 0f
    private var songSeedMix = 0x517CC1B727220A95L
    private var sectionCounter = 1L

    // Musical macro dynamics & peak detector
    private var mixFast = 0f
    private var mixPhrase = 0.02f
    private var mixLong = 0.03f
    private var peakIntensity = 0f
    private var stageMood = "Balanced"

    // Per-stem current & target spherical coordinates
    private data class StemRig(
        var az: Float = 0f,
        var el: Float = 0f,
        var dist: Float = 0.2f,
        var targetAz: Float = 0f,
        var targetEl: Float = 0f,
        var targetDist: Float = 0.2f,
        var envFast: Float = 0f,
        var envFloor: Float = 0.01f,
        var silenceSec: Float = 0f,
        var cooldownSec: Float = 0f,
        var intensityGain: Float = 1.0f
    )

    private val vocalRig = StemRig(az = 0f, el = 6f, dist = 0.14f, targetAz = 0f, targetEl = 6f, targetDist = 0.14f)
    private val instARig = StemRig(az = -48f, el = 20f, dist = 0.44f, targetAz = -48f, targetEl = 20f, targetDist = 0.44f)
    private val instBRig = StemRig(az = 52f, el = -16f, dist = 0.48f, targetAz = 52f, targetEl = -16f, targetDist = 0.48f)
    private val drumRig = StemRig(az = -105f, el = 32f, dist = 0.44f, targetAz = -105f, targetEl = 32f, targetDist = 0.44f)
    private var bassEnv = 0f
    private var bassEl = -18f
    private var bassGain = 1.0f

    private var drumSlowEnv = 0.01f
    private var drumHitPulse = 0f
    private var instABrightness = 1400f
    private var instBBrightness = 1800f
    private var drumBrightness = 2200f

    @Volatile
    var telemetryListener: ((SpatialStageSnapshot) -> Unit)? = null
    private var telemetryHopCounter = 0

    init {
        initTables()
        configure(sampleRate)
    }

    /** Seeds stage planning uniquely per track and resets section memory. */
    fun setTrackSeed(trackKey: String) {
        var h = -0x340d631b7bdddcdbL
        for (ch in trackKey) {
            h = h xor ch.code.toLong()
            h *= 0x100000001b3L
        }
        externalTrackSeed = h
        reset()
    }

    private fun initTables() {
        for (n in 0 until N) {
            val w = (0.5 * (1.0 - cos(2.0 * PI * n / N))).toFloat()
            anaWin[n] = w
            synWin[n] = w / 1.5f
        }
        val logN = 11
        for (i in 0 until N) {
            var rev = 0
            var x = i
            for (b in 0 until logN) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }
        for (k in 0 until N / 2) {
            val angle = -2.0 * PI * k / N
            twCos[k] = cos(angle).toFloat()
            twSin[k] = sin(angle).toFloat()
        }
    }

    fun configure(rate: Int) {
        sampleRate = rate.coerceAtLeast(8000)
        for (k in 0 until BINS) {
            val f = k * sampleRate.toFloat() / N
            binFreq[k] = f
            bassRoll[k] = when {
                f <= 115f -> 1f
                f >= 210f -> 0f
                else -> 0.5f * (1f + cos(PI.toFloat() * (f - 115f) / 95f))
            }
            val lo = when {
                f <= 150f -> 0f
                f >= 260f -> 1f
                else -> 0.5f * (1f - cos(PI.toFloat() * (f - 150f) / 110f))
            }
            val hi = when {
                f <= 4300f -> 1f
                f >= 6800f -> 0f
                else -> 0.5f * (1f + cos(PI.toFloat() * (f - 4300f) / 2500f))
            }
            vocalBandRoll[k] = lo * hi
            combBiasA[k] = 0.5f + 0.22f * sin(PI.toFloat() * k / 18f)
            // Roll off raw carrier phase ITD above ~1.4 kHz to avoid comb pressure on headphones
            itdFreqFade[k] = 1f / (1f + (f / 1550f).pow(2f))
        }
        reset()
    }

    fun reset() {
        winInL.fill(0f); winInR.fill(0f)
        hopInL.fill(0f); hopInR.fill(0f)
        olaL.fill(0f); olaR.fill(0f); olaRev.fill(0f)
        fifoL.fill(0f); fifoR.fill(0f); fifoRev.fill(0f)
        inFill = 0
        fifoIdx = HOP
        ringWrite = 0
        framesSeen = 0
        for (f in 0 until FRAMES) {
            ringLRe[f].fill(0f); ringLIm[f].fill(0f)
            ringRRe[f].fill(0f); ringRIm[f].fill(0f)
            ringMag[f].fill(0f)
        }
        smoothVocal.fill(0f); smoothDrums.fill(0f)
        smoothInstA.fill(0.5f); smoothInstB.fill(0.5f)

        fingerprintReady = false
        fpSamples = 0
        fpCentroidAccum = 0f
        fpHarmRatioAccum = 0f
        fpStereoAccum = 0f
        songSeedMix = externalTrackSeed xor 0x6A09E667F3BCC909L
        sectionCounter = 1L

        mixFast = 0f; mixPhrase = 0.02f; mixLong = 0.03f; peakIntensity = 0f
        stageMood = "Balanced"

        // Derive initial resting stage uniquely from externalTrackSeed when known
        applySongLayoutFromSeed(songSeedMix)

        bassEnv = 0f; bassEl = -16f; bassGain = 1.0f
        drumSlowEnv = 0.01f; drumHitPulse = 0f
        telemetryHopCounter = 0
    }

    private fun applySongLayoutFromSeed(seed: Long) {
        val signA = if (((seed ushr 1) and 1L) == 0L) -1f else 1f
        val signD = if (((seed ushr 2) and 1L) == 0L) 1f else -1f
        val elBias = if (((seed ushr 3) and 1L) == 0L) 1f else -1f

        vocalRig.apply {
            az = 0f; el = 6f; dist = 0.14f
            targetAz = 0f; targetEl = 6f; targetDist = 0.14f
            envFast = 0f; envFloor = 0.01f; silenceSec = 0.8f; cooldownSec = 0f; intensityGain = 1f
        }
        val aAz = signA * (42f + ((seed ushr 4) and 31L).toFloat())
        val aEl = elBias * (16f + ((seed ushr 9) and 15L).toFloat())
        instARig.apply {
            az = aAz; el = aEl; dist = 0.44f
            targetAz = aAz; targetEl = aEl; targetDist = 0.44f
            envFast = 0f; envFloor = 0.01f; silenceSec = 0.4f; cooldownSec = 0f; intensityGain = 1f
        }
        val bAz = -signA * (44f + ((seed ushr 13) and 31L).toFloat())
        val bEl = -elBias * (14f + ((seed ushr 18) and 15L).toFloat())
        instBRig.apply {
            az = bAz; el = bEl; dist = 0.48f
            targetAz = bAz; targetEl = bEl; targetDist = 0.48f
            envFast = 0f; envFloor = 0.01f; silenceSec = 0.4f; cooldownSec = 0f; intensityGain = 1f
        }
        val dAz = signD * (88f + ((seed ushr 22) and 31L).toFloat())
        val dEl = if (((seed ushr 27) and 1L) == 0L) 32f else -24f
        drumRig.apply {
            az = dAz; el = dEl; dist = 0.44f
            targetAz = dAz; targetEl = dEl; targetDist = 0.44f
            envFast = 0f; envFloor = 0.01f; silenceSec = 0.2f; cooldownSec = 0f; intensityGain = 1f
        }
    }

    /**
     * Feeds one stereo sample pair and writes back one time-aligned processed sample pair
     * plus a distance-scaled room reverb mono send in [outTriple] (0 = L, 1 = R, 2 = RevSend).
     */
    fun processSample(inL: Float, inR: Float, room3d: Float, outTriple: FloatArray) {
        if (fifoIdx >= HOP) fifoIdx = 0
        val rL = fifoL[fifoIdx]
        val rR = fifoR[fifoIdx]
        val rRev = fifoRev[fifoIdx]
        fifoIdx++

        hopInL[inFill] = inL
        hopInR[inFill] = inR
        inFill++

        if (inFill >= HOP) {
            inFill = 0
            processHop(room3d.coerceIn(0f, 1f))
            fifoIdx = 0
        }

        outTriple[0] = rL
        outTriple[1] = rR
        outTriple[2] = rRev
    }

    private fun processHop(room3d: Float) {
        System.arraycopy(winInL, HOP, winInL, 0, N - HOP)
        System.arraycopy(winInR, HOP, winInR, 0, N - HOP)
        System.arraycopy(hopInL, 0, winInL, N - HOP, HOP)
        System.arraycopy(hopInR, 0, winInR, N - HOP, HOP)

        for (n in 0 until N) {
            val w = anaWin[n]
            workFftRe[n] = winInL[n] * w
            workFftIm[n] = winInR[n] * w
        }
        fft(workFftRe, workFftIm, inverse = false)

        val slotReL = ringLRe[ringWrite]; val slotImL = ringLIm[ringWrite]
        val slotReR = ringRRe[ringWrite]; val slotImR = ringRIm[ringWrite]
        val slotMag = ringMag[ringWrite]

        slotReL[0] = workFftRe[0]; slotImL[0] = 0f
        slotReR[0] = workFftIm[0]; slotImR[0] = 0f
        slotMag[0] = abs(slotReL[0]) + abs(slotReR[0])

        val half = N / 2
        slotReL[half] = workFftRe[half]; slotImL[half] = 0f
        slotReR[half] = workFftIm[half]; slotImR[half] = 0f
        slotMag[half] = abs(slotReL[half]) + abs(slotReR[half])

        for (k in 1 until half) {
            val mk = N - k
            val zrK = workFftRe[k]; val ziK = workFftIm[k]
            val zrMk = workFftRe[mk]; val ziMk = workFftIm[mk]
            val lr = 0.5f * (zrK + zrMk); val li = 0.5f * (ziK - ziMk)
            val rr = 0.5f * (ziK + ziMk); val ri = -0.5f * (zrK - zrMk)
            slotReL[k] = lr; slotImL[k] = li
            slotReR[k] = rr; slotImR[k] = ri
            slotMag[k] = sqrt(lr * lr + li * li + rr * rr + ri * ri)
        }

        ringWrite = (ringWrite + 1) % FRAMES
        framesSeen++

        val cSlot = (ringWrite + FRAMES / 2) % FRAMES
        if (framesSeen < FRAMES) {
            olaToFifo(0f)
            return
        }

        val cReL = ringLRe[cSlot]; val cImL = ringLIm[cSlot]
        val cReR = ringRRe[cSlot]; val cImR = ringRIm[cSlot]
        val cMag = ringMag[cSlot]

        // 1. Pre-processed 2D HPSS separation over 7-frame lookahead spectrogram
        for (k in 0 until BINS) {
            for (t in 0 until FRAMES) medBuf[t] = ringMag[t][k]
            harmEst[k] = fastMedian7(medBuf)

            val kStart = max(0, k - 3)
            val kEnd = min(BINS - 1, k + 3)
            var pIdx = 0
            for (kk in kStart..kEnd) medBuf[pIdx++] = cMag[kk]
            while (pIdx < MED_LEN) medBuf[pIdx++] = cMag[k]
            percEst[k] = fastMedian7(medBuf)
        }

        var sumBassE = 0f; var sumDrumE = 0f; var sumVocalE = 0f
        var sumInstAE = 0f; var sumInstBE = 0f
        var centroidNum = 0f; var centroidDen = 1e-6f
        var sideTotalE = 0f; var midTotalE = 1e-6f
        var aCentNum = 0f; var bCentNum = 0f; var dCentNum = 0f

        for (k in 0 until BINS) {
            val h2 = harmEst[k] * harmEst[k]
            val p2 = percEst[k] * percEst[k]
            val harmWeight = h2 / (h2 + p2 + 1e-8f)
            val percWeight = 1f - harmWeight

            val lr = cReL[k]; val li = cImL[k]
            val rr = cReR[k]; val ri = cImR[k]
            val eL = lr * lr + li * li
            val eR = rr * rr + ri * ri
            val midRe = 0.5f * (lr + rr); val midIm = 0.5f * (li + ri)
            val sideRe = 0.5f * (lr - rr); val sideIm = 0.5f * (li - ri)
            val eM = midRe * midRe + midIm * midIm
            val eS = sideRe * sideRe + sideIm * sideIm

            midTotalE += eM; sideTotalE += eS

            val centerCoh = eM / (eM + 1.35f * eS + 1e-8f)
            val panBias = ((eR - eL) / (eL + eR + 1e-8f)).coerceIn(-1f, 1f)

            val bMask = bassRoll[k] * (0.65f + 0.35f * harmWeight)
            val avail = (1f - bMask).coerceAtLeast(0f)
            val dMask = avail * percWeight
            val remHarm = (avail - dMask).coerceAtLeast(0f)

            val vCore = remHarm * vocalBandRoll[k] * harmWeight * centerCoh.pow(1.35f)
            val afterVocal = (remHarm - vCore).coerceAtLeast(0f)
            val splitRight = (0.5f + 0.48f * panBias + (0.5f - combBiasA[k]) * (1f - abs(panBias))).coerceIn(0.05f, 0.95f)

            rawBass[k] = bMask
            rawDrums[k] = dMask
            rawVocal[k] = vCore
            rawInstA[k] = afterVocal * (1f - splitRight)
            rawInstB[k] = afterVocal * splitRight

            val f = binFreq[k]
            val m = cMag[k]
            centroidNum += f * m; centroidDen += m
        }

        val mAlpha = 0.52f
        for (k in 0 until BINS) {
            val prevK = max(0, k - 1)
            val nextK = min(BINS - 1, k + 1)
            smoothVocal[k] += ((0.2f * rawVocal[prevK] + 0.6f * rawVocal[k] + 0.2f * rawVocal[nextK]) - smoothVocal[k]) * mAlpha
            smoothDrums[k] += ((0.2f * rawDrums[prevK] + 0.6f * rawDrums[k] + 0.2f * rawDrums[nextK]) - smoothDrums[k]) * mAlpha
            smoothInstA[k] += ((0.2f * rawInstA[prevK] + 0.6f * rawInstA[k] + 0.2f * rawInstA[nextK]) - smoothInstA[k]) * mAlpha
            smoothInstB[k] += ((0.2f * rawInstB[prevK] + 0.6f * rawInstB[k] + 0.2f * rawInstB[nextK]) - smoothInstB[k]) * mAlpha

            val mag = cMag[k]
            val f = binFreq[k]
            sumBassE += mag * rawBass[k]
            val dE = mag * smoothDrums[k]
            sumDrumE += dE; dCentNum += f * dE
            sumVocalE += mag * smoothVocal[k]
            val aE = mag * smoothInstA[k]
            sumInstAE += aE; aCentNum += f * aE
            val bE = mag * smoothInstB[k]
            sumInstBE += bE; bCentNum += f * bE
        }

        instABrightness += ((aCentNum / (sumInstAE + 1e-5f)) - instABrightness) * 0.15f
        instBBrightness += ((bCentNum / (sumInstBE + 1e-5f)) - instBBrightness) * 0.15f
        drumBrightness += ((dCentNum / (sumDrumE + 1e-5f)) - drumBrightness) * 0.15f

        val normScale = 1f / (N * 0.08f)
        val sc = centroidNum / centroidDen
        val harmRatio = (sumVocalE + sumInstAE + sumInstBE) / (sumVocalE + sumInstAE + sumInstBE + sumDrumE + 1e-5f)
        val stereoWidthMetric = (sqrt(sideTotalE) / sqrt(midTotalE + 1e-5f)).coerceIn(0f, 1.5f)

        updateDynamicStage(
            vocalLevel = sumVocalE * normScale,
            instALevel = sumInstAE * normScale,
            instBLevel = sumInstBE * normScale,
            drumLevel = sumDrumE * normScale,
            bassLevel = sumBassE * normScale,
            spectralCentroid = sc,
            harmonicRatio = harmRatio,
            stereoSpread = stereoWidthMetric,
            room3d = room3d
        )

        // 2. Frequency-domain spherical HRTF spatialization
        outLRe.fill(0f); outLIm.fill(0f)
        outRRe.fill(0f); outRIm.fill(0f)
        revRe.fill(0f); revIm.fill(0f)

        val effVocAz = vocalRig.az * room3d
        val effVocEl = vocalRig.el * room3d
        val effVocDist = vocalRig.dist * room3d

        val effAAz = instARig.az * room3d
        val effAEl = instARig.el * room3d
        val effADist = instARig.dist * room3d

        val effBAz = instBRig.az * room3d
        val effBEl = instBRig.el * room3d
        val effBDist = instBRig.dist * room3d

        val effDAz = drumRig.az * room3d
        val effDEl = drumRig.el * room3d
        val effDDist = drumRig.dist * room3d

        val effBassGain = 1f + (bassGain - 1f) * room3d
        val effDrumGain = 1f + (drumRig.intensityGain - 1f) * room3d
        val effAGain = 1f + (instARig.intensityGain - 1f) * room3d
        val effBGain = 1f + (instBRig.intensityGain - 1f) * room3d
        val effVocGain = 1f + (vocalRig.intensityGain - 1f) * room3d

        for (k in 0 until BINS) {
            val lr = cReL[k]; val li = cImL[k]
            val rr = cReR[k]; val ri = cImR[k]
            val midRe = 0.5f * (lr + rr); val midIm = 0.5f * (li + ri)

            val mB = rawBass[k]
            val mD = smoothDrums[k]
            val mV = smoothVocal[k]
            val mA = smoothInstA[k]
            val mBi = smoothInstB[k]
            val invW = 1f / (mB + mD + mV + mA + mBi + 1e-7f)
            val f = binFreq[k]

            // Stem 0: Bass (anchored tight front-center, boosted subtly on song drop peaks)
            val bW = mB * invW * effBassGain
            outLRe[k] += lr * bW; outLIm[k] += li * bW
            outRRe[k] += rr * bW; outRIm[k] += ri * bW

            // Stem 2: Vocals
            val vW = mV * invW
            if (vW > 0.0005f) {
                placeSpherical3D(
                    sRe = midRe * vW, sIm = midIm * vW, freq = f,
                    azDeg = effVocAz, elDeg = effVocEl, distance = effVocDist, bin = k,
                    gainScale = effVocGain, revScale = 0.55f
                )
            }

            // Stem 3: Instruments A
            val aW = mA * invW
            if (aW > 0.0005f) {
                placeSpherical3D(
                    sRe = (0.70f * lr + 0.30f * midRe) * aW, sIm = (0.70f * li + 0.30f * midIm) * aW, freq = f,
                    azDeg = effAAz, elDeg = effAEl, distance = effADist, bin = k,
                    gainScale = effAGain, revScale = 0.60f
                )
            }

            // Stem 4: Instruments B
            val bInstW = mBi * invW
            if (bInstW > 0.0005f) {
                placeSpherical3D(
                    sRe = (0.70f * rr + 0.30f * midRe) * bInstW, sIm = (0.70f * ri + 0.30f * midIm) * bInstW, freq = f,
                    azDeg = effBAz, elDeg = effBEl, distance = effBDist, bin = k,
                    gainScale = effBGain, revScale = 0.60f
                )
            }

            // Stem 1: Drums / Percussion (dynamic beat intensity + dynamically decided placement)
            val dW = mD * invW
            if (dW > 0.0005f) {
                placeSpherical3D(
                    sRe = midRe * dW, sIm = midIm * dW, freq = f,
                    azDeg = effDAz, elDeg = effDEl, distance = effDDist, bin = k,
                    gainScale = effDrumGain, revScale = 0.38f
                )
            }
        }

        workFftRe[0] = outLRe[0]; workFftIm[0] = outRRe[0]
        workFftRe[half] = outLRe[half]; workFftIm[half] = outRRe[half]
        for (k in 1 until half) {
            val lRe = outLRe[k]; val lIm = outLIm[k]
            val rRe = outRRe[k]; val rIm = outRIm[k]
            workFftRe[k] = lRe - rIm
            workFftIm[k] = lIm + rRe
            val mk = N - k
            workFftRe[mk] = lRe + rIm
            workFftIm[mk] = -lIm + rRe
        }
        fft(workFftRe, workFftIm, inverse = true)
        for (n in 0 until N) {
            val w = synWin[n]
            olaL[n] += workFftRe[n] * w
            olaR[n] += workFftIm[n] * w
        }

        workFftRe[0] = revRe[0]; workFftIm[0] = 0f
        workFftRe[half] = revRe[half]; workFftIm[half] = 0f
        for (k in 1 until half) {
            val rr = revRe[k]; val ri = revIm[k]
            workFftRe[k] = rr; workFftIm[k] = ri
            workFftRe[N - k] = rr; workFftIm[N - k] = -ri
        }
        fft(workFftRe, workFftIm, inverse = true)
        for (n in 0 until N) olaRev[n] += workFftRe[n] * synWin[n]

        olaToFifo(room3d)
    }

    /**
     * Comfort-first spherical HRTF renderer covering full 3D space:
     *   - Azimuth ([azDeg]): Left (-), Center (0), Right (+), Back (+/-180)
     *   - Elevation ([elDeg]): Top (+65) via Blauert 7.5-9.5 kHz concha resonance vs Bottom (-55) via chest warmth
     *   - Distance ([distance]): Intimate close (0.05) vs spacious hall (1.0)
     */
    private fun placeSpherical3D(
        sRe: Float,
        sIm: Float,
        freq: Float,
        azDeg: Float,
        elDeg: Float,
        distance: Float,
        bin: Int,
        gainScale: Float,
        revScale: Float
    ) {
        val azRad = azDeg * (PI.toFloat() / 180f)
        val elRad = elDeg.coerceIn(-55f, 65f) * (PI.toFloat() / 180f)
        val sinAz = sin(azRad)
        val cosAz = cos(azRad)
        val cosEl = cos(elRad)
        val sinEl = sin(elRad)

        // True 3D spherical lateral coordinate: overhead sources naturally narrow ITD
        val lateral = (sinAz * cosEl).coerceIn(-1f, 1f)
        val frontness = (cosAz * cosEl).coerceIn(-1f, 1f)

        // 1. Comfortable ITD (max 0.34 ms, tapered above 1.5 kHz so headphones never cause ear suction)
        val farDelaySec = 0.00034f * abs(lateral) * itdFreqFade[bin]

        // 2. Smooth ILD head shadow (> 600 Hz)
        val headShadowWeight = ((freq - 550f) / 3400f).coerceIn(0f, 1f)
        val farGain = (1f - abs(lateral) * 0.34f * headShadowWeight).coerceIn(0.60f, 1f)
        val nearGain = 1f + abs(lateral) * 0.11f * headShadowWeight
        val gainL: Float; val gainR: Float
        val phaseL: Float; val phaseR: Float
        if (lateral >= 0f) {
            gainR = nearGain; gainL = farGain
            phaseR = 0f; phaseL = -2f * PI.toFloat() * freq * farDelaySec
        } else {
            gainL = nearGain; gainR = farGain
            phaseL = 0f; phaseR = -2f * PI.toFloat() * freq * farDelaySec
        }

        // 3. Elevation cues (Top vs Bottom) using physiological pinna & torso bands:
        //    - Above (+sinEl): boosts 7.6-9.6 kHz overhead concha cue + airy 12 kHz lift, dips 1.2 kHz
        //    - Below (-sinEl): boosts 240-460 Hz chest bounce warmth, rolls off 7-10 kHz pinna peak
        var elevGain = 1f
        if (sinEl > 0.02f) {
            if (freq in 6400f..11200f) {
                val bell = (1f - abs(freq - 8500f) / 2600f).coerceIn(0f, 1f)
                elevGain *= 1f + 0.34f * sinEl * bell
            } else if (freq in 800f..1650f) {
                val bell = (1f - abs(freq - 1200f) / 450f).coerceIn(0f, 1f)
                elevGain *= 1f - 0.18f * sinEl * bell
            }
        } else if (sinEl < -0.02f) {
            val down = -sinEl
            if (freq in 180f..560f) {
                val bell = (1f - abs(freq - 330f) / 200f).coerceIn(0f, 1f)
                elevGain *= 1f + 0.28f * down * bell
            } else if (freq in 5800f..11000f) {
                val bell = (1f - abs(freq - 8000f) / 3000f).coerceIn(0f, 1f)
                elevGain *= 1f - 0.32f * down * bell
            } else if (freq in 1400f..2400f) {
                val bell = (1f - abs(freq - 1850f) / 500f).coerceIn(0f, 1f)
                elevGain *= 1f - 0.16f * down * bell
            }
        }

        // 4. Gentle front-vs-back cue (soft warm dip behind, close presence in front)
        val backFactor = ((1f - frontness) * 0.5f).coerceIn(0f, 1f)
        val backContour = if (freq in 2200f..4400f) {
            val bell = (1f - abs(freq - 3200f) / 1200f).coerceIn(0f, 1f)
            1f + bell * ((1f - distance) * 0.14f - backFactor * 0.20f)
        } else 1f

        // 5. Distance air absorption + proximity
        val cutoffHz = 20000f - distance.coerceIn(0f, 1f) * 12500f
        val airLoss = if (freq > cutoffHz * 0.68f) {
            (1f / (1f + ((freq - cutoffHz * 0.68f) / cutoffHz).pow(1.4f))).coerceIn(0.42f, 1f)
        } else 1f
        val proxDry = (1f / (1f + 0.38f * distance)) * gainScale * elevGain * backContour * airLoss

        val cL = cos(phaseL); val siL = sin(phaseL)
        val wL = gainL * proxDry
        outLRe[bin] += (sRe * cL - sIm * siL) * wL
        outLIm[bin] += (sRe * siL + sIm * cL) * wL

        val cR = cos(phaseR); val siR = sin(phaseR)
        val wR = gainR * proxDry
        outRRe[bin] += (sRe * cR - sIm * siR) * wR
        outRIm[bin] += (sRe * siR + sIm * cR) * wR

        val revAmt = (0.08f + 0.52f * distance) * revScale
        revRe[bin] += sRe * revAmt
        revIm[bin] += sIm * revAmt
    }

    private fun updateDynamicStage(
        vocalLevel: Float,
        instALevel: Float,
        instBLevel: Float,
        drumLevel: Float,
        bassLevel: Float,
        spectralCentroid: Float,
        harmonicRatio: Float,
        stereoSpread: Float,
        room3d: Float
    ) {
        val dt = HOP.toFloat() / sampleRate
        val totalMix = vocalLevel + instALevel + instBLevel + drumLevel + bassLevel

        // Establish a unique audio-derived stage profile on first 18 active frames if no external trackSeed was set
        if (!fingerprintReady && totalMix > 0.04f) {
            fpSamples++
            fpCentroidAccum += spectralCentroid
            fpHarmRatioAccum += harmonicRatio
            fpStereoAccum += stereoSpread
            if (fpSamples >= 18) {
                fingerprintReady = true
                val avgC = (fpCentroidAccum / fpSamples).toInt() / 80
                val avgH = ((fpHarmRatioAccum / fpSamples) * 100f).toInt()
                val avgS = ((fpStereoAccum / fpSamples) * 100f).toInt()
                songSeedMix = externalTrackSeed xor (avgC.toLong() * 0x9E3779B97F4A7C15UL.toLong()) xor (avgH.toLong() shl 17) xor (avgS.toLong() shl 35)
                applySongLayoutFromSeed(songSeedMix)
            }
        }

        // Macro dynamics & Peak Intensity (quiet verse vs rising build vs chorus drop)
        mixFast += (totalMix - mixFast) * (1f - exp(-dt / 0.22f))
        mixPhrase += (totalMix - mixPhrase) * (1f - exp(-dt / 3.2f))
        mixLong += (totalMix - mixLong) * (1f - exp(-dt / 18f))

        val relPeak = ((mixFast / (mixLong + 0.02f)) - 0.80f) / 0.85f
        val relBuild = ((mixFast - mixPhrase) / (mixPhrase + 0.02f))
        val targetPeak = (relPeak * 0.75f + relBuild.coerceAtLeast(0f) * 0.55f).coerceIn(0f, 1f)
        peakIntensity += (targetPeak - peakIntensity) * (1f - exp(-dt / 0.40f))

        // 1. Drums & Beat Intelligence (boost beat presence dynamically at peaks, no fixed side rule)
        drumRig.envFast += (drumLevel - drumRig.envFast) * (1f - exp(-dt / 0.018f))
        drumSlowEnv += (drumLevel - drumSlowEnv) * (1f - exp(-dt / 0.28f))
        drumHitPulse *= exp(-dt / 0.16f)
        drumRig.cooldownSec = max(0f, drumRig.cooldownSec - dt)

        val drumHit = drumRig.envFast > drumSlowEnv * 1.40f && drumRig.envFast > 0.02f
        if (drumHit) {
            drumHitPulse = 1f
            // Only relocate percussion anchor on a strong section shift or long beat break (>= 4.8s cooldown)
            if (drumRig.cooldownSec <= 0f && (drumRig.silenceSec >= 0.40f || peakIntensity > 0.72f)) {
                drumRig.cooldownSec = 5.2f
                sectionCounter++
                val zone = pickOpen3dZone(
                    stem = "drums",
                    brightnessHz = drumBrightness,
                    otherRigs = listOf(vocalRig, instARig, instBRig),
                    peak = peakIntensity
                )
                drumRig.targetAz = zone.az
                drumRig.targetEl = zone.el
                drumRig.targetDist = zone.dist
            }
            drumRig.silenceSec = 0f
        } else if (drumRig.envFast < 0.016f) {
            drumRig.silenceSec += dt
        }
        // Dynamic drum intensity boost at peaks ("at its peak maybe we inc sound of beats")
        val targetDrumGain = if (peakIntensity > 0.45f) {
            (0.96f + 0.30f * ((peakIntensity - 0.45f) / 0.55f) * (0.45f + 0.55f * drumHitPulse)).coerceIn(0.90f, 1.32f)
        } else {
            (0.90f + 0.12f * peakIntensity).coerceIn(0.88f, 1.05f)
        }
        drumRig.intensityGain += (targetDrumGain - drumRig.intensityGain) * (1f - exp(-dt / 0.18f))

        // Dynamic bass warmth & drop punch
        bassEnv += (bassLevel - bassEnv) * (1f - exp(-dt / 0.06f))
        val targetBassGain = (0.96f + 0.22f * peakIntensity * (0.4f + 0.6f * drumHitPulse)).coerceIn(0.94f, 1.24f)
        bassGain += (targetBassGain - bassGain) * (1f - exp(-dt / 0.20f))

        // 2. Vocal Entry Intelligence (never ping-pongs L<->R mid-verse! Rests peacefully center)
        vocalRig.envFast += (vocalLevel - vocalRig.envFast) * (1f - exp(-dt / 0.035f))
        vocalRig.envFloor += (vocalLevel - vocalRig.envFloor) * (1f - exp(-dt / 1.1f))
        vocalRig.cooldownSec = max(0f, vocalRig.cooldownSec - dt)

        val vocalThresh = max(0.016f, vocalRig.envFloor * 1.8f)
        if (vocalRig.envFast < vocalThresh) {
            vocalRig.silenceSec += dt
            // If vocals pause for a noticeable break (>= 0.65s), stage next gentle entry silently while silent!
            if (vocalRig.silenceSec >= 0.65f && vocalRig.cooldownSec <= 0f) {
                sectionCounter++
                val entryZone = pickOpen3dZone(
                    stem = "vocal",
                    brightnessHz = 1800f,
                    otherRigs = listOf(instARig, instBRig, drumRig),
                    peak = peakIntensity
                )
                // Keep vocal start angles gentle (max +/-72 deg) & comfortable elevation so transition never hurts ears
                vocalRig.targetAz = entryZone.az.coerceIn(-72f, 72f)
                vocalRig.targetEl = entryZone.el.coerceIn(-12f, 26f)
                vocalRig.targetDist = 0.56f
            }
        } else {
            if (vocalRig.silenceSec >= 0.65f && vocalRig.cooldownSec <= 0f) {
                // Phrase just entered from chosen open angle: now glide calmly home to front-center!
                vocalRig.cooldownSec = 9.0f
                vocalRig.targetAz = 0f
                vocalRig.targetEl = 6f
                vocalRig.targetDist = 0.12f
            } else if (vocalRig.cooldownSec < 5.5f) {
                // Settle comfortably front center when continuously singing
                vocalRig.targetAz = 0f
                vocalRig.targetEl = 6f
                vocalRig.targetDist = if (peakIntensity > 0.68f) 0.09f else 0.14f
            }
            vocalRig.silenceSec = 0f
        }
        vocalRig.intensityGain = 1.0f + 0.06f * peakIntensity

        // 3. Instruments A & B Entry/Section Director (can come from Top, Bottom, Left, Right, Front, Back)
        updateInstrumentRig(instARig, instALevel, "instA", instABrightness, listOf(vocalRig, instBRig, drumRig), dt)
        updateInstrumentRig(instBRig, instBLevel, "instB", instBBrightness, listOf(vocalRig, instARig, drumRig), dt)

        // 4. Velocity-clamped comfortable movement (zero whipping or ear-hurting speeds!)
        moveStemSmoothly(vocalRig, dt, maxDegPerSec = 16f, tau = 1.45f)
        moveStemSmoothly(instARig, dt, maxDegPerSec = 24f, tau = 1.15f)
        moveStemSmoothly(instBRig, dt, maxDegPerSec = 24f, tau = 1.15f)
        moveStemSmoothly(drumRig, dt, maxDegPerSec = 22f, tau = 1.05f)

        stageMood = when {
            peakIntensity >= 0.72f -> "Peak Drop · +Beat"
            relBuild >= 0.18f && peakIntensity >= 0.40f -> "Building"
            peakIntensity < 0.25f -> "Intimate"
            abs(instARig.az - instARig.targetAz) > 8f || abs(instBRig.az - instBRig.targetAz) > 8f -> "Dynamic Entry"
            else -> "Balanced Stage"
        }

        telemetryHopCounter++
        if (telemetryHopCounter >= 6) {
            telemetryHopCounter = 0
            telemetryListener?.invoke(
                SpatialStageSnapshot(
                    active = true,
                    peakIntensity = peakIntensity,
                    stageMood = stageMood,
                    stems = listOf(
                        StemSpatialState("vocal", "Vocals", vocalRig.az * room3d, vocalRig.el * room3d, vocalRig.dist * room3d, (vocalRig.envFast * 3.5f).coerceIn(0f, 1f), vocalRig.intensityGain),
                        StemSpatialState("instA", "Inst A", instARig.az * room3d, instARig.el * room3d, instARig.dist * room3d, (instARig.envFast * 4.5f).coerceIn(0f, 1f), instARig.intensityGain),
                        StemSpatialState("instB", "Inst B", instBRig.az * room3d, instBRig.el * room3d, instBRig.dist * room3d, (instBRig.envFast * 4.5f).coerceIn(0f, 1f), instBRig.intensityGain),
                        StemSpatialState("drums", "Drums", drumRig.az * room3d, drumRig.el * room3d, drumRig.dist * room3d, (drumRig.envFast * 4.5f).coerceIn(0f, 1f), drumRig.intensityGain),
                        StemSpatialState("bass", "Bass", 0f, bassEl * room3d, 0.08f, (bassEnv * 4f).coerceIn(0f, 1f), bassGain)
                    )
                )
            )
        }
    }

    private fun updateInstrumentRig(
        rig: StemRig,
        level: Float,
        stemId: String,
        brightnessHz: Float,
        others: List<StemRig>,
        dt: Float
    ) {
        rig.envFast += (level - rig.envFast) * (1f - exp(-dt / 0.045f))
        rig.envFloor += (level - rig.envFloor) * (1f - exp(-dt / 1.4f))
        rig.cooldownSec = max(0f, rig.cooldownSec - dt)

        val thresh = max(0.015f, rig.envFloor * 1.75f)
        if (rig.envFast < thresh) {
            rig.silenceSec += dt
        } else {
            val newEntry = rig.silenceSec >= 0.45f
            val peakShift = peakIntensity > 0.72f && rig.cooldownSec <= 0f
            if ((newEntry || peakShift) && rig.cooldownSec <= 0f) {
                rig.cooldownSec = if (peakIntensity > 0.65f) 4.8f else 7.5f
                sectionCounter++
                val zone = pickOpen3dZone(
                    stem = stemId,
                    brightnessHz = brightnessHz,
                    otherRigs = others,
                    peak = peakIntensity
                )
                rig.targetAz = zone.az
                rig.targetEl = zone.el
                rig.targetDist = zone.dist
            }
            rig.silenceSec = 0f
        }
        // Subtle calm contrast against vocal intensity
        val wantedGain = if (vocalRig.envFast > rig.envFast * 1.3f && peakIntensity < 0.65f) 0.94f else 1.0f + 0.08f * peakIntensity
        rig.intensityGain += (wantedGain - rig.intensityGain) * (1f - exp(-dt / 0.25f))
    }

    private data class Zone3D(val az: Float, val el: Float, val dist: Float)

    /**
     * Evaluates candidate positions across the full 3D sphere (top, bottom, left, right, front, back)
     * and picks the optimal entry/resting point using anti-collision spacing, stem brightness cues
     * (bright -> overhead, warm -> lower/wide), and song-unique hash variance.
     */
    private fun pickOpen3dZone(
        stem: String,
        brightnessHz: Float,
        otherRigs: List<StemRig>,
        peak: Float
    ): Zone3D {
        // Candidate spherical points spanning Top, Bottom, Left, Right, Front-Side, Back-Side
        val candidates = when (stem) {
            "vocal" -> listOf(
                Zone3D(-58f, 18f, 0.56f),
                Zone3D(58f, 18f, 0.56f),
                Zone3D(-42f, -8f, 0.50f),
                Zone3D(42f, -8f, 0.50f),
                Zone3D(0f, 38f, 0.52f)
            )
            "drums" -> listOf(
                Zone3D(-115f, 36f, 0.46f),  // top rear-left
                Zone3D(115f, 36f, 0.46f),   // top rear-right
                Zone3D(0f, 56f, 0.42f),     // overhead center canopy
                Zone3D(-82f, -28f, 0.38f),  // lower left pocket
                Zone3D(82f, -28f, 0.38f),   // lower right pocket
                Zone3D(150f, 12f, 0.54f),   // deep rear
                Zone3D(-38f, -34f, 0.34f),  // close bottom-left
                Zone3D(38f, -34f, 0.34f)    // close bottom-right
            )
            else -> listOf(
                Zone3D(-64f, 44f, 0.42f),   // top-left
                Zone3D(64f, 44f, 0.42f),    // top-right
                Zone3D(-72f, -34f, 0.46f),  // bottom-left
                Zone3D(72f, -34f, 0.46f),   // bottom-right
                Zone3D(-128f, 24f, 0.64f),  // upper back-left
                Zone3D(128f, 24f, 0.64f),   // upper back-right
                Zone3D(-42f, 8f, 0.28f),    // intimate front-left
                Zone3D(42f, 8f, 0.28f),     // intimate front-right
                Zone3D(0f, 58f, 0.48f),     // directly above
                Zone3D(145f, -22f, 0.66f)   // lower back
            )
        }

        val normBright = ((brightnessHz - 700f) / 2600f).coerceIn(0f, 1f)
        val mixHash = songSeedMix xor (sectionCounter * 0x9E3779B97F4A7C15UL.toLong()) xor stem.hashCode().toLong()

        var best = candidates.first()
        var bestScore = Float.NEGATIVE_INFINITY

        for ((idx, cand) in candidates.withIndex()) {
            // 1. Anti-collision score: maximize angular distance in 3D space from all other stems
            var minSep = 999f
            for (other in otherRigs) {
                val dAz = abs(wrapAngleDeg(cand.az - other.az))
                val dEl = abs(cand.el - other.el) * 1.4f
                val sep = sqrt(dAz * dAz + dEl * dEl)
                if (sep < minSep) minSep = sep
            }
            val spacingScore = (minSep / 180f).coerceAtMost(1.2f)

            // 2. Brightness-to-Elevation match (bright cymbals/arps prefer Top +el; warm chords prefer Bottom -el)
            val candElNorm = (cand.el / 55f).coerceIn(-1f, 1f)
            val desiredEl = (normBright * 2f - 1f) * 0.85f
            val elevMatch = 1f - abs(candElNorm - desiredEl) * 0.5f

            // 3. Peak tightness: at chorus/peak drops, favor closer more immediate placements
            val proxMatch = if (peak > 0.6f) (1f - cand.dist) * 0.45f else cand.dist * 0.20f

            // 4. Deterministic-for-this-song unique tie breaker so every track picks its own sequence
            val h = ((mixHash xor (idx.toLong() * 0x517CC1B727220A95L)) ushr 8) and 0xFFL
            val songBias = (h.toFloat() / 255f) * 0.55f

            val score = spacingScore * 1.15f + elevMatch * 0.65f + proxMatch + songBias
            if (score > bestScore) {
                bestScore = score
                best = cand
            }
        }
        return best
    }

    private fun moveStemSmoothly(rig: StemRig, dt: Float, maxDegPerSec: Float, tau: Float) {
        val alpha = 1f - exp(-dt / tau)
        val maxStep = maxDegPerSec * dt

        val rawAzDelta = wrapAngleDeg(rig.targetAz - rig.az) * alpha
        rig.az = wrapAngleDeg(rig.az + rawAzDelta.coerceIn(-maxStep, maxStep))

        val rawElDelta = (rig.targetEl - rig.el) * alpha
        rig.el = (rig.el + rawElDelta.coerceIn(-maxStep, maxStep)).coerceIn(-55f, 65f)

        rig.dist = (rig.dist + (rig.targetDist - rig.dist) * alpha).coerceIn(0.05f, 1.0f)
    }

    private fun olaToFifo(room3d: Float) {
        for (i in 0 until HOP) {
            val l = olaL[i]
            val r = olaR[i]
            fifoL[i] = if (l.isFinite()) l else 0f
            fifoR[i] = if (r.isFinite()) r else 0f
            fifoRev[i] = if (olaRev[i].isFinite()) olaRev[i] * room3d else 0f
        }
        System.arraycopy(olaL, HOP, olaL, 0, N - HOP); olaL.fill(0f, N - HOP, N)
        System.arraycopy(olaR, HOP, olaR, 0, N - HOP); olaR.fill(0f, N - HOP, N)
        System.arraycopy(olaRev, HOP, olaRev, 0, N - HOP); olaRev.fill(0f, N - HOP, N)
    }

    private fun fastMedian7(v: FloatArray): Float {
        for (i in 1 until MED_LEN) {
            val key = v[i]
            var j = i - 1
            while (j >= 0 && v[j] > key) {
                v[j + 1] = v[j]
                j--
            }
            v[j + 1] = key
        }
        return v[3]
    }

    private fun wrapAngleDeg(deg: Float): Float {
        var a = deg % 360f
        if (a > 180f) a -= 360f
        if (a < -180f) a += 360f
        return a
    }

    private fun fft(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until N) {
            val j = bitRev[i]
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= N) {
            val half = len ushr 1
            val step = N / len
            var start = 0
            while (start < N) {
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
            val invN = 1f / N
            for (i in 0 until N) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    companion object {
        const val N = 2048
        const val BINS = N / 2 + 1
        const val HOP = 512
        const val FRAMES = 7
        const val MED_LEN = 7
    }
}
