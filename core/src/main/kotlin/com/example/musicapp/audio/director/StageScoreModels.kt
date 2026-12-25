package com.example.musicapp.audio.director

import com.example.musicapp.audio.stems.StemRole
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * Perceptual rules and physical safety constraints for the Stage Director and Binaural Renderer.
 * All limits are exposed as named constants in one place for tuning via the listening harness.
 */
@Serializable
data class HrtfConditioningConfig(
    val itdClampEnabled: Boolean = true,
    val maxItdSeconds: Float = PerceptualConfig.MAX_EFFECTIVE_ITD_SECONDS,
    val highFreqPhaseAlignEnabled: Boolean = true,
    val phaseRolloffHz: Float = PerceptualConfig.ITD_PHASE_ROLLOFF_HZ
) {
    companion object {
        val DEFAULT = HrtfConditioningConfig()
        val RAW_UNCLAMPED = HrtfConditioningConfig(
            itdClampEnabled = false,
            highFreqPhaseAlignEnabled = false
        )
    }
}

object PerceptualConfig {
    const val STAGE_SCORE_SCHEMA_VERSION = 1

    // Angular velocity caps (glides)
    const val TYPICAL_GLIDE_AZ_DEG_PER_SEC = 20f
    const val HARD_CAP_AZ_DEG_PER_SEC = 30f
    const val HARD_CAP_EL_DEG_PER_SEC = 12f

    // Concurrency & dwell limits (prevents cocktail-party overload)
    const val MAX_SIMULTANEOUS_MOVERS = 2
    const val MIN_DWELL_MS = 4_000L
    const val PREFERRED_MAX_DWELL_MS = 8_000L

    // Transition timing (equal-power crossfade windows & absolute tempo-independent floor)
    const val MIN_RELOCATE_XFADE_MS = 150
    const val MAX_RELOCATE_XFADE_MS = 400
    const val MIN_GATED_ALT_XFADE_MS = 100
    const val MIN_GATED_ALT_INTERVAL_MS = 500L

    // Pairwise spatial separation, elevation & generic-HRTF rear confidence caps
    const val MIN_PAIRWISE_SEPARATION_DEG = 40f
    const val PREFERRED_SEPARATION_DEG = 60f
    const val MODERATE_ELEVATION_CAP_DEG = 35f
    const val REAR_AZIMUTH_THRESHOLD_DEG = 110f

    // Stem separation quality guard & psychoacoustic ITD/phase settings
    const val LOW_QUALITY_RESIDUAL_THRESHOLD = 0.08f
    const val SEVERE_RESIDUAL_THRESHOLD = 0.12f
    const val MAX_EFFECTIVE_ITD_SECONDS = 0.00038f
    const val ITD_PHASE_ROLLOFF_HZ = 1_500f
    const val MAX_MONO_FOLD_LOSS_DB = 3.0f
    const val MAX_LUFS_DELTA_LU = 1.0f
}

@Serializable
enum class TransitionType {
    HOLD,
    DRIFT,
    GLIDE,
    RELOCATE,
    GATED_ALTERNATE
}

@Serializable
data class TransitionSpec(
    val type: TransitionType,
    val durationMs: Int = 0
)

@Serializable
data class StageKeyframe(
    /** Keyframe timestamp in milliseconds from start of track. */
    val tMs: Long,
    /** Horizontal angle in [-180, +180]: 0 = front, +90 = right, -90 = left, +/-180 = rear. */
    val azimuthDeg: Float,
    /** Vertical angle in [-90, +90]: positive = overhead, negative = below ear level. */
    val elevationDeg: Float,
    /** Relative stage distance in [0.05, 1.0]. */
    val distance: Float,
    /** Trim relative to bypass unity stem sum, in dB (e.g. +2.5 dB for drop punch, -1.5 dB recess). */
    val gainTrimDb: Float,
    /** Room / early-reflection send ratio in [0.0, 1.0]. */
    val reverbSend: Float,
    val transition: TransitionSpec,
    /** Whether this stem is acoustically active during this segment (inactive silent stems are excluded from congestion checks). */
    val active: Boolean = true
)

@Serializable
data class StageSection(
    val label: String,
    val startMs: Long,
    val endMs: Long
)

