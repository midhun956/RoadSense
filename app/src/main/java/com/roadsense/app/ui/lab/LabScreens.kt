package com.roadsense.app.ui.lab

import android.hardware.Sensor
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CompassCalibration
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Terrain
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.math.FftProcessor
import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.VehicleDynamicsState
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.core.perf.PerfLabState
import com.roadsense.app.core.perf.PerfTestTarget
import com.roadsense.app.hardware.sensor.ActiveSensorStatus
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import com.roadsense.app.ui.components.ArtificialHorizonGauge
import com.roadsense.app.ui.components.GForceMeter
import com.roadsense.app.ui.components.LiveLineChart
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.components.TelemetryCard
import com.roadsense.app.ui.components.VehicleLeanSilhouette
import com.roadsense.app.ui.components.cardinalHeading
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

enum class LabModule(val title: String, val desc: String, val icon: ImageVector) {
    DYNAMICS("Vehicle Dynamics", "Horizon, lean, G-force & cornering", Icons.Outlined.Explore),
    VIBRATION("Vibration Lab", "Waveform, FFT spectrum & RMS", Icons.Outlined.Vibration),
    PERFORMANCE("Performance Lab", "0–40/60/100, 1/4 mi & braking", Icons.Outlined.Speed),
    ALTIMETER("Precision Altimeter", "Elevation, geoid correction & road gradient", Icons.Outlined.Terrain),
    ORIENTATION("Orientation", "Compass, pitch/roll/yaw & gyro", Icons.Outlined.CompassCalibration),
    HARDWARE("Hardware Inspector", "Sensors, FIFO, power & live rates", Icons.Outlined.Memory),
    RECORDER("Data Recorder", "Buffered raw sensor CSV export", Icons.Outlined.Save)
}

