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

/** Live 3D position and energy telemetry for one separated audio stem. */
data class StemSpatialState(
    val id: String,
    val label: String,
    /** Horizontal angle in degrees: 0 = front center, +90 = right, +135 = back right, 180 = rear, -135 = back left. */
    val azimuthDeg: Float,
    /** Radial distance in room: 0.05 = right in front of you, 1.0 = far back corner. */
    val distance: Float,
    /** Normalized instantaneous stem activity 0..1. */
    val energy: Float
)

/** Snapshot of all 5 separated stems in the 3D room, safe for UI radar visualization. */
data class SpatialStageSnapshot(
    val active: Boolean = false,
    val stems: List<StemSpatialState> = DEFAULT_STEMS
) {
    companion object {
        val DEFAULT_STEMS = listOf(
            StemSpatialState("vocal", "Vocals", 0f, 0.15f, 0f),
            StemSpatialState("instA", "Guitar / Synth L", -50f, 0.45f, 0f),
            StemSpatialState("instB", "Keys / Strings R", 50f, 0.45f, 0f),
            StemSpatialState("drums", "Drums", 135f, 0.55f, 0f),
            StemSpatialState("bass", "Bass", 0f, 0.08f, 0f)
        )
    }
}

/**
 * Lookahead STFT 5-stem source separator and dynamic 3D trajectory engine.
 *
 * Pipeline (running on a sliding 7-frame lookahead window, N = 2048, hop = 512):
 *  1. Forward packed complex FFT computes both L and R spectra simultaneously.
 *  2. 2D Harmonic-Percussive Separation (time-axis median across 7 lookahead frames vs
 *     frequency-axis median across adjacent bins) + Mid/Side panning coherence splits every
 *     time-frequency bin into 5 energy-conserving stems:
 *       - Bass (< 160 Hz foundation, locked center)
 *       - Drums / Percussion (vertical percussive transients)
 *       - Lead Vocals (center-coherent harmonic formants 185 Hz - 5.2 kHz)
 *       - Instruments A (left-biased harmonic voices / guitars / synths)
 *       - Instruments B (right-biased harmonic voices / keys / strings)
 *  3. Dynamic phrase-onset trajectory engine:
 *       - Each detected vocal line/phrase spawns at an alternating rear corner (e.g. +132 deg back-right)
 *         far back in the room and glides smoothly forward right up to intimate front-center (0 deg).
 *       - Instrument phrases weave along complementary sweeping 3D arcs and step gently outward as
 *         vocals step close, while percussion steps along a beat-synced rear/side halo.
 *  4. Full psychoacoustic frequency-domain HRTF per stem:
 *       - Exact linear-phase ITD (Woodworth spherical head model, up to ~0.66 ms)
 *       - Frequency-dependent ILD head shadow above 1.1 kHz
 *       - Front-vs-back Blauert pinna notch (~7.8 kHz + 3.2 kHz back attenuation)
 *       - Distance attenuation, air absorption low-pass, and distance-weighted reverb send.
 *  5. Single packed inverse complex FFT reconstructs L, R, and a stem-distance reverb feed cleanly.
 */
class SpatialStemEngine(sampleRate: Int) {
    var sampleRate: Int = sampleRate.coerceAtLeast(8000)
        private set

    // FFT configuration (power of 2)
    private val anaWin = FloatArray(N)
    private val synWin = FloatArray(N)

    // Sliding input buffer & OLA output accumulator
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
    private var fifoIdx = HOP // empty until first hop produces HOP output samples

    // 7-frame STFT lookahead ring buffer for 2D HPSS separation (3 past + center + 3 future)
    private val ringLRe = Array(FRAMES) { FloatArray(BINS) }
    private val ringLIm = Array(FRAMES) { FloatArray(BINS) }
    private val ringRRe = Array(FRAMES) { FloatArray(BINS) }
    private val ringRIm = Array(FRAMES) { FloatArray(BINS) }
    private val ringMag = Array(FRAMES) { FloatArray(BINS) }
    private var ringWrite = 0
    private var framesSeen = 0