/** Spatial intensity mode exposed in UI settings. */
@Serializable
enum class SpatialMode(val label: String) {
    OFF("Off"),
    SUBTLE("Subtle"),
    FULL("Full")
}

/** Binaural rendering architecture: Mix-Preserving Delta (default) vs legacy Full-Stem HRTF. */
@Serializable
enum class SpatialRenderMode(val label: String) {
    MIX_PRESERVING_DELTA("Mix-Preserving Delta"),
    FULL_STEM("Full-Stem HRTF")
}

/**
 * Deterministic, validated 3D spatial choreography score for one track (`TrackId + ModelVersion`).
 */
@Serializable
data class StageScore(
    val schemaVersion: Int = PerceptualConfig.STAGE_SCORE_SCHEMA_VERSION,
    val trackId: String,
    val title: String,
    val artist: String,
    val modelVersion: String,
    val seed: Long,
    val bpm: Float,
    val durationMs: Long,
    /** Confidence in [0, 1]; low confidence triggers restraint / azimuth-only fallback. */
    val confidence: Float,
    val hrtfPackId: String,
    val stemRoles: List<StemRole>,
    val sections: List<StageSection> = emptyList(),
    val stems: Map<StemRole, List<StageKeyframe>>,
    val rawResidualRmsRatio: Float = 0f,
    val azimuthOnly: Boolean = false,
    val lowConfidenceReason: String? = null,
    val beatConfidence: Float = 1f,
    val sectionConfidence: Float = 1f,
    val stemConfidences: Map<StemRole, Float> = emptyMap()
) {
    /** Evaluates linearly/smoothly interpolated target state for [role] at playback position [timeMs]. */
    fun sampleStem(role: StemRole, timeMs: Long): StageKeyframe? {
        val frames = stems[role].orEmpty()
        if (frames.isEmpty()) return null
        if (timeMs <= frames.first().tMs || frames.size == 1) return frames.first()
        var idx = frames.indexOfLast { it.tMs <= timeMs }
        if (idx < 0) idx = 0
        if (idx >= frames.lastIndex) return frames.last()

        val prev = frames[idx]
        val next = frames[idx + 1]
        val segDuration = (next.tMs - prev.tMs).coerceAtLeast(1L)
        return when (next.transition.type) {
            TransitionType.HOLD -> prev
            TransitionType.RELOCATE, TransitionType.GATED_ALTERNATE -> {
                val xfade = next.transition.durationMs.toLong().coerceAtLeast(1L)
                val endT = prev.tMs + xfade
                if (timeMs >= endT) next else prev
            }
            TransitionType.DRIFT, TransitionType.GLIDE -> {
                val moveDur = next.transition.durationMs.toLong().coerceIn(1L, segDuration)
                val alpha = ((timeMs - prev.tMs).toFloat() / moveDur).coerceIn(0f, 1f)
                val dAz = wrapAngleDeg(next.azimuthDeg - prev.azimuthDeg)
                StageKeyframe(
                    tMs = timeMs,
                    azimuthDeg = wrapAngleDeg(prev.azimuthDeg + dAz * alpha),
                    elevationDeg = prev.elevationDeg + (next.elevationDeg - prev.elevationDeg) * alpha,
                    distance = prev.distance + (next.distance - prev.distance) * alpha,
                    gainTrimDb = prev.gainTrimDb + (next.gainTrimDb - prev.gainTrimDb) * alpha,
                    reverbSend = prev.reverbSend + (next.reverbSend - prev.reverbSend) * alpha,
                    transition = next.transition,
                    active = prev.active || next.active
                )
            }
        }
    }

    companion object {
        fun wrapAngleDeg(deg: Float): Float {
            var a = (deg + 180f) % 360f
            if (a < 0f) a += 360f
            return a - 180f
        }

        fun angularDistanceDeg(az1: Float, el1: Float, az2: Float, el2: Float): Float {
            val dAz = abs(wrapAngleDeg(az1 - az2))
            val dEl = abs(el1 - el2)
            return kotlin.math.sqrt(dAz * dAz + dEl * dEl)
        }
    }
}

