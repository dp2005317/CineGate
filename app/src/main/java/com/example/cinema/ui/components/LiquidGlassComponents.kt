package com.example.cinema.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.cinema.model.AspectGuide
import com.example.cinema.model.AudioMeterState
import com.example.cinema.model.HistogramData
import com.example.cinema.model.RawBufferHealth
import com.example.ui.theme.CinemaAmber
import com.example.ui.theme.CinemaCrimson
import com.example.ui.theme.CinemaCyan
import com.example.ui.theme.CinemaEmerald
import com.example.ui.theme.GlassBorder
import com.example.ui.theme.GlassDarkFill
import com.example.ui.theme.GlassFill
import com.example.ui.theme.GlassHighlight
import com.example.ui.theme.TelemetryMonoStyle
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Apple-inspired Frosted Liquid Glass pill container with specular top sheen & subtle 1px border.
 */
@Composable
fun LiquidGlassPill(
    modifier: Modifier = Modifier,
    accentColor: Color? = null,
    isActive: Boolean = false,
    cornerRadius: Dp = 14.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    val borderBrush = Brush.verticalGradient(
        colors = listOf(
            if (isActive && accentColor != null) accentColor.copy(alpha = 0.85f) else GlassHighlight,
            if (isActive && accentColor != null) accentColor.copy(alpha = 0.35f) else GlassBorder
        )
    )
    val bgBrush = Brush.verticalGradient(
        colors = listOf(
            if (isActive && accentColor != null) accentColor.copy(alpha = 0.22f) else GlassFill,
            GlassDarkFill
        )
    )

    Row(
        modifier = modifier
            .clip(shape)
            .background(bgBrush)
            .border(width = 0.8.dp, brush = borderBrush, shape = shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        content = content
    )
}

/**
 * Tactile precision rotary / ruler scrubbable slider for manual Shutter, ISO, Kelvin WB,
 * Rack Focus, Log Lift/Roll-off, and Audio Preamp Gain.
 */
@Composable
fun RotaryCinemaSlider(
    label: String,
    valueText: String,
    normalizedValue: Float,
    onNormalizedChange: (Float) -> Unit,
    accentColor: Color = CinemaAmber,
    modifier: Modifier = Modifier,
    trailingAction: (@Composable () -> Unit)? = null
) {
    val haptics = LocalHapticFeedback.current
    var lastDetent by remember { mutableFloatStateOf(normalizedValue) }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(GlassDarkFill)
            .border(0.8.dp, GlassBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = label,
                    style = TelemetryMonoStyle.copy(color = TextSecondary, fontSize = 10.sp)
                )
                Text(
                    text = valueText,
                    style = TelemetryMonoStyle.copy(
                        color = accentColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                )
            }
            trailingAction?.invoke()
        }

        Spacer(modifier = Modifier.height(8.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .pointerInput(normalizedValue) {
                    detectHorizontalDragGestures { change, dragAmount ->
                        change.consume()
                        val delta = dragAmount / size.width.coerceAtLeast(1).toFloat()
                        val updated = (normalizedValue + delta).coerceIn(0f, 1f)
                        if (abs(updated - lastDetent) >= 0.04f) {
                            lastDetent = updated
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        onNormalizedChange(updated)
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val tickCount = 41
                val stepX = w / (tickCount - 1)
                val centerY = h * 0.55f

                for (i in 0 until tickCount) {
                    val x = i * stepX
                    val frac = i.toFloat() / (tickCount - 1)
                    val isMajor = i % 5 == 0
                    val tickH = if (isMajor) h * 0.48f else h * 0.26f
                    val dist = abs(frac - normalizedValue)
                    val alpha = (1f - (dist * 1.4f)).coerceIn(0.22f, 0.95f)
                    val tickColor = if (dist < 0.045f) accentColor else Color.White.copy(alpha = alpha * 0.7f)

                    drawLine(
                        color = tickColor,
                        start = Offset(x, centerY - tickH / 2f),
                        end = Offset(x, centerY + tickH / 2f),
                        strokeWidth = if (isMajor) 2.2f else 1.2f,
                        cap = StrokeCap.Round
                    )
                }

                // Active scrub needle indicator
                val cursorX = normalizedValue.coerceIn(0f, 1f) * w
                drawLine(
                    color = accentColor,
                    start = Offset(cursorX, 2f),
                    end = Offset(cursorX, h - 2f),
                    strokeWidth = 3.5f,
                    cap = StrokeCap.Round
                )
                drawCircle(
                    color = accentColor,
                    radius = 4.5f,
                    center = Offset(cursorX, 5f)
                )
            }
        }
    }
}

/**
 * Live GPU-fed RGB & Luminance Histogram overlay inside a frosted glass module.
 */
@Composable
fun LiveHistogramCard(
    histogram: HistogramData,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .width(136.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(GlassDarkFill)
            .border(0.8.dp, GlassBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "RGB / LUMA",
                style = TelemetryMonoStyle.copy(fontSize = 8.sp, color = TextSecondary)
            )
            Text(
                text = "IRE",
                style = TelemetryMonoStyle.copy(fontSize = 8.sp, color = TextMuted)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
        ) {
            val w = size.width
            val h = size.height

            // Subtle IRE grid lines (25%, 50%, 75%)
            for (q in 1..3) {
                val x = w * (q / 4f)
                drawLine(
                    color = Color.White.copy(alpha = 0.08f),
                    start = Offset(x, 0f),
                    end = Offset(x, h),
                    strokeWidth = 1f
                )
            }

            fun drawChannel(bins: FloatArray, color: Color, fillAlpha: Float) {
                if (bins.isEmpty()) return
                val stepX = w / (bins.size - 1).coerceAtLeast(1)
                val path = Path().apply {
                    moveTo(0f, h)
                    for (i in bins.indices) {
                        val x = i * stepX
                        val y = h - (bins[i].coerceIn(0f, 1f) * h)
                        lineTo(x, y)
                    }
                    lineTo(w, h)
                    close()
                }
                drawPath(path = path, color = color.copy(alpha = fillAlpha))
                drawPath(path = path, color = color.copy(alpha = 0.85f), style = Stroke(width = 1.2f))
            }

            drawChannel(histogram.red, Color(0xFFFF453A), 0.16f)
            drawChannel(histogram.green, Color(0xFF30D158), 0.16f)
            drawChannel(histogram.blue, Color(0xFF0A84FF), 0.16f)
            drawChannel(histogram.luma, Color.White, 0.14f)
        }
    }
}

/**
 * Real-time Stereo 48kHz PCM Audio VU Meter with peak hold needles and clip indicator.
 */
@Composable
fun AudioVuMeterCard(
    audioMeter: AudioMeterState,
    gainDb: Float,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .width(136.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(GlassDarkFill)
            .border(0.8.dp, if (audioMeter.isClipping) CinemaCrimson else GlassBorder, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PCM 48K",
                style = TelemetryMonoStyle.copy(fontSize = 8.sp, color = TextSecondary)
            )
            Text(
                text = if (gainDb >= 0f) "+${gainDb.roundToInt()}dB" else "${gainDb.roundToInt()}dB",
                style = TelemetryMonoStyle.copy(
                    fontSize = 8.sp,
                    color = if (audioMeter.isClipping) CinemaCrimson else CinemaAmber
                )
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        VuBarRow("L", audioMeter.leftDb, audioMeter.leftPeakDb)
        Spacer(modifier = Modifier.height(3.dp))
        VuBarRow("R", audioMeter.rightDb, audioMeter.rightPeakDb)
    }
}

@Composable
private fun VuBarRow(channel: String, db: Float, peakDb: Float) {
    val norm = ((db + 60f) / 60f).coerceIn(0f, 1f)
    val peakNorm = ((peakDb + 60f) / 60f).coerceIn(0f, 1f)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = channel,
            style = TelemetryMonoStyle.copy(fontSize = 8.sp, color = TextMuted)
        )
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
        ) {
            val w = size.width
            val h = size.height
            drawRoundRect(
                color = Color.White.copy(alpha = 0.08f),
                size = Size(w, h)
            )
            val fillW = w * norm
            if (fillW > 0f) {
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        0.0f to CinemaEmerald,
                        0.72f to CinemaEmerald,
                        0.88f to CinemaAmber,
                        1.0f to CinemaCrimson
                    ),
                    size = Size(fillW, h)
                )
            }
            val peakX = (w * peakNorm).coerceIn(1f, w - 1f)
            drawLine(
                color = Color.White,
                start = Offset(peakX, 0f),
                end = Offset(peakX, h),
                strokeWidth = 2f
            )
        }
    }
}

