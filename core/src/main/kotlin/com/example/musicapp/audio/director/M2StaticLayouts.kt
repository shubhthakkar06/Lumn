package com.example.musicapp.audio.director

import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.audio.stems.StemRole

/**
 * Hand-checked Milestone 2 (M2) static layouts for 3 contrasting tracks from the user's library,
 * derived directly from measured acoustic features (stereo width, stem RMS balances, spectral centroids)
 * rather than a uniform template.
 *
 * Measured features used:
 *  1) `A Sky Full of Stars - Coldplay.mp3`: dense wide EDM/piano pop (`mix_width = 0.701`, heavy piano + synth pads `other` + bright vocals).
 *     Because `mix_width` is already very wide (0.701), placements stay moderate so stereo depth doesn't collapse, with bass/drums tight pocket.
 *  2) `Viva La Vida.mp3`: orchestral pop-rock (`mix_width = 0.462`, prominent strings `other` 1662 Hz, high bright drums 9557 Hz -> placed upper-left, guitar 3890 Hz -> rear-left, piano rear-right).
 *  3) `Seva Cleans Our Mind ...mp3`: sparse mono vocal discourse (`mix_width = 0.053`, 99% vocals 1068 Hz) -> triggers **restraint** (`confidence = 0.52`, vocals centered intimate, minimal reverb).
 */
object M2StaticLayouts {

    data class TrackAcousticSummary(
        val trackId: String,
        val title: String,
        val artist: String,
        val bpm: Float,
        val durationMs: Long,
        val mixWidth: Float,
        val dominantRoles: String,
        val listeningNotes: String
    )

    val FEATURED_SUMMARIES = listOf(
        TrackAcousticSummary(
            trackId = "m2_sky_full_of_stars",
            title = "A Sky Full of Stars",
            artist = "Coldplay",
            bpm = 125f,
            durationMs = 268_000L,
            mixWidth = 0.701f,
            dominantRoles = "Piano (1323 Hz), Vocals (6253 Hz), EDM Synths/Other (470 Hz), Drums (3199 Hz)",
            listeningNotes = "Dense wide EDM: vocals sit cleanly front-elevated (+18°), bass anchored front-low (-26°), piano placed moderate forward-left (-48°), drums pocketed front-right (+46°), EDM pads gently diffused rear-right (+124°)."
        ),
        TrackAcousticSummary(
            trackId = "m2_viva_la_vida",
            title = "Viva La Vida",
            artist = "Coldplay",
            bpm = 138f,
            durationMs = 241_400L,
            mixWidth = 0.462f,
            dominantRoles = "Strings/Other (1662 Hz), Vocals (6618 Hz), Bright Drums (9557 Hz), Guitar (3890 Hz), Bass",
            listeningNotes = "Orchestral rock (note: drums are NOT on right): crisp bright drums/bells elevated left (-62°, +26°), sweeping strings front-right (+58°, +10°), guitar tucked back-left (-124°, -12°), piano rear-right (+128°, +20°)."
        ),
        TrackAcousticSummary(
            trackId = "m2_seva_discourse",
            title = "Seva Cleans Our Mind",
            artist = "Sant Param Hitkari",
            bpm = 80f,
            durationMs = 139_000L,
            mixWidth = 0.053f,
            dominantRoles = "Centered Solo Voice (1069 Hz, near-zero instruments)",
            listeningNotes = "Restraint demo on sparse mono-like track (confidence = 0.52): voice anchored cleanly front-center (+0°, +4°) with low reverb (0.06) and zero distracting movement."
        )
    )

    fun scoreFor(trackId: String, hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR): StageScore =
        when (trackId) {
            "m2_sky_full_of_stars" -> skyFullOfStars(hrtfPackId)
            "m2_viva_la_vida" -> vivaLaVida(hrtfPackId)
            "m2_seva_discourse" -> sevaDiscourse(hrtfPackId)
            else -> vivaLaVida(hrtfPackId)
        }

    fun allFeaturedScores(hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR): List<StageScore> =
        listOf(skyFullOfStars(hrtfPackId), vivaLaVida(hrtfPackId), sevaDiscourse(hrtfPackId))

    private fun kf(az: Float, el: Float, dist: Float, gainDb: Float = 0f, rev: Float = 0.14f, active: Boolean = true) =
        StageKeyframe(0L, az, el, dist, gainDb, rev, TransitionSpec(TransitionType.HOLD, 0), active = active)