@Composable
fun LabScreen(
    container: RoadSenseContainer,
    vehicleType: VehicleType,
    gnss: GnssState,
    dynamics: VehicleDynamicsState,
    perfState: PerfLabState,
    activeSensors: Map<Int, ActiveSensorStatus>
) {
    var activeModule by remember { mutableStateOf<LabModule?>(null) }
    val palette = LocalRoadSensePalette.current

    androidx.activity.compose.BackHandler(enabled = activeModule != null) {
        activeModule = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
    ) {
        if (activeModule == null) {
            Text(
                text = "Instrument Lab",
                style = MaterialTheme.typography.headlineMedium,
                color = palette.textPrimary,
                modifier = Modifier.padding(16.dp)
            )
            val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
            LazyVerticalGrid(
                columns = GridCells.Fixed(if (isLandscape) 3 else 2),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(LabModule.entries) { mod ->
                    RoadSenseCard(
                        onClick = { activeModule = mod },
                        modifier = Modifier.height(132.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(14.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Icon(
                                imageVector = mod.icon,
                                contentDescription = mod.title,
                                tint = palette.accent,
                                modifier = Modifier.size(28.dp)
                            )
                            Column {
                                Text(
                                    text = mod.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = mod.desc,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.textSecondary,
                                    maxLines = 2
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                IconButton(onClick = { activeModule = null }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = palette.textPrimary)
                }
                Text(
                    text = activeModule!!.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = palette.textPrimary
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (activeModule!!) {
                    LabModule.DYNAMICS -> VehicleDynamicsView(container, vehicleType, dynamics)
                    LabModule.VIBRATION -> VibrationLabView(container)
                    LabModule.PERFORMANCE -> PerformanceLabView(container, perfState, dynamics.roadGradientPct ?: 0f)
                    LabModule.ALTIMETER -> PrecisionAltimeterLabView(container, gnss, dynamics)
                    LabModule.ORIENTATION -> OrientationLabView(container, gnss, dynamics)
                    LabModule.HARDWARE -> HardwareInspectorView(container, activeSensors)
                    LabModule.RECORDER -> DataRecorderView(container)
                }
            }
        }
    }
}

@Composable
private fun VehicleDynamicsView(
    container: RoadSenseContainer,
    vehicleType: VehicleType,
    dynamics: VehicleDynamicsState
) {
    val palette = LocalRoadSensePalette.current
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    DisposableEffect(visible) {
        if (visible) {
            container.gnssEngine.addConsumer("DynamicsLab")
            container.sensorFusionEngine.start("DynamicsLab")
        }
        onDispose {
            if (visible) {
                container.gnssEngine.removeConsumer("DynamicsLab")
                container.sensorFusionEngine.stop("DynamicsLab")
            }
        }
    }

    val trail = remember(dynamics.combinedG, dynamics.lateralG, dynamics.longitudinalG) {
        synchronized(container.sensorFusionEngine.gForceTrail) {
            container.sensorFusionEngine.gForceTrail.toList()
        }
    }
    val leanHistory = remember(dynamics.leanAngleDeg, dynamics.yawRateDegPerSec, dynamics.rollDeg) {
        container.sensorFusionEngine.leanHistory()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            RoadSenseCard(modifier = Modifier.weight(1f)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Artificial horizon", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                    Spacer(modifier = Modifier.height(8.dp))
                    ArtificialHorizonGauge(rollDeg = dynamics.rollDeg ?: 0f, pitchDeg = dynamics.pitchDeg ?: 0f)
                    Spacer(modifier = Modifier.height(8.dp))
                    val leanVal = dynamics.leanAngleDeg
                    val dir = if ((leanVal ?: 0f) >= 0f) "Right" else "Left"
                    Text(
                        text = leanVal?.let { String.format(Locale.US, "%.1f°", abs(it)) } ?: "—",
                        style = MaterialTheme.typography.headlineMedium,
                        color = palette.textPrimary
                    )
                    Text(
                        text = if (leanVal == null) {
                            dynamics.leanUnavailableReason ?: "Unavailable"
                        } else if (vehicleType == VehicleType.TWO_WHEELER) {
                            "$dir lean (${dynamics.leanConfidence.name})"
                        } else {
                            "Body roll"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
            RoadSenseCard(modifier = Modifier.weight(1f)) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("G-force distribution", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                    Spacer(modifier = Modifier.height(8.dp))
                    GForceMeter(
                        lateralG = dynamics.lateralG ?: 0f,
                        longitudinalG = dynamics.longitudinalG ?: 0f,
                        trail = trail
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = dynamics.combinedG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—",
                        style = MaterialTheme.typography.headlineMedium,
                        color = palette.textPrimary
                    )
                    Text(
                        text = if (dynamics.combinedG == null) {
                            dynamics.gForceUnavailableReason ?: "Unavailable"
                        } else {
                            "Combined force"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
        }

        if (vehicleType == VehicleType.TWO_WHEELER) {
            RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Lean angle history", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                        VehicleLeanSilhouette(leanAngleDeg = dynamics.leanAngleDeg ?: 0f)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    if (leanHistory.size < 2) {
                        Text(
                            text = dynamics.leanUnavailableReason
                                ?: "Calibrate a fixed mount and ride > 8 km/h to record lean history.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                            modifier = Modifier.padding(vertical = 24.dp)
                        )
                    } else {
                        LiveLineChart(
                            values = leanHistory,
                            minY = -55f,
                            maxY = 55f,
                            lineColor = palette.accent,
                            modifier = Modifier.fillMaxWidth().height(120.dp)
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryCard(
                    label = "Max left lean",
                    value = dynamics.maxLeftLeanDeg?.let { String.format(Locale.US, "%.1f°", it) } ?: "—",
                    subtitle = if (dynamics.maxLeftLeanDeg == null) (dynamics.leanUnavailableReason ?: "No left lean yet") else null,
                    modifier = Modifier.weight(1f)
                )
                TelemetryCard(
                    label = "Max right lean",
                    value = dynamics.maxRightLeanDeg?.let { String.format(Locale.US, "%.1f°", it) } ?: "—",
                    subtitle = if (dynamics.maxRightLeanDeg == null) (dynamics.leanUnavailableReason ?: "No right lean yet") else null,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                label = "Peak braking",
                value = dynamics.peakBrakingG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—",
                subtitle = if (dynamics.peakBrakingG == null) (dynamics.gForceUnavailableReason ?: "No braking event yet") else null,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                label = "Yaw rate",
                value = dynamics.yawRateDegPerSec?.let { String.format(Locale.US, "%.1f°/s", it) } ?: "—",
                subtitle = if (dynamics.yawRateDegPerSec == null) (dynamics.horizonUnavailableReason ?: "Unavailable") else null,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun VibrationLabView(container: RoadSenseContainer) {
    val palette = LocalRoadSensePalette.current
    val buffer = remember { FloatRingBuffer(256) }
    var spectrum by remember { mutableStateOf(FftProcessor.computeSpectrum(FloatArray(0), 100f)) }
    var waveform by remember { mutableStateOf(FloatArray(0)) }

    androidx.lifecycle.compose.LifecycleStartEffect(Unit) {
        val id = "VibrationLab"
        container.sensorManager.subscribe(
            SensorSubscriptionRequest(
                consumerId = id,
                reason = "High-frequency FFT vibration analysis",
                sensorType = Sensor.TYPE_ACCELEROMETER,
                requestedHz = 100,
                isLabSession = true
            )
        )
        onStopOrDispose { container.sensorManager.unsubscribeAllForConsumer(id) }
    }

    LaunchedEffect(Unit) {
        container.sensorManager.samples.collect { s ->
            if (s.sensorType == Sensor.TYPE_ACCELEROMETER) {
                val mag = sqrt(s.x * s.x + s.y * s.y + s.z * s.z)
                buffer.push(mag)
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(180L)
            val arr = buffer.toArray()
            if (arr.size >= 64) {
                val actualHz = container.sensorManager.activeSensorStatuses.value[Sensor.TYPE_ACCELEROMETER]?.actualHz
                if (actualHz != null && actualHz > 5f) {
                    val computed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        FftProcessor.computeSpectrum(arr, actualHz)
                    }
                    waveform = arr
                    spectrum = computed
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("ACCELERATION WAVEFORM (m/s²)", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                Spacer(modifier = Modifier.height(8.dp))
                LiveLineChart(
                    values = waveform,
                    minY = 0f,
                    maxY = 25f,
                    lineColor = palette.accent,
                    showZeroLine = false,
                    modifier = Modifier.fillMaxWidth().height(110.dp)
                )
            }
        }
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = String.format(Locale.US, "FFT SPECTRUM (Nyquist: %.1f Hz)", spectrum.nyquistHz),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                LiveLineChart(
                    values = spectrum.magnitudes,
                    minY = 0f,
                    maxY = (spectrum.dominantMagnitude * 1.2f).coerceAtLeast(1f),
                    lineColor = palette.normal,
                    showZeroLine = false,
                    modifier = Modifier.fillMaxWidth().height(110.dp)
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard("Dominant Freq", String.format(Locale.US, "%.1f Hz", spectrum.dominantFrequencyHz), modifier = Modifier.weight(1f))
            TelemetryCard("RMS Vibration", String.format(Locale.US, "%.2f m/s²", spectrum.rms), modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard("Peak Amplitude", String.format(Locale.US, "%.2f m/s²", spectrum.peak), modifier = Modifier.weight(1f))
            TelemetryCard("Peak-to-Peak", String.format(Locale.US, "%.2f m/s²", spectrum.peakToPeak), modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun PerformanceLabView(
    container: RoadSenseContainer,
    perfState: PerfLabState,
    gradientPct: Float
) {
    androidx.lifecycle.compose.LifecycleStartEffect(container) {
        onStopOrDispose {
            val state = container.performanceLabEngine.state.value
            if (state.isArmed || state.isRunning) container.performanceLabEngine.cancel()
        }
    }
    val palette = LocalRoadSensePalette.current
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "SAFETY NOTICE: Use Performance Lab only on legal, closed, and controlled tracks. Standing-start timings begin at 1.5 km/h. Smartphone GNSS update rates (~1 Hz) introduce timing uncertainty.",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.warning,
                modifier = Modifier.padding(12.dp)
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.height(170.dp)
        ) {
            items(PerfTestTarget.entries) { target ->
                val selected = target == perfState.selectedTarget
                RoadSenseCard(
                    onClick = { container.performanceLabEngine.selectTarget(target) }
                ) {
                    Text(
                        text = target.label,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                        ),
                        color = if (selected) palette.accent else palette.textPrimary,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val timeDisplay = perfState.resultSec ?: perfState.elapsedSec
                Text(
                    text = String.format(Locale.US, "%.2f s", timeDisplay),
                    style = MaterialTheme.typography.displayLarge,
                    color = if (perfState.resultSec != null) palette.normal else palette.accent
                )
                Text(
                    text = when {
                        perfState.isArmed -> "ARMED — Accelerate/Brake to start"
                        perfState.isRunning -> "RUNNING • ${perfState.currentSpeedKmh.toInt()} km/h"
                        perfState.resultSec != null -> "COMPLETE (±${String.format(Locale.US, "%.2f", perfState.timingUncertaintySec)} s GNSS uncertainty)"
                        else -> "READY • Gradient ${String.format(Locale.US, "%+.1f%%", gradientPct)}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
            }
        }

        Button(
            onClick = {
                if (perfState.isArmed || perfState.isRunning) container.performanceLabEngine.cancel()
                else container.performanceLabEngine.arm()
            },
            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text(
                text = if (perfState.isArmed || perfState.isRunning) "Cancel Run" else "Arm Timer",
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun OrientationLabView(
    container: RoadSenseContainer,
    gnss: GnssState,
    dynamics: VehicleDynamicsState
) {
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    DisposableEffect(visible) {
        if (visible) {
            container.sensorFusionEngine.start("HorizonLab")
        }
        onDispose {
            if (visible) {
                container.sensorFusionEngine.stop("HorizonLab")
            }
        }
    }
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                "Heading",
                dynamics.headingDeg?.let {
                    if (dynamics.headingSource == com.roadsense.app.core.model.HeadingSource.RELATIVE_GYRO) {
                        String.format(Locale.US, "%.0f°", it)
                    } else cardinalHeading(it)
                } ?: "—",
                subtitle = dynamics.headingSource.name,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                "Yaw Rate",
                dynamics.yawRateDegPerSec?.let { String.format(Locale.US, "%.1f°/s", it) } ?: "—",
                subtitle = if (dynamics.yawRateDegPerSec == null) (dynamics.horizonUnavailableReason ?: "Unavailable") else null,
                modifier = Modifier.weight(1f)
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard(
                "Roll",
                dynamics.rollDeg?.let { String.format(Locale.US, "%.1f°", it) } ?: "—",
                subtitle = if (dynamics.rollDeg == null) (dynamics.horizonUnavailableReason ?: "Unavailable") else null,
                modifier = Modifier.weight(1f)
            )
            TelemetryCard(
                "Pitch",
                dynamics.pitchDeg?.let { String.format(Locale.US, "%.1f°", it) } ?: "—",
                subtitle = if (dynamics.pitchDeg == null) (dynamics.horizonUnavailableReason ?: "Unavailable") else null,
                modifier = Modifier.weight(1f)
            )
        }
        TelemetryCard(
            label = "Heading Source",
            value = dynamics.headingSource.name.replace('_', ' ')
        )
    }
}

@Composable
private fun HardwareInspectorView(
    container: RoadSenseContainer,
    activeSensors: Map<Int, ActiveSensorStatus>
) {
    val palette = LocalRoadSensePalette.current
    val sensors = remember(activeSensors) { container.hardwareInspector.enumerateSensors(activeSensors) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(sensors, key = { "${it.type}_${it.name}" }) { s ->
            RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = s.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (s.isActive) "ACTIVE (${String.format(Locale.US, "%.1f", s.actualHz)} Hz)" else "IDLE",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (s.isActive) palette.normal else palette.textSecondary
                        )
                    }
                    Text(
                        text = "${s.vendor} • v${s.version} • ${s.reportingMode} • Power: ${s.powerMa} mA",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary
                    )
                    Text(
                        text = "MaxRange: ${s.maximumRange} • FIFO: ${s.fifoMaxEvents} • WakeUp: ${s.isWakeUp}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun DataRecorderView(container: RoadSenseContainer) {
    val palette = LocalRoadSensePalette.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var recAccel by remember { mutableStateOf(true) }
    var recGyro by remember { mutableStateOf(true) }
    var recRot by remember { mutableStateOf(false) }
    var recMag by remember { mutableStateOf(false) }
    var isRecording by remember { mutableStateOf(false) }
    var sampleCount by remember { mutableIntStateOf(0) }
    var fileBytes by remember { mutableLongStateOf(0L) }
    var lastFile by remember { mutableStateOf<java.io.File?>(null) }

    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    LaunchedEffect(visible) {
        if (!visible) isRecording = false
    }
    DisposableEffect(visible, isRecording, recAccel, recGyro, recRot, recMag) {
        val id = "RawDataRecorder"
        if (visible && isRecording) {
            if (recAccel) {
                container.sensorManager.subscribe(SensorSubscriptionRequest(id, "Data Recorder", Sensor.TYPE_ACCELEROMETER, 50, isLabSession = true))
            }
            if (recGyro && container.sensorManager.isSensorAvailable(Sensor.TYPE_GYROSCOPE)) {
                container.sensorManager.subscribe(SensorSubscriptionRequest(id, "Data Recorder", Sensor.TYPE_GYROSCOPE, 50, isLabSession = true))
            }
            if (recRot && container.sensorManager.isSensorAvailable(Sensor.TYPE_ROTATION_VECTOR)) {
                container.sensorManager.subscribe(SensorSubscriptionRequest(id, "Data Recorder", Sensor.TYPE_ROTATION_VECTOR, 25, isLabSession = true))
            }
            if (recMag && container.sensorManager.isSensorAvailable(Sensor.TYPE_MAGNETIC_FIELD)) {
                container.sensorManager.subscribe(SensorSubscriptionRequest(id, "Data Recorder", Sensor.TYPE_MAGNETIC_FIELD, 25, isLabSession = true))
            }
        }
        onDispose { container.sensorManager.unsubscribeAllForConsumer(id) }
    }

    LaunchedEffect(isRecording) {
        if (isRecording) {
            sampleCount = 0
            val outFile = java.io.File(context.cacheDir, "roadsense_raw_${System.currentTimeMillis()}.csv")
            lastFile = outFile
            val writer = java.io.BufferedWriter(java.io.FileWriter(outFile))
            writer.write("sensor_type,timestamp_ns,accuracy,x,y,z,w\n")
            try {
                container.sensorManager.samples.collect { s ->
                    writer.write("${s.sensorType},${s.timestampNs},${s.accuracy},${s.x},${s.y},${s.z},${s.w}\n")
                    sampleCount++
                    if (sampleCount % 50 == 0) {
                        writer.flush()
                        fileBytes = outFile.length()
                    }
                }
            } finally {
                runCatching {
                    writer.flush()
                    writer.close()
                    fileBytes = outFile.length()
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("SELECT SENSORS (ISOLATED RAW CSV)", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = recAccel, onCheckedChange = { if (!isRecording) recAccel = it })
                    Text("Accelerometer (50 Hz)", color = palette.textPrimary)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = recGyro, onCheckedChange = { if (!isRecording) recGyro = it })
                    Text("Gyroscope (50 Hz)", color = palette.textPrimary)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = recRot, onCheckedChange = { if (!isRecording) recRot = it })
                    Text("Rotation Vector (25 Hz)", color = palette.textPrimary)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = recMag, onCheckedChange = { if (!isRecording) recMag = it })
                    Text("Magnetometer (25 Hz)", color = palette.textPrimary)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TelemetryCard("Samples", sampleCount.toString(), modifier = Modifier.weight(1f))
            TelemetryCard("File Size", "${fileBytes / 1024} KB", modifier = Modifier.weight(1f))
        }
        Button(
            onClick = { isRecording = !isRecording },
            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text(if (isRecording) "Stop & Save CSV" else "Start Raw Recording", fontWeight = FontWeight.Bold)
        }
        if (!isRecording && lastFile != null && sampleCount > 0) {
            Button(
                onClick = {
                    val file = lastFile!!
                    val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(android.content.Intent.EXTRA_STREAM, uri)
                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching { context.startActivity(android.content.Intent.createChooser(intent, "Share Raw Sensor CSV")) }
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Text("Share Recorded CSV (${lastFile!!.name})")
            }
        }

        // Synchronized Measurement Diagnostics (disabled by default)
        SynchronizedDiagnosticsCard(container = container)
    }
}

@Composable
private fun SynchronizedDiagnosticsCard(container: RoadSenseContainer) {
    val palette = LocalRoadSensePalette.current
    val context = androidx.compose.ui.platform.LocalContext.current
    var syncActive by remember { mutableStateOf(container.diagnosticRecorder.isEnabled) }
    var syncCount by remember { mutableIntStateOf(container.diagnosticRecorder.size()) }
    var lastSyncFile by remember { mutableStateOf<java.io.File?>(null) }

    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val scope = rememberCoroutineScope()
    var syncError by remember { mutableStateOf<String?>(null) }
    val capture = syncActive && visible
    LaunchedEffect(visible) {
        if (!visible) syncActive = false
    }
    DisposableEffect(capture) {
        if (capture) {
            container.diagnosticRecorder.start()
            container.gnssEngine.addConsumer("SyncDiagnostics")
            container.sensorFusionEngine.start("SyncDiagnostics")
            if (container.sensorManager.isSensorAvailable(android.hardware.Sensor.TYPE_PRESSURE)) {
                container.sensorManager.subscribe(com.roadsense.app.hardware.sensor.SensorSubscriptionRequest(
                    consumerId = "SyncDiagnostics", reason = "Diagnostic pressure",
                    sensorType = android.hardware.Sensor.TYPE_PRESSURE, requestedHz = 2, isLabSession = true
                ))
            }
        }
        onDispose {
            if (capture) {
                container.diagnosticRecorder.stop()
                container.gnssEngine.removeConsumer("SyncDiagnostics")
                container.sensorFusionEngine.stop("SyncDiagnostics")
                container.sensorManager.unsubscribeAllForConsumer("SyncDiagnostics")
            }
        }
    }

    LaunchedEffect(syncActive) {
        while (syncActive) {
            kotlinx.coroutines.delay(500L)
            syncCount = container.diagnosticRecorder.size()
        }
    }

    RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("SYNCHRONIZED DIAGNOSTICS (OFF BY DEFAULT)", style = MaterialTheme.typography.labelSmall, color = palette.accent)
            Text(
                text = "Records synchronized GNSS, attitude, bias, impact, and altitude/geoid snapshots.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )
            syncError?.let { Text(it, color = palette.warning) }
            Text("Recorded snapshots: $syncCount", style = MaterialTheme.typography.labelSmall, color = palette.textPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (syncActive) {
                            container.diagnosticRecorder.stop()
                            syncActive = false
                            syncCount = container.diagnosticRecorder.size()
                        } else {
                            syncActive = true
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (syncActive) "Stop Sync" else "Start Sync")
                }
                Button(
                    onClick = {
                        scope.launch {
                            try {
                                val file = java.io.File(context.cacheDir, "roadsense_diag_${System.currentTimeMillis()}.csv")
                                withContext(Dispatchers.IO) {
                                    java.io.FileOutputStream(file).use { container.diagnosticRecorder.exportCsv(it) }
                                }
                                lastSyncFile = file
                                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "text/csv"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                runCatching { context.startActivity(android.content.Intent.createChooser(intent, "Share Diagnostic CSV")) }
                                syncError = null
                            } catch (error: java.io.IOException) {
                                syncError = error.message ?: "Diagnostic export failed"
                            } catch (error: IllegalStateException) {
                                syncError = error.message ?: "Diagnostic export failed"
                            }
                        }
                    },
                    enabled = syncCount > 0 && !syncActive,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Export CSV")
                }
                Button(
                    onClick = {
                        scope.launch {
                            try {
                                val file = java.io.File(context.cacheDir, "roadsense_diag_${System.currentTimeMillis()}.json")
                                withContext(Dispatchers.IO) {
                                    java.io.FileOutputStream(file).use { container.diagnosticRecorder.exportJson(it) }
                                }
                                lastSyncFile = file
                                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "application/json"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                runCatching { context.startActivity(android.content.Intent.createChooser(intent, "Share Diagnostic JSON")) }
                                syncError = null
                            } catch (error: java.io.IOException) {
                                syncError = error.message ?: "Diagnostic export failed"
                            } catch (error: IllegalStateException) {
                                syncError = error.message ?: "Diagnostic export failed"
                            }
                        }
                    },
                    enabled = syncCount > 0 && !syncActive,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Export JSON")
                }
            }
        }
    }
}