/**
 * Live Tier 1 CinemaDNG RAW Ring-Buffer Health Gauge showing RAM fill % and Disk Write Speed (MB/s).
 */
@Composable
fun RawBufferHealthGauge(
    health: RawBufferHealth,
    modifier: Modifier = Modifier
) {
    val fillFrac = (health.fillPercent / 100f).coerceIn(0f, 1f)
    val gaugeColor = when {
        health.fillPercent >= 80f -> CinemaCrimson
        health.fillPercent >= 50f -> CinemaAmber
        else -> CinemaEmerald
    }

    Column(
        modifier = modifier
            .width(156.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(GlassDarkFill)
            .border(0.8.dp, gaugeColor.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(gaugeColor)
                )
                Text(
                    text = if (health.usingNativeNdk) "NDK RAW BUF" else "DNG RING BUF",
                    style = TelemetryMonoStyle.copy(fontSize = 8.sp, color = TextPrimary)
                )
            }
            Text(
                text = String.format("%.0f MB/s", health.writeSpeedMBps),
                style = TelemetryMonoStyle.copy(
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = CinemaCyan
                )
            )
        }
        Spacer(modifier = Modifier.height(5.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color.White.copy(alpha = 0.12f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fillFrac)
                    .fillMaxHeight()
                    .background(gaugeColor)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "RAM ${health.fillPercent.roundToInt()}%",
                style = TelemetryMonoStyle.copy(fontSize = 8.sp, color = gaugeColor)
            )
            Text(
                text = "${health.framesWritten}f / ${health.framesDropped} drop",
                style = TelemetryMonoStyle.copy(
                    fontSize = 8.sp,
                    color = if (health.framesDropped > 0) CinemaCrimson else TextSecondary
                )
            )
        }
    }
}

