package com.example.musicapp.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Rivara Song-Barcode Scrubber inspired by Spotify keychain code bar patterns (without any logo):
 * each track gets a deterministic variable-height vertical pill signature generated from [songId],
 * lights up smoothly across the played portion, and exposes a draggable cursor to seek forward/back.
 */
@Composable
fun SongBarcodeSlider(
    songId: String,
    currentPositionMs: Long,
    totalDurationMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    activeColor: Color = Color(0xFF00F59B),
    secondaryActiveColor: Color = Color(0xFF00D2FF),
    inactiveColor: Color = Color(0x45FFFFFF),
    timeTextColor: Color = Color(0xCCFFFFFF),
    thumbColor: Color = Color.White,
    compact: Boolean = false
) {
    val density = LocalDensity.current
    val safeTotalMs = if (totalDurationMs > 0L) totalDurationMs else 0L
    var isDragging by remember(songId) { mutableStateOf(false) }
    var dragFraction by remember(songId) { mutableFloatStateOf(0f) }

    val actualFraction = if (safeTotalMs > 0L) (currentPositionMs.toFloat() / safeTotalMs.toFloat()).coerceIn(0f, 1f) else 0f
    val displayFraction = if (isDragging) dragFraction else actualFraction
    val displayPosMs = if (safeTotalMs > 0L) (displayFraction * safeTotalMs).toLong().coerceIn(0L, safeTotalMs) else 0L

    val barCount = if (compact) 42 else 48
    val heights = remember(songId, barCount) { barcodePatternFor(songId, barCount) }
    val touchHeight = if (compact) 32.dp else 48.dp
    val canvasHeight = if (compact) 22.dp else 32.dp
    val cursorRadiusPx = with(density) { (if (isDragging) 6.5.dp else if (compact) 4.2.dp else 5.5.dp).toPx() }

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(touchHeight)
                .testTag("seekbar_touch_area")
                .pointerInput(songId, totalDurationMs) {
                    detectTapGestures { offset ->
                        if (size.width > 0 && totalDurationMs > 0L) {
                            val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                            onSeek((frac * totalDurationMs).toLong())
                        }
                    }
                }
                .pointerInput(songId, totalDurationMs) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            if (size.width > 0) {
                                isDragging = true
                                dragFraction = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                            }
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            if (size.width > 0) {
                                dragFraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                            }
                        },
                        onDragEnd = {
                            if (totalDurationMs > 0L) {
                                onSeek((dragFraction * totalDurationMs).toLong())
                            }
                            isDragging = false
                        },
                        onDragCancel = { isDragging = false }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxWidth().height(canvasHeight)) {
                val w = size.width
                val h = size.height
                val centerY = h / 2f
                val pitch = w / barCount.toFloat()
                val barWidth = (pitch * 0.56f).coerceIn(2f, 9f)
                val maxBarH = h * 0.88f
                val minBarH = h * 0.22f
                val corner = CornerRadius(barWidth / 2f, barWidth / 2f)
                val fillRight = (w * displayFraction).coerceIn(0f, w)
                val cursorX = fillRight.coerceIn(cursorRadiusPx, (w - cursorRadiusPx).coerceAtLeast(cursorRadiusPx))
                val playedBrush = Brush.horizontalGradient(listOf(secondaryActiveColor, activeColor), endX = w)

                for (i in 0 until barCount) {
                    val cx = (i + 0.5f) * pitch
                    val left = cx - barWidth / 2f
                    val bh = minBarH + (maxBarH - minBarH) * heights[i]
                    val top = centerY - bh / 2f
                    drawRoundRect(
                        color = inactiveColor,
                        topLeft = Offset(left, top),
                        size = Size(barWidth, bh),
                        cornerRadius = corner
                    )
                }

                if (fillRight > 0f) {
                    clipRect(left = 0f, top = 0f, right = fillRight, bottom = h) {
                        for (i in 0 until barCount) {
                            val cx = (i + 0.5f) * pitch
                            val left = cx - barWidth / 2f
                            val bh = minBarH + (maxBarH - minBarH) * heights[i]
                            val top = centerY - bh / 2f
                            drawRoundRect(
                                brush = playedBrush,
                                topLeft = Offset(left, top),
                                size = Size(barWidth, bh),
                                cornerRadius = corner
                            )
                        }
                    }
                }

                // Vertical cursor glow + crisp draggable thumb kept inside [0..w]
                drawCircle(
                    color = activeColor.copy(alpha = if (isDragging) 0.42f else 0.24f),
                    radius = cursorRadiusPx * 1.9f,
                    center = Offset(cursorX, centerY)
                )
                drawRoundRect(
                    color = thumbColor,
                    topLeft = Offset(cursorX - cursorRadiusPx * 0.42f, centerY - maxBarH * 0.54f),
                    size = Size(cursorRadiusPx * 0.84f, maxBarH * 1.08f),
                    cornerRadius = CornerRadius(cursorRadiusPx, cursorRadiusPx)
                )
                drawCircle(
                    color = thumbColor,
                    radius = cursorRadiusPx,
                    center = Offset(cursorX, centerY)
                )
            }
        }
        if (!compact) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formatTime(displayPosMs),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = timeTextColor,
                    modifier = Modifier.testTag("seekbar_pos_label")
                )
                val remaining = (totalDurationMs - displayPosMs).coerceAtLeast(0L)
                Text(
                    text = if (totalDurationMs > 0L) "-${formatTime(remaining)}" else "0:00",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = timeTextColor.copy(alpha = 0.78f),
                    modifier = Modifier.testTag("seekbar_rem_label")
                )
            }
        }
    }
}

private fun barcodePatternFor(songId: String, count: Int): FloatArray {
    var hash = -0x7ee3623b_2281915L
    val seed = songId.ifBlank { "rivara_default_track" }
    for (c in seed) {
        hash = hash xor c.code.toLong()
        hash *= 0x100000001b3L
    }
    var state = hash xor (hash ushr 29)
    return FloatArray(count) { i ->
        state = state * 6364136223846793005L + 1442695040888963407L
        val r = ((state ushr 33) and 0xFFFFL).toFloat() / 65535f
        // Taper the ends slightly like the classic keychain code while keeping dynamic center peaks
        val edge = kotlin.math.sin(Math.PI * (i + 0.5) / count).toFloat()
        (0.18f + 0.82f * r * (0.45f + 0.55f * edge)).coerceIn(0.12f, 1f)
    }
}

private fun formatTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    return String.format("%d:%02d", totalSec / 60L, totalSec % 60L)
}