    // Smoothed soft masks & per-bin scratch arrays (zero per-frame heap allocation)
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

    // Precomputed static bin frequency tables & bit reversal
    private val bitRev = IntArray(N)
    private val twCos = FloatArray(N / 2)
    private val twSin = FloatArray(N / 2)
    private val binFreq = FloatArray(BINS)
    private val bassRoll = FloatArray(BINS)
    private val vocalBandRoll = FloatArray(BINS)
    private val combBiasA = FloatArray(BINS)

    // Phrase-onset & 3D trajectory state for each stem
    private var vocalEnvFast = 0f
    private var vocalEnvFloor = 0.01f
    private var vocalPeakRecent = 0.02f
    private var vocalSilenceSec = 1f
    private var vocalPhraseAgeSec = 0f
    private var vocalLineIdx = 0
    private var vocalStartAz = 132f
    private var vocalStartDist = 0.88f
    private var vocalAz = 0f
    private var vocalDist = 0.15f

    private var instAEnv = 0f
    private var instBEnv = 0f
    private var instSilenceSec = 1f
    private var instPhraseAgeSec = 0f
    private var instArcIdx = 0
    private var instAAz = -55f
    private var instADist = 0.45f
    private var instBAz = 55f
    private var instBDist = 0.45f

    private var drumEnvFast = 0f
    private var drumEnvSlow = 0.01f
    private var drumCooldownSec = 0f
    private var drumStep = 0
    private var drumAz = 120f
    private var drumDist = 0.50f

    private var bassEnergy = 0f
    private var globalOrbitPhase = 0.0

    // Lock-free telemetry published for the UI radar
    @Volatile
    var telemetryListener: ((SpatialStageSnapshot) -> Unit)? = null
    private var telemetryHopCounter = 0

    init {
        initTables()
        configure(sampleRate)
    }

    private fun initTables() {
        for (n in 0 until N) {
            val w = (0.5 * (1.0 - cos(2.0 * PI * n / N))).toFloat()
            anaWin[n] = w
            // Exact 75% OLA normalization (4-hop Hann^2 sum = 1.5)
            synWin[n] = w / 1.5f
        }
        val logN = 11 // 2^11 = 2048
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
            // Sub/Bass smooth crossover 110 Hz -> 205 Hz
            bassRoll[k] = when {
                f <= 110f -> 1f
                f >= 205f -> 0f
                else -> {
                    val t = (f - 110f) / 95f
                    0.5f * (1f + cos(PI.toFloat() * t))
                }
            }
            // Lead vocal core formant band 175 Hz .. 5400 Hz
            val lo = when {
                f <= 145f -> 0f
                f >= 260f -> 1f
                else -> {
                    val t = (f - 145f) / 115f
                    0.5f * (1f - cos(PI.toFloat() * t))
                }
            }
            val hi = when {
                f <= 4200f -> 1f
                f >= 6800f -> 0f
                else -> {
                    val t = (f - 4200f) / 2600f
                    0.5f * (1f + cos(PI.toFloat() * t))
                }
            }
            vocalBandRoll[k] = lo * hi
            // Gentle octave alternation to help separate layered mono instruments into A/B streams
            combBiasA[k] = 0.5f + 0.22f * sin(PI.toFloat() * k / 18f)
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

        vocalEnvFast = 0f; vocalEnvFloor = 0.01f; vocalPeakRecent = 0.02f
        vocalSilenceSec = 1f; vocalPhraseAgeSec = 0f; vocalLineIdx = 0
        vocalStartAz = 132f; vocalStartDist = 0.88f; vocalAz = 0f; vocalDist = 0.15f

        instAEnv = 0f; instBEnv = 0f; instSilenceSec = 1f; instPhraseAgeSec = 0f; instArcIdx = 0
        instAAz = -55f; instADist = 0.45f; instBAz = 55f; instBDist = 0.45f

        drumEnvFast = 0f; drumEnvSlow = 0.01f; drumCooldownSec = 0f; drumStep = 0
        drumAz = 120f; drumDist = 0.50f
        bassEnergy = 0f
        globalOrbitPhase = 0.0
        telemetryHopCounter = 0
    }