    fun skyFullOfStars(hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR): StageScore = StageScore(
        trackId = "m2_sky_full_of_stars",
        title = "A Sky Full of Stars",
        artist = "Coldplay",
        modelVersion = StemModelCatalog.MODEL_VERSION_6S,
        seed = 0x4A119201L,
        bpm = 125f,
        durationMs = 268_000L,
        confidence = 0.88f,
        hrtfPackId = hrtfPackId,
        stemRoles = StemModelCatalog.ROLES_6S,
        sections = listOf(StageSection("Static Hand-Checked EDM Layout", 0L, 268_000L)),
        stems = mapOf(
            // Wide EDM restraints: bass (-26 el) vs vocals (+18 el) = 44 deg vertical sep; moderate azimuths preserve punch
            StemRole.VOCALS to listOf(kf(0f, 18f, 0.14f, gainDb = 0.4f, rev = 0.14f)),
            StemRole.BASS   to listOf(kf(0f, -26f, 0.12f, gainDb = 0.5f, rev = 0.04f)),
            StemRole.PIANO  to listOf(kf(-48f, 6f, 0.28f, gainDb = 0.0f, rev = 0.18f)),
            StemRole.DRUMS  to listOf(kf(46f, -10f, 0.24f, gainDb = 0.3f, rev = 0.10f)),
            StemRole.OTHER  to listOf(kf(122f, 22f, 0.52f, gainDb = -0.3f, rev = 0.28f)),
            StemRole.GUITAR to listOf(kf(-126f, -12f, 0.54f, gainDb = -0.5f, rev = 0.22f))
        )
    )

    fun vivaLaVida(hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR): StageScore = StageScore(
        trackId = "m2_viva_la_vida",
        title = "Viva La Vida",
        artist = "Coldplay",
        modelVersion = StemModelCatalog.MODEL_VERSION_6S,
        seed = 0x7E3B105CL,
        bpm = 138f,
        durationMs = 241_400L,
        confidence = 0.92f,
        hrtfPackId = hrtfPackId,
        stemRoles = StemModelCatalog.ROLES_6S,
        sections = listOf(StageSection("Static Hand-Checked Orchestral Layout", 0L, 241_400L)),
        stems = mapOf(
            // Orchestral separation: bright timpani/bells on upper-left (-62, +26), strings forward-right (+58, +10),
            // rhythm guitar back-left (-124, -12), piano back-right (+128, +20).
            StemRole.VOCALS to listOf(kf(0f, 16f, 0.14f, gainDb = 0.5f, rev = 0.16f)),
            StemRole.BASS   to listOf(kf(0f, -26f, 0.12f, gainDb = 0.3f, rev = 0.05f)),
            StemRole.DRUMS  to listOf(kf(-62f, 26f, 0.32f, gainDb = 0.2f, rev = 0.15f)),
            StemRole.OTHER  to listOf(kf(58f, 10f, 0.38f, gainDb = 0.2f, rev = 0.24f)),
            StemRole.GUITAR to listOf(kf(-124f, -12f, 0.50f, gainDb = -0.2f, rev = 0.20f)),
            StemRole.PIANO  to listOf(kf(128f, 20f, 0.56f, gainDb = -0.2f, rev = 0.24f))
        )
    )

    fun sevaDiscourse(hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR): StageScore = StageScore(
        trackId = "m2_seva_discourse",
        title = "Seva Cleans Our Mind",
        artist = "Sant Param Hitkari",
        modelVersion = StemModelCatalog.MODEL_VERSION_6S,
        seed = 0x19F084A2L,
        bpm = 80f,
        durationMs = 139_000L,
        confidence = 0.52f, // triggers low-confidence / mono sparse restraint
        hrtfPackId = hrtfPackId,
        stemRoles = StemModelCatalog.ROLES_6S,
        azimuthOnly = true,
        lowConfidenceReason = "Sparse mono vocal discourse (mix_width=0.053)",
        sections = listOf(StageSection("Sparse Restraint Static Layout", 0L, 139_000L)),
        stems = mapOf(
            // Restraint + Fix 4 guard: azimuth-only (el=0), no rear >110 deg, voice dead center, inactive backing muted
            StemRole.VOCALS to listOf(kf(0f, 0f, 0.10f, gainDb = 0.0f, rev = 0.06f, active = true)),
            StemRole.BASS   to listOf(kf(-46f, 0f, 0.24f, gainDb = 0.0f, rev = 0.02f, active = true)),
            StemRole.OTHER  to listOf(kf(46f, 0f, 0.28f, gainDb = 0.0f, rev = 0.05f, active = true)),
            StemRole.PIANO  to listOf(kf(92f, 0f, 0.38f, gainDb = 0.0f, rev = 0.07f, active = false)),
            StemRole.DRUMS  to listOf(kf(-92f, 0f, 0.42f, gainDb = 0.0f, rev = 0.05f, active = false)),
            StemRole.GUITAR to listOf(kf(-92f, 0f, 0.45f, gainDb = 0.0f, rev = 0.06f, active = false))
        )
    )
}
