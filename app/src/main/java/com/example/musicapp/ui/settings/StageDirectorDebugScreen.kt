package com.example.musicapp.ui.settings

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.musicapp.audio.BlindCondition
import com.example.musicapp.audio.BlindListeningLogger
import com.example.musicapp.audio.CinematicDsp
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.SoundEngine
import com.example.musicapp.audio.StageFeedbackEntry
import com.example.musicapp.audio.StageFeedbackLogger
import com.example.musicapp.audio.director.HrtfConditioningConfig
import com.example.musicapp.audio.director.M2StaticLayouts
import com.example.musicapp.audio.director.PerceptualConfig
import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.director.SpatialRenderMode
import com.example.musicapp.audio.director.StageKeyframe
import com.example.musicapp.audio.director.StageScore
import com.example.musicapp.audio.director.TransitionType
import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.audio.hrtf.StageBinauralRenderer
import com.example.musicapp.audio.stems.StemRole
import com.example.musicapp.audio.stems.WavStemIo
import com.example.musicapp.data.stems.StemDiskCache
import com.example.musicapp.ui.main.MainScreenViewModel
import kotlinx.serialization.json.Json
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Milestone 2 (M2) A/B Listening & Tuning Harness.
 *
 * Plays either cached real 6-stem WAVs from [StemDiskCache] or a song-specific 6-stem multi-instrument
 * testbed synthesis through the partitioned-FFT [StageBinauralRenderer] (`MIT KEMAR` / `SADIE II D1`),
 * with instant loudness-matched Bypass <-> Spatial switching and a one-tap "Hurt / Great" marker.
 */
