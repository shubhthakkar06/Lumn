package com.example.musicapp.audio.director

import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.audio.stems.WavStemIo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

@Serializable
data class RealTrackRegressionEntry(
    val slug: String,
    val title: String,
    val librosaBpm: Float,
    val librosaBoundsMs: List<Long>,
    val detectedBpm: Float,
    val detectedBoundsMs: List<Long>,
    val rawResidualRatio: Float,
    val analysis: TrackAnalysis
)

class RealAudioValidationTest {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    @Test
    fun validateRealTracksMeasureFullLengthAnalysisAndGenerateFixtures() {
        val evalRoot = File("../dist/eval_stems").takeIf { it.exists() }
            ?: File("dist/eval_stems").takeIf { it.exists() }
        val fullTrackDir = File("../dist/stems_sample/viva_la_vida").takeIf { it.exists() }
            ?: File("dist/stems_sample/viva_la_vida").takeIf { it.exists() }
        val fixtureOut = File("src/test/resources/fixtures/real_tracks_regression.json")

        // 1. Measure REAL full-length streaming JVM analysis time on 241.4s Viva La Vida 6-stem WAVs
        if (fullTrackDir != null && File(fullTrackDir, "vocals.wav").exists()) {
            val stemFiles = StemModelCatalog.ROLES_6S.associateWith { r -> File(fullTrackDir, "${r.key}.wav") }
            val tCold0 = System.nanoTime()
            val aCold = StemAnalyzer.analyzeStreaming(stemFiles, 44_100, rawResidualRmsRatio = 0.0953f)
            val coldMs = (System.nanoTime() - tCold0) / 1_000_000.0

            val tWarm0 = System.nanoTime()
            val aWarm = StemAnalyzer.analyzeStreaming(stemFiles, 44_100, rawResidualRmsRatio = 0.0953f)
            val warmMs = (System.nanoTime() - tWarm0) / 1_000_000.0

            println(
                "[GAP 3 FULL-LENGTH BENCHMARK] Viva La Vida (${aWarm.durationMs / 1000.0}s audio, 6 stems @ 44.1kHz, streaming <4MB RAM): " +
                    "cold=%.1f ms, warm=%.1f ms (%.1fx realtime), sections=%d, bpm=%.2f"
                        .format(coldMs, warmMs, aWarm.durationMs.toDouble() / warmMs, aWarm.sections.size, aWarm.bpm)
            )
            val scoreFull = StageDirector.compose("viva_full", "Viva La Vida", "Coldplay", StemModelCatalog.MODEL_VERSION_6S, aWarm)
            assertTrue(StageScoreValidator.validate(scoreFull).isEmpty())
            assertEquals(aCold.sections.size, aWarm.sections.size)
        }

        // 2. Evaluate all 12 separated real tracks against librosa reference & refresh cached CI fixtures
        if (evalRoot != null && File(evalRoot, "librosa_refs.json").exists()) {
            @Serializable
            data class LibRef(val name: String, val duration_ms: Long, val librosa_bpm: Float, val librosa_bounds_ms: List<Long>, val raw_residual_pct: Float)
            val refs = json.decodeFromString<Map<String, LibRef>>(File(evalRoot, "librosa_refs.json").readText())
            val entries = ArrayList<RealTrackRegressionEntry>()

            println("\n=== [GAP 1 REAL AUDIO VALIDATION: Kotlin StemAnalyzer vs librosa] ===")
            for ((slug, ref) in refs.toSortedMap()) {
                val tDir = File(evalRoot, slug)
                if (!tDir.exists()) continue
                val stemFiles = StemModelCatalog.ROLES_6S.associateWith { r -> File(tDir, "${r.key}.wav") }
                val resRatio = ref.raw_residual_pct / 100f
                val analysis = StemAnalyzer.analyzeStreaming(stemFiles, 44_100, rawResidualRmsRatio = resRatio)
                val score = StageDirector.compose(slug, ref.name, "", StemModelCatalog.MODEL_VERSION_6S, analysis)
                val valErrors = StageScoreValidator.validate(score)
                assertTrue("Real track $slug failed validation: $valErrors", valErrors.isEmpty())

                val bounds = analysis.sections.map { "${it.role.name}@${it.startMs}ms" }
                val minLenMs = analysis.sections.minOfOrNull { it.endMs - it.startMs } ?: 0L
                println(
                    "  %-28s | refBPM=%6.2f vs detBPM=%6.2f (beatConf=%.2f) | secCnt=%d (minLen=%.1fs) | %s vs libBounds=%s"
                        .format(
                            slug.take(28), ref.librosa_bpm, analysis.bpm,
                            analysis.beatConfidence, analysis.sections.size, minLenMs / 1000f,
                            bounds, ref.librosa_bounds_ms
                        )
                )
                entries += RealTrackRegressionEntry(
                    slug = slug,
                    title = ref.name,
                    librosaBpm = ref.librosa_bpm,
                    librosaBoundsMs = ref.librosa_bounds_ms,
                    detectedBpm = analysis.bpm,
                    detectedBoundsMs = analysis.sections.map { it.startMs },
                    rawResidualRatio = resRatio,
                    analysis = analysis
                )
            }
            if (entries.isNotEmpty()) {
                fixtureOut.parentFile?.mkdirs()
                fixtureOut.writeText(json.encodeToString(entries))
            }
        }
    }

