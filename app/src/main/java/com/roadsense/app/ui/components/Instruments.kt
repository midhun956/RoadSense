package com.roadsense.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import com.roadsense.app.ui.theme.RoadSenseColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Custom motorsport semicircular/270-degree Canvas speedometer.
 * Reads values inside draw phase to minimize Compose recompositions.
 */
@Composable
fun SpeedometerGauge(
    speedValue: Float?,
    maxSpeed: Float,
    unitLabel: String,
    accuracyText: String,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    val textSecondaryArgb = android.graphics.Color.argb(
        (palette.textSecondary.alpha * 255).toInt(),
        (palette.textSecondary.red * 255).toInt(),
        (palette.textSecondary.green * 255).toInt(),
        (palette.textSecondary.blue * 255).toInt()
    )

    val animatedSpeed by androidx.compose.animation.core.animateFloatAsState(
        targetValue = speedValue ?: 0f,
        animationSpec = androidx.compose.animation.core.tween(durationMillis = 250),
        label = "speedGaugeAnim"
    )

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f, fill = false)
                .aspectRatio(1.18f, matchHeightConstraintsFirst = true),
            contentAlignment = Alignment.Center
        ) {
            val dialSizeDp = minOf(maxWidth.value, maxHeight.value)
            val speedFontSp = (dialSizeDp * 0.25f).coerceIn(34f, 72f).sp
            val unitFontSp = (dialSizeDp * 0.055f).coerceIn(10f, 13f).sp
            val showTickLabels = dialSizeDp >= 165f

            Canvas(modifier = Modifier.fillMaxSize().padding(if (dialSizeDp < 180f) 6.dp else 12.dp)) {
                val diameter = minOf(size.width, size.height)
                val strokePx = if (dialSizeDp < 180f) 10.dp.toPx() else 15.dp.toPx()
                val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
                val arcSize = Size(diameter, diameter)
                val startAngle = 135f
                val sweepTotal = 270f

                // Background track
                drawArc(
                    color = palette.border.copy(alpha = 0.45f),
                    startAngle = startAngle,
                    sweepAngle = sweepTotal,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )

                // Active racing-orange progress arc
                val progress = (animatedSpeed / maxSpeed).coerceIn(0f, 1f)
                if (progress > 0.005f) {
                    drawArc(
                        color = palette.accent,
                        startAngle = startAngle,
                        sweepAngle = sweepTotal * progress,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )
                }

                // Tick marks & scale numbers
                val center = Offset(size.width / 2f, size.height / 2f)
                val outerR = diameter / 2f - strokePx * 1.1f
                val majorCount = 6
                val minorPerMajor = 3
                val totalSteps = majorCount * minorPerMajor
                val labelPaint = android.graphics.Paint().apply {
                    color = textSecondaryArgb
                    textSize = if (dialSizeDp < 210f) 10.sp.toPx() else 12.sp.toPx()
                    textAlign = android.graphics.Paint.Align.CENTER
                    isAntiAlias = true
                }

                for (i in 0..totalSteps) {
                    val frac = i.toFloat() / totalSteps
                    val deg = startAngle + frac * sweepTotal
                    val rad = deg * PI.toFloat() / 180f
                    val isMajor = i % minorPerMajor == 0
                    val tickLen = if (dialSizeDp < 180f) {
                        if (isMajor) 9.dp.toPx() else 5.dp.toPx()
                    } else {
                        if (isMajor) 14.dp.toPx() else 7.dp.toPx()
                    }
                    val innerR = outerR - tickLen
                    val p1 = Offset(center.x + cos(rad) * outerR, center.y + sin(rad) * outerR)
                    val p2 = Offset(center.x + cos(rad) * innerR, center.y + sin(rad) * innerR)
                    drawLine(
                        color = if (isMajor) palette.textSecondary else palette.border,
                        start = p1,
                        end = p2,
                        strokeWidth = if (isMajor) 2.dp.toPx() else 1.dp.toPx(),
                        cap = StrokeCap.Round
                    )

                    if (isMajor && showTickLabels) {
                        val labelR = innerR - 13.dp.toPx()
                        val lx = center.x + cos(rad) * labelR
                        val ly = center.y + sin(rad) * labelR + 4.dp.toPx()
                        val tickVal = ((frac * maxSpeed).toInt()).toString()
                        drawContext.canvas.nativeCanvas.drawText(tickVal, lx, ly, labelPaint)
                    }
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = speedValue?.toInt()?.toString() ?: "—",
                    style = MaterialTheme.typography.displayLarge.copy(
                        fontSize = speedFontSp,
                        lineHeight = speedFontSp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = palette.textPrimary
                )
                Text(
                    text = unitLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = unitFontSp),
                    color = palette.textSecondary
                )
            }
        }

        Text(
            text = accuracyText,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
            color = palette.textSecondary,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.padding(bottom = 4.dp)
        )
    }
}