    /**
     * Feeds one stereo sample pair and writes back one time-aligned processed sample pair
     * plus a distance-scaled room reverb mono send in [outTriple] (0 = L, 1 = R, 2 = RevSend).
     */
    fun processSample(inL: Float, inR: Float, room3d: Float, outTriple: FloatArray) {
        if (fifoIdx >= HOP) {
            // Pull next HOP frames? First output starts after first full hop accumulates.
            fifoIdx = 0
            // Note: fifoL/R/Rev contain the most recently synthesized HOP
        }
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
        // Shift input rolling window by HOP and copy new HOP samples
        System.arraycopy(winInL, HOP, winInL, 0, N - HOP)
        System.arraycopy(winInR, HOP, winInR, 0, N - HOP)
        System.arraycopy(hopInL, 0, winInL, N - HOP, HOP)
        System.arraycopy(hopInR, 0, winInR, N - HOP, HOP)

        // Pack L + j*R windowed into workFft and compute single forward FFT
        for (n in 0 until N) {
            val w = anaWin[n]
            workFftRe[n] = winInL[n] * w
            workFftIm[n] = winInR[n] * w
        }
        fft(workFftRe, workFftIm, inverse = false)

        // Unpack L and R spectra into current ring slot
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
            val lr = 0.5f * (zrK + zrMk)
            val li = 0.5f * (ziK - ziMk)
            val rr = 0.5f * (ziK + ziMk)
            val ri = -0.5f * (zrK - zrMk)
            slotReL[k] = lr; slotImL[k] = li
            slotReR[k] = rr; slotImR[k] = ri
            slotMag[k] = sqrt(lr * lr + li * li + rr * rr + ri * ri)
        }

        ringWrite = (ringWrite + 1) % FRAMES
        framesSeen++

        // Wait until lookahead window has full 7 frames before spatializing center frame
        val cSlot = (ringWrite + FRAMES / 2) % FRAMES // center = 3 past, 1 current, 3 future
        val ready = framesSeen >= FRAMES

        if (!ready) {
            // Pass delayed center frame silently/untouched during first 7-hop lookahead warm-up
            olaToFifo(0f)
            return
        }

        val cReL = ringLRe[cSlot]; val cImL = ringLIm[cSlot]
        val cReR = ringRRe[cSlot]; val cImR = ringRIm[cSlot]
        val cMag = ringMag[cSlot]

        // 1. Pre-processed 2D HPSS separation using the 7-frame lookahead spectrogram
        for (k in 0 until BINS) {
            for (t in 0 until FRAMES) {
                medBuf[t] = ringMag[t][k]
            }
            harmEst[k] = fastMedian7(medBuf)

            val kStart = max(0, k - 3)
            val kEnd = min(BINS - 1, k + 3)
            var pIdx = 0
            for (kk in kStart..kEnd) {
                medBuf[pIdx++] = cMag[kk]
            }
            while (pIdx < MED_LEN) medBuf[pIdx++] = cMag[k]
            percEst[k] = fastMedian7(medBuf)
        }

        var sumBassE = 0f
        var sumDrumE = 0f
        var sumVocalE = 0f
        var sumInstAE = 0f
        var sumInstBE = 0f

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

            // Center correlation: 1 when identical L & R, ~0 when wide panned or anti-phase
            val centerCoh = eM / (eM + 1.35f * eS + 1e-8f)
            // Left vs Right directional energy bias [-1..+1]
            val panBias = ((eR - eL) / (eL + eR + 1e-8f)).coerceIn(-1f, 1f)

            val bMask = bassRoll[k] * (0.65f + 0.35f * harmWeight)
            val avail = (1f - bMask).coerceAtLeast(0f)
            val dMask = avail * percWeight
            val remHarm = (avail - dMask).coerceAtLeast(0f)

