package com.example.musicapp.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.musicapp.audio.OutputKind
import com.example.musicapp.audio.SoundMode
import com.example.musicapp.audio.SpatialStageSnapshot
import com.example.musicapp.audio.StemSpatialState
import com.example.musicapp.audio.director.SpatialMode
import com.example.musicapp.audio.hrtf.BundledResourceHrtfProvider
import com.example.musicapp.ui.main.MainScreenViewModel
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Rivara Sound: the in-player sound engine (works on every phone and Bluetooth device). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioEffectsSheet(
    viewModel: MainScreenViewModel,
    onDismiss: () -> Unit
) {
    val settings by viewModel.soundSettings.collectAsStateWithLifecycle()
    val output by viewModel.soundOutput.collectAsStateWithLifecycle()
    val signalInfo by viewModel.audioSignalInfo.collectAsStateWithLifecycle()
    val spatialStage by viewModel.spatialStage.collectAsStateWithLifecycle()
    val accent = MaterialTheme.colorScheme.primary
    val studio = settings.mode == SoundMode.STUDIO

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0F141C),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 36.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(Brush.linearGradient(listOf(accent, Color(0xFF00D2FF)))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        when (output.kind) {
                            OutputKind.HEADPHONES, OutputKind.EARBUDS -> Icons.Default.Headphones
                            OutputKind.CAR -> Icons.Default.DirectionsCar
                            OutputKind.EXTERNAL_SPEAKER -> Icons.Default.Speaker
                            OutputKind.SPEAKER -> Icons.Default.PhoneAndroid
                        },
                        contentDescription = null, tint = Color.Black
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Rivara Sound", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 19.sp)
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x2600F59B))
                                .border(1.dp, Color(0x5500F59B), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(signalInfo.label, color = Color(0xFF00F59B), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        if (settings.adaptive && !studio) "Tuned for ${output.name} (${output.kind.label.lowercase()})" else output.name,
                        color = Color(0xFF94A3B8), fontSize = 13.sp
                    )
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF94A3B8)) }
            }

            Spacer(Modifier.height(18.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(SoundMode.entries.toList()) { mode ->
                    val selected = settings.mode == mode
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(22.dp))
                            .background(if (selected) accent else Color(0xFF1E293B))
                            .border(1.dp, if (selected) Color.Transparent else Color(0xFF334155), RoundedCornerShape(22.dp))
                            .clickable { viewModel.selectSoundMode(mode) }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text(mode.label, color = if (selected) Color.Black else Color.White, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(settings.mode.blurb, color = Color(0xFF94A3B8), fontSize = 13.sp)

            if (!studio && (settings.room3d > 0.05f || settings.spatialMode != SpatialMode.OFF)) {
                Spacer(Modifier.height(14.dp))
                Spatial3dStageCard(snapshot = spatialStage, room3d = settings.room3d, accent = accent)
            }

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF1A2538)).border(1.dp, Color(0xFF2D3E58), RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Experimental 3D Stage (beta)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text(
                        if (settings.experimentalStageBetaEnabled) "Opt-in active: cached 6-stem HRTF binaural stage enabled" else "Off by default (stereo mastering only)",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = settings.experimentalStageBetaEnabled,
                    enabled = !studio,
                    onCheckedChange = { on ->
                        viewModel.tweakSound {
                            it.copy(
                                experimentalStageBetaEnabled = on,
                                spatialMode = if (on && it.spatialMode == SpatialMode.OFF) SpatialMode.SUBTLE else if (!on) SpatialMode.OFF else it.spatialMode
                            )
                        }
                    }
                )
            }
            if (settings.experimentalStageBetaEnabled) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { viewModel.tweakSound { it.copy(spatialMode = SpatialMode.OFF) } },
                    enabled = !studio && settings.spatialMode != SpatialMode.OFF,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (settings.spatialMode == SpatialMode.OFF) "Bypassed (Original Stereo Active)" else "Bypass 3D Stage (Instant A/B)",
                        color = if (settings.spatialMode == SpatialMode.OFF) Color(0xFF00F59B) else Color(0xFFF59E0B),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text("Binaural Stage Director (HRTF)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpatialMode.entries.forEach { sm ->
                    val sel = settings.spatialMode == sm
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) accent else Color(0xFF1E293B))
                            .clickable { viewModel.tweakSound { it.copy(spatialMode = sm) } }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(sm.label, color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    BundledResourceHrtfProvider.PACK_MIT_KEMAR to "MIT KEMAR",
                    BundledResourceHrtfProvider.PACK_SADIE_D1 to "SADIE II D1"
                ).forEach { (id, title) ->
                    val sel = settings.hrtfPackId == id
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) Color(0xFF38BDF8) else Color(0xFF1E293B))
                            .clickable { viewModel.tweakSound { it.copy(hrtfPackId = id) } }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(title, color = if (sel) Color.Black else Color.White, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }
            }
            SoundSlider("Director Intensity", "Alpha mix & movement budget (0–100%)", settings.spatialIntensity.coerceIn(0f, 1f), 0f..1f, percent = true, enabled = !studio && settings.spatialMode != SpatialMode.OFF, accent = accent) { v ->
                viewModel.tweakSound { it.copy(spatialIntensity = v) }
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF161F2E)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Comfort cap", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Enforces <= 30 deg/s H, <= 12 deg/s V speed limits", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Switch(checked = settings.comfortCap, enabled = !studio, onCheckedChange = { c -> viewModel.tweakSound { it.copy(comfortCap = c) } })
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF161F2E)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Head tracking (when supported)", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Compensates stage orientation via Android head tracker", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Switch(checked = settings.headTrackingEnabled, enabled = !studio, onCheckedChange = { h -> viewModel.tweakSound { it.copy(headTrackingEnabled = h) } })
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF161F2E)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("ITD clamp (<= 0.5 ms) & >1.5 kHz align", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Conditioned HRIR vs raw unclamped phase/ITD", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Switch(
                    checked = settings.itdClampEnabled && settings.highFreqPhaseAlignEnabled,
                    enabled = !studio,
                    onCheckedChange = { on ->
                        viewModel.tweakSound { it.copy(itdClampEnabled = on, highFreqPhaseAlignEnabled = on) }
                    }
                )
            }

            Spacer(Modifier.height(18.dp))
            SoundSlider("3D Instrument Stage", "Separates vocals & instruments and moves phrases toward you", settings.room3d, 0f..1f, percent = true, enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(room3d = v) }
            }
            SoundSlider("3D Space", "Room and hall around the music", settings.space, 0f..1f, percent = true, enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(space = v) }
            }
            SoundSlider(
                "Surround", if (output.kind == OutputKind.HEADPHONES || output.kind == OutputKind.EARBUDS) "Moves sound out of your head, in front of you" else "Headphones only",
                settings.surround, 0f..1f, percent = true, enabled = !studio, accent = accent
            ) { v -> viewModel.tweakSound { it.copy(surround = v) } }
            SoundSlider("Width", "Stereo spread (bass stays centred)", settings.width, 0f..1f, percent = true, enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(width = v) }
            }
            SoundSlider("Bass", "Low-end weight", settings.bassDb, -6f..12f, unit = "dB", enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(bassDb = v) }
            }
            SoundSlider("Vocals", "Presence around 3 kHz", settings.presenceDb, -6f..8f, unit = "dB", enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(presenceDb = v) }
            }
            SoundSlider("Treble", "Air and detail", settings.trebleDb, -6f..10f, unit = "dB", enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(trebleDb = v) }
            }
            SoundSlider("Clarity", "Harmonic air & micro-transient detail", settings.clarity, 0f..1f, percent = true, enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(clarity = v) }
            }
            SoundSlider("Punch", "Glue compression for impact", settings.punch, 0f..1f, percent = true, enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(punch = v) }
            }
            SoundSlider("Loudness", "Extra volume, limited at -1 dBTP so it never distorts", settings.loudnessDb, 0f..8f, unit = "dB", enabled = !studio, accent = accent) { v ->
                viewModel.tweakSound { it.copy(loudnessDb = v) }
            }

            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF161F2E)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Sound Check leveling", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Normalizes loudness across quiet acoustic and loud studio masters automatically", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Switch(checked = settings.soundCheck, enabled = !studio, onCheckedChange = { viewModel.setSoundCheck(it) })
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF161F2E)).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Adapt to device", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Safer bass on the phone speaker, crossfeed only on headphones, clearer vocals in the car", color = Color(0xFF94A3B8), fontSize = 12.sp)
                }
                Switch(checked = settings.adaptive, enabled = !studio, onCheckedChange = { viewModel.setSoundAdaptive(it) })
            }
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = { viewModel.selectSoundMode(SoundMode.LOSSLESS_MASTER) }) {
                Text("Reset to Lossless Master", color = Color(0xFFCBD5E1))
            }
        }
    }
}