/**
 * Aviation-inspired circular Artificial Horizon displaying estimated roll & pitch.
 */
@Composable
fun ArtificialHorizonGauge(
    rollDeg: Float,
    pitchDeg: Float,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    Canvas(modifier = modifier.size(160.dp)) {
        val radius = minOf(size.width, size.height) / 2f
        val center = Offset(size.width / 2f, size.height / 2f)
        val circlePath = Path().apply {
            addOval(androidx.compose.ui.geometry.Rect(center - Offset(radius, radius), Size(radius * 2, radius * 2)))
        }

        clipPath(circlePath) {
            rotate(degrees = -rollDeg, pivot = center) {
                val pitchOffsetPx = (pitchDeg.coerceIn(-45f, 45f) / 45f) * radius * 0.7f
                // Sky
                drawRect(
                    color = RoadSenseColors.HorizonSky,
                    topLeft = Offset(-size.width, -size.height + center.y + pitchOffsetPx),
                    size = Size(size.width * 3f, size.height * 2f)
                )
                // Ground
                drawRect(
                    color = RoadSenseColors.HorizonGround,
                    topLeft = Offset(-size.width, center.y + pitchOffsetPx),
                    size = Size(size.width * 3f, size.height * 2f)
                )
                // Horizon line
                drawLine(
                    color = Color.White,
                    start = Offset(-size.width, center.y + pitchOffsetPx),
                    end = Offset(size.width * 2f, center.y + pitchOffsetPx),
                    strokeWidth = 2.5.dp.toPx()
                )
                // Pitch ladder
                for (step in listOf(-20f, -10f, 10f, 20f)) {
                    val y = center.y + pitchOffsetPx - (step / 45f) * radius * 0.7f
                    val halfW = radius * 0.25f
                    drawLine(
                        color = Color.White.copy(alpha = 0.7f),
                        start = Offset(center.x - halfW, y),
                        end = Offset(center.x + halfW, y),
                        strokeWidth = 1.5.dp.toPx()
                    )
                }
            }
        }

        // Fixed orange vehicle reference wings
        val wingY = center.y
        val wingPath = Path().apply {
            moveTo(center.x - radius * 0.52f, wingY)
            lineTo(center.x - radius * 0.16f, wingY)
            lineTo(center.x, wingY + 8.dp.toPx())
            lineTo(center.x + radius * 0.16f, wingY)
            lineTo(center.x + radius * 0.52f, wingY)
        }
        drawPath(
            path = wingPath,
            color = palette.accent,
            style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
        )

        // Top roll pointer
        val ptrPath = Path().apply {
            moveTo(center.x, center.y - radius + 4.dp.toPx())
            lineTo(center.x - 6.dp.toPx(), center.y - radius + 14.dp.toPx())
            lineTo(center.x + 6.dp.toPx(), center.y - radius + 14.dp.toPx())
            close()
        }
        drawPath(ptrPath, color = palette.accent)

        // Outer ring
        drawCircle(
            color = palette.border,
            radius = radius,
            center = center,
            style = Stroke(width = 2.dp.toPx())
        )
    }
}

/**
 * Circular motorsport G-Force meter with concentric rings & fading historical trail.
 */
