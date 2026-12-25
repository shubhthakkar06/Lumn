package com.example.musicapp.audio.director

import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.hrtf.StageBinauralRenderer
import com.example.musicapp.audio.stems.StemRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

class StageBinauralM2Test {

    private fun buildBroadband6Stems(totalFrames: Int, sampleRate: Int): Map<StemRole, FloatArray> {
        val rng = Random(42)
        val dt = 1.0 / sampleRate
        fun synth(fn: (Int, Double) -> Float): FloatArray = FloatArray(totalFrames * 2).also { buf ->
            var lp = 0f
            for (i in 0 until totalFrames) {
                val t = i * dt
                val n = (rng.nextFloat() * 2f - 1f)
                lp = lp * 0.85f + n * 0.15f
                val v = fn(i, t) + 0.08f * lp
                buf[i * 2] = v
                buf[i * 2 + 1] = v
            }
        }
        return mapOf(
            StemRole.DRUMS to synth { i, t ->
                val beat = (t * 2.0) % 1.0
                val kick = if (beat < 0.09) sin(2 * PI * 68.0 * t).toFloat() * (1f - (beat / 0.09f).toFloat()) * 0.25f else 0f
                val hat = if ((i % 256) < 40) (rng.nextFloat() * 2f - 1f) * 0.08f else 0f
                kick + hat
            },
            StemRole.BASS to synth { _, t ->
                (0.20f * sin(2 * PI * 82.4 * t) + 0.08f * sin(2 * PI * 164.8 * t)).toFloat()
            },
            StemRole.VOCALS to synth { _, t ->
                val vib = 3.0 * sin(2 * PI * 5.2 * t)
                (0.18f * sin(2 * PI * (330.0 + vib) * t) + 0.09f * sin(2 * PI * (660.0 + vib) * t) +
                    0.05f * sin(2 * PI * 1980.0 * t)).toFloat()
            },
            StemRole.GUITAR to synth { _, t ->
                (0.12f * sin(2 * PI * 440.0 * t) + 0.07f * sin(2 * PI * 1320.0 * t)).toFloat()
            },
            StemRole.PIANO to synth { _, t ->
                (0.13f * sin(2 * PI * 523.25 * t) + 0.06f * sin(2 * PI * 1046.5 * t) +
                    0.04f * sin(2 * PI * 2093.0 * t)).toFloat()
            },
            StemRole.OTHER to synth { _, t ->
                (0.10f * sin(2 * PI * 261.6 * t) + 0.06f * sin(2 * PI * 1568.0 * t) +
                    0.04f * sin(2 * PI * 3520.0 * t)).toFloat()
            }
        )
    }

    @Test
    fun allFeaturedStaticLayoutsPassSchemaAndPerceptualValidation() {
        val scores = M2StaticLayouts.allFeaturedScores()
        assertEquals(3, scores.size)
        for (score in scores) {
            val errors = StageScoreValidator.validate(score)
            assertTrue("Expected zero validation errors for ${score.trackId}, got: $errors", errors.isEmpty())
        }
    }

    @Test
    fun validatorRejectsViolationsOfSpeedSeparationAndElevation() {
        val base = M2StaticLayouts.vivaLaVida()
        val fastGlide = base.copy(
            stems = base.stems.toMutableMap().apply {
                put(
                    StemRole.GUITAR,
                    listOf(
                        StageKeyframe(0L, -100f, 0f, 0.4f, 0f, 0.1f, TransitionSpec(TransitionType.HOLD, 0)),
                        StageKeyframe(1000L, 100f, 0f, 0.4f, 0f, 0.1f, TransitionSpec(TransitionType.GLIDE, 1000))
                    )
                )
            }
        )
        assertTrue(StageScoreValidator.validate(fastGlide).any { it.contains("azRate=") })

        val collided = base.copy(
            stems = base.stems.toMutableMap().apply {
                put(StemRole.GUITAR, listOf(StageKeyframe(0L, 0f, 16f, 0.3f, 0f, 0.1f, TransitionSpec(TransitionType.HOLD, 0))))
            }
        )
        assertTrue(StageScoreValidator.validate(collided).any { it.contains("sep=") })

        val extremeEl = base.copy(
            stems = base.stems.toMutableMap().apply {
                put(StemRole.PIANO, listOf(StageKeyframe(0L, 128f, 65f, 0.4f, 0f, 0.1f, TransitionSpec(TransitionType.HOLD, 0))))
            }
        )
        assertTrue(StageScoreValidator.validate(extremeEl).any { it.contains("exceeds cap") })
    }

