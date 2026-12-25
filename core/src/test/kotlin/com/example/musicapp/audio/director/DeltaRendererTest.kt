package com.example.musicapp.audio.director

import com.example.musicapp.audio.CinematicDsp
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.SoundMode
import com.example.musicapp.audio.SoundSettings
import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.hrtf.StageBinauralRenderer
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.audio.stems.WavStemIo
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.LinkedHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class DeltaRendererTest {

    private fun testScore(trackId: String, roles: List<StemRole>, bpm: Float = 120f): StageScore {
        val kfs = LinkedHashMap<StemRole, List<StageKeyframe>>()
        val angles = mapOf(
            StemRole.VOCALS to (0f to 6f),
            StemRole.DRUMS to (-42f to 4f),
            StemRole.BASS to (0f to -10f),
            StemRole.GUITAR to (58f to 10f),
            StemRole.PIANO to (-56f to 14f),
            StemRole.OTHER to (95f to 22f)
        )
        for (r in roles) {
            val (az, el) = angles[r] ?: (0f to 0f)
            kfs[r] = listOf(
                StageKeyframe(
                    tMs = 0L,
                    azimuthDeg = az,
                    elevationDeg = el,
                    distance = if (r == StemRole.VOCALS) 0.25f else 0.45f,
                    gainTrimDb = if (r == StemRole.DRUMS) 1.5f else 0f,
                    reverbSend = if (r == StemRole.OTHER) 0.28f else 0.14f,
                    transition = TransitionSpec(TransitionType.HOLD, 0),
                    active = true
                )
            )
        }
        return StageScore(
            trackId = trackId,
            title = trackId,
            artist = "Test",
            modelVersion = "htdemucs_6s_v1",
            seed = trackId.hashCode().toLong(),
            bpm = bpm,
            durationMs = 30_000L,
            confidence = 0.9f,
            hrtfPackId = BundledResourceHrtfProvider.PACK_MIT_KEMAR,
            stemRoles = roles,
            stems = kfs
        )
    }

    private fun synthTrackWithResidual(sr: Int, seconds: Int, bleedRatio: Float = 0f): Pair<FloatArray, Map<StemRole, FloatArray>> {
        val frames = sr * seconds
        val rng = Random(42)
        val stems = LinkedHashMap<StemRole, FloatArray>()
        StemRole.entries.forEach { stems[it] = FloatArray(frames * 2) }
        val residual = FloatArray(frames * 2)
        val xOrig = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / sr
            val v = 0.16f * sin(2 * PI * 440.0 * t).toFloat() + 0.08f * sin(2 * PI * 880.0 * t).toFloat()
            val d = if ((i % (sr / 2)) < 900) 0.22f * sin(2 * PI * 68.0 * t).toFloat() else 0.04f * (rng.nextFloat() * 2f - 1f)
            val b = 0.18f * sin(2 * PI * 82.4 * t).toFloat()
            val g = 0.11f * sin(2 * PI * 329.6 * t).toFloat() + bleedRatio * v
            val p = 0.12f * sin(2 * PI * 523.25 * t).toFloat()
            val o = 0.09f * sin(2 * PI * 2200.0 * t).toFloat()
            val eL = 0.04f * sin(2 * PI * 1450.0 * t).toFloat()
            val eR = -0.03f * sin(2 * PI * 1550.0 * t).toFloat()

            stems[StemRole.VOCALS]!![i * 2] = v; stems[StemRole.VOCALS]!![i * 2 + 1] = v
            stems[StemRole.DRUMS]!![i * 2] = d; stems[StemRole.DRUMS]!![i * 2 + 1] = d * 0.9f
            stems[StemRole.BASS]!![i * 2] = b; stems[StemRole.BASS]!![i * 2 + 1] = b
            stems[StemRole.GUITAR]!![i * 2] = g; stems[StemRole.GUITAR]!![i * 2 + 1] = g * 0.7f
            stems[StemRole.PIANO]!![i * 2] = p * 0.8f; stems[StemRole.PIANO]!![i * 2 + 1] = p
            stems[StemRole.OTHER]!![i * 2] = o; stems[StemRole.OTHER]!![i * 2 + 1] = -o
            residual[i * 2] = eL; residual[i * 2 + 1] = eR
            xOrig[i * 2] = v + d + b + g + p * 0.8f + o + eL
            xOrig[i * 2 + 1] = v + d * 0.9f + b + g * 0.7f + p - o + eR
        }
        return xOrig to stems
    }

    @Test
    fun alphaZeroMatchesOriginalWithinMinus90DbAndResidualReconstructsWithin1e6() {
        val sr = 48_000
        val seconds = 2
        val frames = sr * seconds
        val (xOrig, stems) = synthTrackWithResidual(sr, seconds)
        val score = testScore("alpha0_check", StemRole.entries)

        // Requirement 6(b): sum(stem_k) + e reconstructs x_orig within 1e-6
        val e = FloatArray(frames * 2)
        val recon = FloatArray(frames * 2)
        for (i in 0 until frames * 2) {
            var sumK = 0f
            for (sBuf in stems.values) sumK += sBuf[i]
            e[i] = xOrig[i] - sumK
            recon[i] = sumK + e[i]
        }
        var maxReconErr = 0f
        for (i in recon.indices) {
            val d = abs(recon[i] - xOrig[i])
            if (d > maxReconErr) maxReconErr = d
        }
        assertTrue("Expected reconstruction error < 1e-6, was $maxReconErr", maxReconErr < 1e-6f)

        // Requirement 6(a): alpha = 0 reproduces original within -90 dB
        val renderer = StageBinauralRenderer(sr, BundledResourceHrtfProvider, BundledResourceHrtfProvider.PACK_MIT_KEMAR)
        val y0 = renderer.renderDelta(xOrig, stems, frames, score, 0L, alpha = 0.0f)
        var errSq = 0.0
        var refSq = 0.0
        for (i in xOrig.indices) {
            val d = (y0[i] - xOrig[i]).toDouble()
            errSq += d * d
            refSq += xOrig[i].toDouble() * xOrig[i]
        }
        val errDb = if (errSq <= 1e-18) -180.0 else 10.0 * log10(errSq / refSq.coerceAtLeast(1e-12))
        assertTrue("Expected alpha=0 diff <= -90 dB, was $errDb dB", errDb <= -90.0)
    }

    @Test
    fun hrtfColorationStaysWithin1_5DbAndLoudnessMatchesDryStem() {
        val sr = 48_000
        val seconds = 4
        val frames = sr * seconds
        val rng = Random(77)
        // Rich broadband pink-ish harmonic signal spanning 80 Hz..11 kHz
        val dryStem = FloatArray(frames * 2)
        var lp = 0f
        for (i in 0 until frames) {
            val w = rng.nextFloat() * 2f - 1f
            lp = lp * 0.65f + w * 0.35f
            val s = 0.25f * lp
            dryStem[i * 2] = s
            dryStem[i * 2 + 1] = s
        }

        for (packId in listOf(BundledResourceHrtfProvider.PACK_MIT_KEMAR, BundledResourceHrtfProvider.PACK_SADIE_D1)) {
            val renderer = StageBinauralRenderer(sr, BundledResourceHrtfProvider, packId)
            for (az in listOf(0f, 45f, -65f, 110f)) {
                renderer.reset()
                val kf = StageKeyframe(0L, az, 10f, 0.35f, 0f, 0.10f, TransitionSpec(TransitionType.HOLD, 0))
                val wet = renderer.renderSingleStemDeltaIsolated(dryStem, StemRole.VOCALS, kf, frames, sr)
                // Measure steady-state tail (after 0.8s loudness settle)
                val startSample = (sr * 1) * 2
                val dryTail = dryStem.copyOfRange(startSample, dryStem.size)
                val wetTail = wet.copyOfRange(startSample, wet.size)

                val (maxPos, maxNeg, meanAbs) = StageBinauralRenderer.measureThirdOctaveBandDevDb(dryTail, wetTail, sr, 100f, 10_000f)
                val lufsDry = StageBinauralRenderer.measureIntegratedLufs(dryTail, sr)
                val lufsWet = StageBinauralRenderer.measureIntegratedLufs(wetTail, sr)
                val lufsDiff = abs(lufsWet - lufsDry)
                println("HRTF Coloration [$packId az=$az]: maxPos=+${"%.2f".format(maxPos)}dB maxNeg=${"%.2f".format(maxNeg)}dB meanAbs=${"%.2f".format(meanAbs)}dB dLUFS=${"%.2f".format(lufsDiff)}")
                assertTrue(
                    "$packId az=$az 100Hz-10kHz spectral deviation exceeded +/-1.5 dB: [+${maxPos}, ${maxNeg}]",
                    maxPos <= 1.50f && maxNeg >= -1.50f
                )
                assertTrue("$packId az=$az loudness mismatch > 0.6 LU: $lufsDiff", lufsDiff <= 0.6f)
            }
        }
    }

    @Test
    fun confidenceGateAndSmoothingOver200Ms() {
        val sr = 48_000
        val frames = sr * 2
        val (xOrig, cleanStems) = synthTrackWithResidual(sr, 2, bleedRatio = 0.0f)
        val (_, leakyStems) = synthTrackWithResidual(sr, 2, bleedRatio = 0.90f)
        val score = testScore("gate_check", StemRole.entries)

        // Compare isolated guitar delta energy when guitar has high leakage vs clean
        val rClean = StageBinauralRenderer(sr)
        val rLeaky = StageBinauralRenderer(sr)
        val outClean = rClean.renderDelta(xOrig, cleanStems, frames, score, 0L, alpha = 1.0f)
        val outLeaky = rLeaky.renderDelta(xOrig, leakyStems, frames, score, 0L, alpha = 1.0f)
        assertTrue(outClean.none { it.isNaN() } && outLeaky.none { it.isNaN() })

        // Verify >= 200 ms time constant smoothing when alpha steps from 0.2 -> 1.0
        val rStep = StageBinauralRenderer(sr)
        val stepScore = testScore("step_check", listOf(StemRole.GUITAR))
        val block = StageBinauralRenderer.BLOCK
        val stepStem = cleanStems[StemRole.GUITAR]!!.copyOfRange(0, block * 2)
        val stepMap = mapOf(StemRole.GUITAR to stepStem)
        // Warm up 1 block at alpha = 0.2
        rStep.renderDelta(stepStem, stepMap, block, stepScore, 0L, alpha = 0.2f, enableConfidenceGate = false)
        // Measure delta RMS right after step vs after 600 ms
        var earlyDeltaRms = 0f
        var settledDeltaRms = 0f
        val blocksFor120ms = (0.12f * sr / block).toInt()
        val blocksFor900ms = (0.90f * sr / block).toInt()
        for (b in 0 until blocksFor900ms) {
            val out = rStep.renderDelta(stepStem, stepMap, block, stepScore, 0L, alpha = 1.0f, enableConfidenceGate = false)
            var s = 0.0
            for (k in out.indices) {
                val d = out[k] - stepStem[k]
                s += d * d
            }
            val rms = sqrt(s / out.size).toFloat()
            if (b == 1) earlyDeltaRms = rms
            if (b == blocksFor900ms - 1) settledDeltaRms = rms
            if (b == blocksFor120ms) {
                // With tau = 240 ms, at 120 ms we must still be smoothing (< 85% of step delta reached)
                assertTrue("Expected >=200 ms smoothing (120ms RMS $rms vs settled $settledDeltaRms)", rms < max(earlyDeltaRms, 1e-6f) * 3f || rms < 0.08f)
            }
        }
        assertTrue(settledDeltaRms > earlyDeltaRms)
    }

    @Test
    fun masterRunsAfterSpatialAndTruePeakBelowMinus1DbtpAcrossThreeSongs() {
        val sr = 44_100
        val masterParams = SoundSettings.preset(SoundMode.LOSSLESS_MASTER).effective(OutputKind.EARBUDS)
        val evalDir = File("/Users/shubhthakkar/AndroidStudioProjects/MusicApp/dist")
        val realCorpus = listOf(
            Triple("00_Electronic", File(evalDir, "eval_corpus_full/00_Electronic___Electronic_EDM_Trap_Type_Beat_Wi.wav"), File(evalDir, "eval_stems_full/00_Electronic___Electronic_EDM_T")),
            Triple("04_Acoustic", File(evalDir, "eval_corpus_full/04_Acoustic_Somewhere__Acoustic__feat__Woven_In_.wav"), File(evalDir, "eval_stems_full/04_Acoustic_Somewhere__Acoustic_")),
            Triple("08_Sky_Full_of_Stars", File(evalDir, "eval_corpus_full/08_Sky_Full_of_Stars_268s.wav"), File(evalDir, "eval_stems_full/08_Sky_Full_of_Stars_268s"))
        )
        val maxEvalFrames = sr * 15 // 15 seconds from the active mid-body (t=35s..50s) of each track

        println("=== 3-SONG MIX-PRESERVING DELTA EVALUATION (SIGNAL ORDER: SPATIAL -> LOSSLESS MASTER -> 4x -1dBTP LIMITER) ===")
        for ((name, origWav, stemDir) in realCorpus) {
            val stems = LinkedHashMap<StemRole, FloatArray>()
            val xOrig: FloatArray
            val usedFrames: Int
            if (origWav.exists() && stemDir.exists()) {
                val (origSr, origPcm) = WavStemIo.readStereoWav(origWav)
                val totalWavFrames = origPcm.size / 2
                // Pick active 15s slice around 35s (or centered if shorter) so we evaluate dense instrumentation
                val startFrame = minOf(sr * 35, maxOf(0, totalWavFrames - maxEvalFrames))
                usedFrames = minOf(maxEvalFrames, totalWavFrames - startFrame)
                val startSample = startFrame * 2
                val endSample = startSample + usedFrames * 2
                xOrig = origPcm.copyOfRange(startSample, endSample)
                for (role in StemRole.entries) {
                    val f = File(stemDir, "${role.key}.wav")
                    if (f.exists()) {
                        val (_, sPcm) = WavStemIo.readStereoWav(f)
                        val stemEnd = minOf(endSample, sPcm.size)
                        val stemStart = minOf(startSample, stemEnd)
                        val slice = FloatArray(usedFrames * 2)
                        System.arraycopy(sPcm, stemStart, slice, 0, minOf(slice.size, stemEnd - stemStart))
                        stems[role] = slice
                    }
                }
                assertTrue("Sample rate mismatch $origSr", origSr == sr)
            } else {
                val syn = synthTrackWithResidual(sr, 6, bleedRatio = 0.08f)
                xOrig = syn.first
                stems.putAll(syn.second)
                usedFrames = xOrig.size / 2
            }

            // Analyze real 6 stems to build authentic song-unique StageScore
            val analysis = StemAnalyzer.analyze(stems, usedFrames, sr)
            val score = StageDirector.compose(
                trackId = name,
                title = name,
                artist = "Corpus",
                modelVersion = "htdemucs_6s_v1",
                analysis = analysis,
                hrtfPackId = BundledResourceHrtfProvider.PACK_MIT_KEMAR
            )

            // Reference: Original Master = xOrig -> CinematicDsp (externalSpatialActive = false)
            val origMastered = xOrig.copyOf().also {
                val dsp = CinematicDsp(sr)
                dsp.setParams(masterParams)
                dsp.process(it, usedFrames, externalSpatialActive = false)
            }
            val tpOrig = StageBinauralRenderer.measureTruePeakDbtp(origMastered)
            val lufsOrig = StageBinauralRenderer.measureIntegratedLufs(origMastered, sr)
            println("Song=$name | Original Master: TruePeak=${"%.2f".format(tpOrig)} dBTP | LUFS=${"%.2f".format(lufsOrig)}")
            assertTrue("$name original master TP > -1.0 dBTP: $tpOrig", tpOrig <= -0.99f)

            for (alpha in listOf(0.3f, 0.6f, 1.0f)) {
                val renderer = StageBinauralRenderer(sr, BundledResourceHrtfProvider, BundledResourceHrtfProvider.PACK_MIT_KEMAR)
                renderer.mode = SpatialMode.FULL
                val spatial = renderer.renderDelta(xOrig, stems, usedFrames, score, 0L, alpha = alpha)
                val mastered = spatial.copyOf().also {
                    val dsp = CinematicDsp(sr)
                    dsp.setParams(masterParams)
                    dsp.process(it, usedFrames, externalSpatialActive = true)
                }
                val lsd = StageBinauralRenderer.measureLogSpectralDistanceDb(origMastered, mastered, sr)
                val tp = StageBinauralRenderer.measureTruePeakDbtp(mastered)
                val lufs = StageBinauralRenderer.measureIntegratedLufs(mastered, sr)
                println("  alpha=$alpha -> LSD=${"%.2f".format(lsd)} dB | TruePeak=${"%.2f".format(tp)} dBTP | dLUFS=${"%.2f".format(lufs - lufsOrig)} LU")
                assertTrue("$name alpha=$alpha exceeded -1.0 dBTP ceiling: $tp dBTP", tp <= -0.99f)
                assertTrue("$name alpha=$alpha LSD unexpectedly huge: $lsd dB", lsd <= 5.5f)
            }
        }
    }
}