            val vCore = remHarm * vocalBandRoll[k] * harmWeight * centerCoh.pow(1.35f)
            val afterVocal = (remHarm - vCore).coerceAtLeast(0f)

            // Split harmonic instruments into complementary left-heavy (A) and right-heavy (B) groups
            val splitRight = (0.5f + 0.48f * panBias + (0.5f - combBiasA[k]) * (1f - abs(panBias))).coerceIn(0.05f, 0.95f)
            val aMask = afterVocal * (1f - splitRight)
            val bMaskInst = afterVocal * splitRight

            rawBass[k] = bMask
            rawDrums[k] = dMask
            rawVocal[k] = vCore
            rawInstA[k] = aMask
            rawInstB[k] = bMaskInst
        }

        // Smooth spectral masks across bins & frames cleanly so separated stems have zero musical noise
        val mAlpha = 0.52f
        for (k in 0 until BINS) {
            val prevK = max(0, k - 1)
            val nextK = min(BINS - 1, k + 1)
            val sv = 0.2f * rawVocal[prevK] + 0.6f * rawVocal[k] + 0.2f * rawVocal[nextK]
            val sd = 0.2f * rawDrums[prevK] + 0.6f * rawDrums[k] + 0.2f * rawDrums[nextK]
            val sa = 0.2f * rawInstA[prevK] + 0.6f * rawInstA[k] + 0.2f * rawInstA[nextK]
            val sb = 0.2f * rawInstB[prevK] + 0.6f * rawInstB[k] + 0.2f * rawInstB[nextK]

            smoothVocal[k] += (sv - smoothVocal[k]) * mAlpha
            smoothDrums[k] += (sd - smoothDrums[k]) * mAlpha
            smoothInstA[k] += (sa - smoothInstA[k]) * mAlpha
            smoothInstB[k] += (sb - smoothInstB[k]) * mAlpha

            val mag = cMag[k]
            sumBassE += mag * rawBass[k]
            sumDrumE += mag * smoothDrums[k]
            sumVocalE += mag * smoothVocal[k]
            sumInstAE += mag * smoothInstA[k]
            sumInstBE += mag * smoothInstB[k]
        }

        // Normalize RMS scale gently for phrase detectors
        val normScale = 1f / (N * 0.08f)
        updateTrajectories(
            vocalLevel = sumVocalE * normScale,
            instALevel = sumInstAE * normScale,
            instBLevel = sumInstBE * normScale,
            drumLevel = sumDrumE * normScale,
            bassLevel = sumBassE * normScale
        )

        // 2. Render all 5 stems at their live 3D coordinates inside frequency domain
        val sV = (0.08f + 0.92f * room3d)
        val effVocAz = vocalAz * sV
        val effVocDist = vocalDist * room3d
        val effInstAAz = instAAz * sV
        val effInstADist = instADist * room3d
        val effInstBAz = instBAz * sV
        val effInstBDist = instBDist * room3d
        val effDrumAz = drumAz * sV
        val effDrumDist = drumDist * room3d

        outLRe.fill(0f); outLIm.fill(0f)
        outRRe.fill(0f); outRIm.fill(0f)
        revRe.fill(0f); revIm.fill(0f)

        for (k in 0 until BINS) {
            val lr = cReL[k]; val li = cImL[k]
            val rr = cReR[k]; val ri = cImR[k]
            val midRe = 0.5f * (lr + rr); val midIm = 0.5f * (li + ri)

            // Renormalize partitioned masks at this bin strictly so sum == 1.0
            val mB = rawBass[k]
            val mD = smoothDrums[k]
            val mV = smoothVocal[k]
            val mA = smoothInstA[k]
            val mBi = smoothInstB[k]
            val sumW = mB + mD + mV + mA + mBi + 1e-7f
            val invW = 1f / sumW

            val f = binFreq[k]

            // Stem 0: Bass (anchored tight front-center, keeps original stereo coherence for stereo kicks)
            val bW = mB * invW
            outLRe[k] += lr * bW; outLIm[k] += li * bW
            outRRe[k] += rr * bW; outRIm[k] += ri * bW

            // Stem 2: Vocals (centered vocal core placed dynamically along phrase approach curve)
            val vW = mV * invW
            if (vW > 0.0005f) {
                placeMonoSourceIn3D(midRe * vW, midIm * vW, f, effVocAz, effVocDist, k, dryBoost = 1.04f, revScale = 0.72f)
            }

            // Stem 3: Instruments A (extract harmonic energy focused from L-biased side + mid blend)
            val aW = mA * invW
            if (aW > 0.0005f) {
                val sigRe = (0.72f * lr + 0.28f * midRe) * aW
                val sigIm = (0.72f * li + 0.28f * midIm) * aW
                placeMonoSourceIn3D(sigRe, sigIm, f, effInstAAz, effInstADist, k, dryBoost = 1.02f, revScale = 0.65f)
            }

            // Stem 4: Instruments B (extract complementary harmonic voices)
            val bInstW = mBi * invW
            if (bInstW > 0.0005f) {
                val sigRe = (0.72f * rr + 0.28f * midRe) * bInstW
                val sigIm = (0.72f * ri + 0.28f * midIm) * bInstW
                placeMonoSourceIn3D(sigRe, sigIm, f, effInstBAz, effInstBDist, k, dryBoost = 1.02f, revScale = 0.65f)
            }

            // Stem 1: Drums / Percussion (placed dynamically along beat-synced arc)
            val dW = mD * invW
            if (dW > 0.0005f) {
                val sigRe = midRe * dW
                val sigIm = midIm * dW
                placeMonoSourceIn3D(sigRe, sigIm, f, effDrumAz, effDrumDist, k, dryBoost = 1.0f, revScale = 0.42f)
            }
        }

        // Pack OutL + j*OutR back into one Hermitian complex IFFT buffer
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

        // Accumulate OLA for L & R
        for (n in 0 until N) {
            val w = synWin[n]
            olaL[n] += workFftRe[n] * w
            olaR[n] += workFftIm[n] * w
        }

        // Second packed tiny Hermitian IFFT ONLY for mono room reverb send (`revRe + j * 0`) -> real output
        workFftRe[0] = revRe[0]; workFftIm[0] = 0f
        workFftRe[half] = revRe[half]; workFftIm[half] = 0f
        for (k in 1 until half) {
            val rr = revRe[k]; val ri = revIm[k]
            workFftRe[k] = rr; workFftIm[k] = ri
            workFftRe[N - k] = rr; workFftIm[N - k] = -ri
        }
        fft(workFftRe, workFftIm, inverse = true)
        for (n in 0 until N) {
            olaRev[n] += workFftRe[n] * synWin[n]
        }

        olaToFifo(room3d)
    }

    /**
     * Psychoacoustic frequency-domain HRTF rendering for a separated stem at spherical coordinates:
     *  - [azDeg] in [-180, +180]: 0 = front, +90 = right, +135 = back-right, -135 = back-left
     *  - [distance] in [0, 1]: 0.05 = intimate close-up, 1.0 = distant back of room
     */
    private fun placeMonoSourceIn3D(
        sRe: Float,
        sIm: Float,
        freq: Float,
        azDeg: Float,
        distance: Float,
        bin: Int,
        dryBoost: Float,
        revScale: Float
    ) {
        val azRad = azDeg * (PI.toFloat() / 180f)
        val sinAz = sin(azRad)
        val cosAz = cos(azRad)

        // 1. Woodworth spherical head ITD (~0.66 ms max at 90 deg lateral)
        val thetaEff = sinAz + if (sinAz >= 0f) 0.35f * sinAz * sinAz else -0.35f * sinAz * sinAz
        val itdSec = 0.00050f * thetaEff // far ear lags
        val farDelaySec = abs(itdSec)

        // 2. ILD head shadow: attenuates far ear softly above 900 Hz, gentle lift on near ear
        val headShadowWeight = ((freq - 700f) / 3600f).coerceIn(0f, 1f)
        val ildSpan = abs(sinAz) * 0.42f * headShadowWeight
        val nearGain = 1f + abs(sinAz) * 0.14f * headShadowWeight
        val farGain = (1f - ildSpan).coerceIn(0.45f, 1f)
        val gainL: Float; val gainR: Float
        val phaseL: Float; val phaseR: Float
        if (sinAz >= 0f) {
            // Source on RIGHT side -> RIGHT ear is near (0 delay), LEFT ear is far (delayed)
            gainR = nearGain; gainL = farGain
            phaseR = 0f; phaseL = -2f * PI.toFloat() * freq * farDelaySec
        } else {
            // Source on LEFT side -> LEFT ear is near, RIGHT ear is far
            gainL = nearGain; gainR = farGain
            phaseL = 0f; phaseR = -2f * PI.toFloat() * freq * farDelaySec
        }

        // 3. Front-vs-Back Pinna Directional Cues (Blauert rear bands):
        //    Behind the listener (cosAz < 0) dips ~7.8 kHz pinna notch + 3.2 kHz front presence.
        //    Directly in front (cosAz > 0, close distance) gets crisp presence bloom.
        val backFactor = ((1f - cosAz) * 0.5f).coerceIn(0f, 1f)
        val pinnaNotch = if (freq in 5800f..10200f) {
            val bell = 1f - abs(freq - 7800f) / 2400f
            1f - 0.36f * backFactor * bell.coerceIn(0f, 1f)
        } else 1f
        val presContour = if (freq in 1900f..4600f) {
            val bell = 1f - abs(freq - 3200f) / 1400f
            1f + bell.coerceIn(0f, 1f) * ((1f - distance) * 0.16f - backFactor * 0.24f)
        } else 1f

        // 4. Distance air absorption + proximity inverse gain
        val cutoffHz = 19500f - distance.coerceIn(0f, 1f) * 14800f // 19.5 kHz close -> 4.7 kHz far
        val airLoss = if (freq > cutoffHz * 0.65f) {
            (1f / (1f + ((freq - cutoffHz * 0.65f) / cutoffHz).pow(1.6f))).coerceIn(0.32f, 1f)
        } else 1f
        val proxDry = (1f / (1f + 0.52f * distance)) * dryBoost * pinnaNotch * presContour * airLoss

        // Apply exact complex rotation + gains to Left and Right ear bins
        val cL = cos(phaseL); val siL = sin(phaseL)
        val wL = gainL * proxDry
        outLRe[bin] += (sRe * cL - sIm * siL) * wL
        outLIm[bin] += (sRe * siL + sIm * cL) * wL

        val cR = cos(phaseR); val siR = sin(phaseR)
        val wR = gainR * proxDry
        outRRe[bin] += (sRe * cR - sIm * siR) * wR
        outRIm[bin] += (sRe * siR + sIm * cR) * wR

        // Distance-proportional room reverb send (far phrases bloom into the room, close stems stay crisp)
        val revAmt = (0.10f + 0.62f * distance) * revScale
        revRe[bin] += sRe * revAmt
        revIm[bin] += sIm * revAmt
    }

    private fun updateTrajectories(
        vocalLevel: Float,
        instALevel: Float,
        instBLevel: Float,
        drumLevel: Float,
        bassLevel: Float
    ) {
        val dt = HOP.toFloat() / sampleRate
        globalOrbitPhase = (globalOrbitPhase + 2.0 * PI * 0.055 * dt) % (2.0 * PI)

        // --- A. VOCAL PHRASE APPROACH ENGINE ---
        // Detects pauses/breaths and launches each new line at an alternating rear diagonal (+132 / -132 deg)
        // far back (distance 0.88), then smoothly walks forward toward intimate center (0 deg, dist 0.06).
        val vAtt = 1f - exp(-dt / 0.025f)
        val vFloorRel = 1f - exp(-dt / 0.90f)
        vocalEnvFast += (vocalLevel - vocalEnvFast) * vAtt
        if (vocalLevel < vocalEnvFloor * 1.4f) {
            vocalEnvFloor += (vocalLevel - vocalEnvFloor) * vFloorRel
        } else {
            vocalEnvFloor += (vocalLevel - vocalEnvFloor) * (vFloorRel * 0.25f)
        }
        vocalPeakRecent = max(vocalPeakRecent * (1f - dt * 0.55f), vocalEnvFast)

        val vocalThreshold = max(0.014f, vocalEnvFloor * 1.75f)
        val isVocalPresent = vocalEnvFast > vocalThreshold
        if (!isVocalPresent) {
            vocalSilenceSec += dt
        } else {
            val freshAfterPause = vocalSilenceSec >= 0.16f && vocalEnvFast > vocalThreshold * 1.25f
            val subPhraseRenew = vocalPhraseAgeSec >= 4.8f && vocalEnvFast > vocalPeakRecent * 0.62f
            if (freshAfterPause || subPhraseRenew) {
                val pattern = VOCAL_ORIGINS[vocalLineIdx % VOCAL_ORIGINS.size]
                vocalStartAz = pattern.first
                vocalStartDist = pattern.second
                vocalPhraseAgeSec = 0f
                vocalLineIdx++
            }
            vocalSilenceSec = 0f
        }

        vocalPhraseAgeSec += dt
        val phraseDur = 2.35f
        val progress = (vocalPhraseAgeSec / phraseDur).coerceIn(0f, 1f)
        val eased = 1f - (1f - progress).pow(2.35f) // smooth ease-out arrival right up to listener
        val sway = if (progress >= 0.98f) sin(globalOrbitPhase).toFloat() * 14f else 0f
        val targetVocalAz = vocalStartAz * (1f - eased) + sway
        val targetVocalDist = vocalStartDist + (0.06f - vocalStartDist) * eased
        val vSlew = 1f - exp(-dt / 0.065f)
        vocalAz = wrapAngleDeg(vocalAz + wrapAngleDeg(targetVocalAz - vocalAz) * vSlew)
        vocalDist += (targetVocalDist - vocalDist) * vSlew

        // --- B. INSTRUMENTS A & B COMPLEMENTARY APPROACH / ORBIT ENGINE ---
        // Also responds to phrase/section swells: sweeps from rear corners up toward side-front,
        // stepping out gracefully when vocals arrive at intimate front center.
        val iSmooth = 1f - exp(-dt / 0.045f)
        instAEnv += (instALevel - instAEnv) * iSmooth
        instBEnv += (instBLevel - instBEnv) * iSmooth
        instPhraseAgeSec += dt
        val avgInst = (instAEnv + instBEnv) * 0.5f
        if (avgInst < 0.015f) {
            instSilenceSec += dt
        } else {
            if ((instSilenceSec >= 0.25f || instPhraseAgeSec >= 5.2f) && avgInst > 0.024f) {
                instArcIdx++
                instPhraseAgeSec = 0f
            }
            instSilenceSec = 0f
        }
        val instProg = (instPhraseAgeSec / 3.1f).coerceIn(0f, 1f)
        val instEase = 1f - (1f - instProg).pow(2.0f)
        val vocalCloserPullBack = (1f - eased) * 0.35f // push instruments wider/deeper when vocals sit right in front

        // Alternate Inst A and Inst B gracefully from rear diagonals toward front-left / front-right
        val aStartAz = if (instArcIdx % 2 == 0) -142f else -95f
        val aEndAz = (-36f + sin(globalOrbitPhase * 0.9).toFloat() * 18f)
        val bStartAz = if (instArcIdx % 2 == 0) 142f else 95f
        val bEndAz = (36f - sin(globalOrbitPhase * 0.9).toFloat() * 18f)

        val tInstAAz = aStartAz + (aEndAz - aStartAz) * instEase
        val tInstADist = (0.86f + (0.20f - 0.86f) * instEase + (0.22f - vocalCloserPullBack)).coerceIn(0.14f, 0.92f)
        val tInstBAz = bStartAz + (bEndAz - bStartAz) * instEase
        val tInstBDist = (0.86f + (0.22f - 0.86f) * instEase + (0.22f - vocalCloserPullBack)).coerceIn(0.14f, 0.92f)

        val iMove = 1f - exp(-dt / 0.14f)
        instAAz = wrapAngleDeg(instAAz + wrapAngleDeg(tInstAAz - instAAz) * iMove)
        instADist += (tInstADist - instADist) * iMove
        instBAz = wrapAngleDeg(instBAz + wrapAngleDeg(tInstBAz - instBAz) * iMove)
        instBDist += (tInstBDist - instBDist) * iMove

        // --- C. DRUMS / PERCUSSION BEAT HALO ---
        drumEnvFast += (drumLevel - drumEnvFast) * (1f - exp(-dt / 0.015f))
        drumEnvSlow += (drumLevel - drumEnvSlow) * (1f - exp(-dt / 0.22f))
        drumCooldownSec = max(0f, drumCooldownSec - dt)
        if (drumCooldownSec <= 0f && drumEnvFast > drumEnvSlow * 1.38f && drumEnvFast > 0.02f) {
            drumCooldownSec = 0.24f
            drumStep = (drumStep + 1) % DRUM_ARC.size
        }
        val tDrumAz = DRUM_ARC[drumStep].first
        val tDrumDist = if (drumCooldownSec > 0.14f) DRUM_ARC[drumStep].second * 0.72f else DRUM_ARC[drumStep].second
        val dMove = 1f - exp(-dt / 0.11f)
        drumAz = wrapAngleDeg(drumAz + wrapAngleDeg(tDrumAz - drumAz) * dMove)
        drumDist += (tDrumDist - drumDist) * dMove

        // --- D. BASS ---
        bassEnergy += (bassLevel - bassEnergy) * (1f - exp(-dt / 0.05f))

        // Publish throttled (~15 Hz) telemetry snapshot for UI stage visualizer
        telemetryHopCounter++
        if (telemetryHopCounter >= 6) {
            telemetryHopCounter = 0
            telemetryListener?.invoke(
                SpatialStageSnapshot(
                    active = true,
                    stems = listOf(
                        StemSpatialState("vocal", "Vocals", vocalAz, vocalDist, (vocalEnvFast * 3.5f).coerceIn(0f, 1f)),
                        StemSpatialState("instA", "Inst L", instAAz, instADist, (instAEnv * 4.5f).coerceIn(0f, 1f)),
                        StemSpatialState("instB", "Inst R", instBAz, instBDist, (instBEnv * 4.5f).coerceIn(0f, 1f)),
                        StemSpatialState("drums", "Drums", drumAz, drumDist, (drumEnvFast * 4.5f).coerceIn(0f, 1f)),
                        StemSpatialState("bass", "Bass", 0f, 0.06f, (bassEnergy * 4f).coerceIn(0f, 1f))
                    )
                )
            )
        }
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
        // Insertion sort on 7 elements in place (~12 comparisons, zero allocation)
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

    /** In-place iterative Cooley-Tukey Radix-2 complex FFT (divided by N on inverse). */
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

        // Alternating phrase origin points: e.g. Right-Back-End (+132 deg, far 0.88) walking toward front center
        private val VOCAL_ORIGINS = listOf(
            132f to 0.88f,
            -132f to 0.88f,
            106f to 0.80f,
            -106f to 0.80f
        )

        private val DRUM_ARC = listOf(
            118f to 0.56f,
            -72f to 0.36f,
            -118f to 0.56f,
            72f to 0.36f,
            150f to 0.62f,
            0f to 0.25f
        )
    }
}
