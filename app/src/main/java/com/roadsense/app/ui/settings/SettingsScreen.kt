package com.roadsense.app.ui.settings

import android.hardware.Sensor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.calibration.MountingCalibrationSolver
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.CockpitMode
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.PowerHealthState
import com.roadsense.app.core.model.PowerProfile
import com.roadsense.app.core.model.RecordingConfig
import com.roadsense.app.core.model.TelemetryCardType
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.hardware.sensor.ActiveSensorStatus
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import com.roadsense.app.map.OpenFreeMapConfig
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    container: RoadSenseContainer,
    settings: UserSettings,
    powerHealth: PowerHealthState,
    activeSensors: Map<Int, ActiveSensorStatus>
) {
    val palette = LocalRoadSensePalette.current
    val scope = rememberCoroutineScope()
    var showPowerDetail by remember { mutableStateOf(false) }
    var isCalibrating by remember { mutableStateOf(false) }
    var calibrationJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    androidx.lifecycle.compose.LifecycleStartEffect(container) {
        onStopOrDispose { calibrationJob?.cancel() }
    }
    var selectedMount by remember(settings.calibration.mountType) { mutableStateOf(settings.calibration.mountType) }
    var customTileInput by remember(settings.customTileKeyOrUrl) { mutableStateOf(settings.customTileKeyOrUrl) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium, color = palette.textPrimary)

        // 1. Vehicle Type
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("VEHICLE TYPE", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VehicleType.entries.forEach { vt ->
                        FilterChip(
                            selected = settings.vehicleType == vt,
                            onClick = { scope.launch { container.settingsRepository.setVehicleType(vt) } },
                            label = { Text(if (vt == VehicleType.TWO_WHEELER) "Two-Wheeler" else "Four-Wheeler") }
                        )
                    }
                }
            }
        }

        // 2. Mounting Calibration (vibration-robust)
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("MOUNTING CALIBRATION", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Text(
                    text = when {
                        settings.calibration.mountType == MountType.POCKET ->
                            "Pocket mode active — GNSS speed, altitude & route tracking enabled; mount-dependent dynamics disabled."
                        settings.calibration.isCalibrated ->
                            "Calibrated (${settings.calibration.mountType.name}) • Idle vibration baseline: ${String.format(Locale.US, "%.2f", settings.calibration.idleVibrationRms)} m/s²"
                        else ->
                            "Not calibrated. Park on level ground (engine idling is fine; vibration outliers are filtered)."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    MountType.entries.forEach { mt ->
                        FilterChip(
                            selected = selectedMount == mt,
                            onClick = { selectedMount = mt },
                            label = { Text(mt.name.lowercase().replaceFirstChar { it.uppercase() }) }
                        )
                    }
                }
                Button(
                    enabled = !isCalibrating,
                    onClick = {
                        if (selectedMount == MountType.POCKET) {
                            scope.launch {
                                container.settingsRepository.saveCalibration(
                                    com.roadsense.app.core.model.MountingCalibration(
                                        isCalibrated = false,
                                        vehicleType = settings.vehicleType,
                                        mountType = MountType.POCKET
                                    )
                                )
                            }
                            return@Button
                        }
                        isCalibrating = true
                        calibrationJob = scope.launch {
                            val id = "CalibrationWizard"
                            container.sensorFusionEngine.setCalibrationInProgress(true)
                            try {
                                val accelSamples = mutableStateListOf<Vec3>()
                                val gyroSamples = mutableStateListOf<Vec3>()
                                container.sensorManager.subscribe(
                                    SensorSubscriptionRequest(id, "Calibration", Sensor.TYPE_ACCELEROMETER, 50, isLabSession = true)
                                )
                                if (container.sensorManager.isSensorAvailable(Sensor.TYPE_GYROSCOPE)) {
                                    container.sensorManager.subscribe(
                                        SensorSubscriptionRequest(id, "Calibration", Sensor.TYPE_GYROSCOPE, 50, isLabSession = true)
                                    )
                                }
                                val collectJob = launch {
                                    container.sensorManager.samples.collect { s ->
                                        when (s.sensorType) {
                                            Sensor.TYPE_ACCELEROMETER -> accelSamples.add(Vec3(s.x, s.y, s.z))
                                            Sensor.TYPE_GYROSCOPE -> gyroSamples.add(Vec3(s.x, s.y, s.z))
                                        }
                                    }
                                }
                                delay(2200L)
                                collectJob.cancel()

                                val solved = MountingCalibrationSolver.solveStationaryCalibration(
                                    vehicleType = settings.vehicleType,
                                    mountType = selectedMount,
                                    accelSamples = accelSamples.toList(),
                                    gyroSamples = gyroSamples.toList(),
                                    timestampMs = System.currentTimeMillis()
                                )
                                container.settingsRepository.saveCalibration(solved)
                            } finally {
                                container.sensorManager.unsubscribeAllForConsumer(id)
                                container.sensorFusionEngine.setCalibrationInProgress(false)
                                isCalibrating = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = when {
                            isCalibrating -> "Capturing (2s)…"
                            selectedMount == MountType.POCKET -> "Enable Pocket Mode"
                            else -> "Calibrate Mount Now"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
                if (settings.calibration.mountType == MountType.POCKET) {
                    Text("POCKET RECORDING MODE", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.recordingConfig == RecordingConfig.POCKET_BASIC,
                            onClick = { scope.launch { container.settingsRepository.setRecordingConfig(RecordingConfig.POCKET_BASIC) } },
                            label = { Text("Pocket Basic (GNSS Only)") }
                        )
                        FilterChip(
                            selected = settings.recordingConfig == RecordingConfig.POCKET_ENHANCED,
                            onClick = { scope.launch { container.settingsRepository.setRecordingConfig(RecordingConfig.POCKET_ENHANCED) } },
                            label = { Text("Pocket Enhanced") }
                        )
                    }
                }
            }
        }

        // 3. Power Profile & Power Management
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("POWER PROFILE", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                    Text(
                        text = "${powerHealth.batteryPercent}% • ${powerHealth.batteryTempC}°C • ${powerHealth.thermalLevel.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PowerProfile.entries.forEach { p ->
                        FilterChip(
                            selected = settings.powerProfile == p,
                            onClick = { scope.launch { container.settingsRepository.setPowerProfile(p) } },
                            label = {
                                Text(
                                    when (p) {
                                        PowerProfile.BATTERY_SAVER -> "Saver"
                                        PowerProfile.BALANCED -> "Balanced"
                                        PowerProfile.MAXIMUM_PRECISION -> "Max"
                                    }
                                )
                            }
                        )
                    }
                }
                Button(
                    onClick = { showPowerDetail = !showPowerDetail },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary)
                ) {
                    Text(if (showPowerDetail) "Hide Active Sensors" else "Inspect Active Sensors (${activeSensors.size})")
                }
                if (showPowerDetail) {
                    if (activeSensors.isEmpty()) {
                        Text("No motion sensors currently active (0 Hz).", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                    } else {
                        activeSensors.values.forEach { st ->
                            Text(
                                text = "• ${st.sensorName}: req ${st.requestedHz} Hz / actual ${String.format(Locale.US, "%.1f", st.actualHz)} Hz — ${st.consumers.joinToString()}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.textSecondary
                            )
                        }
                    }
                }
            }
        }

        // 4. Units, Theme & Display
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("DISPLAY & UNITS", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    UnitSystem.entries.forEach { u ->
                        FilterChip(
                            selected = settings.unitSystem == u,
                            onClick = { scope.launch { container.settingsRepository.setUnitSystem(u) } },
                            label = { Text(if (u == UnitSystem.METRIC) "Metric (km/h)" else "Imperial (mph)") }
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Keep screen on in Cockpit", color = palette.textPrimary)
                    Switch(
                        checked = settings.keepScreenOn,
                        onCheckedChange = { scope.launch { container.settingsRepository.setKeepScreenOn(it) } }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Immersive mode (hide system bars)", color = palette.textPrimary)
                    Switch(
                        checked = settings.immersiveMode,
                        onCheckedChange = { scope.launch { container.settingsRepository.setImmersiveMode(it) } }
                    )
                }
            }
        }

        // 5. Map Provider & Optional Key
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("MAPS & OFFLINE", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Text(
                    text = "Primary provider: OpenFreeMap (No API key required). Offline regions enforce max 3,000 tiles and 50 MB per download.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary
                )
                OutlinedTextField(
                    value = customTileInput,
                    onValueChange = { customTileInput = it },
                    label = { Text("Optional custom style URL / API key") },
                    placeholder = { Text("Leave blank for OpenFreeMap Liberty") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Button(
                    onClick = { scope.launch { container.settingsRepository.setCustomTileKeyOrUrl(customTileInput) } },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.surfaceElevated, contentColor = palette.textPrimary)
                ) {
                    Text("Save Map Override")
                }
            }
        }

        // 6. Telemetry Card Customization
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("TELEMETRY CARDS", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Spacer(modifier = Modifier.height(6.dp))
                TelemetryCardType.entries.forEach { card ->
                    val checked = card in settings.enabledTelemetryCards
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { isChecked ->
                                val next = if (isChecked) settings.enabledTelemetryCards + card else settings.enabledTelemetryCards - card
                                scope.launch { container.settingsRepository.setEnabledTelemetryCards(next) }
                            }
                        )
                        Text(card.label, color = palette.textPrimary)
                    }
                }
            }
        }

        GoogleNavigationSettingsCard(container, settings)

        BackupSettingsCard(container.backup)

        // 7. Attribution & Privacy
        RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("PRIVACY & LICENCES", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                Text(
                    text = "Ride recording works offline. Online maps, destination searches and route requests contact the selected map, search and routing providers.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary
                )
                Text(
                    text = OpenFreeMapConfig.ATTRIBUTION_TEXT,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
                Text("Offline locality index adapted from GeoNames (geonames.org), CC BY 4.0 · creativecommons.org/licenses/by/4.0",
                    style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            }
        }
    }
}
