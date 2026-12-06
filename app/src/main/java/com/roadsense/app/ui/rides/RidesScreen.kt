package com.roadsense.app.ui.rides

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.LocalGasStation
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.data.db.FuelLogEntity
import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.RoadEventEntity
import com.roadsense.app.data.db.TrackPointEntity
import com.roadsense.app.data.export.RideExporter
import com.roadsense.app.ui.components.LiveLineChart
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.components.RoadSenseMapView
import com.roadsense.app.ui.components.TelemetryCard
import com.roadsense.app.ui.components.formatDuration
import com.roadsense.app.ui.components.formatGnssTime
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun RidesScreen(
    container: RoadSenseContainer,
    rides: List<RideEntity>,
    fuelLogs: List<FuelLogEntity>
) {
    val palette = LocalRoadSensePalette.current
    var selectedRide by remember { mutableStateOf<RideEntity?>(null) }
    var showFuelSheet by remember { mutableStateOf(false) }

    androidx.activity.compose.BackHandler(enabled = selectedRide != null) {
        selectedRide = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
    ) {
        if (selectedRide != null) {
            RideDetailView(
                ride = selectedRide!!,
                container = container,
                onBack = { selectedRide = null }
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Ride History",
                    style = MaterialTheme.typography.headlineMedium,
                    color = palette.textPrimary
                )
                OutlinedButton(onClick = { showFuelSheet = !showFuelSheet }) {
                    Icon(Icons.Outlined.LocalGasStation, contentDescription = null, tint = palette.accent)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Fuel Log", color = palette.textPrimary)
                }
            }

            if (showFuelSheet) {
                FuelLogSection(container = container, fuelLogs = fuelLogs)
            }

            // Monthly Summary Card
            val totalDistKm = rides.sumOf { it.distanceMeters } / 1000.0
            val totalDurMs = rides.sumOf { (it.endTimeMs - it.startTimeMs).coerceAtLeast(0L) }
            val totalElevM = rides.sumOf { (it.elevationGainM ?: 0f).toDouble() }.toInt()

            RoadSenseCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("SUMMARY", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        SummaryStat("Distance", String.format(Locale.US, "%.1f km", totalDistKm))
                        SummaryStat("Rides", rides.size.toString())
                        SummaryStat("Time", formatDuration(totalDurMs))
                        SummaryStat("Ascent", "$totalElevM m")
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (rides.isEmpty()) {
                RoadSenseCard(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(
                        text = "No recorded rides yet. Press Start ride in Cockpit to record your first trip offline.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    items(rides, key = { it.id }) { ride ->
                        val dateStr = SimpleDateFormat("dd MMM yyyy • HH:mm", Locale.getDefault())
                            .format(Date(ride.startTimeMs))
                        RoadSenseCard(
                            onClick = { selectedRide = ride },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = ride.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = palette.textPrimary
                                    )
                                    Text(
                                        text = "$dateStr • ${ride.vehicleType.replace('_', ' ')}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.textSecondary
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = String.format(Locale.US, "%.2f km", ride.distanceMeters / 1000.0),
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = palette.accent
                                    )
                                    Text(
                                        text = formatDuration((ride.endTimeMs - ride.startTimeMs).coerceAtLeast(0L)),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RideDetailView(
    ride: RideEntity,
    container: RoadSenseContainer,
    onBack: () -> Unit
) {
    val palette = LocalRoadSensePalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var points by remember { mutableStateOf<List<TrackPointEntity>>(emptyList()) }
    var events by remember { mutableStateOf<List<RoadEventEntity>>(emptyList()) }
    var timelineIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(ride.id) {
        withContext(Dispatchers.IO) {
            val pts = container.database.trackPointDao().getPointsForRide(ride.id)
            val evs = container.database.roadEventDao().getEventsForRide(ride.id)
            withContext(Dispatchers.Main) {
                points = pts
                events = evs
                timelineIndex = 0
            }
        }
    }

    val routePoints = remember(points) {
        val accurate = points.filter { it.accuracyM <= 25f }.ifEmpty { points }
        // Light 3-point weighted smoothing to reduce GPS cross-track jitter along roads
        accurate.mapIndexed { idx, pt ->
            val prev = accurate.getOrElse(idx - 1) { pt }
            val next = accurate.getOrElse(idx + 1) { pt }
            val smoothLat = prev.lat * 0.2 + pt.lat * 0.6 + next.lat * 0.2
            val smoothLon = prev.lon * 0.2 + pt.lon * 0.6 + next.lon * 0.2
            val surface = runCatching { RoadSurfaceQuality.valueOf(pt.roadQuality) }
                .getOrDefault(RoadSurfaceQuality.UNKNOWN)
            Triple(smoothLat, smoothLon, surface)
        }
    }
    val selectedPoint = points.getOrNull(timelineIndex.coerceIn(0, (points.size - 1).coerceAtLeast(0)))
    val speedProfile = remember(points) { points.mapNotNull { it.speedMs.takeUnless { _ -> it.speedMeasured == false }?.times(3.6f) }.toFloatArray() }
    val altProfile = remember(points) {
        points.mapNotNull { (it.filteredElevationM ?: it.mslAltitudeM ?: it.altitudeM)?.toFloat() }.toFloatArray()
    }
    val leanProfile = remember(points) { points.mapNotNull { it.leanAngleDeg }.toFloatArray() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = palette.textPrimary)
                }
                Text(ride.name, style = MaterialTheme.typography.headlineMedium, color = palette.textPrimary)
            }
            IconButton(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        container.database.rideDao().deleteRide(ride.id)
                        withContext(Dispatchers.Main) { onBack() }
                    }
                }
            ) {
                Icon(Icons.Outlined.Delete, contentDescription = "Delete ride", tint = palette.critical)
            }
        }

        // Ride Configuration & Source Info Card (based on the ride's recorded metadata)
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("RECORDING CONFIGURATION", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Text(
                    text = "${ride.recordingConfig.replace('_', ' ')} • ${ride.mountType.replace('_', ' ')} • ${ride.vehicleType.replace('_', ' ')}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textPrimary
                )
                Text(
                    text = "Dynamics: ${ride.dynamicsAvailability.replace('_', ' ')} • Road Intel: ${ride.roadIntelAvailability.replace('_', ' ')} • Alt: ${ride.altitudeReferenceSystem.replace('_', ' ')}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
            }
        }

        Text("CORE RIDE STATISTICS", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard("Distance", String.format(Locale.US, "%.2f km", ride.distanceMeters / 1000.0), modifier = Modifier.weight(1f))
            TelemetryCard(
                label = "Avg / Max",
                value = String.format(Locale.US, "%.0f / %.0f", ride.avgSpeedKmh, ride.maxSpeedKmh),
                subtitle = "km/h",
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard("Moving Time", formatDuration(ride.movingDurationMs), modifier = Modifier.weight(1f))
            TelemetryCard(
                label = "Ascent",
                value = ride.elevationGainM?.let { String.format(Locale.US, "%.0f m", it) } ?: "—",
                subtitle = if (ride.elevationGainM == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
        }

        Text("VEHICLE DYNAMICS", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Max Left Lean",
                value = ride.maxLeftLeanDeg?.let { String.format(Locale.US, "%.1f°", it) } ?: "—",
                subtitle = if (ride.maxLeftLeanDeg == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Max Right Lean",
                value = ride.maxRightLeanDeg?.let { String.format(Locale.US, "%.1f°", it) } ?: "—",
                subtitle = if (ride.maxRightLeanDeg == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Peak Braking",
                value = ride.peakBrakingG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—",
                subtitle = if (ride.peakBrakingG == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Peak Accel",
                value = ride.peakAccelG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—",
                subtitle = if (ride.peakAccelG == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
        }

        Text("ROAD INTELLIGENCE", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Comfort Score",
                value = ride.comfortScore?.let { "$it/100" } ?: "—",
                subtitle = if (ride.comfortScore == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Potholes / Bumps",
                value = if (ride.potholeCount != null && ride.bumpCount != null) "${ride.potholeCount} / ${ride.bumpCount}" else "—",
                subtitle = if (ride.potholeCount == null) "Unavailable" else null,
                modifier = Modifier.weight(1f)
            )
        }

        if (points.isNotEmpty() && selectedPoint != null) {
            // Interactive Route Map History
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, palette.border, RoundedCornerShape(14.dp))
            ) {
                RoadSenseMapView(
                    latitude = selectedPoint.lat,
                    longitude = selectedPoint.lon,
                    hasPosition = true,
                    replay = true,
                    fixTimeMs = selectedPoint.timestampMs,
                    bearingDeg = selectedPoint.bearingDeg.takeUnless { selectedPoint.bearingMeasured == false },
                    speedKmh = selectedPoint.speedMs.takeUnless { selectedPoint.speedMeasured == false }?.times(3.6f),
                    is3dEnabled = false,
                    headingUp = false,
                    followVehicle = true,
                    isDarkStyle = palette.isDark,
                    maxFps = 30,
                    accuracyM = selectedPoint.accuracyM,
                    routePoints = routePoints,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Interactive Timeline Scrubber
            RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("TIMELINE SCRUBBER", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                        Text(
                            text = formatGnssTime(selectedPoint.timestampMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textPrimary
                        )
                    }
                    if (points.size > 1) {
                        Slider(
                            value = timelineIndex.toFloat(),
                            onValueChange = { timelineIndex = it.toInt() },
                            valueRange = 0f..(points.size - 1).toFloat(),
                            colors = SliderDefaults.colors(
                                thumbColor = palette.accent,
                                activeTrackColor = palette.accent
                            )
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (selectedPoint.speedMeasured == false) "— km/h" else String.format(Locale.US, "%.0f km/h", selectedPoint.speedMs * 3.6f),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textPrimary
                        )
                        Text(
                            text = (selectedPoint.filteredElevationM ?: selectedPoint.mslAltitudeM ?: selectedPoint.altitudeM)?.let {
                                String.format(Locale.US, "Alt %.0f m", it)
                            } ?: "Alt —",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary
                        )
                        Text(
                            text = selectedPoint.leanAngleDeg?.let { String.format(Locale.US, "Lean %.1f°", it) } ?: selectedPoint.idealizedGnssLeanDeg?.let { String.format(Locale.US, "Idealized GNSS lean %.1f°", it) } ?: "Lean —",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary
                        )
                        Text(
                            text = selectedPoint.roadQuality.lowercase().replaceFirstChar { it.uppercase() },
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.normal
                        )
                    }
                }
            }
        }

        if (points.size >= 2) {
            RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("SPEED PROFILE (KM/H)", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                    Spacer(modifier = Modifier.height(6.dp))
                    LiveLineChart(
                        values = speedProfile,
                        minY = 0f,
                        maxY = (ride.maxSpeedKmh * 1.1f).coerceAtLeast(20f),
                        lineColor = palette.accent,
                        showZeroLine = false,
                        modifier = Modifier.fillMaxWidth().height(95.dp)
                    )
                }
            }
            if (altProfile.size >= 2) {
                RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        val minAlt = remember(altProfile) { altProfile.minOrNull() ?: 0f }
                        val maxAlt = remember(altProfile, minAlt) { (altProfile.maxOrNull() ?: 100f).coerceAtLeast(minAlt + 5f) }
                        Text("ELEVATION PROFILE (M)", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                        Spacer(modifier = Modifier.height(6.dp))
                        LiveLineChart(
                            values = altProfile,
                            minY = minAlt,
                            maxY = maxAlt,
                            lineColor = palette.normal,
                            showZeroLine = false,
                            modifier = Modifier.fillMaxWidth().height(85.dp)
                        )
                    }
                }
            }
            if (leanProfile.size >= 2) {
                RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text("LEAN ANGLE HISTORY (°)", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                        Spacer(modifier = Modifier.height(6.dp))
                        LiveLineChart(
                            values = leanProfile,
                            minY = -55f,
                            maxY = 55f,
                            lineColor = palette.accent,
                            modifier = Modifier.fillMaxWidth().height(85.dp)
                        )
                    }
                }
            }
        }

        if (events.isNotEmpty()) {
            RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("ROAD EVENTS TIMELINE (${events.size})", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    events.take(20).forEach { ev ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${formatGnssTime(ev.timestampMs)} • ${ev.eventType.replace('_', ' ')}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.textPrimary
                            )
                            Text(
                                text = String.format(Locale.US, "%.0f km/h • %.2f G", ev.speedMs * 3.6f, ev.peakVerticalG),
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.warning
                            )
                        }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        val file = File(context.cacheDir, "ride_${ride.id}.gpx")
                        FileOutputStream(file).use { RideExporter.exportGpx(ride, points, it) }
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/gpx+xml"
                            putExtra(Intent.EXTRA_STREAM, FileProvider.getUriForFile(context, "${context.packageName}.provider", file))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { context.startActivity(Intent.createChooser(intent, "Export GPX")) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.FileDownload, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("GPX")
            }
            Button(
                onClick = {
                    scope.launch(Dispatchers.IO) {
                        val file = File(context.cacheDir, "ride_${ride.id}.csv")
                        FileOutputStream(file).use { RideExporter.exportCsv(points, it) }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.FileDownload, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("CSV")
            }
        }
    }
}

@Composable
private fun FuelLogSection(container: RoadSenseContainer, fuelLogs: List<FuelLogEntity>) {
    val palette = LocalRoadSensePalette.current
    val scope = rememberCoroutineScope()
    var odoText by remember { mutableStateOf("") }
    var litersText by remember { mutableStateOf("") }

    RoadSenseCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("MANUAL FUEL LOG", style = MaterialTheme.typography.labelSmall, color = palette.accent)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = odoText,
                    onValueChange = { odoText = it },
                    label = { Text("Odo (km)") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = litersText,
                    onValueChange = { litersText = it },
                    label = { Text("Liters") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
            }
            Button(
                onClick = {
                    val odo = odoText.toDoubleOrNull() ?: return@Button
                    val liters = litersText.toFloatOrNull() ?: return@Button
                    scope.launch(Dispatchers.IO) {
                        container.database.fuelLogDao().insertFuelLog(
                            FuelLogEntity(
                                timestampMs = System.currentTimeMillis(),
                                odometerKm = odo,
                                liters = liters,
                                pricePerLiter = 0f,
                                totalCost = 0f
                            )
                        )
                    }
                    odoText = ""
                    litersText = ""
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
            ) {
                Text("Save Entry", fontWeight = FontWeight.Bold)
            }
            if (fuelLogs.size >= 2) {
                val latest = fuelLogs[0]
                val prev = fuelLogs[1]
                val km = (latest.odometerKm - prev.odometerKm).coerceAtLeast(0.0)
                val kmPerL = if (latest.liters > 0f) km / latest.liters else 0.0
                Text(
                    text = String.format(Locale.US, "Last efficiency: %.1f km/L (%.1f km)", kmPerL, km),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.normal
                )
            }
        }
    }
}

@Composable
private fun SummaryStat(label: String, value: String) {
    val palette = LocalRoadSensePalette.current
    Column {
        Text(value, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = palette.textPrimary)
        Text(label, style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
    }
}
