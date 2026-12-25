package com.example.musicapp.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import com.example.musicapp.audio.stems.OverlapAddSeparator
import com.example.musicapp.audio.stems.SeparationConfig
import com.example.musicapp.data.stems.AudioPcmDecoder
import com.example.musicapp.data.stems.OnnxDemucsRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.sin
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.musicapp.audio.stems.ModelQualityTier
import com.example.musicapp.audio.stems.StemModelCatalog
import com.example.musicapp.data.download.MusicDownloadManager
import com.example.musicapp.data.stems.ModelDownloadState
import com.example.musicapp.data.stems.SeparationJobStatus
import com.example.musicapp.data.stems.StemConsentSettings
import com.example.musicapp.data.stems.StemDiskCache
import com.example.musicapp.data.stems.StemModelManager
import com.example.musicapp.data.stems.StemSeparationScheduler
import kotlinx.coroutines.launch

/**
 * M1 Stage Director Neural Stem Separation & Attribution Dialog.
 *
 * Enforces explicit consent before downloading ONNX weights, Wi-Fi-only gating by default,
 * Quantized INT8 vs FP16 High-Quality toggle, configurable model URL/SHA-256 overrides,
 * LRU stem cache inspection, and one-tap opt-out deletion.
 */
@Composable
fun StemSeparationSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val consentSettings = remember { StemConsentSettings.getInstance(context) }
    val modelManager = remember { StemModelManager.getInstance(context) }
    val stemCache = remember { StemDiskCache.getInstance(context) }
    val downloads by MusicDownloadManager.getInstance(context).downloadedSongs.collectAsStateWithLifecycle()

    val consentGranted by consentSettings.consentGranted.collectAsStateWithLifecycle()
    val wifiOnly by consentSettings.wifiOnly.collectAsStateWithLifecycle()
    val requireCharging by consentSettings.requireCharging.collectAsStateWithLifecycle()
    val qualityTier by consentSettings.qualityTier.collectAsStateWithLifecycle()
    val urlOverrides by consentSettings.urlOverrides.collectAsStateWithLifecycle()
    val shaOverrides by consentSettings.shaOverrides.collectAsStateWithLifecycle()
    val modelState by modelManager.state.collectAsStateWithLifecycle()
    val bundledError by modelManager.bundledError.collectAsStateWithLifecycle()
    val isBundledMode = remember(modelState, bundledError) { modelManager.isBundledModeActive() }
    val jobStatuses by StemSeparationScheduler.statuses.collectAsStateWithLifecycle()

    val totalRamMb = remember { modelManager.deviceTotalRamMb() }
    val activeDescriptor = remember(totalRamMb, qualityTier, urlOverrides, shaOverrides, isBundledMode) {
        modelManager.activeDescriptor()
    }

    var cachedEntries by remember { mutableStateOf(stemCache.listEntries()) }
    var stemCacheMb by remember { mutableStateOf(stemCache.totalBytes() / (1024.0 * 1024.0)) }
    var modelMb by remember { mutableStateOf(modelManager.diskFootprintBytes() / (1024.0 * 1024.0)) }
    var showCustomUrls by remember { mutableStateOf(false) }
    var benchRunning by remember { mutableStateOf(false) }
    var benchReport by remember { mutableStateOf<String?>(null) }
    var urlInput by remember(activeDescriptor.id) { mutableStateOf(activeDescriptor.downloadUrl) }
    var shaInput by remember(activeDescriptor.id) { mutableStateOf(activeDescriptor.sha256) }

    LaunchedEffect(modelState, jobStatuses) {
        cachedEntries = stemCache.listEntries()
        stemCacheMb = stemCache.totalBytes() / (1024.0 * 1024.0)
        modelMb = modelManager.diskFootprintBytes() / (1024.0 * 1024.0)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF131A26),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Stage Director Stems (M1)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        val ramNote = if (totalRamMb < 5120L) "RAM too low for 6-stem (<5120 MB): 4-stem" else "6-stem ready"
                        Text(
                            if (isBundledMode) "Model: bundled • Device RAM: $totalRamMb MB"
                            else "Device RAM: $totalRamMb MB • $ramNote (${activeDescriptor.id})",
                            color = if (!isBundledMode && totalRamMb < 5120L) Color(0xFFF59E0B) else Color(0xFF94A3B8),
                            fontSize = 11.sp
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF94A3B8))
                    }
                }

                if (!bundledError.isNullOrBlank()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF2B171D))
                            .border(1.dp, Color(0xFFFF6B81), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text("Bundled Model Fallback Active", color = Color(0xFFFF6B81), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        Text(bundledError!!, color = Color(0xFFFCA5A5), fontSize = 11.sp)
                    }
                }

                // 1. Explicit Consent Card (separation + stem cache consent; skips model download consent in bundledModel)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1A2333))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        when {
                            isBundledMode && consentGranted -> "Offline Separation & Stem Storage Enabled"
                            isBundledMode -> "Consent Required to Separate & Store Stems"
                            consentGranted -> "Offline Neural Separation Enabled"
                            else -> "Consent Required Before Model Download"
                        },
                        color = if (consentGranted) Color(0xFF00F59B) else Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        if (isBundledMode) {
                            "Model: bundled (${activeDescriptor.displayName} included in test APK; no model download needed). Grant consent to run offline stem separation and store separated stems in app cache."
                        } else {
                            "Downloads ${activeDescriptor.displayName} (~${activeDescriptor.approximateBytes / (1024 * 1024)} MB) into app storage for offline stem separation. Original stereo plays immediately until stems are ready."
                        },
                        color = Color(0xFFB0BAC9),
                        fontSize = 12.sp
                    )
                    if (!consentGranted) {
                        Button(
                            onClick = {
                                consentSettings.grantConsent()
                                modelManager.refreshStatus()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00F59B), contentColor = Color.Black),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                if (isBundledMode) "Consent & Enable Stem Separation" else "Consent & Enable Downloads",
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                consentSettings.optOutAndPurge()
                                cachedEntries = emptyList()
                                stemCacheMb = 0.0
                                modelMb = modelManager.diskFootprintBytes() / (1024.0 * 1024.0)
                                Toast.makeText(
                                    context,
                                    if (isBundledMode) "Revoked consent and deleted cached stems."
                                    else "Deleted downloaded models and cached stems.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null, tint = Color(0xFFFF6B81), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (isBundledMode) "Revoke Consent & Delete Cached Stems" else "Opt Out & Delete Models + Stems",
                                color = Color(0xFFFF6B81),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // 2. Quality & Network Constraints (skipped when bundled model is active)
                if (!isBundledMode) {
                    Text("Model Quality", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    ModelQualityTier.entries.forEach { tier ->
                        val selected = qualityTier == tier
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .border(1.dp, if (selected) Color(0xFF00F59B) else Color(0xFF2B364A), RoundedCornerShape(10.dp))
                                .clickable {
                                    consentSettings.setQualityTier(tier)
                                    modelManager.refreshStatus()
                                }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = {
                                    consentSettings.setQualityTier(tier)
                                    modelManager.refreshStatus()
                                },
                                colors = RadioButtonDefaults.colors(selectedColor = Color(0xFF00F59B))
                            )
                            Spacer(Modifier.width(6.dp))
                            Column {
                                Text(tier.label, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                Text(tier.description, color = Color(0xFF94A3B8), fontSize = 11.sp)
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Wi-Fi only downloads", color = Color.White, fontSize = 13.sp)
                            Text("Recommended for 30-68 MB ONNX weights", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                        Switch(checked = wifiOnly, onCheckedChange = { consentSettings.setWifiOnly(it) })
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Only separate while charging", color = Color.White, fontSize = 13.sp)
                        Text("Optional battery saver for background jobs", color = Color(0xFF94A3B8), fontSize = 11.sp)
                    }
                    Switch(checked = requireCharging, onCheckedChange = { consentSettings.setRequireCharging(it) })
                }

                // 3. Configurable URL / SHA-256 (only when using network downloads)
                if (!isBundledMode) {
                    TextButton(onClick = { showCustomUrls = !showCustomUrls }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (showCustomUrls) "Hide Model URL & SHA-256" else "Configure Custom Model URL / SHA-256", color = Color(0xFF00D2FF), fontSize = 12.sp)
                    }
                    if (showCustomUrls) {
                        OutlinedTextField(
                            value = urlInput,
                            onValueChange = { urlInput = it },
                            label = { Text("${activeDescriptor.id} URL", fontSize = 11.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = shaInput,
                            onValueChange = { shaInput = it },
                            label = { Text("Expected SHA-256 (optional hex)", fontSize = 11.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(
                            onClick = {
                                consentSettings.setModelUrlOverride(activeDescriptor.id, urlInput)
                                consentSettings.setModelSha256Override(activeDescriptor.id, shaInput)
                                modelManager.refreshStatus()
                                Toast.makeText(context, "Saved URL / SHA-256 override", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Apply Override", color = Color.White, fontSize = 12.sp)
                        }
                    }
                }

                // 4. Model Status & Separation Check
                if (isBundledMode) {
                    val bundledStatusText = when (val st = modelState) {
                        is ModelDownloadState.Ready -> "Model: bundled (${String.format("%.1f MB", modelMb)} verified)"
                        is ModelDownloadState.Verifying -> "Model: bundled (copying & verifying SHA-256…)"
                        is ModelDownloadState.Failed -> "Failed: ${st.message}"
                        else -> "Model: bundled"
                    }
                    Text(bundledStatusText, color = Color(0xFF00F59B), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
                if (consentGranted) {
                    if (!isBundledMode) {
                        val statusText = when (val st = modelState) {
                            is ModelDownloadState.NeedsConsent -> "Consent required"
                            is ModelDownloadState.NotDownloaded -> "Model not downloaded yet (${st.descriptor.fileName})"
                            is ModelDownloadState.Downloading -> "Downloading ${(st.progress * 100).toInt()}% (${st.bytesRead / (1024 * 1024)} MB)"
                            is ModelDownloadState.Verifying -> "Verifying SHA-256…"
                            is ModelDownloadState.Ready -> "Model ready (${String.format("%.1f MB", modelMb)})"
                            is ModelDownloadState.Failed -> "Failed: ${st.message}"
                        }
                        Text(statusText, color = Color(0xFFCBD5E1), fontSize = 12.sp)

                        if (modelState !is ModelDownloadState.Ready) {
                            Button(
                                onClick = { scope.launch { modelManager.ensureModelReady() } },
                                enabled = modelState !is ModelDownloadState.Downloading && modelState !is ModelDownloadState.Verifying,
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00F59B), contentColor = Color.Black),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Download & Verify Model Now", fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    val firstDownload = downloads.firstOrNull()
                    if (firstDownload != null) {
                        val activeStatus = jobStatuses[firstDownload.videoId]
                        OutlinedButton(
                            onClick = {
                                StemSeparationScheduler.enqueue(context, firstDownload.toSongInfo())
                                Toast.makeText(context, "Queued offline stem separation for ${firstDownload.title}", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val label = when (activeStatus) {
                                is SeparationJobStatus.Separating -> "Separating ${activeStatus.completedSegments}/${activeStatus.totalSegments}…"
                                is SeparationJobStatus.DownloadingModel -> "Downloading model…"
                                is SeparationJobStatus.Queued -> "Queued: ${firstDownload.title}"
                                else -> "Separate Sample Track: ${firstDownload.title}"
                            }
                            Text(label, maxLines = 1, fontSize = 12.sp, color = Color(0xFF00F59B))
                        }
                    }

                    // 4b. On-Device Benchmark & Thermal/RAM Telemetry Trigger (Fix 5)
                    Button(
                        onClick = {
                            if (!benchRunning) {
                                benchRunning = true
                                scope.launch {
                                    benchReport = runOnDeviceSampleBenchmark(
                                        context = context,
                                        modelManager = modelManager,
                                        sampleVideoId = firstDownload?.videoId,
                                        sampleTitle = firstDownload?.title
                                    )
                                    benchRunning = false
                                }
                            }
                        },
                        enabled = !benchRunning,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B), contentColor = Color.White),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (benchRunning) "Running 30s On-Device Benchmark…" else "Run On-Device 30s Benchmark (RTF / RAM / Thermal)",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    benchReport?.let { rep ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF0D131D))
                                .padding(10.dp)
                        ) {
                            Text(rep, color = Color(0xFFCBD5E1), fontSize = 11.sp, lineHeight = 15.sp)
                            TextButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Rivara On-Device Benchmark", rep))
                                    Toast.makeText(context, "Benchmark report copied", Toast.LENGTH_SHORT).show()
                                },
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Text("Copy Benchmark Report", color = Color(0xFF00F59B), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Stem Cache: ${cachedEntries.size} track(s) • ${String.format("%.1f MB", stemCacheMb)} / 1500 MB LRU",
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp
                    )
                    if (cachedEntries.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                stemCache.deleteAll()
                                cachedEntries = emptyList()
                                stemCacheMb = 0.0
                                Toast.makeText(context, "Cleared stem cache", Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("Clear Cache", color = Color(0xFFFF6B81), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                cachedEntries.take(5).forEach { entry ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF0E1520)).padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "${entry.trackId} (${entry.stemRoles.size}s, ${(entry.rawResidualRmsRatio * 100f).let { String.format("%.1f%%", it) }}, ${String.format("%.1f", entry.totalSizeBytes / (1024.0 * 1024.0))} MB)",
                            color = Color(0xFFCBD5E1),
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f)
                        )
                        val matchSong = downloads.firstOrNull { it.videoId == entry.trackId }
                        if (matchSong != null) {
                            TextButton(
                                onClick = {
                                    stemCache.deleteEntry(entry.cacheKey)
                                    StemSeparationScheduler.enqueue(context, matchSong.toSongInfo())
                                    cachedEntries = stemCache.listEntries()
                                    stemCacheMb = stemCache.totalBytes() / (1024.0 * 1024.0)
                                    Toast.makeText(context, "Re-separating ${matchSong.title}", Toast.LENGTH_SHORT).show()
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            ) {
                                Text("Re-run", color = Color(0xFF38BDF8), fontSize = 11.sp)
                            }
                        }
                        TextButton(
                            onClick = {
                                stemCache.deleteEntry(entry.cacheKey)
                                cachedEntries = stemCache.listEntries()
                                stemCacheMb = stemCache.totalBytes() / (1024.0 * 1024.0)
                            },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                        ) {
                            Text("Del", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF263144))

                // 5. License Attributions
                Text("Open-Source Audio & HRTF Licenses", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(
                    "${StemModelCatalog.META_DEMUCS_ATTRIBUTION}\n" +
                        "${StemModelCatalog.MIT_KEMAR_ATTRIBUTION}\n" +
                        "${StemModelCatalog.SADIE_II_ATTRIBUTION}\n" +
                        StemModelCatalog.ONNXRUNTIME_ATTRIBUTION,
                    color = Color(0xFF94A3B8),
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }
    }
}

private suspend fun runOnDeviceSampleBenchmark(
    context: Context,
    modelManager: StemModelManager,
    sampleVideoId: String?,
    sampleTitle: String?
): String = withContext(Dispatchers.IO) {
    val modelRes = modelManager.ensureModelReady()
    val modelFile = modelRes.getOrElse { err ->
        return@withContext "Benchmark blocked: ${err.message ?: "model download failed"}"
    }
    val desc = modelManager.activeDescriptor()

    fun readBatteryTempC(): Float {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        return if (tenths > 0) tenths / 10f else Float.NaN
    }
    fun readThermalStatus(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "n/a (<API29)"
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN(${pm.currentThermalStatus})"
        }
    }

    val sr = desc.sampleRate
    val maxFrames = sr * 30 // 30s sample window
    val dlFile = sampleVideoId?.let { MusicDownloadManager.getInstance(context).getDownloadedFile(it) }
    val (pcm, frames, srcDesc) = if (dlFile != null && dlFile.exists()) {
        val d = AudioPcmDecoder.decodeToStereoFloat(dlFile, sr)
        val clamped = d.frames.coerceAtMost(maxFrames)
        Triple(d.interleavedStereo.copyOf(clamped * 2), clamped, "Downloaded: ${sampleTitle ?: sampleVideoId}")
    } else {
        val synth = FloatArray(maxFrames * 2) { idx ->
            val t = (idx / 2).toDouble() / sr
            (0.25 * sin(2 * PI * 220.0 * t) + 0.15 * sin(2 * PI * 554.37 * t)).toFloat()
        }
        Triple(synth, maxFrames, "30s Synthetic PCM")
    }

    val tempBefore = readBatteryTempC()
    val thermBefore = readThermalStatus()
    var peakPssKb = Debug.getPss()
    var peakNativeMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)

    val separator = OverlapAddSeparator(
        roles = desc.stemRoles,
        sampleRate = sr,
        segmentFrames = desc.segmentSamples,
        overlapRatio = SeparationConfig.OVERLAP_RATIO,
        transitionPower = SeparationConfig.TRANSITION_POWER,
        // Never fold residual into OTHER; keep `e` anchored in original stereo mix.
        maxResidualRmsRatio = Float.POSITIVE_INFINITY
    )

    val t0 = System.nanoTime()
    var runnerInfo = ""
    val out = OnnxDemucsRunner(modelFile, desc.stemRoles.size).use { runner ->
        runnerInfo = runner.executionProviderLabel
        separator.separate(pcm, frames, runner) { _, _ ->
            val pss = Debug.getPss()
            if (pss > peakPssKb) peakPssKb = pss
            val nat = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
            if (nat > peakNativeMb) peakNativeMb = nat
        }
    }
    val elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0
    val audioSec = frames.toDouble() / sr
    val rtf = if (elapsedSec > 0.0) audioSec / elapsedSec else 0.0
    val tempAfter = readBatteryTempC()
    val thermAfter = readThermalStatus()

    val report = buildString {
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, RAM=${modelManager.deviceTotalRamMb()}MB)")
        appendLine("Model: ${desc.id} (${desc.stemRoles.size}-stem) | EP: $runnerInfo")
        appendLine("Audio: $srcDesc (${String.format("%.1fs", audioSec)})")
        appendLine("Elapsed: ${String.format("%.2fs", elapsedSec)} | Real-Time Factor: ${String.format("%.2fx", rtf)} (${String.format("%.2f", elapsedSec / audioSec)}x audio time)")
        appendLine("Peak RAM: ${String.format("%.1f MB", peakPssKb / 1024f)} PSS (Native Heap peak: ${String.format("%.1f MB", peakNativeMb)})")
        appendLine("Thermal: $thermBefore -> $thermAfter | Battery Temp: ${String.format("%.1fC -> %.1fC", tempBefore, tempAfter)}")
        appendLine("Null-Sum Raw Residual: ${String.format("%.2f%%", out.rawResidualRmsRatio * 100f)} (foldedToOther=${out.residualFoldedToOther})")
    }.trim()
    Log.i("RivaraStemBench", report)
    report
}
