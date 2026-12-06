package com.roadsense.app.ui.road

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.VehicleDynamicsState
import com.roadsense.app.core.road.DetectedRoadEvent
import com.roadsense.app.core.road.RoadIntelligenceSummary
import com.roadsense.app.ui.components.LiveLineChart
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.components.RoadSenseMapView
import com.roadsense.app.ui.components.TelemetryCard
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoadScreen(
    gnss: GnssState,
    dynamics: VehicleDynamicsState,
    roadSummary: RoadIntelligenceSummary,
    routePoints: List<Triple<Double, Double, RoadSurfaceQuality>> = emptyList(),
    allow3dMap: Boolean,
    maxMapFps: Int
) {
    val palette = LocalRoadSensePalette.current
    var selectedEvent by remember { mutableStateOf<DetectedRoadEvent?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Road Intelligence",
                style = MaterialTheme.typography.headlineMedium,
                color = palette.textPrimary
            )
            Text(
                text = "EXPERIMENTAL",
                style = MaterialTheme.typography.labelSmall,
                color = palette.accent
            )
        }

        // Colour-coded Route Quality Map
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .clip(RoundedCornerShape(14.dp))
                .border(1.dp, palette.border, RoundedCornerShape(14.dp))
        ) {
            RoadSenseMapView(
                latitude = gnss.latitude,
                longitude = gnss.longitude,
                hasPosition = gnss.hasPosition,
                lastKnown = gnss.freshness != com.roadsense.app.core.model.GnssFreshness.FRESH,
                fixTimeMs = gnss.elapsedRealtimeNanos / 1_000_000,
                speedErrorKmh = gnss.speedAccuracyMps?.times(3.6f),
                bearingDeg = gnss.bearingDeg.takeIf { gnss.hasBearing },
                speedKmh = gnss.speedMs.takeIf { gnss.hasSpeed }?.times(3.6f),
                is3dEnabled = false,
                headingUp = true,
                followVehicle = true,
                isDarkStyle = palette.isDark,
                maxFps = maxMapFps,
                accuracyM = gnss.accuracyM,
                routePoints = routePoints,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Legend
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            LegendDot("Smooth", palette.normal)
            LegendDot("Moderate", palette.warning)
            LegendDot("Rough", palette.critical)
            LegendDot("Unknown", palette.unknown)
        }

        // Ride Comfort Score
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Estimated ride comfort",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary
                    )
                    val score = roadSummary.comfortScore
                    val rating = when {
                        score == null -> "Collecting…"
                        score >= 75 -> "Good"
                        score >= 45 -> "Moderate"
                        else -> "Rough"
                    }
                    val ratingColor = when {
                        score == null -> palette.textSecondary
                        score >= 75 -> palette.normal
                        score >= 45 -> palette.warning
                        else -> palette.critical
                    }
                    Text(
                        text = if (score != null) "$score/100 • $rating" else "— • $rating",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = ratingColor
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { (roadSummary.comfortScore ?: 0) / 100f },
                    modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp)),
                    color = palette.normal,
                    trackColor = palette.border
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Potential potholes",
                value = roadSummary.potholeCount.toString(),
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Road bumps",
                value = roadSummary.bumpCount.toString(),
                modifier = Modifier.weight(1f)
            )
        }

        Text(
            text = "DETECTED ROAD EVENTS (TAP TO INSPECT)",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary
        )

        if (roadSummary.recentEvents.isEmpty()) {
            RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No road impacts detected yet. Start a ride with fixed mounting above 10 km/h to analyze surface quality locally.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(14.dp)
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(roadSummary.recentEvents.reversed()) { event ->
                    RoadSenseCard(
                        onClick = { selectedEvent = event },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = if (event.severity > 0.65f) palette.critical else palette.warning,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = event.eventType.name.replace('_', ' '),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.textPrimary
                                    )
                                    Text(
                                        text = "${(event.speedMs * 3.6f).toInt()} km/h • Confidence ${(event.confidence * 100).toInt()}%",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.textSecondary
                                    )
                                }
                            }
                            Text(
                                text = String.format(Locale.US, "%.2f G", event.peakVerticalG),
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = palette.accent
                            )
                        }
                    }
                }
            }
        }
    }

    selectedEvent?.let { ev ->
        ModalBottomSheet(
            onDismissRequest = { selectedEvent = null },
            containerColor = palette.surface
        ) {
            val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ev.timestampMs))
            Column(
                modifier = Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "${ev.eventType.name.replace('_', ' ')} Event",
                    style = MaterialTheme.typography.headlineMedium,
                    color = palette.textPrimary
                )
                Text(
                    text = "Time: $timeStr • Speed: ${(ev.speedMs * 3.6f).toInt()} km/h • Peak: ${String.format(Locale.US, "%.2f G", ev.peakVerticalG)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary
                )
                Text(
                    text = "Location: ${String.format(Locale.US, "%.5f, %.5f", ev.lat, ev.lon)} • Confidence: ${(ev.confidence * 100).toInt()}%",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary
                )
                Text(
                    text = "VERTICAL ACCELERATION WAVEFORM",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
                LiveLineChart(
                    values = ev.waveform,
                    minY = -2f,
                    maxY = 2f,
                    lineColor = palette.accent,
                    modifier = Modifier.fillMaxWidth().height(100.dp)
                )
                Text(
                    text = "Experimental estimate based on smartphone motion sensors; not a certified road condition assessment.",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    val palette = LocalRoadSensePalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
    }
}
