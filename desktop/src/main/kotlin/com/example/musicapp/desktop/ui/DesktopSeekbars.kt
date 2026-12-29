package com.example.musicapp.desktop.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.musicapp.design.SeekbarStyle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@Composable
fun DesktopAdaptiveSeekbar(
    style: SeekbarStyle,
    trackSeed: String,
    progressMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    activeColor: Color,
    inactiveColor: Color,
    thumbColor: Color,
    timeColor: Color,
    onSeek: (Long) -> Unit,
    showTimestamps: Boolean = true,
    compact: Boolean = false,
    modifier: Modifier = Modifier
) {
    val safeDuration = durationMs.coerceAtLeast(1000L)
    val externalFrac = (progressMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    var isDragging by remember { mutableStateOf(false) }
    var dragFrac by remember { mutableFloatStateOf(externalFrac) }
    val displayFrac = if (isDragging) dragFrac else externalFrac

    Column(modifier = modifier) {
        when (style) {
            SeekbarStyle.BARCODE -> {
                val barCount = if (compact) 42 else 48
                val heights = remember(trackSeed, barCount) {
                    val seedHash = trackSeed.hashCode().toLong()
                    FloatArray(barCount) { idx ->
                        val step = ((seedHash * 6364136223846793005L + idx * 1442695040888963407L) ushr 16)
                        val norm = (abs(step % 1000L) / 1000f)
                        val envelope = 0.35f + 0.65f * sin(PI * (idx + 0.5) / barCount).toFloat()
                        (0.24f + 0.76f * norm * envelope).coerceIn(0.22f, 1f)
                    }
                }
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (compact) 28.dp else 38.dp)
                        .pointerInput(safeDuration) {
                            detectTapGestures { offset ->
                                val f = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                onSeek((f * safeDuration).toLong())
                            }
                        }
                        .pointerInput(safeDuration) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    isDragging = true
                                    dragFrac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                },
                                onDragEnd = {
                                    onSeek((dragFrac * safeDuration).toLong())
                                    isDragging = false
                                },
                                onDragCancel = { isDragging = false }
                            ) { change, _ ->
                                change.consume()
                                dragFrac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            }
                        }
                ) {
                    val w = size.width
                    val h = size.height
                    val stepW = w / barCount
                    val barW = (stepW * 0.58f).coerceAtLeast(2.dp.toPx())
                    val maxBarH = h * 0.82f

                    for (i in 0 until barCount) {
                        val barH = maxBarH * heights[i]
                        val x = i * stepW + (stepW - barW) / 2f
                        val y = (h - barH) / 2f
                        drawRoundRect(
                            color = inactiveColor,
                            topLeft = Offset(x, y),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(barW / 2f, barW / 2f)
                        )
                    }

                    val fillX = w * displayFrac
                    clipRect(left = 0f, top = 0f, right = fillX, bottom = h) {
                        for (i in 0 until barCount) {
                            val barH = maxBarH * heights[i]
                            val x = i * stepW + (stepW - barW) / 2f
                            val y = (h - barH) / 2f
                            drawRoundRect(
                                color = activeColor,
                                topLeft = Offset(x, y),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(barW / 2f, barW / 2f)
                            )
                        }
                    }

                    drawCircle(
                        color = thumbColor,
                        radius = if (isDragging) 6.dp.toPx() else 4.5.dp.toPx(),
                        center = Offset(fillX.coerceIn(4.dp.toPx(), w - 4.dp.toPx()), h / 2f)
                    )
                }
            }

            SeekbarStyle.WAVY -> {
                val infiniteTransition = rememberInfiniteTransition(label = "DesktopWavyPhase")
                val wavePhase by infiniteTransition.animateFloat(
                    initialValue = 0f,
                    targetValue = 2f * PI.toFloat(),
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 2000, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart
                    ),
                    label = "WaveAnim"
                )
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (compact) 24.dp else 32.dp)
                        .pointerInput(safeDuration) {
                            detectTapGestures { offset ->
                                val f = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                onSeek((f * safeDuration).toLong())
                            }
                        }
                        .pointerInput(safeDuration) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    isDragging = true
                                    dragFrac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                },
                                onDragEnd = {
                                    onSeek((dragFrac * safeDuration).toLong())
                                    isDragging = false
                                },
                                onDragCancel = { isDragging = false }
                            ) { change, _ ->
                                change.consume()
                                dragFrac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            }
                        }
                ) {
                    val w = size.width
                    val h = size.height
                    val cy = h / 2f
                    val playedW = w * displayFrac

                    drawLine(
                        color = inactiveColor,
                        start = Offset(playedW, cy),
                        end = Offset(w, cy),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )

                    if (playedW > 0f) {
                        val path = Path()
                        val amp = if (isPlaying) 3.dp.toPx() else 0f
                        val waveLen = 26.dp.toPx()
                        var x = 0f
                        path.moveTo(0f, cy)
                        while (x <= playedW) {
                            val y = cy + amp * sin((2.0 * PI * (x / waveLen) - wavePhase)).toFloat()
                            path.lineTo(x, y)
                            x += 2f
                        }
                        drawPath(
                            path = path,
                            color = activeColor,
                            style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }

                    drawCircle(
                        color = thumbColor,
                        radius = if (isDragging) 6.5.dp.toPx() else 5.dp.toPx(),
                        center = Offset(playedW.coerceIn(4.dp.toPx(), w - 4.dp.toPx()), cy)
                    )
                }
            }
        }

        if (showTimestamps) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val curSec = (displayFrac * (safeDuration / 1000L)).toLong()
                val totSec = durationMs / 1000L
                Text(
                    text = formatSeekTime(curSec),
                    color = timeColor,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = formatSeekTime(totSec),
                    color = timeColor,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

fun formatSeekTime(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val hrs = safe / 3600
    val mins = (safe % 3600) / 60
    val secs = safe % 60
    return if (hrs > 0) "%d:%02d:%02d".format(hrs, mins, secs) else "%d:%02d".format(mins, secs)
}