/** Validates a [StageScore] against schema invariants and all [PerceptualConfig] rules. */
object StageScoreValidator {
    fun validate(score: StageScore): List<String> {
        val errors = mutableListOf<String>()
        if (score.schemaVersion != PerceptualConfig.STAGE_SCORE_SCHEMA_VERSION) {
            errors += "Unsupported schemaVersion=${score.schemaVersion}"
        }
        if (score.trackId.isBlank()) errors += "trackId must not be blank"
        if (score.confidence !in 0f..1f) errors += "confidence=${score.confidence} out of [0,1]"
        if (score.stemRoles.isEmpty()) errors += "stemRoles must not be empty"

        val mildResidual = score.rawResidualRmsRatio > PerceptualConfig.LOW_QUALITY_RESIDUAL_THRESHOLD
        val severeResidual = score.rawResidualRmsRatio > PerceptualConfig.SEVERE_RESIDUAL_THRESHOLD
        if (severeResidual) {
            if (score.confidence >= 0.65f) {
                errors += "rawResidual=${score.rawResidualRmsRatio} > ${PerceptualConfig.SEVERE_RESIDUAL_THRESHOLD} must mark low confidence (<0.65), got ${score.confidence}"
            }
            if (!score.azimuthOnly) {
                errors += "rawResidual > 12% requires azimuthOnly=true restraint"
            }
        }
        val lowConf = score.confidence < 0.70f || severeResidual || score.azimuthOnly

        for (role in score.stemRoles) {
            val kfs = score.stems[role].orEmpty()
            if (kfs.isEmpty()) {
                errors += "Missing keyframes for active role $role"
                continue
            }
            for (i in kfs.indices) {
                val kf = kfs[i]
                if (kf.azimuthDeg !in -180f..180f) errors += "$role t=${kf.tMs}: az=${kf.azimuthDeg} out of [-180,180]"
                if (kf.elevationDeg !in -PerceptualConfig.MODERATE_ELEVATION_CAP_DEG..PerceptualConfig.MODERATE_ELEVATION_CAP_DEG) {
                    errors += "$role t=${kf.tMs}: el=${kf.elevationDeg} exceeds cap +/-${PerceptualConfig.MODERATE_ELEVATION_CAP_DEG}"
                }
                if (score.azimuthOnly && abs(kf.elevationDeg) > 0.5f) {
                    errors += "$role t=${kf.tMs}: elevation=${kf.elevationDeg} violates azimuthOnly restraint"
                }
                if (role == StemRole.VOCALS || role == StemRole.DRUMS || role == StemRole.BASS) {
                    if (abs(kf.azimuthDeg) > PerceptualConfig.REAR_AZIMUTH_THRESHOLD_DEG + 0.5f) {
                        errors += "$role t=${kf.tMs}: rear az=${kf.azimuthDeg} forbidden for vocals/rhythm stem"
                    }
                } else if (lowConf && abs(kf.azimuthDeg) > PerceptualConfig.REAR_AZIMUTH_THRESHOLD_DEG + 0.5f) {
                    errors += "$role t=${kf.tMs}: rear az=${kf.azimuthDeg} forbidden under low confidence / restraint"
                }
                if (mildResidual && role == StemRole.OTHER) {
                    if (abs(kf.azimuthDeg) > 20f || kf.reverbSend > 0.09f) {
                        errors += "OTHER t=${kf.tMs}: residual-folded stem must stay near front/center with low reverb when residual > 8%"
                    }
                }
                if (kf.distance !in 0.05f..1.0f) errors += "$role t=${kf.tMs}: distance=${kf.distance} out of [0.05,1.0]"
                if (i > 0) {
                    val prev = kfs[i - 1]
                    if (kf.tMs < prev.tMs) errors += "$role timestamps out of order (${prev.tMs} -> ${kf.tMs})"
                    if (kf.transition.type == TransitionType.RELOCATE && i < kfs.lastIndex) {
                        val nextMove = kfs[i + 1]
                        if (nextMove.transition.type != TransitionType.HOLD) {
                            val dwellMs = nextMove.tMs - (kf.tMs + kf.transition.durationMs)
                            if (dwellMs in 0 until PerceptualConfig.MIN_DWELL_MS) {
                                errors += "$role t=${kf.tMs}: dwell ${dwellMs}ms after relocate < ${PerceptualConfig.MIN_DWELL_MS}ms"
                            }
                        }
                    }
                    val dAz = abs(StageScore.wrapAngleDeg(kf.azimuthDeg - prev.azimuthDeg))
                    val dEl = abs(kf.elevationDeg - prev.elevationDeg)
                    val moveMs = kf.transition.durationMs.coerceAtLeast(1)
                    when (kf.transition.type) {
                        TransitionType.HOLD -> Unit
                        TransitionType.DRIFT, TransitionType.GLIDE -> {
                            val sec = moveMs / 1000f
                            val azRate = dAz / sec
                            val elRate = dEl / sec
                            if (azRate > PerceptualConfig.HARD_CAP_AZ_DEG_PER_SEC + 0.5f) {
                                errors += "$role t=${kf.tMs}: azRate=$azRate deg/s > cap ${PerceptualConfig.HARD_CAP_AZ_DEG_PER_SEC}"
                            }
                            if (elRate > PerceptualConfig.HARD_CAP_EL_DEG_PER_SEC + 0.5f) {
                                errors += "$role t=${kf.tMs}: elRate=$elRate deg/s > cap ${PerceptualConfig.HARD_CAP_EL_DEG_PER_SEC}"
                            }
                        }
                        TransitionType.RELOCATE -> {
                            if (moveMs !in PerceptualConfig.MIN_RELOCATE_XFADE_MS..PerceptualConfig.MAX_RELOCATE_XFADE_MS) {
                                errors += "$role t=${kf.tMs}: relocate xfade ${moveMs}ms outside [${PerceptualConfig.MIN_RELOCATE_XFADE_MS}, ${PerceptualConfig.MAX_RELOCATE_XFADE_MS}]"
                            }
                        }
                        TransitionType.GATED_ALTERNATE -> {
                            if (moveMs < PerceptualConfig.MIN_GATED_ALT_XFADE_MS) {
                                errors += "$role t=${kf.tMs}: gatedAlternate xfade ${moveMs}ms < ${PerceptualConfig.MIN_GATED_ALT_XFADE_MS}ms"
                            }
                            if (prev.transition.type == TransitionType.GATED_ALTERNATE &&
                                (kf.tMs - prev.tMs) < PerceptualConfig.MIN_GATED_ALT_INTERVAL_MS
                            ) {
                                errors += "$role t=${kf.tMs}: gatedAlternate interval ${kf.tMs - prev.tMs}ms < ${PerceptualConfig.MIN_GATED_ALT_INTERVAL_MS}ms"
                            }
                        }
                    }
                }
            }
        }

        // Check simultaneous movers and pairwise angular separation across sampled timestamps
        val checkTimes = score.stems.values.flatten().map { it.tMs }.distinct().sorted()
        for (t in checkTimes) {
            var activeMovers = 0
            val activePositions = mutableListOf<Pair<StemRole, StageKeyframe>>()
            for (role in score.stemRoles) {
                val kf = score.sampleStem(role, t) ?: continue
                if (kf.active) {
                    activePositions += role to kf
                }
                val rawList = score.stems[role].orEmpty()
                val seg = rawList.lastOrNull { it.tMs <= t }
                val next = rawList.firstOrNull { it.tMs > t }
                if (next != null && seg != null && next.transition.type != TransitionType.HOLD) {
                    val moved = abs(StageScore.wrapAngleDeg(next.azimuthDeg - seg.azimuthDeg)) > 1f ||
                        abs(next.elevationDeg - seg.elevationDeg) > 1f
                    if (moved && t < seg.tMs + next.transition.durationMs) {
                        activeMovers++
                    }
                }
            }
            if (activeMovers > PerceptualConfig.MAX_SIMULTANEOUS_MOVERS) {
                errors += "t=$t: $activeMovers simultaneous movers > ${PerceptualConfig.MAX_SIMULTANEOUS_MOVERS}"
            }
            for (a in activePositions.indices) {
                for (b in a + 1 until activePositions.size) {
                    val (ra, pa) = activePositions[a]
                    val (rb, pb) = activePositions[b]
                    val sep = StageScore.angularDistanceDeg(pa.azimuthDeg, pa.elevationDeg, pb.azimuthDeg, pb.elevationDeg)
                    if (sep < PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG - 0.5f) {
                        errors += "t=$t: $ra (${pa.azimuthDeg},${pa.elevationDeg}) & $rb (${pb.azimuthDeg},${pb.elevationDeg}) sep=$sep < ${PerceptualConfig.MIN_PAIRWISE_SEPARATION_DEG}"
                    }
                }
            }
        }
        return errors
    }
}