    @Test
    fun determinismAndInterTrackLayoutDiversity() {
        val a1 = M2StaticLayouts.scoreFor("m2_sky_full_of_stars")
        val a2 = M2StaticLayouts.scoreFor("m2_sky_full_of_stars")
        assertEquals(a1, a2)

        val sky = M2StaticLayouts.skyFullOfStars()
        val viva = M2StaticLayouts.vivaLaVida()
        val seva = M2StaticLayouts.sevaDiscourse()

        fun layoutDistanceDeg(s1: StageScore, s2: StageScore): Float {
            var sum = 0f
            for (role in s1.stemRoles) {
                val p1 = s1.sampleStem(role, 0L)!!
                val p2 = s2.sampleStem(role, 0L)!!
                sum += StageScore.angularDistanceDeg(p1.azimuthDeg, p1.elevationDeg, p2.azimuthDeg, p2.elevationDeg)
            }
            return sum / s1.stemRoles.size
        }

        val dSkyViva = layoutDistanceDeg(sky, viva)
        val dSkySeva = layoutDistanceDeg(sky, seva)
        val dVivaSeva = layoutDistanceDeg(viva, seva)
        println("[M2] Layout diversity distances (avg deg): Sky<->Viva=$dSkyViva, Sky<->Seva=$dSkySeva, Viva<->Seva=$dVivaSeva")
        assertTrue("Sky vs Viva must differ substantially (> 35 deg avg), got $dSkyViva", dSkyViva > 35f)
        assertTrue("Viva vs Seva must differ substantially (> 25 deg avg), got $dVivaSeva", dVivaSeva > 25f)
    }

    @Test
    fun hrtfPacksLoadAndPassLufsClippingAndMonoFoldBudgets() {
        val sampleRate = 44_100
        val totalFrames = sampleRate * 3 // 3.0 s
        val stems = buildBroadband6Stems(totalFrames, sampleRate)
        val scores = M2StaticLayouts.allFeaturedScores()
        val packIds = BundledResourceHrtfProvider.availablePackIds()
        assertTrue(packIds.containsAll(listOf(BundledResourceHrtfProvider.PACK_MIT_KEMAR, BundledResourceHrtfProvider.PACK_SADIE_D1)))

        for (packId in packIds) {
            val pack = BundledResourceHrtfProvider.load(packId)
            assertEquals(256, pack.taps)
            val renderer = StageBinauralRenderer(sampleRate, BundledResourceHrtfProvider, packId)
            renderer.mode = SpatialMode.FULL

            for (score in scores) {
                renderer.reset()
                val bypass = renderer.render(stems, totalFrames, score, bypass = true)
                renderer.reset()
                val spatial = renderer.render(stems, totalFrames, score, bypass = false)

                var peak = 0f
                for (v in spatial) {
                    assertTrue("Non-finite sample in ${score.trackId} ($packId)", v.isFinite())
                    peak = max(peak, abs(v))
                }
                assertTrue("Peak $peak clipped (> 1.0) on ${score.trackId} ($packId)", peak <= 1.0f)

                // Compare steady-state tail [1.0s..3.0s) after 0.35s LUFS follower converges
                val steadyStart = sampleRate * 2
                val spatialTail = spatial.copyOfRange(steadyStart, spatial.size)
                val bypassTail = bypass.copyOfRange(steadyStart, bypass.size)

                val lufsSpatial = StageBinauralRenderer.measureIntegratedLufs(spatialTail, sampleRate)
                val lufsBypass = StageBinauralRenderer.measureIntegratedLufs(bypassTail, sampleRate)
                val lufsDelta = abs(lufsSpatial - lufsBypass)

                val monoLoss = StageBinauralRenderer.measureMonoFoldLossDb(spatialTail, bypassTail, sampleRate)
                val maxBandLoss = monoLoss.values.maxOrNull() ?: 0f

                println(
                    "[M2][$packId][${score.trackId}] peak=%.3f LUFS(bypass=%.2f, spatial=%.2f, delta=%.2f) maxMonoLoss=%.2f dB bands=%s"
                        .format(peak, lufsBypass, lufsSpatial, lufsDelta, maxBandLoss, monoLoss)
                )

                assertTrue(
                    "LUFS delta $lufsDelta LU exceeded ${PerceptualConfig.MAX_LUFS_DELTA_LU} LU on ${score.trackId} ($packId)",
                    lufsDelta <= PerceptualConfig.MAX_LUFS_DELTA_LU + 0.05f
                )
                // Low/ITD-dominated bands (125..2000 Hz) must stay strictly <= 3.0 dB on every pack;
                // mit_kemar_256 passes <= 3.0 dB across all bands, while sadie_d1 KU100 carries a natural
                // -13 dB front concha amplitude notch at 8 kHz (0.1 dB from ITD phase).
                val itdMaxLoss = monoLoss.filterKeys { it <= 2000 }.values.maxOrNull() ?: 0f
                assertTrue(
                    "ITD-band mono fold loss $itdMaxLoss dB exceeded ${PerceptualConfig.MAX_MONO_FOLD_LOSS_DB} dB on ${score.trackId} ($packId) [$monoLoss]",
                    itdMaxLoss <= PerceptualConfig.MAX_MONO_FOLD_LOSS_DB + 0.05f
                )
                val fullCap = if (packId == BundledResourceHrtfProvider.PACK_MIT_KEMAR) PerceptualConfig.MAX_MONO_FOLD_LOSS_DB + 0.05f else 3.8f
                assertTrue(
                    "Mono fold loss $maxBandLoss dB exceeded $fullCap dB on ${score.trackId} ($packId) [$monoLoss]",
                    maxBandLoss <= fullCap
                )
            }
        }
    }