    @Test
    fun ciRegressionOverCached12RealAudioTracks() {
        val fixtureFile = File("src/test/resources/fixtures/real_tracks_regression.json")
        if (!fixtureFile.exists()) {
            validateRealTracksMeasureFullLengthAnalysisAndGenerateFixtures()
        }
        val stream = javaClass.getResourceAsStream("/fixtures/real_tracks_regression.json")
            ?: fixtureFile.takeIf { it.exists() }?.inputStream()
            ?: throw IllegalStateException("Missing real_tracks_regression.json fixture")
        val entries = stream.use { json.decodeFromString<List<RealTrackRegressionEntry>>(it.bufferedReader().readText()) }
        assertTrue("Expected >= 10 real track regression fixtures, got ${entries.size}", entries.size >= 10)

        val scores = entries.map { e ->
            val s1 = StageDirector.compose(e.slug, e.title, "", StemModelCatalog.MODEL_VERSION_6S, e.analysis)
            val s2 = StageDirector.compose(e.slug, e.title, "", StemModelCatalog.MODEL_VERSION_6S, e.analysis)
            assertEquals("Determinism failed on real track ${e.slug}", s1, s2)
            val errs = StageScoreValidator.validate(s1)
            assertTrue("Validation errors on real track ${e.slug}: $errs", errs.isEmpty())
            s1
        }

        // Verify per-track real-audio layout diversity
        var pairSum = 0f
        var pairs = 0
        for (i in scores.indices) {
            for (j in i + 1 until scores.size) {
                var d = 0f
                for (r in scores[i].stemRoles) {
                    val p1 = scores[i].sampleStem(r, 0L)!!
                    val p2 = scores[j].sampleStem(r, 0L)!!
                    d += StageScore.angularDistanceDeg(p1.azimuthDeg, p1.elevationDeg, p2.azimuthDeg, p2.elevationDeg)
                }
                pairSum += d / scores[i].stemRoles.size
                pairs++
            }
        }
        val avgDist = pairSum / pairs
        println("[GAP 2 REAL FIXTURES n=${scores.size}] avgLayoutDist=%.2f deg".format(avgDist))
        assertTrue("Real track fixtures must produce distinct layouts (> 20 deg avg), got $avgDist", avgDist > 20f)
    }

