package com.example.musicapp.audio

import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.director.SpatialRenderMode
import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import kotlinx.serialization.Serializable

/** Where the sound is going; the engine tunes itself to it. */
enum class OutputKind(val label: String) {
    HEADPHONES("Headphones"),
    EARBUDS("Earbuds"),
    SPEAKER("Phone speaker"),
    CAR("Car"),
    EXTERNAL_SPEAKER("Speaker")
}

enum class SoundMode(val label: String, val blurb: String) {
    LOSSLESS_MASTER("Lossless Master", "32-bit float studio curve, Sound Check leveling & micro-detail air"),
    SPATIAL_3D("3D Live Room", "Song-adaptive 3D stage (left/right/top/bottom), gentle pacing & dynamic beat peaks"),
    SPATIAL_AUDIO("Spatial Audio", "Apple-style out-of-head binaural soundstage with warm sub-bass"),
    CINEMATIC("Cinematic 3D", "Wide, out-of-head sound with a real room around it"),
    CONCERT("Concert Hall", "Big hall ambience, like hearing it live"),
    DEEP_BASS("Deep Bass", "Heavy, tight sub-bass without muddying vocals"),
    VOCAL("Vocal Focus", "Voices forward and clear, gentle ambience"),
    STUDIO("Studio Direct", "Bit-transparent: zero EQ or DSP processing"),
    CUSTOM("Custom", "Your own mastering sliders")
}

/**
 * User-facing sound settings. Values are in natural units so the UI and the DSP agree:
 * dB for tone and loudness, 0..1 for amounts. New fields carry defaults for backwards-compatible
 * JSON persistence.
 */