@Composable
fun StageDirectorDebugScreen(
    viewModel: MainScreenViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by viewModel.soundSettings.collectAsStateWithLifecycle()
    val accent = MaterialTheme.colorScheme.primary

    val summaries = remember { M2StaticLayouts.FEATURED_SUMMARIES }
    var selectedTrackId by remember { mutableStateOf(summaries[1].trackId) } // Default: Viva La Vida
    val summary = remember(selectedTrackId) { summaries.first { it.trackId == selectedTrackId } }
    val cachedM3Score = remember(selectedTrackId, settings.hrtfPackId) {
        val diskCache = StemDiskCache.getInstance(context)
        diskCache.findForTrack(selectedTrackId)?.let { m ->
            val f = diskCache.stageScoreFile(m.cacheKey)
            if (f.exists()) runCatching { Json { ignoreUnknownKeys = true }.decodeFromString<StageScore>(f.readText()) }.getOrNull() else null
        }
    }
    val score = remember(selectedTrackId, settings.hrtfPackId, cachedM3Score) {
        cachedM3Score ?: M2StaticLayouts.scoreFor(selectedTrackId, settings.hrtfPackId)
    }

    var isBypass by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember(selectedTrackId) { mutableLongStateOf(0L) }
    var usingRealStems by remember { mutableStateOf(false) }
    var feedbackEntries by remember { mutableStateOf(StageFeedbackLogger.loadAll(context)) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    // Blind Listening Mode (randomized, LUFS-matched <= 0.5 LU, identity hidden while rating)
    var blindModeEnabled by remember { mutableStateOf(false) }
    var blindTrialSeed by remember(selectedTrackId) { mutableIntStateOf(1) }
    val blindOrder = remember(selectedTrackId, blindTrialSeed) {
        BlindCondition.entries.shuffled(Random(System.nanoTime()))
    }
    var activeBlindClipIdx by remember(selectedTrackId, blindTrialSeed) { mutableIntStateOf(0) }
    var blindQualityTap by remember(selectedTrackId, blindTrialSeed, activeBlindClipIdx) { mutableIntStateOf(0) }
    var blindClarityTap by remember(selectedTrackId, blindTrialSeed, activeBlindClipIdx) { mutableIntStateOf(0) }
    var ratedInTrial by remember(selectedTrackId, blindTrialSeed) { mutableStateOf(setOf<Int>()) }
    var blindEntries by remember { mutableStateOf(BlindListeningLogger.loadAll(context)) }

    val bypassAtomic = remember { AtomicBoolean(false) }
    bypassAtomic.set(isBypass)
    val blindModeAtomic = remember { AtomicBoolean(false) }
    blindModeAtomic.set(blindModeEnabled)
    val blindConditionAtomic = remember { AtomicReference(blindOrder[activeBlindClipIdx.coerceIn(0, blindOrder.lastIndex)]) }
    blindConditionAtomic.set(blindOrder[activeBlindClipIdx.coerceIn(0, blindOrder.lastIndex)])
    val lastLufsMatchDbRef = remember { AtomicReference(0f) }
    val seekRequestMs = remember { AtomicLong(-1L) }

    val rendererHolder = remember { arrayOfNulls<StageBinauralRenderer>(1) }
    DisposableEffect(isPlaying, selectedTrackId, settings.hrtfPackId) {
        val sr = 44_100
        var active = true
        var thread: Thread? = null
        if (isPlaying) {
            thread = Thread({
                runCatching {
                    val renderer = StageBinauralRenderer(sr, BundledResourceHrtfProvider, settings.hrtfPackId)
                    rendererHolder[0] = renderer

                    // Attempt to load real cached HT-Demucs 6-stem WAVs first; fall back to tailored 6-stem synth
                    val diskCache = StemDiskCache.getInstance(context)
                    val manifest = diskCache.findForTrack(selectedTrackId)
                    val realStems: Map<StemRole, FloatArray>? = if (manifest != null) {
                        val loaded = LinkedHashMap<StemRole, FloatArray>()
                        for (role in manifest.stemRoles) {
                            val file = diskCache.stemFile(manifest.cacheKey, role)
                            if (file.exists()) {
                                loaded[role] = WavStemIo.readStereoWav(file).second
                            }
                        }
                        if (loaded.isNotEmpty()) loaded else null
                    } else null
                    usingRealStems = realStems != null

                    val minBufBytes = AudioTrack.getMinBufferSize(
                        sr,
                        AudioFormat.CHANNEL_OUT_STEREO,
                        AudioFormat.ENCODING_PCM_FLOAT
                    ).coerceAtLeast(sr / 10 * 8)

                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                .setSampleRate(sr)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build()
                        )
                        .setBufferSizeInBytes(minBufBytes * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    val block = StageBinauralRenderer.BLOCK
                    val stemBlock = LinkedHashMap<StemRole, FloatArray>(6)
                    for (role in StemRole.entries) stemBlock[role] = FloatArray(block * 2)
                    val origBlock = FloatArray(block * 2)
                    val synth = M2MultiStemSynthesizer(selectedTrackId, sr)
                    val masterDsp = CinematicDsp(sr)
                    val outKind = SoundEngine.get(context).output.value.kind
                    masterDsp.setParams(settings.effective(outKind))
                    masterDsp.setTrackSeed(selectedTrackId)

                    fun fillOrigFromStems(dst: FloatArray, framesCount: Int) {
                        dst.fill(0f, 0, framesCount * 2)
                        for (sBuf in stemBlock.values) {
                            for (k in 0 until framesCount * 2) dst[k] += sBuf[k]
                        }
                    }

                    // Pre-calibrate per-condition LUFS match trim (within 0.5 LU of Original Master)
                    val calFrames = sr
                    val calOrig = FloatArray(calFrames * 2)
                    val calStems = LinkedHashMap<StemRole, FloatArray>(6)
                    for (role in StemRole.entries) calStems[role] = FloatArray(calFrames * 2)
                    var calPos = 0
                    while (calPos < calFrames) {
                        val b = minOf(block, calFrames - calPos)
                        if (realStems != null) {
                            val srcOffset = calPos * 2
                            for (role in StemRole.entries) {
                                val dst = stemBlock[role]!!
                                val src = realStems[role]
                                if (src == null || srcOffset >= src.size) dst.fill(0f) else {
                                    val avail = minOf(b * 2, src.size - srcOffset)
                                    System.arraycopy(src, srcOffset, dst, 0, avail)
                                }
                            }
                        } else {
                            synth.fillBlock(calPos.toLong(), b, stemBlock)
                        }
                        fillOrigFromStems(origBlock, b)
                        System.arraycopy(origBlock, 0, calOrig, calPos * 2, b * 2)
                        for (role in StemRole.entries) {
                            System.arraycopy(stemBlock[role]!!, 0, calStems[role]!!, calPos * 2, b * 2)
                        }
                        calPos += b
                    }
                    val calDsp = CinematicDsp(sr).apply { setParams(settings.effective(outKind)); setTrackSeed(selectedTrackId) }
                    val calMaster = calOrig.copyOf().also { calDsp.process(it, calFrames, externalSpatialActive = false) }
                    val targetLufs = StageBinauralRenderer.measureIntegratedLufs(calMaster, sr)
                    val lufsTrimGainByCond = EnumMap<BlindCondition, Float>(BlindCondition::class.java)
                    val lufsOffsetDbByCond = EnumMap<BlindCondition, Float>(BlindCondition::class.java)
                    val calRenderer = StageBinauralRenderer(sr, BundledResourceHrtfProvider, settings.hrtfPackId)
                    for (cond in BlindCondition.entries) {
                        calRenderer.reset()
                        calRenderer.mode = SpatialMode.FULL
                        val raw = when (cond) {
                            BlindCondition.ORIGINAL_MASTER -> calOrig.copyOf()
                            BlindCondition.DELTA_0_3 -> calRenderer.renderDelta(calOrig, calStems, calFrames, score, 0L, alpha = 0.3f)
                            BlindCondition.DELTA_0_6 -> calRenderer.renderDelta(calOrig, calStems, calFrames, score, 0L, alpha = 0.6f)
                            BlindCondition.DELTA_1_0 -> calRenderer.renderDelta(calOrig, calStems, calFrames, score, 0L, alpha = 1.0f)
                            BlindCondition.CURRENT_FULL_STEM -> calRenderer.render(calStems, calFrames, score, 0L, bypass = false)
                        }
                        val cd = CinematicDsp(sr).apply { setParams(settings.effective(outKind)); setTrackSeed(selectedTrackId) }
                        cd.process(raw, calFrames, externalSpatialActive = cond != BlindCondition.ORIGINAL_MASTER)
                        val lufs = StageBinauralRenderer.measureIntegratedLufs(raw, sr)
                        val diffDb = (targetLufs - lufs).coerceIn(-6f, 6f)
                        lufsOffsetDbByCond[cond] = diffDb
                        lufsTrimGainByCond[cond] = 10f.pow(diffDb / 20f)
                    }

                    var sampleCursor = (positionMs * sr) / 1000L
                    val maxSamples = (summary.durationMs * sr) / 1000L

                    track.play()
                    try {
                        while (active) {
                            val seekTo = seekRequestMs.getAndSet(-1L)
                            if (seekTo >= 0L) {
                                sampleCursor = (seekTo * sr) / 1000L
                                renderer.reset()
                                masterDsp.reset()
                            }
                            if (sampleCursor >= maxSamples) {
                                sampleCursor = 0L
                            }

                            renderer.mode = if (blindModeAtomic.get()) SpatialMode.FULL else settings.spatialMode
                            renderer.renderMode = settings.spatialRenderMode
                            renderer.intensity = settings.spatialIntensity.coerceIn(0f, 1f)
                            renderer.comfortCap = settings.comfortCap
                            renderer.updateHrtfConfig(
                                settings.hrtfPackId,
                                HrtfConditioningConfig(
                                    itdClampEnabled = settings.itdClampEnabled,
                                    highFreqPhaseAlignEnabled = settings.highFreqPhaseAlignEnabled
                                )
                            )
                            masterDsp.setParams(settings.effective(outKind))

                            val posMsNow = (sampleCursor * 1000L) / sr
                            positionMs = posMsNow

                            if (realStems != null) {
                                val srcOffset = (sampleCursor * 2).toInt()
                                for (role in StemRole.entries) {
                                    val dst = stemBlock[role]!!
                                    val src = realStems[role]
                                    if (src == null || srcOffset >= src.size) {
                                        dst.fill(0f)
                                    } else {
                                        val avail = minOf(dst.size, src.size - srcOffset)
                                        System.arraycopy(src, srcOffset, dst, 0, avail)
                                        if (avail < dst.size) dst.fill(0f, avail, dst.size)
                                    }
                                }
                            } else {
                                synth.fillBlock(sampleCursor, block, stemBlock)
                            }
                            fillOrigFromStems(origBlock, block)

                            val pcm: FloatArray
                            val extSpatial: Boolean
                            if (blindModeAtomic.get()) {
                                val cond = blindConditionAtomic.get()
                                lastLufsMatchDbRef.set(lufsOffsetDbByCond[cond] ?: 0f)
                                pcm = when (cond) {
                                    BlindCondition.ORIGINAL_MASTER -> origBlock.copyOf()
                                    BlindCondition.DELTA_0_3 -> renderer.renderDelta(origBlock, stemBlock, block, score, posMsNow, alpha = 0.3f)
                                    BlindCondition.DELTA_0_6 -> renderer.renderDelta(origBlock, stemBlock, block, score, posMsNow, alpha = 0.6f)
                                    BlindCondition.DELTA_1_0 -> renderer.renderDelta(origBlock, stemBlock, block, score, posMsNow, alpha = 1.0f)
                                    BlindCondition.CURRENT_FULL_STEM -> renderer.render(stemBlock, block, score, posMsNow, bypass = false)
                                }
                                val gTrim = lufsTrimGainByCond[cond] ?: 1f
                                if (abs(gTrim - 1f) > 0.001f) {
                                    for (s in pcm.indices) pcm[s] *= gTrim
                                }
                                extSpatial = cond != BlindCondition.ORIGINAL_MASTER
                            } else {
                                val isByp = bypassAtomic.get() || settings.spatialMode == SpatialMode.OFF
                                pcm = if (isByp) {
                                    origBlock.copyOf()
                                } else if (settings.spatialRenderMode == SpatialRenderMode.MIX_PRESERVING_DELTA) {
                                    renderer.renderDelta(origBlock, stemBlock, block, score, posMsNow)
                                } else {
                                    renderer.render(stemBlock, block, score, posMsNow, bypass = false)
                                }
                                extSpatial = !isByp
                            }
                            // Mastering ("Lossless Master" chain + 4x -1 dBTP limiter) ALWAYS runs AFTER spatial stage
                            masterDsp.process(pcm, block, externalSpatialActive = extSpatial)
                            track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                            sampleCursor += block
                        }
                    } finally {
                        track.stop()
                        track.release()
                    }
                }
            }, "RivaraM2HarnessAudio").also { it.start() }
        } else {
            val manifest = StemDiskCache.getInstance(context).findForTrack(selectedTrackId)
            usingRealStems = manifest != null
        }
        onDispose {
            active = false
            thread?.join(600)
        }
    }

    // Live snapshots for UI radar & table
    val sampledFrames = remember(score, positionMs) {
        score.stemRoles.associateWith { role -> score.sampleStem(role, positionMs) }
    }

    fun recordMarker(rating: String) {
        val kfs = sampledFrames.mapNotNull { (role, kf) -> kf?.let { role.key to it } }.toMap()
        val secLabel = score.sections.lastOrNull { it.startMs <= positionMs }?.label ?: "Static"
        feedbackEntries = StageFeedbackLogger.append(
            context = context,
            songId = score.trackId,
            songTitle = score.title,
            trackPositionMs = positionMs,
            sectionLabel = secLabel,
            rating = rating,
            bypass = isBypass,
            spatialMode = settings.spatialMode,
            hrtfPackId = settings.hrtfPackId,
            intensity = settings.spatialIntensity,
            comfortCap = settings.comfortCap,
            itdClampEnabled = settings.itdClampEnabled,
            highFreqPhaseAlignEnabled = settings.highFreqPhaseAlignEnabled,
            activeKeyframes = kfs
        )
        statusBanner = "Saved '${rating.uppercase()}' marker at ${formatTimeMs(positionMs)} ($secLabel, ${if (settings.itdClampEnabled) "ITD-clamp" else "Raw"})"
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .padding(bottom = 120.dp)
    ) {
        // Header
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text("M2 Stage Director A/B Harness", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                Text(
                    if (usingRealStems) "Source: Real HT-Demucs 6-stem cache" else "Source: Multi-instrument 6-stem testbed synth",
                    color = if (usingRealStems) Color(0xFF00F59B) else Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // 3 Contrasting Songs Selector
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            summaries.forEach { item ->
                val selected = item.trackId == selectedTrackId
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (selected) accent else Color(0xFF161F2E))
                        .border(1.dp, if (selected) Color.Transparent else Color(0xFF283548), RoundedCornerShape(14.dp))
                        .clickable {
                            selectedTrackId = item.trackId
                            positionMs = 0L
                            seekRequestMs.set(0L)
                        }
                        .padding(horizontal = 10.dp, vertical = 10.dp)
                ) {
                    Column {
                        Text(
                            item.title,
                            color = if (selected) Color.Black else Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${item.bpm.toInt()} BPM · W=${"%.2f".format(item.mixWidth)}",
                            color = if (selected) Color(0xFF111827) else Color(0xFF94A3B8),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Measured Feature Notes Card
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF131B28))
                .border(1.dp, Color(0xFF243146), RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            Text("${summary.title} — ${summary.artist}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text("Confidence: ${(score.confidence * 100).roundToInt()}% · Seed 0x${score.seed.toString(16)}", color = Color(0xFF38BDF8), fontSize = 11.sp)
            Spacer(Modifier.height(6.dp))
            Text(summary.dominantRoles, color = Color(0xFFCBD5E1), fontSize = 12.sp)
            Spacer(Modifier.height(4.dp))
            Text(summary.listeningNotes, color = Color(0xFF00F59B), fontSize = 12.sp)
        }

        Spacer(Modifier.height(14.dp))

        // Instant A/B Bypass vs Spatial Switch + Transport
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(true to "BYPASS (Stereo Sum)", false to "SPATIAL (HRTF 3D)").forEach { (bypassMode, label) ->
                val activeBtn = isBypass == bypassMode
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            when {
                                activeBtn && !bypassMode -> Color(0xFF00F59B)
                                activeBtn && bypassMode -> Color(0xFFE2E8F0)
                                else -> Color(0xFF182232)
                            }
                        )
                        .clickable { isBypass = bypassMode }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        color = if (activeBtn) Color.Black else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF131B28))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { isPlaying = !isPlaying },
                modifier = Modifier.size(44.dp).clip(CircleShape).background(accent)
            ) {
                Icon(
                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = Color.Black
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Slider(
                    value = positionMs.toFloat().coerceIn(0f, summary.durationMs.toFloat()),
                    onValueChange = { target ->
                        val ms = target.toLong()
                        positionMs = ms
                        seekRequestMs.set(ms)
                    },
                    valueRange = 0f..summary.durationMs.toFloat(),
                    colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent)
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatTimeMs(positionMs), color = Color(0xFF94A3B8), fontSize = 11.sp)
                    Text(formatTimeMs(summary.durationMs), color = Color(0xFF94A3B8), fontSize = 11.sp)
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // HRTF Pack + Mode + Comfort Controls
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF131B28))
                .padding(14.dp)
        ) {
            Text("HRTF Pack & Spatial Mode", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    BundledResourceHrtfProvider.PACK_MIT_KEMAR to "MIT KEMAR (256)",
                    BundledResourceHrtfProvider.PACK_SADIE_D1 to "SADIE II D1 (256)"
                ).forEach { (id, title) ->
                    val sel = settings.hrtfPackId == id
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) Color(0xFF38BDF8) else Color(0xFF1E293B))
                            .clickable { viewModel.tweakSound { it.copy(hrtfPackId = id) } }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(title, color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpatialMode.entries.forEach { m ->
                    val sel = settings.spatialMode == m
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) accent else Color(0xFF1E293B))
                            .clickable { viewModel.tweakSound { it.copy(spatialMode = m) } }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(m.label, color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpatialRenderMode.entries.forEach { rm ->
                    val sel = settings.spatialRenderMode == rm
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) Color(0xFF00F59B) else Color(0xFF1E293B))
                            .clickable { viewModel.tweakSound { it.copy(spatialRenderMode = rm) } }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(rm.label, color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 11.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Alpha / Intensity: ${(settings.spatialIntensity.coerceIn(0f, 1f) * 100).roundToInt()}%", color = Color.White, fontSize = 12.sp, modifier = Modifier.width(132.dp))
                Slider(
                    value = settings.spatialIntensity.coerceIn(0f, 1f),
                    onValueChange = { v -> viewModel.tweakSound { it.copy(spatialIntensity = v) } },
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("Comfort cap (<=30 deg/s H, <=12 deg/s V)", color = Color(0xFFCBD5E1), fontSize = 12.sp)
                Switch(checked = settings.comfortCap, onCheckedChange = { c -> viewModel.tweakSound { it.copy(comfortCap = c) } })
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("ITD clamp (<= 0.5 ms)", color = Color(0xFFCBD5E1), fontSize = 12.sp)
                Switch(checked = settings.itdClampEnabled, onCheckedChange = { v -> viewModel.tweakSound { it.copy(itdClampEnabled = v) } })
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text("Above-1.5 kHz HF phase align", color = Color(0xFFCBD5E1), fontSize = 12.sp)
                Switch(checked = settings.highFreqPhaseAlignEnabled, onCheckedChange = { v -> viewModel.tweakSound { it.copy(highFreqPhaseAlignEnabled = v) } })
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val isRaw = !settings.itdClampEnabled && !settings.highFreqPhaseAlignEnabled
                OutlinedButton(
                    onClick = { viewModel.tweakSound { it.copy(itdClampEnabled = true, highFreqPhaseAlignEnabled = true) } },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (!isRaw) "Conditioned HRIR ✓" else "Conditioned HRIR", fontSize = 11.sp, color = Color(0xFF00F59B))
                }
                OutlinedButton(
                    onClick = { viewModel.tweakSound { it.copy(itdClampEnabled = false, highFreqPhaseAlignEnabled = false) } },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isRaw) "Raw / Unclamped ✓" else "Raw / Unclamped", fontSize = 11.sp, color = Color(0xFFF59E0B))
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Randomized LUFS-Matched Blind Listening Mode (clips 1..5, hidden identities)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF131B28))
                .border(1.dp, if (blindModeEnabled) Color(0xFF00F59B) else Color(0xFF243146), RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("Blind Listening Mode (Randomized, <=0.5 LU)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        "Compare Original Master, Delta 0.3/0.6/1.0 & Current Stem without revealing labels",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )
                }
                Switch(checked = blindModeEnabled, onCheckedChange = { blindModeEnabled = it })
            }
            if (blindModeEnabled) {
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    blindOrder.indices.forEach { idx ->
                        val activeClip = idx == activeBlindClipIdx
                        val doneClip = idx in ratedInTrial
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        activeClip -> Color(0xFF00F59B)
                                        doneClip -> Color(0xFF1E3A2F)
                                        else -> Color(0xFF1E293B)
                                    }
                                )
                                .clickable { activeBlindClipIdx = idx }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (doneClip) "Clip ${idx + 1} ✓" else "Clip ${idx + 1}",
                                color = if (activeClip) Color.Black else Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                fun maybeCommitBlindRating(qVal: Int, cVal: Int) {
                    if (qVal > 0 && cVal > 0) {
                        val cond = blindOrder[activeBlindClipIdx]
                        blindEntries = BlindListeningLogger.append(
                            context = context,
                            trialId = "${selectedTrackId}_$blindTrialSeed",
                            clipIndex = activeBlindClipIdx + 1,
                            songId = selectedTrackId,
                            songTitle = summary.title,
                            condition = cond,
                            lufsMatchDb = lastLufsMatchDbRef.get(),
                            qualityRating = qVal,
                            directionClarityRating = cVal
                        )
                        ratedInTrial = ratedInTrial + activeBlindClipIdx
                        statusBanner = "Logged blind rating for Clip ${activeBlindClipIdx + 1} (Q=$qVal, Clarity=$cVal)"
                        val nextUnrated = blindOrder.indices.firstOrNull { it !in (ratedInTrial + activeBlindClipIdx) }
                        if (nextUnrated != null) activeBlindClipIdx = nextUnrated
                    }
                }
                Text("1. Tap Quality (1 = Poor, 5 = Studio Master)", color = Color(0xFFCBD5E1), fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    (1..5).forEach { scoreVal ->
                        val sel = blindQualityTap == scoreVal
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (sel) Color(0xFF38BDF8) else Color(0xFF1E293B))
                                .clickable {
                                    blindQualityTap = scoreVal
                                    maybeCommitBlindRating(scoreVal, blindClarityTap)
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("$scoreVal", color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("2. Tap Direction Clarity (1 = Flat/Muddy, 5 = Clear 3D)", color = Color(0xFFCBD5E1), fontSize = 12.sp)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    (1..5).forEach { scoreVal ->
                        val sel = blindClarityTap == scoreVal
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (sel) Color(0xFFA78BFA) else Color(0xFF1E293B))
                                .clickable {
                                    blindClarityTap = scoreVal
                                    maybeCommitBlindRating(blindQualityTap, scoreVal)
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("$scoreVal", color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Rated ${ratedInTrial.size}/5 · Saved CSV: ${blindEntries.size} entries",
                        color = Color(0xFF00F59B),
                        fontSize = 11.sp
                    )
                    OutlinedButton(onClick = {
                        blindTrialSeed++
                        statusBanner = "Started new shuffled blind trial"
                    }) {
                        Text("Shuffle New Trial", fontSize = 11.sp)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Live StageScore Radar + Motion-Budget & Active Keyframes
        val activeSection = score.sections.lastOrNull { it.startMs <= positionMs }?.label ?: "Static"
        val movingNow = score.stemRoles.count { role ->
            val raw = score.stems[role].orEmpty()
            val seg = raw.lastOrNull { it.tMs <= positionMs }
            val next = raw.firstOrNull { it.tMs > positionMs }
            next != null && seg != null && next.transition.type != TransitionType.HOLD && positionMs < seg.tMs + next.transition.durationMs
        }
        M2StageRadarPanel(
            sampledFrames = sampledFrames,
            mode = settings.spatialMode,
            intensity = settings.spatialIntensity,
            sectionLabel = activeSection,
            movingCount = movingNow
        )

        Spacer(Modifier.height(12.dp))

        // One-Tap Thumbs Up / Thumbs Down Markers
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { recordMarker("hurt") },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7F1D1D)),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.ThumbDown, contentDescription = null, tint = Color(0xFFFCA5A5), modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Thumbs Down", color = Color.White, fontWeight = FontWeight.Bold)
            }
            Button(
                onClick = { recordMarker("great") },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF065F46)),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.ThumbUp, contentDescription = null, tint = Color(0xFF6EE7B7), modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Thumbs Up", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }

        statusBanner?.let { banner ->
            Spacer(Modifier.height(8.dp))
            Text(banner, color = Color(0xFF00F59B), fontSize = 12.sp)
        }

        if (feedbackEntries.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Saved Markers (${feedbackEntries.size})", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Row {
                    TextButton(onClick = {
                        val csv = StageFeedbackLogger.exportCsv(context)
                        statusBanner = "Exported CSV -> ${csv.absolutePath}"
                    }) { Text("Export CSV", color = Color(0xFF00F59B), fontWeight = FontWeight.Bold) }
                    TextButton(onClick = {
                        StageFeedbackLogger.clear(context)
                        feedbackEntries = emptyList()
                    }) { Text("Clear", color = Color(0xFF94A3B8)) }
                }
            }
            feedbackEntries.take(6).forEach { entry ->
                FeedbackLogRow(entry)
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun M2StageRadarPanel(
    sampledFrames: Map<StemRole, StageKeyframe?>,
    mode: SpatialMode,
    intensity: Float,
    sectionLabel: String = "Static",
    movingCount: Int = 0
) {
    val scale = when (mode) {
        SpatialMode.OFF -> 0f
        SpatialMode.SUBTLE -> 0.50f * intensity
        SpatialMode.FULL -> 1.0f * intensity
    }
    val roleColors = remember {
        mapOf(
            StemRole.VOCALS to Color(0xFF00F59B),
            StemRole.DRUMS to Color(0xFFF472B6),
            StemRole.BASS to Color(0xFF818CF8),
            StemRole.GUITAR to Color(0xFFF59E0B),
            StemRole.PIANO to Color(0xFF38BDF8),
            StemRole.OTHER to Color(0xFFA78BFA)
        )
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF131B28))
            .padding(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("StageScore Radar ($sectionLabel)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                "Motion Budget: $movingCount/${PerceptualConfig.MAX_SIMULTANEOUS_MOVERS}",
                color = if (movingCount <= PerceptualConfig.MAX_SIMULTANEOUS_MOVERS) Color(0xFF00F59B) else Color(0xFFEF4444),
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(144.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val c = Offset(size.width / 2f, size.height / 2f)
                    val maxR = size.minDimension * 0.44f
                    listOf(0.35f, 0.7f, 1.0f).forEach { f ->
                        drawCircle(Color(0xFF283548), radius = maxR * f, center = c, style = Stroke(1.2.dp.toPx()))
                    }
                    drawLine(Color(0xFF223045), Offset(c.x, c.y - maxR), Offset(c.x, c.y + maxR), strokeWidth = 1.dp.toPx())
                    drawLine(Color(0xFF223045), Offset(c.x - maxR, c.y), Offset(c.x + maxR, c.y), strokeWidth = 1.dp.toPx())
                    drawCircle(Color.White, radius = 4.5.dp.toPx(), center = c)

                    sampledFrames.forEach { (role, kf) ->
                        kf ?: return@forEach
                        val col = roleColors[role] ?: Color.White
                        val rad = (kf.azimuthDeg * scale) * (PI / 180.0)
                        val dist = (0.14f + 0.84f * (0.05f + (kf.distance - 0.05f) * scale).coerceIn(0.05f, 1f)) * maxR
                        val px = c.x + (dist * sin(rad)).toFloat()
                        val py = c.y - (dist * cos(rad)).toFloat()
                        drawCircle(col.copy(alpha = 0.25f), radius = 10.dp.toPx(), center = Offset(px, py))
                        drawCircle(col, radius = 4.8.dp.toPx(), center = Offset(px, py))
                        if (kf.elevationDeg * scale > 10f) {
                            drawCircle(Color.White, radius = 7.dp.toPx(), center = Offset(px, py), style = Stroke(1.dp.toPx()))
                        }
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                sampledFrames.forEach { (role, kf) ->
                    kf ?: return@forEach
                    val col = roleColors[role] ?: Color.White
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(col))
                        Spacer(Modifier.width(6.dp))
                        Text(role.displayName, color = Color.White, fontSize = 11.sp, modifier = Modifier.width(52.dp))
                        Text(
                            "az=${(kf.azimuthDeg * scale).roundToInt()}° el=${(kf.elevationDeg * scale).roundToInt()}° d=${"%.2f".format(kf.distance)}",
                            color = Color(0xFF94A3B8),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedbackLogRow(entry: StageFeedbackEntry) {
    val badgeColor = if (entry.rating == "hurt") Color(0xFFEF4444) else Color(0xFF10B981)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF151E2C))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(badgeColor.copy(alpha = 0.2f))
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(entry.rating.uppercase(), color = badgeColor, fontWeight = FontWeight.Bold, fontSize = 10.sp)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            "${entry.songTitle} @ ${formatTimeMs(entry.trackPositionMs)} · ${if (entry.bypass) "BYPASS" else entry.spatialMode.label} · ${entry.hrtfPackId}",
            color = Color(0xFFCBD5E1),
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun formatTimeMs(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(sec / 60, sec % 60)
}

/**
 * Song-tailored 6-stem real-time synthesis for immediate offline A/B comparison on devices
 * where full track ONNX separation hasn't been cached yet.
 */
private class M2MultiStemSynthesizer(trackId: String, private val sampleRate: Int) {
    private val rng = Random(trackId.hashCode())
    private val bpm = when (trackId) {
        "m2_sky_full_of_stars" -> 125f
        "m2_viva_la_vida" -> 138f
        else -> 80f
    }
    private val isSparseSpeech = trackId == "m2_seva_discourse"
    private val dt = 1.0 / sampleRate
    private var lpNoise = 0f

    fun fillBlock(startSample: Long, frames: Int, out: Map<StemRole, FloatArray>) {
        val drums = out[StemRole.DRUMS]!!
        val bass = out[StemRole.BASS]!!
        val vocals = out[StemRole.VOCALS]!!
        val guitar = out[StemRole.GUITAR]!!
        val piano = out[StemRole.PIANO]!!
        val other = out[StemRole.OTHER]!!

        val beatSec = 60.0 / bpm
        for (i in 0 until frames) {
            val n = startSample + i
            val t = n * dt
            val beatPos = (t / beatSec) % 1.0
            val barIdx = ((t / beatSec).toInt()) % 4
            lpNoise = lpNoise * 0.84f + (rng.nextFloat() * 2f - 1f) * 0.16f

            if (isSparseSpeech) {
                // Calm solo vocal phrasing with near-silent ambient pad
                val phraseEnv = (0.5 + 0.5 * sin(2 * PI * 0.45 * t)).toFloat()
                val f0 = 148.0 + 18.0 * sin(2 * PI * 1.4 * t)
                val v = phraseEnv * (0.20f * sin(2 * PI * f0 * t) + 0.10f * sin(2 * PI * 2 * f0 * t) + 0.05f * sin(2 * PI * 4.5 * f0 * t)).toFloat()
                vocals[i * 2] = v; vocals[i * 2 + 1] = v
                val pad = 0.02f * sin(2 * PI * 220.0 * t).toFloat()
                other[i * 2] = pad; other[i * 2 + 1] = pad
                bass[i * 2] = 0.015f * sin(2 * PI * 73.4 * t).toFloat(); bass[i * 2 + 1] = bass[i * 2]
                drums[i * 2] = 0f; drums[i * 2 + 1] = 0f
                guitar[i * 2] = 0f; guitar[i * 2 + 1] = 0f
                piano[i * 2] = 0f; piano[i * 2 + 1] = 0f
            } else {
                val kickEnv = if (beatPos < 0.14) (1f - (beatPos / 0.14).toFloat()).pow(2.2f) else 0f
                val hatEnv = if (abs(beatPos - 0.5) < 0.05) 1f else 0f
                val d = 0.24f * kickEnv * sin(2 * PI * (56.0 + 80.0 * kickEnv) * t).toFloat() +
                    0.07f * hatEnv * (rng.nextFloat() * 2f - 1f) +
                    if (barIdx == 1 || barIdx == 3) 0.06f * lpNoise * kickEnv else 0f
                drums[i * 2] = d; drums[i * 2 + 1] = d

                val bassFreq = when (barIdx) {
                    0 -> 73.42
                    1 -> 87.31
                    2 -> 65.41
                    else -> 98.00
                }
                val b = (0.20f * sin(2 * PI * bassFreq * t) + 0.07f * sin(2 * PI * 2 * bassFreq * t)).toFloat()
                bass[i * 2] = b; bass[i * 2 + 1] = b

                val vib = 4.0 * sin(2 * PI * 5.2 * t)
                val vFreq = (bassFreq * 4.0) + vib
                val v = (0.17f * sin(2 * PI * vFreq * t) + 0.09f * sin(2 * PI * 2.0 * vFreq * t) + 0.05f * sin(2 * PI * 5.0 * vFreq * t)).toFloat()
                vocals[i * 2] = v; vocals[i * 2 + 1] = v

                val arp = if ((beatPos * 2.0) % 1.0 < 0.35) 1f else 0.25f
                val p = arp * (0.13f * sin(2 * PI * 523.25 * t) + 0.07f * sin(2 * PI * 1046.5 * t) + 0.04f * sin(2 * PI * 2093.0 * t)).toFloat()
                piano[i * 2] = p; piano[i * 2 + 1] = p

                val g = (0.11f * sin(2 * PI * 329.63 * t) + 0.07f * sin(2 * PI * 988.88 * t) + 0.04f * sin(2 * PI * 1975.5 * t)).toFloat()
                guitar[i * 2] = g; guitar[i * 2 + 1] = g

                val o = (0.10f * sin(2 * PI * 261.63 * t) + 0.08f * sin(2 * PI * 1318.5 * t) + 0.04f * sin(2 * PI * 3136.0 * t)).toFloat()
                other[i * 2] = o; other[i * 2 + 1] = o
            }
        }
    }
}
