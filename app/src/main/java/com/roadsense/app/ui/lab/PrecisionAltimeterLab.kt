package com.roadsense.app.ui.lab

import android.hardware.Sensor
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.model.AltitudeConversionStatus
import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MeasurementConfidence
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.core.model.VehicleDynamicsState
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.components.TelemetryCard
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

private const val MAX_HISTORY_SAMPLES = 240
private const val LAB_ALTIMETER_CONSUMER_ID = "PrecisionAltimeterLab"

private data class ElevationHistoryPoint(
    val elapsedSec: Float,
    val rawAltM: Float?,
    val filteredAltM: Float?,
    val isValid: Boolean
)

@Composable
fun PrecisionAltimeterLabView(
    container: RoadSenseContainer,
    gnss: GnssState,
    dynamics: VehicleDynamicsState
) {
    val palette = LocalRoadSensePalette.current
    val scope = rememberCoroutineScope()
    val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(
        initialValue = com.roadsense.app.data.prefs.UserSettings()
    )
    val isImperial = settings.unitSystem == UnitSystem.IMPERIAL
    val unitLabel = if (isImperial) "ft" else "m"
    val factor = if (isImperial) 3.28084 else 1.0

    val estimator = remember { com.roadsense.app.core.altitude.ElevationAndGradientEstimator() }
    val hasBarometer = remember { container.sensorManager.isSensorAvailable(Sensor.TYPE_PRESSURE) }
    var pressureHpa by remember { mutableStateOf<Float?>(null) }
    var baroAltM by remember { mutableStateOf<Double?>(null) }

    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    var pressureTimestamp by remember { mutableLongStateOf(0L) }
    LaunchedEffect(pressureTimestamp, visible) {
        if (visible && pressureTimestamp > 0L) kotlinx.coroutines.delay(5_000L)
        pressureHpa = null
        baroAltM = null
    }

    // Subscribe to GNSS + optional barometer ONLY while Precision Altimeter is active
    DisposableEffect(visible) {
        if (visible) container.gnssEngine.addConsumer(LAB_ALTIMETER_CONSUMER_ID)
        if (visible && hasBarometer) {
            container.sensorManager.subscribe(
                SensorSubscriptionRequest(
                    consumerId = LAB_ALTIMETER_CONSUMER_ID,
                    reason = "Precision Altimeter Barometer",
                    sensorType = Sensor.TYPE_PRESSURE,
                    requestedHz = 2,
                    isLabSession = true
                )
            )
        }
        onDispose {
            container.gnssEngine.removeConsumer(LAB_ALTIMETER_CONSUMER_ID)
            container.sensorManager.unsubscribeAllForConsumer(LAB_ALTIMETER_CONSUMER_ID)
        }
    }

    LaunchedEffect(hasBarometer, visible) {
        if (!hasBarometer || !visible) return@LaunchedEffect
        container.sensorManager.samples.collect { sample ->
            if (sample.sensorType == Sensor.TYPE_PRESSURE && sample.x > 300f && sample.x < 1200f) {
                pressureTimestamp = sample.timestampNs
                estimator.onBarometerSample(sample.x, sample.timestampNs)
                pressureHpa = sample.x
                // Standard ICAO atmosphere ISA formula (1013.25 hPa sea-level baseline)
                baroAltM = 44330.0 * (1.0 - (sample.x / 1013.25).pow(0.19029495))
            }
        }
    }

    // Session state (bounded history, relative zero, min/max/ascent/descent, vertical speed)
    val sessionStartMonoMs = remember { SystemClock.elapsedRealtime() }
    val history = remember { mutableStateListOf<ElevationHistoryPoint>() }
    var relativeRefM by remember { mutableStateOf<Double?>(null) }
    var sessionMinM by remember { mutableStateOf<Double?>(null) }
    var sessionMaxM by remember { mutableStateOf<Double?>(null) }
    var sessionAscentM by remember { mutableDoubleStateOf(0.0) }
    var sessionDescentM by remember { mutableDoubleStateOf(0.0) }
    var verticalSpeedMs by remember { mutableStateOf<Float?>(null) }
    var filteredElevM by remember { mutableStateOf<Double?>(null) }
    var showRawOverlay by remember { mutableStateOf(true) }
    var cursorIndex by remember { mutableIntStateOf(-1) }
    var showSchematicInfo by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }

    val fresh = gnss.freshness == GnssFreshness.FRESH
    val selectedReference = if (settings.preferredAltitudeReference == AltitudeReferenceSystem.WGS84_ELLIPSOID) {
        AltitudeReferenceSystem.WGS84_ELLIPSOID
    } else gnss.altitudeReferenceSystem
    val rawAltitude = if (selectedReference == AltitudeReferenceSystem.WGS84_ELLIPSOID) gnss.ellipsoidalAltitudeM else gnss.mslAltitudeM
    val selectedAccuracy = if (selectedReference == AltitudeReferenceSystem.MSL_ORTHOMETRIC) {
        gnss.mslVerticalAccuracyM
    } else gnss.ellipsoidalVerticalAccuracyM
    var previousReference by remember { mutableStateOf<AltitudeReferenceSystem?>(null) }
    var lastAltitudeTimestamp by remember { mutableLongStateOf(0L) }

    LaunchedEffect(gnss.elapsedRealtimeNanos, gnss.freshness, rawAltitude, selectedReference) {
        val elapsedSec = (SystemClock.elapsedRealtime() - sessionStartMonoMs) / 1000f
        if (!fresh || rawAltitude == null) {
            filteredElevM = null
            verticalSpeedMs = null
            if (!fresh && history.lastOrNull()?.isValid == true) {
                if (history.size >= MAX_HISTORY_SAMPLES) history.removeAt(0)
                history.add(ElevationHistoryPoint(elapsedSec, null, null, isValid = false))
            }
            return@LaunchedEffect
        }
        if (previousReference != selectedReference) {
            relativeRefM = null
            history.clear()
            cursorIndex = -1
            lastAltitudeTimestamp = 0L
            previousReference = selectedReference
        }
        if (gnss.elapsedRealtimeNanos <= lastAltitudeTimestamp) return@LaunchedEffect
        lastAltitudeTimestamp = gnss.elapsedRealtimeNanos
        val estimate = estimator.onGnssSample(
            rawAltitude, selectedAccuracy, gnss.accuracyM,
            gnss.speedMs.takeIf { gnss.hasSpeed } ?: 0f, 0.0, gnss.elapsedRealtimeNanos, selectedReference
        )
        filteredElevM = estimate.filteredElevationM
        verticalSpeedMs = estimate.verticalSpeedMs
        sessionMinM = estimate.minElevationM?.toDouble()
        sessionMaxM = estimate.maxElevationM?.toDouble()
        sessionAscentM = estimate.elevationGainM.toDouble()
        sessionDescentM = estimate.elevationLossM.toDouble()
        if (history.size >= MAX_HISTORY_SAMPLES) history.removeAt(0)
        history.add(ElevationHistoryPoint(elapsedSec, rawAltitude.toFloat(), filteredElevM?.toFloat(), filteredElevM != null))
    }

    val activeAltM = if (!fresh || rawAltitude == null) null
        else if (settings.preferredAltitudeReference == AltitudeReferenceSystem.RELATIVE) {
            relativeRefM?.takeIf { previousReference == selectedReference }?.let { reference -> filteredElevM?.minus(reference) }
        } else filteredElevM.takeIf { previousReference == selectedReference }

    val primaryBadge = when {
        activeAltM == null -> "UNAVAILABLE"
        settings.preferredAltitudeReference == AltitudeReferenceSystem.RELATIVE -> "RELATIVE ELEVATION"
        gnss.altitudeReferenceSystem == AltitudeReferenceSystem.MSL_ORTHOMETRIC &&
            settings.preferredAltitudeReference == AltitudeReferenceSystem.MSL_ORTHOMETRIC -> "MSL CORRECTED"
        else -> "WGS84 ELLIPSOID"
    }

    val primarySubtext = when {
        activeAltM == null -> if (settings.preferredAltitudeReference == AltitudeReferenceSystem.RELATIVE) {
            "Tap Set Reference with a valid fix"
        } else {
            "Waiting for valid 3D GNSS fix"
        }
        settings.preferredAltitudeReference == AltitudeReferenceSystem.RELATIVE -> "Relative to zeroed reference"
        gnss.altitudeReferenceSystem == AltitudeReferenceSystem.MSL_ORTHOMETRIC &&
            settings.preferredAltitudeReference == AltitudeReferenceSystem.MSL_ORTHOMETRIC -> "Above mean sea level"
        else -> "Height above WGS84 ellipsoid"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // G. Altitude reference selector
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                AltitudeReferenceSystem.MSL_ORTHOMETRIC to "MSL",
                AltitudeReferenceSystem.WGS84_ELLIPSOID to "WGS84",
                AltitudeReferenceSystem.RELATIVE to "Relative"
            ).forEach { (ref, label) ->
                val selected = settings.preferredAltitudeReference == ref
                FilterChip(
                    selected = selected,
                    onClick = { scope.launch { container.settingsRepository.setPreferredAltitudeReference(ref) } },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = palette.accent.copy(alpha = 0.2f),
                        selectedLabelColor = palette.accent
                    )
                )
            }
        }

        // A. Primary altitude instrument
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = primaryBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (activeAltM != null) palette.accent else palette.textSecondary
                    )
                    Text(
                        text = "${gnss.freshness.name} • ${gnss.altitudeConversionStatus.name.replace('_', ' ')}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }

                Text(
                    text = activeAltM?.let {
                        val v = it * factor
                        if (settings.preferredAltitudeReference == AltitudeReferenceSystem.RELATIVE) {
                            String.format(Locale.US, "%+.1f %s", v, unitLabel)
                        } else {
                            String.format(Locale.US, "%.1f %s", v, unitLabel)
                        }
                    } ?: "—",
                    fontSize = 44.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (activeAltM != null) palette.textPrimary else palette.textSecondary
                )

                Text(text = primarySubtext, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)

                val accM = selectedAccuracy
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = accM?.let {
                            String.format(Locale.US, "Vertical accuracy: ±%.1f %s", it * factor, unitLabel)
                        } ?: "Vertical accuracy: —",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                    Text(
                        text = "Source: ${gnss.altitudeSource.name.replace('_', ' ')}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
        }

        // H. Relative elevation session controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    val valid = filteredElevM.takeIf { fresh && rawAltitude != null && selectedReference == previousReference }
                    if (valid != null && gnss.freshness == GnssFreshness.FRESH) {
                        relativeRefM = valid
                    }
                },
                enabled = (filteredElevM.takeIf { fresh && rawAltitude != null && selectedReference == previousReference }) != null && gnss.freshness == GnssFreshness.FRESH,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black)
            ) {
                Text(if (relativeRefM == null) "Set Reference" else "Zero Relative", fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(
                onClick = { relativeRefM = null },
                enabled = relativeRefM != null,
                modifier = Modifier.weight(1f)
            ) {
                Text("Reset Ref")
            }
        }

        // B. Geoid and altitude reference grid
        Text("GEOID & ALTITUDE REFERENCES", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "WGS84 Ellipsoidal",
                value = gnss.ellipsoidalAltitudeM?.let { String.format(Locale.US, "%+.1f %s", it * factor, unitLabel) } ?: "—",
                subtitle = if (gnss.ellipsoidalAltitudeM == null) "Unavailable" else "Raw h",
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Mean Sea Level",
                value = gnss.mslAltitudeM?.let { String.format(Locale.US, "%+.1f %s", it * factor, unitLabel) } ?: "—",
                subtitle = if (gnss.mslAltitudeM == null) "Unavailable" else "H = h - N",
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Geoid Separation",
                value = gnss.geoidSeparationM?.let { String.format(Locale.US, "%+.1f %s", it * factor, unitLabel) } ?: "—",
                subtitle = if (gnss.geoidSeparationM == null) "Unavailable" else "N = h - H",
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Applied Correction",
                value = gnss.appliedGeoidCorrectionM?.let { String.format(Locale.US, "%+.1f %s", it * factor, unitLabel) } ?: "—",
                subtitle = if (gnss.appliedGeoidCorrectionM == null) "Unavailable" else "-N",
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Vertical Accuracy",
                value = (selectedAccuracy)?.let {
                    String.format(Locale.US, "±%.1f %s", it * factor, unitLabel)
                } ?: "—",
                subtitle = if (selectedAccuracy == null) "Unavailable" else if (selectedReference == AltitudeReferenceSystem.MSL_ORTHOMETRIC) "MSL 68% CI" else "Ellipsoid 68% CI",
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Raw Pressure Altitude",
                value = if (hasBarometer) {
                    baroAltM?.let { String.format(Locale.US, "%.1f %s", it * factor, unitLabel) } ?: "—"
                } else "—",
                subtitle = if (!hasBarometer) "Unsupported hardware" else pressureHpa?.let { String.format(Locale.US, "%.1f hPa", it) } ?: "Reading…",
                modifier = Modifier.weight(1f)
            )
        }

        // C. Altitude reference schematic visualization
        AltitudeReferenceSchematicCard(
            ellipsoidalM = gnss.ellipsoidalAltitudeM,
            mslM = gnss.mslAltitudeM,
            geoidSepM = gnss.geoidSeparationM,
            expandedInfo = showSchematicInfo,
            onToggleInfo = { showSchematicInfo = !showSchematicInfo }
        )

        // D. Gradient and vertical movement
        Text("GRADIENT & VERTICAL MOVEMENT", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
        val gradDir = dynamics.roadGradientPct?.let {
            when {
                it > 1.0f -> "Uphill"
                it < -1.0f -> "Downhill"
                else -> "Level"
            }
        } ?: "Unavailable"
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Road Gradient",
                value = dynamics.roadGradientPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "—",
                subtitle = gradDir,
                confidence = dynamics.gradientConfidence,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Vertical Speed",
                value = verticalSpeedMs?.let {
                    if (isImperial) String.format(Locale.US, "%+.0f ft/m", it * 196.85f)
                    else String.format(Locale.US, "%+.2f m/s", it)
                } ?: "—",
                subtitle = if (verticalSpeedMs == null) "Unavailable" else "Filtered",
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val relDelta = if (relativeRefM != null && (filteredElevM.takeIf { fresh && rawAltitude != null && selectedReference == previousReference }) != null) {
                (filteredElevM.takeIf { fresh && rawAltitude != null && selectedReference == previousReference })!! - relativeRefM!!
            } else null
            TelemetryCard(
                label = "Relative Change",
                value = relDelta?.let { String.format(Locale.US, "%+.1f %s", it * factor, unitLabel) } ?: "—",
                subtitle = if (relativeRefM == null) "No ref set" else "Since zero",
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Min / Max",
                value = if (sessionMinM != null && sessionMaxM != null) {
                    String.format(Locale.US, "%.0f / %.0f", sessionMinM!! * factor, sessionMaxM!! * factor)
                } else "—",
                subtitle = unitLabel,
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Session Ascent",
                value = String.format(Locale.US, "%.1f %s", sessionAscentM * factor, unitLabel),
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Session Descent",
                value = String.format(Locale.US, "%.1f %s", sessionDescentM * factor, unitLabel),
                modifier = Modifier.weight(1f)
            )
        }

        // E. Live elevation history chart (bounded 240 samples, gap-aware, interactive cursor)
        LiveElevationHistoryCard(
            history = history,
            factor = factor.toFloat(),
            unitLabel = unitLabel,
            showRawOverlay = showRawOverlay,
            onToggleRaw = { showRawOverlay = it },
            cursorIndex = cursorIndex,
            onCursorChange = { cursorIndex = it }
        )

        // F. Expandable technical diagnostics
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showDiagnostics = !showDiagnostics },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("MEASUREMENT DIAGNOSTICS", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    Icon(
                        imageVector = if (showDiagnostics) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = "Toggle diagnostics",
                        tint = palette.textSecondary
                    )
                }
                if (showDiagnostics) {
                    DiagRow("Altitude Source", gnss.altitudeSource.name)
                    DiagRow("Reference System", gnss.altitudeReferenceSystem.name)
                    DiagRow("Geoid Model", gnss.geoidModelName ?: "Unknown / Unavailable")
                    DiagRow("Local Geoid Sep.", gnss.geoidSeparationM?.let { String.format(Locale.US, "%+.2f m", it) } ?: "Unavailable")
                    DiagRow("Conversion Status", gnss.altitudeConversionStatus.name)
                    DiagRow("Geographic Coverage", "Worldwide offline (bundled geoid tiles)")
                    DiagRow("Conversion", gnss.geoidModelName ?: gnss.altitudeConversionStatus.name)
                    DiagRow("GNSS Vert. Accuracy", gnss.verticalAccuracyM?.let { String.format(Locale.US, "±%.2f m", it) } ?: "Unavailable")
                    DiagRow("MSL Alt. Accuracy", gnss.mslVerticalAccuracyM?.let { String.format(Locale.US, "±%.2f m", it) } ?: "Unavailable")
                    DiagRow("Sample Age", "${gnss.sampleAgeMs} ms")
                    DiagRow("Barometer", if (hasBarometer) "Available" else "Unsupported hardware")
                    DiagRow("Barometric Pressure", pressureHpa?.let { String.format(Locale.US, "%.2f hPa", it) } ?: "Unavailable")
                    DiagRow("Estimator Status", if (filteredElevM != null) "Active (smoothed)" else "Waiting for fix")
                    DiagRow("Confidence", when {
                        gnss.altitudeM == null -> MeasurementConfidence.UNAVAILABLE.name
                        (gnss.verticalAccuracyM ?: 25f) <= 8f -> MeasurementConfidence.HIGH.name
                        (gnss.verticalAccuracyM ?: 25f) <= 20f -> MeasurementConfidence.MEDIUM.name
                        else -> MeasurementConfidence.LOW.name
                    })
                }
            }
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    val palette = LocalRoadSensePalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = palette.textPrimary)
    }
}

