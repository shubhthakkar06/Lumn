package com.example.musicapp.data.stems

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import com.example.musicapp.BuildConfig
import com.example.musicapp.audio.stems.SeparationConfig
import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.audio.stems.StemModelDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

sealed interface ModelDownloadState {
    object NeedsConsent : ModelDownloadState
    data class NotDownloaded(val descriptor: StemModelDescriptor) : ModelDownloadState
    data class Downloading(
        val descriptor: StemModelDescriptor,
        val progress: Float,
        val bytesRead: Long,
        val totalBytes: Long
    ) : ModelDownloadState
    data class Verifying(val descriptor: StemModelDescriptor) : ModelDownloadState
    data class Ready(
        val descriptor: StemModelDescriptor,
        val modelFile: File,
        val actualSha256: String,
        val isBundled: Boolean = false
    ) : ModelDownloadState
    data class Failed(val descriptor: StemModelDescriptor, val message: String) : ModelDownloadState
}

/**
 * Manages versioned ONNX HT-Demucs model downloads with explicit consent, RAM selection
 * (6-stem vs low-RAM 4-stem), Wi-Fi gating, atomic temp-file writes, and SHA-256 verification.
 */
class StemModelManager private constructor(private val context: Context) {
    private val consent = StemConsentSettings.getInstance(context)
    private val modelsDir = File(context.filesDir, "models").apply { if (!exists()) mkdirs() }
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.MINUTES)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NeedsConsent)
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    private val _bundledError = MutableStateFlow<String?>(null)
    val bundledError: StateFlow<String?> = _bundledError.asStateFlow()

    private val bundledMutex = Mutex()
    @Volatile
    private var bundledFallbackToDownload: Boolean = false

    @Volatile
    internal var isBundledBuildProvider: () -> Boolean = { BuildConfig.BUNDLED_MODEL }

    @Volatile
    internal var bundledAssetOpener: (String) -> InputStream = { assetPath -> context.assets.open(assetPath) }

    init {
        refreshStatus()
    }

    fun isBundledModeActive(): Boolean = isBundledBuildProvider() && !bundledFallbackToDownload

    @Volatile
    internal var bundledDescriptorProvider: () -> StemModelDescriptor = {
        StemModelCatalog.DEFAULT_MODELS.first { it.id == "htdemucs_6s_fp16" }
    }

    private fun bundledDescriptor(): StemModelDescriptor = bundledDescriptorProvider()

    fun deviceTotalRamMb(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 4_096L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return (info.totalMem / (1024L * 1024L)).coerceAtLeast(1024L)
    }

    fun activeDescriptor(): StemModelDescriptor =
        if (isBundledModeActive()) bundledDescriptor() else consent.resolvedDescriptor(deviceTotalRamMb())

    fun modelFileFor(descriptor: StemModelDescriptor): File =
        File(modelsDir, descriptor.fileName)

    fun refreshStatus() {
        if (isBundledModeActive()) {
            val desc = bundledDescriptor()
            val file = modelFileFor(desc)
            val shaFile = File(modelsDir, "${desc.fileName}.sha256")
            val storedSha = runCatching { shaFile.readText().trim().lowercase() }.getOrDefault("")
            val expectedSha = desc.sha256.trim().lowercase()
            _state.value = if (file.exists() && file.length() > 1024L && (expectedSha.isBlank() || storedSha == expectedSha)) {
                ModelDownloadState.Ready(desc, file, storedSha, isBundled = true)
            } else {
                ModelDownloadState.Verifying(desc)
            }
            return
        }
        if (!consent.consentGranted.value) {
            _state.value = ModelDownloadState.NeedsConsent
            return
        }
        val desc = activeDescriptor()
        val file = modelFileFor(desc)
        _state.value = if (file.exists() && file.length() > 1024L) {
            val shaFile = File(modelsDir, "${desc.fileName}.sha256")
            val storedSha = runCatching { shaFile.readText().trim() }.getOrDefault("")
            ModelDownloadState.Ready(desc, file, storedSha)
        } else {
            ModelDownloadState.NotDownloaded(desc)
        }
    }

    /**
     * In the `bundledModel` build type, streams the packaged 6-stem model from APK assets to
     * `filesDir/models/` in 16 KB chunks and verifies its SHA-256 against the bundled manifest.
     * On any failure, marks fallback so normal download flow takes over with a specific error.
     */
    suspend fun ensureBundledModelInstalledIfApplicable(): Result<File> = withContext(Dispatchers.IO) {
        if (!isBundledBuildProvider()) {
            return@withContext Result.failure(IllegalStateException("Not a bundledModel build."))
        }
        if (bundledFallbackToDownload) {
            return@withContext Result.failure(
                IllegalStateException(_bundledError.value ?: "Bundled model install previously failed; using download fallback.")
            )
        }
        bundledMutex.withLock {
            if (bundledFallbackToDownload) {
                return@withContext Result.failure(
                    IllegalStateException(_bundledError.value ?: "Bundled model install previously failed; using download fallback.")
                )
            }
            val desc = bundledDescriptor()
            val target = modelFileFor(desc)
            val shaMarker = File(modelsDir, "${desc.fileName}.sha256")
            val tmp = File(modelsDir, "${desc.fileName}.bundled.tmp")

            runCatching {
                val manifestJson = bundledAssetOpener("models/manifest.json").use { input ->
                    input.readBytes().toString(Charsets.UTF_8)
                }
                val root = JSONObject(manifestJson)
                val models = root.optJSONArray("models")
                    ?: throw IllegalStateException("Bundled manifest missing 'models' array.")
                var manifestEntry: JSONObject? = null
                for (i in 0 until models.length()) {
                    val item = models.optJSONObject(i) ?: continue
                    if (item.optString("id") == desc.id) {
                        manifestEntry = item
                        break
                    }
                }
                val entry = manifestEntry
                    ?: throw IllegalStateException("Bundled manifest missing entry for ${desc.id}.")
                val manifestSha = entry.optString("sha256", "").trim().lowercase()
                if (!SHA256_HEX_REGEX.matches(manifestSha)) {
                    throw IllegalStateException("Bundled manifest has invalid sha256 for ${desc.id}.")
                }
                val catalogSha = desc.sha256.trim().lowercase()
                if (catalogSha.isNotBlank() && manifestSha != catalogSha) {
                    throw SecurityException("Bundled manifest sha256 mismatch vs catalog: expected ${catalogSha.take(12)}…, got ${manifestSha.take(12)}…")
                }
                val expectedBytes = entry.optLong("bytes", -1L)

                if (target.exists() && shaMarker.exists() &&
                    runCatching { shaMarker.readText().trim().lowercase() }.getOrDefault("") == manifestSha &&
                    (expectedBytes <= 0L || target.length() == expectedBytes)
                ) {
                    _bundledError.value = null
                    _state.value = ModelDownloadState.Ready(desc, target, manifestSha, isBundled = true)
                    return@runCatching target
                }

                _state.value = ModelDownloadState.Verifying(desc)
                if (!modelsDir.exists()) modelsDir.mkdirs()

                val neededBytes = (if (expectedBytes > 0L) expectedBytes else desc.approximateBytes) + 16L * 1024L * 1024L
                val availBytes = runCatching {
                    val stat = StatFs(modelsDir.absolutePath)
                    if (stat.blockCountLong > 0L) stat.availableBytes else Long.MAX_VALUE
                }.getOrDefault(Long.MAX_VALUE)
                if (availBytes < neededBytes) {
                    throw IllegalStateException("No storage: ${availBytes / (1024 * 1024)} MB free, need ${neededBytes / (1024 * 1024)} MB to unpack ${desc.fileName}.")
                }

                val buf = ByteArray(16_384)
                val md = MessageDigest.getInstance("SHA-256")
                var bytesCopied = 0L
                bundledAssetOpener("models/htdemucs_6s_fp16.onnx").use { input ->
                    FileOutputStream(tmp).use { out ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            bytesCopied += n
                        }
                        out.fd.sync()
                    }
                }
                if (bytesCopied <= 0L || (expectedBytes > 0L && bytesCopied != expectedBytes)) {
                    throw IllegalStateException("Bundled asset size mismatch for ${desc.fileName}: expected $expectedBytes bytes, copied $bytesCopied bytes.")
                }

                val streamSha = md.digest().joinToString("") { "%02x".format(it) }
                if (streamSha != manifestSha) {
                    throw SecurityException("Bundled SHA-256 mismatch for ${desc.fileName}: expected ${manifestSha.take(12)}…, got ${streamSha.take(12)}…")
                }
                // Re-verify persisted temp file from flash with bounded buffer before atomic promote.
                val fileSha = sha256Hex(tmp)
                if (fileSha != manifestSha) {
                    throw SecurityException("Bundled SHA-256 verify mismatch on disk for ${desc.fileName}: expected ${manifestSha.take(12)}…, got ${fileSha.take(12)}…")
                }

                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    FileInputStream(tmp).use { src ->
                        FileOutputStream(target).use { dst ->
                            while (true) {
                                val n = src.read(buf)
                                if (n < 0) break
                                dst.write(buf, 0, n)
                            }
                            dst.fd.sync()
                        }
                    }
                    tmp.delete()
                }
                shaMarker.writeText(fileSha)
                _bundledError.value = null
                _state.value = ModelDownloadState.Ready(desc, target, fileSha, isBundled = true)
                target
            }.onFailure { err ->
                tmp.delete()
                target.delete()
                shaMarker.delete()
                bundledFallbackToDownload = true
                val msg = "Bundled model install failed (${err.message ?: err.javaClass.simpleName}). Falling back to download."
                _bundledError.value = msg
                val fallbackDesc = consent.resolvedDescriptor(deviceTotalRamMb())
                _state.value = if (consent.consentGranted.value) {
                    ModelDownloadState.Failed(fallbackDesc, msg)
                } else {
                    ModelDownloadState.NeedsConsent
                }
            }
        }
    }

    fun isUnmeteredNetwork(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    /**
     * Ensures the active ONNX model is present and SHA-256 verified on disk.
     * Refuses to download unless explicit user consent is granted and Wi-Fi constraint is satisfied.
     */
    fun isRamTooLowFor6Stem(): Boolean =
        deviceTotalRamMb() < SeparationConfig.LOW_RAM_THRESHOLD_MB

    suspend fun ensureModelReady(): Result<File> = withContext(Dispatchers.IO) {
        if (isBundledBuildProvider() && !bundledFallbackToDownload) {
            val bundledResult = ensureBundledModelInstalledIfApplicable()
            if (bundledResult.isSuccess) return@withContext bundledResult
        }
        if (!consent.consentGranted.value) {
            _state.value = ModelDownloadState.NeedsConsent
            return@withContext Result.failure(IllegalStateException("No consent: grant permission in Settings -> 3D Neural Stems first."))
        }
        val totalRamMb = deviceTotalRamMb()
        val desc = activeDescriptor()
        if (totalRamMb < desc.minDeviceRamMb) {
            val msg = "RAM too low (${totalRamMb} MB < ${desc.minDeviceRamMb} MB required for ${desc.id})."
            _state.value = ModelDownloadState.Failed(desc, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }
        val target = modelFileFor(desc)
        val shaMarker = File(modelsDir, "${desc.fileName}.sha256")

        if (target.exists() && target.length() > 1024L) {
            val expected = desc.sha256.trim().lowercase()
            if (expected.isNotBlank()) {
                val actual = sha256Hex(target)
                if (actual != expected) {
                    target.delete()
                    shaMarker.delete()
                } else {
                    shaMarker.writeText(actual)
                    _state.value = ModelDownloadState.Ready(desc, target, actual)
                    return@withContext Result.success(target)
                }
            } else {
                val recorded = runCatching { shaMarker.readText().trim() }.getOrDefault("")
                _state.value = ModelDownloadState.Ready(desc, target, recorded)
                return@withContext Result.success(target)
            }
        }

        if (!modelsDir.exists()) modelsDir.mkdirs()
        val availBytes = runCatching {
            val stat = StatFs(modelsDir.absolutePath)
            if (stat.blockCountLong > 0L) stat.availableBytes else Long.MAX_VALUE
        }.getOrDefault(Long.MAX_VALUE)
        val neededBytes = desc.approximateBytes + 32L * 1024L * 1024L
        if (availBytes < neededBytes) {
            val msg = "No storage: ${availBytes / (1024 * 1024)} MB free, need ${neededBytes / (1024 * 1024)} MB for ${desc.fileName}."
            _state.value = ModelDownloadState.Failed(desc, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        if (consent.wifiOnly.value && !isUnmeteredNetwork()) {
            val msg = "Not on unmetered Wi-Fi (blocked by Wi-Fi-only download setting)."
            _state.value = ModelDownloadState.Failed(desc, msg)
            return@withContext Result.failure(IllegalStateException(msg))
        }

        if (desc.downloadUrl.isBlank()) {
            val msg = "No model URL configured for ${desc.displayName}."
            _state.value = ModelDownloadState.Failed(desc, msg)
            return@withContext Result.failure(IllegalArgumentException(msg))
        }

        val tmp = File(modelsDir, "${desc.fileName}.tmp")
        return@withContext runCatching {
            _state.value = ModelDownloadState.Downloading(desc, 0f, 0L, desc.approximateBytes)
            val req = Request.Builder().url(desc.downloadUrl).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code} (${resp.message.ifBlank { "download error" }}) for ${desc.downloadUrl}")
                }
                val body = resp.body ?: throw IllegalStateException("Empty HTTP response body from ${desc.downloadUrl}")
                val contentLength = body.contentLength()
                val expectedTotal = if (contentLength > 0) contentLength else desc.approximateBytes
                var bytesRead = 0L
                val buf = ByteArray(32_768)

                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out ->
                        while (true) {
                            if (!consent.consentGranted.value) {
                                throw IllegalStateException("Download cancelled on opt-out.")
                            }
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            bytesRead += n
                            val pct = (bytesRead.toFloat() / expectedTotal.coerceAtLeast(1L)).coerceIn(0f, 0.99f)
                            _state.value = ModelDownloadState.Downloading(desc, pct, bytesRead, expectedTotal)
                        }
                    }
                }
                if (contentLength > 0 && bytesRead != contentLength) {
                    throw IllegalStateException("Incomplete download ($bytesRead / $contentLength bytes) for ${desc.fileName}.")
                }
            }

            _state.value = ModelDownloadState.Verifying(desc)
            val actualSha = sha256Hex(tmp)
            val expectedSha = desc.sha256.trim().lowercase()
            if (expectedSha.isNotBlank() && actualSha != expectedSha) {
                throw SecurityException("SHA-256 mismatch for ${desc.fileName}: expected ${expectedSha.take(12)}…, got ${actualSha.take(12)}…")
            }

            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            shaMarker.writeText(actualSha)
            _state.value = ModelDownloadState.Ready(desc, target, actualSha)
            target
        }.onFailure { err ->
            tmp.delete()
            val detail = err.message?.takeIf { it.isNotBlank() } ?: "${err.javaClass.simpleName} downloading ${desc.fileName}"
            _state.value = ModelDownloadState.Failed(desc, detail)
        }
    }

    fun diskFootprintBytes(): Long =
        modelsDir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    companion object {
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(32_768)
            FileInputStream(file).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        @Volatile
        private var instance: StemModelManager? = null

        fun getInstance(context: Context): StemModelManager {
            val appCtx = context.applicationContext
            val existing = instance
            if (existing != null && existing.context === appCtx) return existing
            return synchronized(this) {
                val cur = instance
                if (cur != null && cur.context === appCtx) cur
                else StemModelManager(appCtx).also { instance = it }
            }
        }
    }
}