@Composable
private fun SoundSlider(
    title: String,
    subtitle: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    unit: String = "",
    percent: Boolean = false,
    enabled: Boolean,
    accent: Color,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = if (enabled) Color.White else Color(0xFF64748B), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(subtitle, color = Color(0xFF94A3B8), fontSize = 12.sp)
            }
            Text(
                when {
                    percent -> "${(value * 100).roundToInt()}%"
                    else -> (if (value > 0.05f) "+" else "") + "%.1f %s".format(value, unit)
                },
                color = if (enabled) accent else Color(0xFF64748B), fontWeight = FontWeight.Bold, fontSize = 14.sp
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            enabled = enabled,
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = Color(0xFF243247))
        )
    }
}

@Composable
private fun Spatial3dStageCard(
    snapshot: SpatialStageSnapshot,
    room3d: Float,
    accent: Color
) {
    val colors = remember {
        mapOf(
            "vocal" to Color(0xFF00F59B),
            "instA" to Color(0xFF38BDF8),
            "instB" to Color(0xFFF59E0B),
            "drums" to Color(0xFFF472B6),
            "bass" to Color(0xFF818CF8)
        )
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF141D2B))
            .border(1.dp, Color(0xFF253247), RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (snapshot.usingCachedStems) "Live 3D Stage Director (6-Stem HRTF)" else "Live 3D Stage Director",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                if (snapshot.active) {
                    Text(
                        "${snapshot.stageMood} · Motion ${snapshot.movingStemCount}/${snapshot.movingBudgetMax} · Peak ${(snapshot.peakIntensity * 100).roundToInt()}%",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )
                    if (snapshot.latencyReport.isNotBlank()) {
                        Text(snapshot.latencyReport, color = Color(0xFF64748B), fontSize = 10.sp)
                    }
                    snapshot.lowConfidenceReason?.let { reason ->
                        Text("Restraint: $reason", color = Color(0xFFF59E0B), fontSize = 10.sp)
                    }
                }
            }
            Text(
                when {
                    snapshot.usingCachedStems -> "Stems Active"
                    snapshot.active -> "Stereo Stage"
                    else -> "Waiting…"
                },
                color = when {
                    snapshot.usingCachedStems -> Color(0xFF00F59B)
                    snapshot.active -> Color(0xFF38BDF8)
                    else -> Color(0xFF64748B)
                },
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(136.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    val c = Offset(size.width / 2f, size.height / 2f)
                    val maxR = size.minDimension * 0.44f
                    // Room rings (close / mid / far back)
                    listOf(0.34f, 0.68f, 1.0f).forEach { factor ->
                        drawCircle(
                            color = Color(0xFF29384F),
                            radius = maxR * factor,
                            center = c,
                            style = Stroke(width = 1.2.dp.toPx())
                        )
                    }
                    // Crosshair (Front = Up, Right Back = Bottom-Right)
                    drawLine(Color(0xFF233044), Offset(c.x, c.y - maxR), Offset(c.x, c.y + maxR), strokeWidth = 1.dp.toPx())
                    drawLine(Color(0xFF233044), Offset(c.x - maxR, c.y), Offset(c.x + maxR, c.y), strokeWidth = 1.dp.toPx())

                    // Listener head dot at center
                    drawCircle(color = accent.copy(alpha = 0.22f), radius = 11.dp.toPx(), center = c)
                    drawCircle(color = Color.White, radius = 4.5.dp.toPx(), center = c)

                    // Plot 5 separated stems across azimuth, distance & elevation (ring outline = Top vs Bottom)
                    snapshot.stems.forEach { stem ->
                        val col = colors[stem.id] ?: accent
                        val rad = stem.azimuthDeg * (PI / 180.0)
                        val rPx = maxR * (0.14f + 0.84f * (stem.distance * room3d).coerceIn(0f, 1f))
                        val px = c.x + (rPx * sin(rad)).toFloat()
                        val py = c.y - (rPx * cos(rad)).toFloat()
                        val haloR = 7.dp.toPx() + stem.energy * 9.dp.toPx() + (stem.intensityGain - 1f).coerceAtLeast(0f) * 14.dp.toPx()
                        drawCircle(color = col.copy(alpha = 0.24f + 0.20f * stem.energy), radius = haloR, center = Offset(px, py))
                        val dotR = 4.2.dp.toPx() + stem.energy * 2f + (stem.elevationDeg / 65f) * 1.4.dp.toPx()
                        drawCircle(color = col, radius = dotR.coerceAtLeast(2.8f), center = Offset(px, py))
                        if (stem.elevationDeg > 14f) {
                            // Top ring cue
                            drawCircle(color = Color.White.copy(alpha = 0.75f), radius = dotR + 2.dp.toPx(), center = Offset(px, py), style = Stroke(width = 1.dp.toPx()))
                        }
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                snapshot.stems.forEach { stem ->
                    val col = colors[stem.id] ?: accent
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(col))
                        Spacer(Modifier.width(7.dp))
                        Text(stem.label, color = Color(0xFFE2E8F0), fontSize = 11.sp, modifier = Modifier.weight(1f))
                        Text(
                            placeTag(stem),
                            color = Color(0xFF94A3B8),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }
}

private fun placeTag(stem: StemSpatialState): String {
    val elTag = when {
        stem.elevationDeg >= 16f -> " Top"
        stem.elevationDeg <= -14f -> " Low"
        else -> ""
    }
    val boostTag = if (stem.intensityGain >= 1.10f) " +Punch" else ""
    if (stem.distance < 0.16f && kotlin.math.abs(stem.azimuthDeg) < 20f) return "Center$elTag$boostTag"
    val fb = when {
        kotlin.math.abs(stem.azimuthDeg) > 105f -> "Back"
        kotlin.math.abs(stem.azimuthDeg) > 55f -> "Side"
        else -> "Front"
    }
    val lr = when {
        stem.azimuthDeg > 18f -> "R"
        stem.azimuthDeg < -18f -> "L"
        else -> "C"
    }
    return "$fb $lr$elTag$boostTag"
}