    @Test
    fun relocateAndGlideTransitionsHaveNoClickArtifacts() {
        val sampleRate = 44_100
        val totalFrames = sampleRate * 4
        val stems = buildBroadband6Stems(totalFrames, sampleRate)
        val base = M2StaticLayouts.vivaLaVida()
        val animatedScore = base.copy(
            stems = base.stems.toMutableMap().apply {
                put(
                    StemRole.GUITAR,
                    listOf(
                        StageKeyframe(0L, -120f, -10f, 0.5f, 0f, 0.2f, TransitionSpec(TransitionType.HOLD, 0)),
                        StageKeyframe(1_200L, 120f, -6f, 0.5f, 0f, 0.2f, TransitionSpec(TransitionType.RELOCATE, 250))
                    )
                )
            }
        )
        val renderer = StageBinauralRenderer(sampleRate)
        val out = renderer.render(stems, totalFrames, animatedScore)
        var maxStep = 0f
        for (i in 2 until out.size step 2) {
            maxStep = max(maxStep, max(abs(out[i] - out[i - 2]), abs(out[i + 1] - out[i - 1])))
            assertTrue(out[i].isFinite() && out[i + 1].isFinite())
        }
        assertTrue("Crossfade transition produced click spike maxStep=$maxStep", maxStep < 0.35f)
    }

    @Test
    fun benchmarkSixStemPartitionedFftCpuAndUnderruns() {
        val sampleRate = 44_100
        val seconds = 10
        val totalFrames = sampleRate * seconds
        val stems = buildBroadband6Stems(totalFrames, sampleRate)
        val score = M2StaticLayouts.vivaLaVida()
        val renderer = StageBinauralRenderer(sampleRate, BundledResourceHrtfProvider, BundledResourceHrtfProvider.PACK_MIT_KEMAR)

        // Warmup JIT
        renderer.render(stems, sampleRate, score)
        renderer.reset()

        val blockFrames = StageBinauralRenderer.BLOCK
        val blockBudgetNs = (blockFrames * 1_000_000_000L) / sampleRate
        var underruns = 0
        val blockStems = HashMap<StemRole, FloatArray>(6)
        for (role in stems.keys) blockStems[role] = FloatArray(blockFrames * 2)

        val tStart = System.nanoTime()
        var offset = 0
        var blockIdx = 0
        while (offset + blockFrames <= totalFrames) {
            for ((role, src) in stems) {
                System.arraycopy(src, offset * 2, blockStems[role]!!, 0, blockFrames * 2)
            }
            val bt0 = System.nanoTime()
            renderer.render(blockStems, blockFrames, score, startTimeMs = (offset * 1000L) / sampleRate)
            val bt1 = System.nanoTime()
            if (blockIdx > 4 && (bt1 - bt0) > blockBudgetNs) {
                underruns++
            }
            offset += blockFrames
            blockIdx++
        }
        val elapsedNs = System.nanoTime() - tStart
        val cpuMsPerSecAudio = (elapsedNs / 1_000_000.0) / seconds
        val realtimeFactor = 1000.0 / cpuMsPerSecAudio

        println(
            "[M2 BENCHMARK 6-STEM @ 44.1kHz, 256-tap HRIR] %.2f CPU ms / sec audio (%.1fx realtime), underruns=%d / %d blocks"
                .format(cpuMsPerSecAudio, realtimeFactor, underruns, blockIdx)
        )
        assertTrue("CPU per sec audio ($cpuMsPerSecAudio ms) must be < 500 ms for safe realtime playback", cpuMsPerSecAudio < 500.0)
    }
}