@Serializable
data class SoundSettings(
    val mode: SoundMode = SoundMode.LOSSLESS_MASTER,
    val bassDb: Float = 2.0f,
    val trebleDb: Float = 1.8f,
    val presenceDb: Float = 0.8f,
    /** 0 = original stereo, 1 = very wide. */
    val width: Float = 0.25f,
    /** 0 = dry, 1 = large room. */
    val space: Float = 0.12f,
    /** Headphone crossfeed / externalization, 0..1. */
    val surround: Float = 0.45f,
    /** Glue compression, 0..1. */
    val punch: Float = 0.25f,
    val loudnessDb: Float = 0.5f,
    /** High-frequency harmonic air & micro-transient detail, 0..1. */
    val clarity: Float = 0.35f,
    /** Beat-synchronized 3D room instrument stage motion (vocals & sub-bass anchored front), 0..1. */
    val room3d: Float = 0.0f,
    /** Apple Sound Check-style automatic RMS loudness leveling across quiet and loud masters. */
    val soundCheck: Boolean = true,
    /** Tune automatically to the connected output (speaker, buds, car…). */
    val adaptive: Boolean = true,
    /** Master M4 opt-in gate for Experimental 3D Stage (beta); off by default with obvious Bypass. */
    val experimentalStageBetaEnabled: Boolean = false,
    /** Binaural Stage Director mode (Off / Subtle / Full). */
    val spatialMode: SpatialMode = SpatialMode.OFF,
    /** Binaural rendering architecture (Mix-Preserving Delta vs legacy Full-Stem HRTF). */
    val spatialRenderMode: SpatialRenderMode = SpatialRenderMode.MIX_PRESERVING_DELTA,
    /** Stage Director delta mix & movement intensity scale [0.0..1.0]. */
    val spatialIntensity: Float = 1.0f,
    /** Enforces PerceptualConfig speed & concurrent mover caps when enabled. */
    val comfortCap: Boolean = true,
    /** Selected HRTF pack id (`mit_kemar_256` or `sadie_d1_256`). */
    val hrtfPackId: String = BundledResourceHrtfProvider.PACK_MIT_KEMAR,
    /** Compensate binaural stage for Android Spatializer head-tracking when supported. */
    val headTrackingEnabled: Boolean = false,
    /** Caps interaural time difference to PerceptualConfig.MAX_EFFECTIVE_ITD_SECONDS (0.5 ms). */
    val itdClampEnabled: Boolean = true,
    /** Aligns high-frequency interaural phase above 1.5 kHz to avoid mono-fold comb filtering. */
    val highFreqPhaseAlignEnabled: Boolean = true
) {
    companion object {
        fun preset(mode: SoundMode): SoundSettings = when (mode) {
            SoundMode.LOSSLESS_MASTER -> SoundSettings(
                mode = mode, bassDb = 1.8f, trebleDb = 1.5f, presenceDb = 0.6f,
                width = 0.2f, space = 0.0f, surround = 0.35f, punch = 0.15f,
                loudnessDb = 0f, clarity = 0.35f, room3d = 0f, soundCheck = true, adaptive = true
            )
            SoundMode.SPATIAL_3D -> SoundSettings(
                mode = mode, bassDb = 2.8f, trebleDb = 2.2f, presenceDb = 1.2f,
                width = 0.55f, space = 0.32f, surround = 0.72f, punch = 0.35f,
                loudnessDb = 0.6f, clarity = 0.42f, room3d = 0.78f, soundCheck = true, adaptive = true
            )
            SoundMode.SPATIAL_AUDIO -> SoundSettings(
                mode = mode, bassDb = 3.2f, trebleDb = 2.2f, presenceDb = 1.2f,
                width = 0.65f, space = 0.35f, surround = 0.85f, punch = 0.35f,
                loudnessDb = 0.8f, clarity = 0.4f, room3d = 0.30f, soundCheck = true, adaptive = true
            )
            SoundMode.CINEMATIC -> SoundSettings(
                mode = mode, bassDb = 4f, trebleDb = 2.5f, presenceDb = 1f,
                width = 0.45f, space = 0.4f, surround = 0.65f, punch = 0.45f,
                loudnessDb = 1.5f, clarity = 0.3f, room3d = 0.20f, soundCheck = true, adaptive = true
            )
            SoundMode.CONCERT -> SoundSettings(
                mode = mode, bassDb = 2f, trebleDb = 1.5f, presenceDb = 0.5f,
                width = 0.35f, space = 0.85f, surround = 0.55f, punch = 0.3f,
                loudnessDb = 1f, clarity = 0.2f, room3d = 0.25f, soundCheck = true, adaptive = true
            )
            SoundMode.DEEP_BASS -> SoundSettings(
                mode = mode, bassDb = 8f, trebleDb = 1.5f, presenceDb = 0f,
                width = 0.25f, space = 0.15f, surround = 0.4f, punch = 0.6f,
                loudnessDb = 1f, clarity = 0.25f, room3d = 0f, soundCheck = true, adaptive = true
            )
            SoundMode.VOCAL -> SoundSettings(
                mode = mode, bassDb = -1f, trebleDb = 2f, presenceDb = 4f,
                width = 0.1f, space = 0.12f, surround = 0.35f, punch = 0.35f,
                loudnessDb = 1f, clarity = 0.4f, room3d = 0f, soundCheck = true, adaptive = true
            )
            SoundMode.STUDIO -> SoundSettings(
                mode = mode, bassDb = 0f, trebleDb = 0f, presenceDb = 0f,
                width = 0f, space = 0f, surround = 0f, punch = 0f,
                loudnessDb = 0f, clarity = 0f, room3d = 0f, soundCheck = false, adaptive = false
            )
            SoundMode.CUSTOM -> SoundSettings(mode)
        }
    }

    /** What the DSP actually runs, after adapting to the output. */
    fun effective(output: OutputKind): DspParams {
        if (mode == SoundMode.STUDIO) return DspParams.BYPASS
        var bass = bassDb
        var treble = trebleDb
        var presence = presenceDb
        var w = width
        var room = space
        var crossfeed = surround
        var detail = clarity
        var stage3d = room3d
        if (adaptive) when (output) {
            OutputKind.SPEAKER -> {
                bass = minOf(bass, 2.5f)
                presence += 1.5f
                w = minOf(w, 0.25f)
                room *= 0.6f
                crossfeed = 0f
                stage3d *= 0.20f
            }
            OutputKind.EARBUDS -> {
                treble -= 0.4f
                detail = minOf(1f, detail + 0.08f)
                crossfeed = minOf(1f, crossfeed * 1.1f)
            }
            OutputKind.HEADPHONES -> Unit
            OutputKind.CAR -> {
                bass += 1.2f
                presence += 1.2f
                room *= 0.3f
                crossfeed = 0f
                stage3d *= 0.30f
            }
            OutputKind.EXTERNAL_SPEAKER -> {
                crossfeed = 0f
                room *= 0.65f
                stage3d *= 0.35f
            }
        } else if (output == OutputKind.SPEAKER || output == OutputKind.CAR || output == OutputKind.EXTERNAL_SPEAKER) {
            crossfeed = 0f
        }
        return DspParams(
            enabled = true,
            bassDb = bass.coerceIn(-8f, 12f),
            trebleDb = treble.coerceIn(-8f, 10f),
            presenceDb = presence.coerceIn(-6f, 8f),
            width = w.coerceIn(0f, 1f),
            space = room.coerceIn(0f, 1f),
            crossfeed = crossfeed.coerceIn(0f, 1f),
            punch = punch.coerceIn(0f, 1f),
            loudnessDb = loudnessDb.coerceIn(0f, 8f),
            clarity = detail.coerceIn(0f, 1f),
            room3d = stage3d.coerceIn(0f, 1f),
            soundCheck = soundCheck
        )
    }
}

data class DspParams(
    val enabled: Boolean,
    val bassDb: Float,
    val trebleDb: Float,
    val presenceDb: Float,
    val width: Float,
    val space: Float,
    val crossfeed: Float,
    val punch: Float,
    val loudnessDb: Float,
    val clarity: Float = 0f,
    val room3d: Float = 0f,
    val soundCheck: Boolean = false
) {
    companion object {
        val BYPASS = DspParams(false, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, false)
    }
}
