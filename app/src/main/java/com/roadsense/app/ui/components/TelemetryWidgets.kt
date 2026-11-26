package com.roadsense.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.BatteryStd
import androidx.compose.material.icons.outlined.GpsFixed
import androidx.compose.material.icons.outlined.GpsOff
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MeasurementConfidence
import com.roadsense.app.core.model.PowerHealthState
import com.roadsense.app.core.model.PowerProfile
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.core.model.ThermalLevel
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import java.util.Locale

@Composable
fun RoadSenseCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val palette = LocalRoadSensePalette.current
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .clip(shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = shape,
        color = palette.surface,
        border = BorderStroke(1.dp, palette.border)
    ) {
        content()
    }
}

@Composable
fun TelemetryCard(
    label: String,
    value: String,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
    valueColor: Color? = null,
    confidence: MeasurementConfidence? = null,
    subtitle: String? = null
) {
    val palette = LocalRoadSensePalette.current
    RoadSenseCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    if (icon != null) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = label.uppercase(Locale.US),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (confidence != null && confidence != MeasurementConfidence.HIGH) {
                    val dotColor = when (confidence) {
                        MeasurementConfidence.UNAVAILABLE -> palette.unknown
                        MeasurementConfidence.LOW -> palette.warning
                        MeasurementConfidence.MEDIUM -> palette.normal
                        MeasurementConfidence.HIGH -> palette.normal
                    }
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 22.sp
                ),
                color = valueColor ?: palette.textPrimary,
                maxLines = 1
            )
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun CockpitStatusBar(
    gnss: GnssState,
    recordingState: RecordingState,
    powerHealth: PowerHealthState,
    onPowerClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Brand + Recording dot
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(palette.accentDim)
                    .border(1.5.dp, palette.accent, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(palette.accent)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "RoadSense",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = palette.textPrimary
            )
            if (recordingState != RecordingState.IDLE) {
                Spacer(modifier = Modifier.width(8.dp))
                val recColor = if (recordingState == RecordingState.RECORDING) palette.normal else palette.warning
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(recColor)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (recordingState == RecordingState.RECORDING) "REC" else "PAUSED",
                    style = MaterialTheme.typography.labelSmall,
                    color = recColor
                )
            }
        }

        // Right status pills: Power Profile, Thermal (if warning), Battery, Time
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Power profile chip
            val profileLabel = when (powerHealth.powerProfile) {
                PowerProfile.BATTERY_SAVER -> "ECO"
                PowerProfile.BALANCED -> "BAL"
                PowerProfile.MAXIMUM_PRECISION -> "MAX"
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(6.dp))
                    .clickable(onClick = onPowerClick)
                    .padding(horizontal = 7.dp, vertical = 3.dp)
            ) {
                Text(
                    text = profileLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent
                )
            }

            if (powerHealth.thermalLevel.ordinal >= ThermalLevel.MODERATE.ordinal) {
                Icon(
                    imageVector = Icons.Outlined.Thermostat,
                    contentDescription = "Thermal warning",
                    tint = if (powerHealth.thermalLevel.ordinal >= ThermalLevel.SEVERE.ordinal) {
                        palette.critical
                    } else {
                        palette.warning
                    },
                    modifier = Modifier.size(16.dp)
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (powerHealth.isCharging) Icons.Outlined.BatteryChargingFull else Icons.Outlined.BatteryStd,
                    contentDescription = "Battery",
                    tint = if (powerHealth.batteryPercent <= 15) palette.critical else palette.textSecondary,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = "${powerHealth.batteryPercent}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
            }

            if (gnss.timestampMs > 0L) {
                Text(
                    text = formatGnssTime(gnss.timestampMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textPrimary
                )
            }
        }
    }
}

fun formatGnssTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return "--:--"
    return java.text.SimpleDateFormat("h:mm:ss a", Locale.getDefault()).format(java.util.Date(timestampMs))
}

fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

fun cardinalHeading(deg: Float): String {
    val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    val norm = ((deg % 360f) + 360f) % 360f
    val idx = (((norm + 22.5f) / 45f).toInt()) % 8
    return "${dirs[idx]} ${norm.toInt()}°"
}