@Composable
fun GForceMeter(
    lateralG: Float,
    longitudinalG: Float,
    trail: List<Pair<Float, Float>>,
    maxScaleG: Float = 1.2f,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    Canvas(modifier = modifier.size(160.dp)) {
        val radius = minOf(size.width, size.height) / 2f - 4.dp.toPx()
        val center = Offset(size.width / 2f, size.height / 2f)

        // Concentric measurement rings (0.4G, 0.8G, 1.2G)
        listOf(0.33f, 0.66f, 1.0f).forEach { frac ->
            drawCircle(
                color = palette.border,
                radius = radius * frac,
                center = center,
                style = Stroke(width = 1.2.dp.toPx())
            )
        }

        // Crosshair axes
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
        drawLine(
            color = palette.border,
            start = Offset(center.x - radius, center.y),
            end = Offset(center.x + radius, center.y),
            strokeWidth = 1.2.dp.toPx(),
            pathEffect = dash
        )
        drawLine(
            color = palette.border,
            start = Offset(center.x, center.y - radius),
            end = Offset(center.x, center.y + radius),
            strokeWidth = 1.2.dp.toPx(),
            pathEffect = dash
        )

        // Fading historical trail
        trail.forEachIndexed { idx, (lat, lon) ->
            val alpha = ((idx + 1).toFloat() / trail.size.coerceAtLeast(1)) * 0.45f
            val px = center.x + (lat / maxScaleG).coerceIn(-1f, 1f) * radius
            val py = center.y - (lon / maxScaleG).coerceIn(-1f, 1f) * radius
            drawCircle(
                color = palette.accent.copy(alpha = alpha),
                radius = 4.dp.toPx(),
                center = Offset(px, py)
            )
        }

        // Live G indicator
        val lx = center.x + (lateralG / maxScaleG).coerceIn(-1f, 1f) * radius
        val ly = center.y - (longitudinalG / maxScaleG).coerceIn(-1f, 1f) * radius
        drawCircle(
            color = palette.accent,
            radius = 7.dp.toPx(),
            center = Offset(lx, ly)
        )
    }
}

/**
 * Reusable zero-allocation line chart for Lean History, Elevation, FFT, and Vibration waveforms.
 */
@Composable
fun LiveLineChart(
    values: FloatArray,
    minY: Float,
    maxY: Float,
    lineColor: Color,
    modifier: Modifier = Modifier,
    showZeroLine: Boolean = true
) {
    val palette = LocalRoadSensePalette.current
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val range = (maxY - minY).takeIf { it > 1e-5f } ?: 1f

        if (showZeroLine && minY < 0f && maxY > 0f) {
            val zeroY = h - ((0f - minY) / range) * h
            drawLine(
                color = palette.border,
                start = Offset(0f, zeroY),
                end = Offset(w, zeroY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
            )
        }

        if (values.size < 2) return@Canvas
        val path = Path()
        val dx = w / (values.size - 1).coerceAtLeast(1)
        values.forEachIndexed { i, v ->
            val x = i * dx
            val norm = ((v - minY) / range).coerceIn(0f, 1f)
            val y = h - norm * h
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = lineColor,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

/**
 * Lightweight 2W silhouette that rotates with estimated lean angle.
 */
@Composable
fun VehicleLeanSilhouette(
    leanAngleDeg: Float,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    Canvas(modifier = modifier.size(64.dp)) {
        val c = Offset(size.width / 2f, size.height * 0.78f)
        // Ground contact line
        drawLine(
            color = palette.border,
            start = Offset(8.dp.toPx(), c.y),
            end = Offset(size.width - 8.dp.toPx(), c.y),
            strokeWidth = 2.dp.toPx()
        )
        rotate(degrees = leanAngleDeg.coerceIn(-60f, 60f), pivot = c) {
            // Rear/front tire silhouette (vertical oval)
            drawOval(
                color = palette.textSecondary,
                topLeft = Offset(c.x - 6.dp.toPx(), c.y - 22.dp.toPx()),
                size = Size(12.dp.toPx(), 22.dp.toPx()),
                style = Stroke(width = 2.5.dp.toPx())
            )
            // Fairing & windscreen
            drawLine(
                color = palette.accent,
                start = Offset(c.x, c.y - 16.dp.toPx()),
                end = Offset(c.x, c.y - 42.dp.toPx()),
                strokeWidth = 4.dp.toPx(),
                cap = StrokeCap.Round
            )
            // Handlebars
            drawLine(
                color = palette.textPrimary,
                start = Offset(c.x - 14.dp.toPx(), c.y - 34.dp.toPx()),
                end = Offset(c.x + 14.dp.toPx(), c.y - 34.dp.toPx()),
                strokeWidth = 3.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
    }
}