    @Test
    fun validateFullLength8PlusSongsAndEnforceSectionMinimumRegression() {
        val fullRoot = File("../dist/eval_stems_full").takeIf { it.exists() }
            ?: File("dist/eval_stems_full").takeIf { it.exists() }
        val fullFixture = File("src/test/resources/fixtures/full_length_regression.json")

        if (fullRoot != null && File(fullRoot, "librosa_refs_full.json").exists()) {
            @Serializable
            data class LibFullRef(val name: String, val duration_ms: Long, val librosa_bpm: Float, val librosa_bounds_ms: List<Long>, val raw_residual_pct: Float)
            val refs = json.decodeFromString<Map<String, LibFullRef>>(File(fullRoot, "librosa_refs_full.json").readText())
            val outEntries = ArrayList<RealTrackRegressionEntry>()

            println("\n=== [FULL-LENGTH 3-5 MIN SONG VALIDATION: n=${refs.size}] ===")
            println("| Track | Dur(s) | Ref BPM | Det BPM | OctRatio | beatConf | Agreement | Top2Ratio | Sections | Section Lengths (s) | Static? |")
            for ((slug, ref) in refs.toSortedMap()) {
                val tDir = File(fullRoot, slug)
                if (!tDir.exists()) continue
                val stemFiles = StemModelCatalog.ROLES_6S.associateWith { r -> File(tDir, "${r.key}.wav") }
                val analysis = StemAnalyzer.analyzeStreaming(stemFiles, 44_100, rawResidualRmsRatio = ref.raw_residual_pct / 100f)

                val ratio = analysis.bpm / ref.librosa_bpm.coerceAtLeast(1f)
                val octLabel = when {
                    ratio in 0.93f..1.07f -> "1x"
                    ratio in 1.84f..2.16f -> "2x"
                    ratio in 0.46f..0.54f -> "0.5x"
                    else -> "other(%.2fx)".format(ratio)
                }
                val secLengths = analysis.sections.map { "%.1fs".format((it.endMs - it.startMs) / 1000f) }
                println(
                    "| %-30s | %6.1f | %7.2f | %7.2f | %-11s | %8.2f | %9.2f | %9.2f | %8d | %s | %-5s |"
                        .format(
                            slug.take(30), analysis.durationMs / 1000f, ref.librosa_bpm, analysis.bpm,
                            octLabel, analysis.beatConfidence, analysis.estimatorAgreement,
                            analysis.acTop2PeakRatio, analysis.sections.size, secLengths, analysis.isGenuinelyStatic
                        )
                )

                if (analysis.durationMs >= 120_000L && !analysis.isGenuinelyStatic) {
                    assertTrue(
                        "Full-length non-static track $slug (${analysis.durationMs}ms) had ${analysis.sections.size} < 3 sections",
                        analysis.sections.size >= 3
                    )
                }
                outEntries += RealTrackRegressionEntry(
                    slug = slug,
                    title = ref.name,
                    librosaBpm = ref.librosa_bpm,
                    librosaBoundsMs = ref.librosa_bounds_ms,
                    detectedBpm = analysis.bpm,
                    detectedBoundsMs = analysis.sections.map { it.startMs },
                    rawResidualRatio = ref.raw_residual_pct / 100f,
                    analysis = analysis
                )
            }
            if (outEntries.isNotEmpty()) {
                fullFixture.parentFile?.mkdirs()
                fullFixture.writeText(json.encodeToString(outEntries))
            }
        }

        // CI regression over cached full-length tracks
        val stream = javaClass.getResourceAsStream("/fixtures/full_length_regression.json")
            ?: fullFixture.takeIf { it.exists() }?.inputStream()
        if (stream != null) {
            val fullEntries = stream.use { json.decodeFromString<List<RealTrackRegressionEntry>>(it.bufferedReader().readText()) }
            assertTrue("Expected >= 8 full-length tracks in fixture, got ${fullEntries.size}", fullEntries.size >= 8)
            for (e in fullEntries) {
                assertTrue("Expected track >= 120s in full-length set (${e.slug}=${e.analysis.durationMs}ms)", e.analysis.durationMs >= 120_000L)
                if (!e.analysis.isGenuinelyStatic) {
                    assertTrue(
                        "Regression: full track ${e.slug} produced ${e.analysis.sections.size} < 3 sections",
                        e.analysis.sections.size >= 3
                    )
                }
                val errs = StageScoreValidator.validate(StageDirector.compose(e.slug, e.title, "", StemModelCatalog.MODEL_VERSION_6S, e.analysis))
                assertTrue("StageScore validation failed on ${e.slug}: $errs", errs.isEmpty())
            }
        }

        // Verify genuinely static >= 120s track is allowed < 3 sections
        val sr = 44_100
        val staticFrames = sr * 130 // 130s steady drone (no spectral change, flat dynamic range)
        val staticDrone = FloatArray(staticFrames * 2) { idx ->
            val t = (idx / 2).toDouble() / sr
            (0.14 * kotlin.math.sin(2.0 * kotlin.math.PI * 110.0 * t) + 0.08 * kotlin.math.sin(2.0 * kotlin.math.PI * 220.0 * t)).toFloat()
        }
        val zero = FloatArray(staticFrames * 2)
        val staticStems = mapOf(
            StemRole.VOCALS to zero, StemRole.BASS to zero, StemRole.DRUMS to zero,
            StemRole.GUITAR to zero, StemRole.PIANO to zero, StemRole.OTHER to staticDrone
        )
        val staticAnalysis = StemAnalyzer.analyze(staticStems, staticFrames, sr)
        assertTrue("Expected stationary drone to satisfy isGenuinelyStatic", staticAnalysis.isGenuinelyStatic)
        assertTrue("Static 130s track may have < 3 sections (got ${staticAnalysis.sections.size})", staticAnalysis.sections.size in 1..2)

        // Verify a 40s clip may legitimately produce 1-2 sections
        val clipFrames = sr * 40
        val clipStems = staticStems.mapValues { (role, _) ->
            FloatArray(clipFrames * 2) { idx ->
                val t = (idx / 2).toDouble() / sr
                if (role == StemRole.VOCALS) (0.15 * kotlin.math.sin(2.0 * kotlin.math.PI * 330.0 * t)).toFloat() else 0.01f
            }
        }
        val clipAnalysis = StemAnalyzer.analyze(clipStems, clipFrames, sr)
        assertTrue("40s clip may legitimately produce 1-2 sections (got ${clipAnalysis.sections.size})", clipAnalysis.sections.size in 1..2)
    }
}