/**
 * Vector Cinema Framing Guides (2.39:1, 1.85:1, 16:9, and 9:16 vertical safe zone inside 4:3 Open Gate)
 * plus optional Rule-of-Thirds & center crosshair.
 */
@Composable
fun FramingGuidesOverlay(
    guide: AspectGuide,
    showGrid: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        if (showGrid) {
            val gridColor = Color.White.copy(alpha = 0.14f)
            drawLine(gridColor, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = 1f)
            drawLine(gridColor, Offset(w * 2f / 3f, 0f), Offset(w * 2f / 3f, h), strokeWidth = 1f)
            drawLine(gridColor, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = 1f)
            drawLine(gridColor, Offset(0f, h * 2f / 3f), Offset(w, h * 2f / 3f), strokeWidth = 1f)

            // Center precision crosshair
            val cx = w / 2f
            val cy = h / 2f
            drawLine(Color.White.copy(alpha = 0.35f), Offset(cx - 12f, cy), Offset(cx + 12f, cy), strokeWidth = 1.2f)
            drawLine(Color.White.copy(alpha = 0.35f), Offset(cx, cy - 12f), Offset(cx, cy + 12f), strokeWidth = 1.2f)
        }

        val targetRatio = guide.ratio ?: return@Canvas
        val screenRatio = w / h.coerceAtLeast(1f)

        val rectW: Float
        val rectH: Float
        if (targetRatio > screenRatio) {
            rectW = w
            rectH = w / targetRatio
        } else {
            rectH = h
            rectW = h * targetRatio
        }

        val left = (w - rectW) / 2f
        val top = (h - rectH) / 2f
        val maskColor = Color.Black.copy(alpha = 0.24f)

        // Subtle cinema letterbox / pillarbox matte shading
        if (top > 1f) {
            drawRect(maskColor, Offset(0f, 0f), Size(w, top))
            drawRect(maskColor, Offset(0f, top + rectH), Size(w, h - (top + rectH)))
        }
        if (left > 1f) {
            drawRect(maskColor, Offset(0f, top), Size(left, rectH))
            drawRect(maskColor, Offset(left + rectW, top), Size(w - (left + rectW), rectH))
        }

        // Crisp guide frame border
        val frameColor = if (guide == AspectGuide.RATIO_9_16) CinemaCyan.copy(alpha = 0.78f) else Color.White.copy(alpha = 0.72f)
        drawRect(
            color = frameColor,
            topLeft = Offset(left, top),
            size = Size(rectW, rectH),
            style = Stroke(width = 1.5f)
        )
    }
}
