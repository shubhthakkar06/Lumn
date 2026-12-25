package com.example.musicapp.audio.stems

import kotlinx.serialization.Serializable

/**
 * Discrete stem roles matching Meta HT-Demucs 4-stem and 6-stem channel layouts.
 * Ordinal/list order mirrors the neural model's output axis `[drums, bass, other, vocals, (guitar, piano)]`.
 */
@Serializable
enum class StemRole(val key: String, val displayName: String) {
    DRUMS("drums", "Drums"),
    BASS("bass", "Bass"),
    OTHER("other", "Other"),
    VOCALS("vocals", "Vocals"),
    GUITAR("guitar", "Guitar"),
    PIANO("piano", "Piano")
}

/** Weight precision tier offered when downloading separation models. */
@Serializable
enum class ModelQualityTier(val label: String, val description: String) {
    FP16_HIGH_QUALITY(
        label = "Recommended (FP16 Weights)",
        description = "Smallest 6-stem size (57 MB), near-FP32 accuracy (1.6e-4 max diff) & clean vocals/drums."
    ),
    QUANTIZED_INT8(
        label = "INT8 Dynamic Quantized (Opt-In)",
        description = "Quantized linear weights; ~2 dB more bleed on sparse instruments."
    )
}

/** Configuration for a downloadable HT-Demucs ONNX artifact. */
@Serializable
data class StemModelDescriptor(
    val id: String,
    val displayName: String,
    val modelVersion: String,
    val qualityTier: ModelQualityTier,
    val stemRoles: List<StemRole>,
    val sampleRate: Int = SeparationConfig.DEFAULT_SAMPLE_RATE,
    val segmentSeconds: Float = SeparationConfig.SEGMENT_SECONDS,
    val downloadUrl: String,
    val sha256: String,
    val approximateBytes: Long,
    val minDeviceRamMb: Long,
    val attribution: String = StemModelCatalog.META_DEMUCS_ATTRIBUTION
) {
    val fileName: String get() = "${id}_v${modelVersion}.onnx"
    val segmentSamples: Int get() = (sampleRate * segmentSeconds).toInt()
}

/** Tunable overlap-add and verification parameters (named constants, zero hidden magic numbers). */
object SeparationConfig {
    const val DEFAULT_SAMPLE_RATE = 44_100
    const val SEGMENT_SECONDS = 7.8f
    const val OVERLAP_RATIO = 0.25f
    const val TRANSITION_POWER = 1.0f
    const val MAX_RESIDUAL_RMS_RATIO = 0.02f
    const val LOW_RAM_THRESHOLD_MB = 5_120L
    const val MAX_STEM_CACHE_BYTES = 1_500L * 1024L * 1024L
}

/** Built-in configurable catalog of HT-Demucs ONNX model releases + attribution texts. */
object StemModelCatalog {
    const val MODEL_VERSION_6S = "htdemucs_6s_v1"
    const val MODEL_VERSION_4S = "htdemucs_4s_v1"

    const val META_DEMUCS_ATTRIBUTION =
        "Stem separation uses Meta Research Hybrid Transformer Demucs (HT-Demucs), licensed under the MIT License."
    const val MIT_KEMAR_ATTRIBUTION =
        "KEMAR HRTF measurements courtesy of Bill Gardner & Keith Martin, MIT Media Lab (MIT License)."
    const val SADIE_II_ATTRIBUTION =
        "SADIE II HRTF database courtesy of the University of York AudioLab, licensed under CC-BY-4.0."
    const val ONNXRUNTIME_ATTRIBUTION =
        "Inference powered by Microsoft ONNX Runtime, licensed under the MIT License."

    val ROLES_6S = listOf(
        StemRole.DRUMS,
        StemRole.BASS,
        StemRole.OTHER,
        StemRole.VOCALS,
        StemRole.GUITAR,
        StemRole.PIANO
    )

    val ROLES_4S = listOf(
        StemRole.DRUMS,
        StemRole.BASS,
        StemRole.OTHER,
        StemRole.VOCALS
    )