@Composable
private fun AltitudeReferenceSchematicCard(
    ellipsoidalM: Double?,
    mslM: Double?,
    geoidSepM: Double?,
    expandedInfo: Boolean,
    onToggleInfo: () -> Unit
) {
    val palette = LocalRoadSensePalette.current
    RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text("ALTITUDE REFERENCE SCHEMATIC", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Text("Not surrounding terrain", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(10.dp)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val sep = geoidSepM ?: 0.0
                    val phoneHeight = ellipsoidalM ?: mslM?.plus(sep)
                    val low = minOf(0.0, sep, phoneHeight ?: 0.0)
                    val high = maxOf(0.0, sep, phoneHeight ?: 0.0)
                    val margin = maxOf(1.0, (high - low) * 0.25)
                    fun y(heightM: Double): Float = (h * (high + margin - heightM) / (high - low + 2 * margin)).toFloat()
                    val ellipY = y(0.0)
                    val geoidY = y(sep)
                    val phoneY = phoneHeight?.let(::y)

                    val blue = Color(0xFF4FC3F7)
                    val green = Color(0xFF66BB6A)
                    val orange = palette.accent
                    val muted = palette.textSecondary

                    // Ellipsoid dashed curve
                    val ellipPath = Path().apply {
                        moveTo(0f, ellipY + 6f)
                        quadraticTo(w * 0.5f, ellipY - 8f, w, ellipY + 6f)
                    }
                    drawPath(
                        path = ellipPath,
                        color = blue,
                        style = Stroke(width = 3f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f)))
                    )

                    // Geoid solid undulation curve
                    val geoidPath = Path().apply {
                        moveTo(0f, geoidY)
                        cubicTo(w * 0.30f, geoidY - 8f, w * 0.70f, geoidY + 8f, w, geoidY)
                    }
                    drawPath(
                        path = geoidPath,
                        color = green,
                        style = Stroke(width = 3.5f)
                    )

                    // Vertical separation & height indicators at center
                    val cx = w * 0.5f
                    if (phoneY != null) {
                        drawLine(
                            color = muted,
                            start = Offset(cx, phoneY),
                            end = Offset(cx, geoidY),
                            strokeWidth = 2f
                        )
                        // Phone marker
                        drawCircle(color = orange, radius = 9f, center = Offset(cx, phoneY))
                    }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("● WGS84 Ellipsoid", style = MaterialTheme.typography.labelSmall, color = Color(0xFF4FC3F7))
                Text("● Geoid (MSL)", style = MaterialTheme.typography.labelSmall, color = Color(0xFF66BB6A))
                Text("● Device", style = MaterialTheme.typography.labelSmall, color = palette.accent)
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleInfo() },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Why Ellipsoid ≠ Mean Sea Level?", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                Icon(
                    imageVector = if (expandedInfo) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = "Explain altitude references",
                    tint = palette.textSecondary
                )
            }
            if (expandedInfo) {
                Text(
                    text = "GNSS measures altitude relative to an idealized mathematical Earth model. " +
                        "The geoid represents an approximation of global mean sea level. " +
                        "The difference between these reference surfaces varies geographically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
            }
        }
    }
}

