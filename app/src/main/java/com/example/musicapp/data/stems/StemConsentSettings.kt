package com.example.musicapp.data.stems

import android.content.Context
import android.content.SharedPreferences
import androidx.work.WorkManager
import com.example.musicapp.BuildConfig
import com.example.musicapp.audio.stems.ModelQualityTier
import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.audio.stems.StemModelDescriptor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Explicit user consent & lifecycle preferences for downloadable neural stem separation models.
 *
 * - Download is gated strictly behind [consentGranted] (`false` by default).
 * - Defaults to Wi-Fi only (`wifiOnly = true`) and Balanced INT8 quality.
 * - [optOutAndPurge] cancels pending jobs and deletes all downloaded `.onnx` weights + cached stems.
 */
class StemConsentSettings private constructor(private val context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _consentGranted = MutableStateFlow(loadInitialConsent())
    val consentGranted: StateFlow<Boolean> = _consentGranted.asStateFlow()

    private val _firstRunPromptShown = MutableStateFlow(
        BuildConfig.BUNDLED_MODEL || prefs.getBoolean(KEY_FIRST_RUN_PROMPT_SHOWN, false)
    )
    val firstRunPromptShown: StateFlow<Boolean> = _firstRunPromptShown.asStateFlow()

    private val _developerUnlocked = MutableStateFlow(prefs.getBoolean(KEY_DEVELOPER_UNLOCKED, false))
    val developerUnlocked: StateFlow<Boolean> = _developerUnlocked.asStateFlow()

    private val _wifiOnly = MutableStateFlow(prefs.getBoolean(KEY_WIFI_ONLY, true))
    val wifiOnly: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    private val _requireCharging = MutableStateFlow(prefs.getBoolean(KEY_REQUIRE_CHARGING, false))
    val requireCharging: StateFlow<Boolean> = _requireCharging.asStateFlow()

    private val _qualityTier = MutableStateFlow(loadTier())
    val qualityTier: StateFlow<ModelQualityTier> = _qualityTier.asStateFlow()

    private val _urlOverrides = MutableStateFlow(loadMap(PREFIX_URL))
    val urlOverrides: StateFlow<Map<String, String>> = _urlOverrides.asStateFlow()

    private val _shaOverrides = MutableStateFlow(loadMap(PREFIX_SHA))
    val shaOverrides: StateFlow<Map<String, String>> = _shaOverrides.asStateFlow()

    private fun loadInitialConsent(): Boolean {
        if (BuildConfig.BUNDLED_MODEL && !prefs.contains(KEY_CONSENT)) {
            prefs.edit().putBoolean(KEY_CONSENT, true).apply()
            return true
        }
        return prefs.getBoolean(KEY_CONSENT, false)
    }

    fun markFirstRunPromptShown() {
        _firstRunPromptShown.value = true
        prefs.edit().putBoolean(KEY_FIRST_RUN_PROMPT_SHOWN, true).apply()
    }

    fun unlockDeveloperOptions() {
        _developerUnlocked.value = true
        prefs.edit().putBoolean(KEY_DEVELOPER_UNLOCKED, true).apply()
    }

    fun lockDeveloperOptions() {
        _developerUnlocked.value = false
        prefs.edit().putBoolean(KEY_DEVELOPER_UNLOCKED, false).apply()
    }

    private fun loadTier(): ModelQualityTier = runCatching {
        ModelQualityTier.valueOf(
            prefs.getString(KEY_QUALITY_TIER, ModelQualityTier.FP16_HIGH_QUALITY.name)
                ?: ModelQualityTier.FP16_HIGH_QUALITY.name
        )
    }.getOrDefault(ModelQualityTier.FP16_HIGH_QUALITY)

    private fun loadMap(prefix: String): Map<String, String> =
        StemModelCatalog.DEFAULT_MODELS.mapNotNull { model ->
            prefs.getString("$prefix${model.id}", null)?.takeIf { it.isNotBlank() }?.let { model.id to it }
        }.toMap()

    fun grantConsent() {
        _consentGranted.value = true
        prefs.edit().putBoolean(KEY_CONSENT, true).apply()
    }

    fun setWifiOnly(enabled: Boolean) {
        _wifiOnly.value = enabled
        prefs.edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
    }

    fun setRequireCharging(enabled: Boolean) {
        _requireCharging.value = enabled
        prefs.edit().putBoolean(KEY_REQUIRE_CHARGING, enabled).apply()
    }

    fun setQualityTier(tier: ModelQualityTier) {
        _qualityTier.value = tier
        prefs.edit().putString(KEY_QUALITY_TIER, tier.name).apply()
    }

    fun setModelUrlOverride(modelId: String, url: String) {
        val clean = url.trim()
        prefs.edit().apply {
            if (clean.isBlank()) remove("$PREFIX_URL$modelId") else putString("$PREFIX_URL$modelId", clean)
        }.apply()
        _urlOverrides.value = loadMap(PREFIX_URL)
    }

    fun setModelSha256Override(modelId: String, sha256: String) {
        val clean = sha256.trim().lowercase()
        prefs.edit().apply {
            if (clean.isBlank()) remove("$PREFIX_SHA$modelId") else putString("$PREFIX_SHA$modelId", clean)
        }.apply()
        _shaOverrides.value = loadMap(PREFIX_SHA)
    }

    fun resolvedDescriptor(totalRamMb: Long): StemModelDescriptor =
        StemModelCatalog.selectForDevice(
            totalRamMb = totalRamMb,
            tier = _qualityTier.value,
            urlOverrides = _urlOverrides.value,
            shaOverrides = _shaOverrides.value
        )

    /**
     * Explicit opt-out: revokes consent, cancels queued separation work, and removes all
     * downloaded ONNX model files and separated stem caches from disk.
     */
    fun optOutAndPurge() {
        _consentGranted.value = false
        prefs.edit().putBoolean(KEY_CONSENT, false).apply()

        runCatching { WorkManager.getInstance(context).cancelAllWorkByTag(WORK_TAG_STEMS) }
        val modelManager = StemModelManager.getInstance(context)
        if (!modelManager.isBundledModeActive()) {
            File(context.filesDir, "models").deleteRecursively()
        }
        StemDiskCache.getInstance(context).deleteAll()
        modelManager.refreshStatus()
        StemSeparationScheduler.clearAllStatuses()
    }

    companion object {
        private const val PREFS_NAME = "rivara_stem_director"
        private const val KEY_CONSENT = "consent_granted"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_REQUIRE_CHARGING = "require_charging"
        private const val KEY_QUALITY_TIER = "quality_tier"
        private const val KEY_FIRST_RUN_PROMPT_SHOWN = "first_run_3d_prompt_shown"
        private const val KEY_DEVELOPER_UNLOCKED = "developer_options_unlocked"
        private const val PREFIX_URL = "url_"
        private const val PREFIX_SHA = "sha_"
        const val WORK_TAG_STEMS = "rivara_stem_separation"

        @Volatile
        private var instance: StemConsentSettings? = null

        fun getInstance(context: Context): StemConsentSettings {
            val appCtx = context.applicationContext
            val existing = instance
            if (existing != null && existing.context === appCtx) return existing
            return synchronized(this) {
                val cur = instance
                if (cur != null && cur.context === appCtx) cur
                else StemConsentSettings(appCtx).also { instance = it }
            }
        }
    }
}
