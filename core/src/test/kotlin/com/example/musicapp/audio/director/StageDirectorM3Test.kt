package com.example.musicapp.audio.director

import com.example.musicapp.audio.hrtf.BinauralStreamAdapter
import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.hrtf.StageBinauralRenderer
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.audio.stems.WavStemIo
import com.example.musicapp.audio.stems.WavStemStreamReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class StageDirectorM3Test {

    private enum class CorpusArchetype {
        SPARSE_ACOUSTIC,
        DENSE_EDM,
        HIP_HOP,
        ORCHESTRAL,
        MONO_SPEECH,
        LIVE_BAND
    }

    private fun synthCorpusTrack(
        archetype: CorpusArchetype,
        variant: Int,
        seconds: Int = 24,
        sampleRate: Int = 44_100
    ): Pair<Map<StemRole, FloatArray>, Float> {
        val totalFrames = seconds * sampleRate
        val rng = Random(1000 + archetype.ordinal * 97 + variant)
        val dt = 1.0 / sampleRate
        val bpm = when (archetype) {
            CorpusArchetype.DENSE_EDM -> 124f + variant * 4f
            CorpusArchetype.HIP_HOP -> 88f + variant * 5f
            CorpusArchetype.ORCHESTRAL -> 108f + variant * 6f
            CorpusArchetype.SPARSE_ACOUSTIC -> 92f + variant * 3f
            CorpusArchetype.MONO_SPEECH -> 76f
            CorpusArchetype.LIVE_BAND -> 132f + variant * 4f
        }
        val beatHz = bpm / 60.0

        val drums = FloatArray(totalFrames * 2)
        val bass = FloatArray(totalFrames * 2)
        val vocals = FloatArray(totalFrames * 2)
        val guitar = FloatArray(totalFrames * 2)
        val piano = FloatArray(totalFrames * 2)
        val other = FloatArray(totalFrames * 2)

        for (i in 0 until totalFrames) {
            val t = i * dt
            val beatPhase = (t * beatHz) % 1.0
            // 3 sections over 24s: intro/verse (0-8s), chorus/drop (8-16s), bridge/outro (16-24s)
            val envSec = when {
                t < 8.0 -> 0.55f
                t < 16.0 -> 1.00f
                else -> 0.48f
            }

            if (archetype == CorpusArchetype.MONO_SPEECH) {
                val phrase = (0.5 + 0.5 * sin(2 * PI * 0.4 * t)).toFloat()
                val v = phrase * (0.18f * sin(2 * PI * 190.0 * t).toFloat() + 0.08f * sin(2 * PI * 380.0 * t).toFloat())
                vocals[i * 2] = v; vocals[i * 2 + 1] = v
                val a = 0.012f * sin(2 * PI * 220.0 * t).toFloat()
                other[i * 2] = a; other[i * 2 + 1] = a
                continue
            }

            // Broadband rhythmic & harmonic mix per archetype
            val kick = if (beatPhase < 0.11) (1f - (beatPhase / 0.11).toFloat()).pow(2f) else 0f
            val hat = if (abs(beatPhase - 0.5) < 0.04) (rng.nextFloat() * 2f - 1f) * 0.11f else 0f
            val drumAmp = when (archetype) {
                CorpusArchetype.SPARSE_ACOUSTIC -> 0.0f
                CorpusArchetype.DENSE_EDM -> 0.25f * envSec
                CorpusArchetype.HIP_HOP -> 0.26f * envSec
                CorpusArchetype.ORCHESTRAL -> if (t >= 8.0) 0.16f * envSec else 0f
                CorpusArchetype.LIVE_BAND -> 0.22f * envSec
                else -> 0.15f
            }
            val d = drumAmp * (kick * sin(2 * PI * 64.0 * t).toFloat() + hat)
            drums[i * 2] = d; drums[i * 2 + 1] = d * 0.94f

            val bassFreq = if (t < 8.0) 65.4 else if (t < 16.0) 82.4 else 73.4
            val bassAmp = if (archetype == CorpusArchetype.SPARSE_ACOUSTIC) 0.08f else 0.19f * envSec
            val b = bassAmp * (sin(2 * PI * bassFreq * t) + 0.35 * sin(2 * PI * 2 * bassFreq * t)).toFloat()
            bass[i * 2] = b; bass[i * 2 + 1] = b

            val vFreq = 260.0 + variant * 28.0 + 4.0 * sin(2 * PI * 5.0 * t)
            val vActive = if (t in 1.0..18.5) 1f else 0f
            val v = vActive * 0.15f * envSec * (sin(2 * PI * vFreq * t) + 0.45 * sin(2 * PI * 2 * vFreq * t) + 0.2 * sin(2 * PI * 6 * vFreq * t)).toFloat()
            vocals[i * 2] = v; vocals[i * 2 + 1] = v

            val gSpread = if (archetype == CorpusArchetype.DENSE_EDM) 0.55f else 0.85f
            val gVal = 0.11f * envSec * (sin(2 * PI * 440.0 * t) + 0.4 * sin(2 * PI * 1320.0 * t)).toFloat()
            guitar[i * 2] = gVal; guitar[i * 2 + 1] = gVal * gSpread

            val pRest = if (t in 9.5..11.0) 0f else 1f // silent window for clean RELOCATE
            val pVal = pRest * 0.12f * envSec * (sin(2 * PI * 523.25 * t) + 0.5 * sin(2 * PI * 2093.0 * t)).toFloat()
            piano[i * 2] = pVal; piano[i * 2 + 1] = pVal * 0.72f

            val n = (rng.nextFloat() * 2f - 1f) * 0.03f * envSec
            val oVal = 0.09f * envSec * (sin(2 * PI * 330.0 * t) + 0.4 * sin(2 * PI * 2640.0 * t)).toFloat() + n
            other[i * 2] = oVal; other[i * 2 + 1] = -oVal * if (archetype == CorpusArchetype.LIVE_BAND) 0.6f else 0.9f
        }

        val rawResidual = if (variant == 3 && archetype == CorpusArchetype.LIVE_BAND) 0.135f else 0.032f
        return mapOf(
            StemRole.DRUMS to drums,
            StemRole.BASS to bass,
            StemRole.VOCALS to vocals,
            StemRole.GUITAR to guitar,
            StemRole.PIANO to piano,
            StemRole.OTHER to other
        ) to rawResidual
    }

    @Test
    fun corpusOf24DiverseTracksSatisfiesAllPerceptualAudioAndDiversityProperties() {
        val sr = 44_100
        val renderer = StageBinauralRenderer(sr, BundledResourceHrtfProvider, BundledResourceHrtfProvider.PACK_MIT_KEMAR)
        val generatedScores = ArrayList<StageScore>(24)

        val archetypes = CorpusArchetype.entries
        var idx = 0
        for (a in archetypes) {
            for (v in 0 until 4) {
                val trackId = "corpus_${a.name.lowercase()}_$v"
                val (stems, res) = synthCorpusTrack(a, v, seconds = 24, sampleRate = sr)
                val frames = stems.values.first().size / 2

                val analysis = StemAnalyzer.analyze(stems, frames, sr, rawResidualRmsRatio = res)
                val score = StageDirector.compose(trackId, "Track $idx", a.name, "htdemucs_6s_v1", analysis)
                val errors = StageScoreValidator.validate(score)
                assertTrue("Validation failed on $trackId: $errors", errors.isEmpty())

                // Severe-residual (> 12%) check (Fix 3 graded threshold)
                if (res > PerceptualConfig.SEVERE_RESIDUAL_THRESHOLD) {
                    assertTrue("Severe residual track must lower confidence < 0.65", score.confidence < 0.65f)
                    assertTrue("Severe residual track must use azimuth-only restraint", score.azimuthOnly)
                    val otherFrames = score.stems[StemRole.OTHER].orEmpty()
                    assertTrue(otherFrames.all { abs(it.azimuthDeg) <= 20f && it.reverbSend <= 0.09f && abs(it.elevationDeg) <= 0.5f })
                }

                // Determinism check
                val scoreAgain = StageDirector.compose(trackId, "Track $idx", a.name, "htdemucs_6s_v1", analysis)
                assertEquals("StageDirector must be deterministic on identical input", score, scoreAgain)

                // Check rendering safety on first 4s of each archetype-0 track + high-residual track + Chorus slice
                if (v == 0 || res > 0.08f) {
                    val evalFrames = minOf(frames, sr * 4)
                    val evalStems = stems.mapValues { (_, buf) -> buf.copyOfRange(0, evalFrames * 2) }
                    renderer.reset()
                    val bypass = renderer.render(evalStems, evalFrames, score, startTimeMs = 8_000L, bypass = true)
                    renderer.reset()
                    val spatial = renderer.render(evalStems, evalFrames, score, startTimeMs = 8_000L, bypass = false)

                    var peak = 0f
                    for (x in spatial) {
                        assertTrue("Non-finite sample on $trackId", x.isFinite())
                        peak = max(peak, abs(x))
                    }
                    assertTrue("Clipping peak $peak on $trackId", peak <= 1.0f)

                    val sTail = spatial.copyOfRange(sr, spatial.size)
                    val bTail = bypass.copyOfRange(sr, bypass.size)
                    val lufsDelta = abs(
                        StageBinauralRenderer.measureIntegratedLufs(sTail, sr) -
                            StageBinauralRenderer.measureIntegratedLufs(bTail, sr)
                    )
                    assertTrue("LUFS delta $lufsDelta LU > 1.0 on $trackId", lufsDelta <= PerceptualConfig.MAX_LUFS_DELTA_LU + 0.05f)

                    val monoLoss = StageBinauralRenderer.measureMonoFoldLossDb(sTail, bTail, sr)
                    val maxLoss = monoLoss.values.maxOrNull() ?: 0f
                    assertTrue("Mono fold loss $maxLoss dB > 3.0 dB on $trackId [$monoLoss]", maxLoss <= PerceptualConfig.MAX_MONO_FOLD_LOSS_DB + 0.05f)
                }

                generatedScores += score
                idx++
            }
        }
        assertEquals(24, generatedScores.size)

        // Check inter-track layout diversity metric across all 24 scores (comparing t=8s section)
        var pairCount = 0
        var sumDist = 0f
        var nonZeroPairs = 0
        for (i in generatedScores.indices) {
            for (j in i + 1 until generatedScores.size) {
                var d = 0f
                for (r in generatedScores[i].stemRoles) {
                    val p1 = generatedScores[i].sampleStem(r, 8_000L)!!
                    val p2 = generatedScores[j].sampleStem(r, 8_000L)!!
                    d += StageScore.angularDistanceDeg(p1.azimuthDeg, p1.elevationDeg, p2.azimuthDeg, p2.elevationDeg)
                }
                d /= generatedScores[i].stemRoles.size
                sumDist += d
                if (d > 15f) nonZeroPairs++
                pairCount++
            }
        }
        val avgLayoutDist = sumDist / pairCount
        println("[M3 CORPUS 24 TRACKS] avgLayoutDistance=%.2f deg (%d/%d pairs > 15 deg)".format(avgLayoutDist, nonZeroPairs, pairCount))
        assertTrue("Expected distinct layouts across 24 tracks (avg > 22 deg), got $avgLayoutDist", avgLayoutDist > 22f)
    }

    @Test
    fun keyframeTransitionsHaveNoSpectralFluxClickArtifacts() {
        val sr = 44_100
        val seconds = 6
        val totalFrames = sr * seconds
        val (stems, _) = synthCorpusTrack(CorpusArchetype.LIVE_BAND, variant = 0, seconds = seconds, sampleRate = sr)

        // Trigger RELOCATE (260ms), GLIDE (18 deg/s), and GATED_ALTERNATE (140ms) inside steady audio
        val animatedScore = StageScore(
            trackId = "flux_artifact_test",
            title = "Transition Test",
            artist = "QA",
            modelVersion = "test",
            seed = 1L,
            bpm = 120f,
            durationMs = 6000L,
            confidence = 0.90f,
            hrtfPackId = BundledResourceHrtfProvider.PACK_MIT_KEMAR,
            stemRoles = StemRole.entries,
            stems = mapOf(
                StemRole.VOCALS to listOf(StageKeyframe(0L, 0f, 16f, 0.14f, 0f, 0.1f, TransitionSpec(TransitionType.HOLD, 0))),
                StemRole.BASS to listOf(StageKeyframe(0L, 0f, -26f, 0.14f, 0f, 0.04f, TransitionSpec(TransitionType.HOLD, 0))),
                StemRole.PIANO to listOf(
                    StageKeyframe(0L, -54f, 6f, 0.35f, 0f, 0.15f, TransitionSpec(TransitionType.HOLD, 0)),
                    StageKeyframe(1_500L, -54f, 6f, 0.35f, 0f, 0.15f, TransitionSpec(TransitionType.HOLD, 0)),
                    StageKeyframe(1_760L, 108f, -6f, 0.35f, 0f, 0.15f, TransitionSpec(TransitionType.RELOCATE, 260))
                ),
                StemRole.GUITAR to listOf(
                    StageKeyframe(0L, -124f, -8f, 0.45f, 0f, 0.18f, TransitionSpec(TransitionType.HOLD, 0)),
                    StageKeyframe(3_000L, -124f, -8f, 0.45f, 0f, 0.18f, TransitionSpec(TransitionType.HOLD, 0)),
                    StageKeyframe(5_000L, -152f, 4f, 0.42f, 0f, 0.18f, TransitionSpec(TransitionType.GLIDE, 2_000))
                ),
                StemRole.DRUMS to listOf(
                    StageKeyframe(0L, 56f, 14f, 0.25f, 0f, 0.12f, TransitionSpec(TransitionType.HOLD, 0)),
                    StageKeyframe(2_200L, 56f, 14f, 0.25f, 0f, 0.12f, TransitionSpec(TransitionType.HOLD, 0)),
                    StageKeyframe(2_340L, -56f, 14f, 0.25f, 0f, 0.12f, TransitionSpec(TransitionType.GATED_ALTERNATE, 140))
                ),
                StemRole.OTHER to listOf(StageKeyframe(0L, 162f, 20f, 0.50f, 0f, 0.24f, TransitionSpec(TransitionType.HOLD, 0)))
            )
        )
        assertTrue(StageScoreValidator.validate(animatedScore).isEmpty())

        // Verify absolute GATED_ALTERNATE interval floor (>= 500 ms) catches sub-500ms rapid switching
        val fastGated = animatedScore.copy(
            stems = animatedScore.stems.toMutableMap().apply {
                put(
                    StemRole.DRUMS,
                    listOf(
                        StageKeyframe(0L, 56f, 14f, 0.25f, 0f, 0.12f, TransitionSpec(TransitionType.HOLD, 0)),
                        StageKeyframe(2_200L, -56f, 14f, 0.25f, 0f, 0.12f, TransitionSpec(TransitionType.GATED_ALTERNATE, 140)),
                        StageKeyframe(2_450L, 56f, 14f, 0.25f, 0f, 0.12f, TransitionSpec(TransitionType.GATED_ALTERNATE, 140))
                    )
                )
            }
        )
        assertTrue(StageScoreValidator.validate(fastGated).any { it.contains("gatedAlternate interval") })

        // Verify octave-ambiguous rhythm drops beatConf strictly below 0.80
        val ambigFrames = sr * 25
        val ambigDrums = FloatArray(ambigFrames * 2)
        for (i in 0 until ambigFrames) {
            val t = i.toDouble() / sr
            // Alternating strong/weak pulse at 70 & 140 BPM (strong 70 BPM beat, sharp half-beat accents)
            val p1 = (t * 70.0 / 60.0) % 1.0
            val p2 = (t * 140.0 / 60.0) % 1.0
            val hit = (if (p1 < 0.04) 0.30f else 0f) + (if (p2 < 0.04) 0.24f else 0f)
            ambigDrums[i * 2] = hit * sin(2 * PI * 90.0 * t).toFloat()
            ambigDrums[i * 2 + 1] = ambigDrums[i * 2]
        }
        val ambigAnalysis = StemAnalyzer.analyze(
            mapOf(
                StemRole.DRUMS to ambigDrums,
                StemRole.BASS to FloatArray(ambigFrames * 2),
                StemRole.VOCALS to FloatArray(ambigFrames * 2),
                StemRole.OTHER to FloatArray(ambigFrames * 2)
            ),
            ambigFrames,
            sr
        )
        assertTrue("Octave-ambiguous beatConf (${ambigAnalysis.beatConfidence}) should stay < 0.80", ambigAnalysis.beatConfidence < 0.80f)

        val renderer = StageBinauralRenderer(sr)
        val out = renderer.render(stems, totalFrames, animatedScore)

        // Check HF first-difference click detector + short-window RMS flux spikes around 1.5s..5s transitions
        var maxSampleDelta = 0f
        var baselineSq = 0.0
        for (i in sr * 2 until (sr * 2 + sr / 2) * 2 step 2) {
            val d = abs(out[i] - out[i - 2])
            baselineSq += d * d
        }
        val rmsDeltaBaseline = sqrt(baselineSq / (sr / 2)).toFloat().coerceAtLeast(1e-4f)

        var maxFluxRatio = 0f
        val hop = 256
        var prevWinRms = rmsDeltaBaseline
        var f = sr // skip startup fade
        while (f + hop < totalFrames) {
            var acc = 0.0
            for (k in 0 until hop) {
                val i = (f + k) * 2
                val dl = abs(out[i] - out[i - 2])
                val dr = abs(out[i + 1] - out[i - 1])
                maxSampleDelta = max(maxSampleDelta, max(dl, dr))
                acc += dl * dl + dr * dr
            }
            val winRms = sqrt(acc / (hop * 2)).toFloat()
            val ratio = (winRms - prevWinRms) / rmsDeltaBaseline
            if (ratio > maxFluxRatio) maxFluxRatio = ratio
            prevWinRms = winRms
            f += hop
        }
        println("[M3 ARTIFACT CHECK] maxSampleStep=%.4f, maxFluxJumpRatio=%.2f".format(maxSampleDelta, maxFluxRatio))
        assertTrue("Detected click spike maxSampleDelta=$maxSampleDelta", maxSampleDelta < 0.35f)
        assertTrue("Detected spectral-flux discontinuity ratio=$maxFluxRatio", maxFluxRatio < 10.0f)
    }

    @Test
    fun streamReaderAndArbitraryChunkBinauralAdapterStayAlignedAndCrossfadeAtBoundary() {
        val sr = 44_100
        val tmpDir: File = Files.createTempDirectory("rivara_stream_test").toFile()
        try {
            val (stems, _) = synthCorpusTrack(CorpusArchetype.DENSE_EDM, variant = 0, seconds = 6, sampleRate = sr)
            val files = stems.mapValues { (role, buf) ->
                File(tmpDir, "${role.key}.wav").also { WavStemIo.writeStereoWav(it, buf, sr * 6, sr) }
            }

            // Read 44.1k stems into a 48k ExoPlayer audio sink
            val sinkSr = 48_000
            val reader = WavStemStreamReader(files, sinkSr)
            val adapter = BinauralStreamAdapter(sinkSr)
            val score = StageDirector.compose("stream_id", "EDM", "Test", "htdemucs_6s_v1", StemAnalyzer.analyze(stems, sr * 6, sr))

            // Crossfade from stereo mix -> stems starting at 500 ms
            adapter.scheduleStemActivation(enable = true, boundaryMs = 500L)

            val chunkFrames = 1152 // typical MP3 frame size (non-multiple of 256!)
            val stemChunk = LinkedHashMap<StemRole, FloatArray>()
            val dryBuf = FloatArray(chunkFrames * 2)
            var pos = 0L
            var crossedOver = false
            for (iter in 0 until 60) {
                reader.readAlignedBlock(pos, chunkFrames, stemChunk)
                for (i in 0 until chunkFrames * 2) dryBuf[i] = stemChunk[StemRole.VOCALS]!![i]
                val tel = adapter.processChunk(dryBuf, stemChunk, chunkFrames, score, pos, bypass = false)
                for (v in dryBuf) assertTrue(v.isFinite())
                if (iter > 35 && tel.usingStems) crossedOver = true
                pos += chunkFrames
            }
            assertTrue("Expected stereo-to-stems crossfade after boundary", crossedOver)
            reader.close()

            // Verify raw vs clamped HRTF live conditioning toggle produces finite output with different response
            val rCond = StageBinauralRenderer(sr, BundledResourceHrtfProvider, BundledResourceHrtfProvider.PACK_MIT_KEMAR, HrtfConditioningConfig.DEFAULT)
            val outCond = rCond.render(stems.mapValues { it.value.copyOf(sr * 2) }, sr, score)
            rCond.reset()
            rCond.updateHrtfConfig(BundledResourceHrtfProvider.PACK_MIT_KEMAR, HrtfConditioningConfig.RAW_UNCLAMPED)
            val outRaw = rCond.render(stems.mapValues { it.value.copyOf(sr * 2) }, sr, score)
            var diff = 0f
            for (i in outCond.indices) diff += abs(outCond[i] - outRaw[i])
            assertFalse("Raw unclamped HRIR must differ measurably from conditioned ITD+phase HRIR", diff < 1f)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