@Composable
private fun LiveElevationHistoryCard(
    history: List<ElevationHistoryPoint>,
    factor: Float,
    unitLabel: String,
    showRawOverlay: Boolean,
    onToggleRaw: (Boolean) -> Unit,
    cursorIndex: Int,
    onCursorChange: (Int) -> Unit
) {
    val palette = LocalRoadSensePalette.current
    val validValues = history.mapNotNull { it.filteredAltM ?: it.rawAltM }
    val minVal = validValues.minOrNull()?.times(factor)
    val maxVal = validValues.maxOrNull()?.times(factor)
    val selected = history.getOrNull(cursorIndex)

    RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("LIVE ELEVATION HISTORY", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    Text(
                        text = if (minVal != null && maxVal != null) {
                            String.format(Locale.US, "Min %.1f %s • Max %.1f %s", minVal, unitLabel, maxVal, unitLabel)
                        } else "Waiting for valid elevation samples",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Raw", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                    Switch(checked = showRawOverlay, onCheckedChange = onToggleRaw)
                }
            }

            if (selected != null && selected.isValid) {
                Text(
                    text = String.format(
                        Locale.US,
                        "Cursor t=%.0fs • Filtered: %s • Raw: %s",
                        selected.elapsedSec,
                        selected.filteredAltM?.let { String.format(Locale.US, "%.1f %s", it * factor, unitLabel) } ?: "—",
                        selected.rawAltM?.let { String.format(Locale.US, "%.1f %s", it * factor, unitLabel) } ?: "—"
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(8.dp)
                    .pointerInput(history.size) {
                        detectTapGestures { offset ->
                            if (history.isNotEmpty() && size.width > 0) {
                                val idx = ((offset.x / size.width) * (history.size - 1)).toInt()
                                    .coerceIn(0, history.size - 1)
                                onCursorChange(idx)
                            }
                        }
                    }
                    .pointerInput(history.size) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            if (history.isNotEmpty() && size.width > 0) {
                                val idx = ((change.position.x / size.width) * (history.size - 1)).toInt()
                                    .coerceIn(0, history.size - 1)
                                onCursorChange(idx)
                            }
                        }
                    }
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (history.size < 2 || minVal == null || maxVal == null) return@Canvas
                    val rawMin = validValues.minOrNull()!!
                    val rawMax = validValues.maxOrNull()!!
                    val span = (rawMax - rawMin).coerceAtLeast(2f)
                    val w = size.width
                    val h = size.height
                    val stepX = w / (history.size - 1).coerceAtLeast(1)

                    fun yFor(v: Float): Float = h - ((v - rawMin) / span) * (h - 12f) - 6f

                    // Raw overlay (muted) — break line at invalid gaps
                    if (showRawOverlay) {
                        var inSeg = false
                        val rawPath = Path()
                        history.forEachIndexed { idx, pt ->
                            val v = pt.rawAltM
                            if (pt.isValid && v != null) {
                                val x = idx * stepX
                                val y = yFor(v)
                                if (!inSeg) {
                                    rawPath.moveTo(x, y)
                                    inSeg = true
                                } else {
                                    rawPath.lineTo(x, y)
                                }
                            } else {
                                inSeg = false
                            }
                        }
                        drawPath(rawPath, color = palette.textSecondary.copy(alpha = 0.6f), style = Stroke(width = 2f))
                    }

                    // Filtered elevation (accent) — break line at invalid gaps
                    var inSeg = false
                    val filtPath = Path()
                    var lastX = 0f
                    var lastY = h * 0.5f
                    history.forEachIndexed { idx, pt ->
                        val v = pt.filteredAltM
                        if (pt.isValid && v != null) {
                            val x = idx * stepX
                            val y = yFor(v)
                            if (!inSeg) {
                                filtPath.moveTo(x, y)
                                inSeg = true
                            } else {
                                filtPath.lineTo(x, y)
                            }
                            lastX = x
                            lastY = y
                        } else {
                            inSeg = false
                        }
                    }
                    drawPath(
                        filtPath,
                        color = palette.accent,
                        style = Stroke(width = 3.5f, cap = StrokeCap.Round)
                    )
                    if (inSeg) {
                        drawCircle(color = palette.accent, radius = 5f, center = Offset(lastX, lastY))
                    }

                    if (cursorIndex in history.indices) {
                        val cx = cursorIndex * stepX
                        drawLine(
                            color = Color.White.copy(alpha = 0.6f),
                            start = Offset(cx, 0f),
                            end = Offset(cx, h),
                            strokeWidth = 2f
                        )
                    }
                }
            }

            val firstSec = history.firstOrNull()?.elapsedSec ?: 0f
            val lastSec = history.lastOrNull()?.elapsedSec ?: 0f
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(String.format(Locale.US, "%.0fs", firstSec), style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                Text("Elapsed time (gap = unavailable)", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                Text(String.format(Locale.US, "%.0fs", lastSec), style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            }
        }
    }
}