    // Default release URLs match `tools/export_htdemucs_onnx.py` outputs and can be overridden in Settings.
    val DEFAULT_MODELS = listOf(
        StemModelDescriptor(
            id = "htdemucs_6s_fp16",
            displayName = "HT-Demucs 6-Stem (FP16 Recommended)",
            modelVersion = MODEL_VERSION_6S,
            qualityTier = ModelQualityTier.FP16_HIGH_QUALITY,
            stemRoles = ROLES_6S,
            downloadUrl = "https://github.com/shubhthakkar06/Lumn/releases/download/models-v1/htdemucs_6s_fp16.onnx",
            sha256 = "d7b8d90bb84e809b85fb5eb2eda29313e993cc0ed3f20e4718161728d2fc8d7a",
            approximateBytes = 59_803_687L,
            minDeviceRamMb = SeparationConfig.LOW_RAM_THRESHOLD_MB
        ),
        StemModelDescriptor(
            id = "htdemucs_6s_int8",
            displayName = "HT-Demucs 6-Stem (INT8 Opt-In)",
            modelVersion = MODEL_VERSION_6S,
            qualityTier = ModelQualityTier.QUANTIZED_INT8,
            stemRoles = ROLES_6S,
            downloadUrl = "https://github.com/shubhthakkar06/Lumn/releases/download/models-v1/htdemucs_6s_int8.onnx",
            sha256 = "e2ed3abecd69981808bc1711d3ee256351f31a8caf3016e76cf3bb9c88650321",
            approximateBytes = 64_428_651L,
            minDeviceRamMb = SeparationConfig.LOW_RAM_THRESHOLD_MB
        ),
        StemModelDescriptor(
            id = "htdemucs_4s_fp16",
            displayName = "HT-Demucs 4-Stem (FP16 Recommended)",
            modelVersion = MODEL_VERSION_4S,
            qualityTier = ModelQualityTier.FP16_HIGH_QUALITY,
            stemRoles = ROLES_4S,
            downloadUrl = "https://github.com/shubhthakkar06/Lumn/releases/download/models-v1/htdemucs_fp16.onnx",
            sha256 = "3368644f09de6813528668d16967a3c0c136533ca76b94133f5c77cf563d4768",
            approximateBytes = 90_370_181L,
            minDeviceRamMb = 2_048L
        ),
        StemModelDescriptor(
            id = "htdemucs_4s_int8",
            displayName = "HT-Demucs 4-Stem (INT8 Opt-In)",
            modelVersion = MODEL_VERSION_4S,
            qualityTier = ModelQualityTier.QUANTIZED_INT8,
            stemRoles = ROLES_4S,
            downloadUrl = "https://github.com/shubhthakkar06/Lumn/releases/download/models-v1/htdemucs_int8.onnx",
            sha256 = "326ecab4e92f80a37ab2f747549c462d1ee4426f13506a4ec9450cbe9faf2836",
            approximateBytes = 84_910_445L,
            minDeviceRamMb = 2_048L
        )
    )

    /**
     * Selects the best model variant for this phone's RAM budget and requested quality tier.
     * Falls back automatically from 6-stem to 4-stem on low-RAM devices.
     */
    fun selectForDevice(
        totalRamMb: Long,
        tier: ModelQualityTier,
        urlOverrides: Map<String, String> = emptyMap(),
        shaOverrides: Map<String, String> = emptyMap()
    ): StemModelDescriptor {
        val want6s = totalRamMb >= SeparationConfig.LOW_RAM_THRESHOLD_MB
        val candidate = DEFAULT_MODELS.firstOrNull {
            val is6s = it.stemRoles.size == 6
            is6s == want6s && it.qualityTier == tier && totalRamMb >= it.minDeviceRamMb
        } ?: DEFAULT_MODELS.firstOrNull {
            it.stemRoles.size == 4 && it.qualityTier == tier
        } ?: DEFAULT_MODELS.first { it.id == "htdemucs_4s_int8" }

        return candidate.copy(
            downloadUrl = urlOverrides[candidate.id]?.takeIf { it.isNotBlank() } ?: candidate.downloadUrl,
            sha256 = shaOverrides[candidate.id]?.takeIf { it.isNotBlank() } ?: candidate.sha256
        )
    }

    fun cacheKey(trackId: String, modelVersion: String): String {
        val safeTrack = trackId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeVer = modelVersion.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "${safeTrack}__${safeVer}"
    }
}

/** Disk manifest persisted alongside cached separated stems (`manifest.json`). */
@Serializable
data class StemCacheManifest(
    val cacheKey: String,
    val trackId: String,
    val modelId: String,
    val modelVersion: String,
    val sampleRate: Int,
    val totalFrames: Int,
    val stemRoles: List<StemRole>,
    /** Pre-fold residual RMS / original RMS ratio from null-sum check. */
    val rawResidualRmsRatio: Float,
    /** Whether excess residual was folded into [StemRole.OTHER]. */
    val residualFoldedToOther: Boolean,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastAccessedMs: Long = System.currentTimeMillis(),
    val totalSizeBytes: Long = 0L
)
