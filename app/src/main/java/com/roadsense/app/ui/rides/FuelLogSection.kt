package com.roadsense.app.ui.rides

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.fuel.FuelLogCalculator
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.data.db.FuelLogEntity
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun FuelLogSection(
    container: RoadSenseContainer,
    fuelLogs: List<FuelLogEntity>,
    unitSystem: UnitSystem
) {
    val palette = LocalRoadSensePalette.current
    val scope = rememberCoroutineScope()
    val analysis = remember(fuelLogs) { FuelLogCalculator.analyze(fuelLogs) }

    val distUnit = FuelLogCalculator.distUnit(unitSystem)
    val volUnit = FuelLogCalculator.volUnit(unitSystem)
    val effUnit = FuelLogCalculator.effUnit(unitSystem)

    var odoText by remember { mutableStateOf("") }
    var fuelText by remember { mutableStateOf("") }
    var costText by remember { mutableStateOf("") }
    var noteText by remember { mutableStateOf("") }
    var isFullTank by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Pre-fill prediction volume from latest logged fill and keep units in sync
    var predictFuelText by remember { mutableStateOf("") }
    var lastPredictUnit by remember { mutableStateOf(unitSystem) }
    LaunchedEffect(analysis.latestFillLiters, unitSystem) {
        val unitChanged = unitSystem != lastPredictUnit
        if (unitChanged && predictFuelText.isNotBlank()) {
            val prevVol = predictFuelText.trim().toDoubleOrNull()
            if (prevVol != null && prevVol.isFinite() && prevVol > 0.0) {
                val liters = FuelLogCalculator.displayVolumeToLiters(prevVol, lastPredictUnit)
                predictFuelText = String.format(Locale.US, "%.1f", FuelLogCalculator.litersToDisplayVolume(liters, unitSystem))
            }
            lastPredictUnit = unitSystem
        } else if (predictFuelText.isBlank()) {
            lastPredictUnit = unitSystem
            val latestL = analysis.latestFillLiters ?: return@LaunchedEffect
            val displayVol = FuelLogCalculator.litersToDisplayVolume(latestL, unitSystem)
            predictFuelText = String.format(Locale.US, "%.1f", displayVol)
        } else {
            lastPredictUnit = unitSystem
        }
    }

    var pendingDelete by remember { mutableStateOf<FuelLogEntity?>(null) }
    var showAllEntries by remember { mutableStateOf(false) }

    RoadSenseCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("FUEL LOG & MILEAGE", style = MaterialTheme.typography.labelSmall, color = palette.accent)

            // Short "How it works" explanation
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = palette.textSecondary,
                    modifier = Modifier.size(16.dp).padding(top = 2.dp)
                )
                Text(
                    text = "Fill up to full and log your odometer + $volUnit added. The first full fill sets the baseline; accurate mileage and range predictions appear from the second full fill onward. Mark mid-trip top-ups as Partial so they're counted accurately on the next full fill.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary
                )
            }

            // Summary & Prediction Card (shown whenever any average or baseline exists)
            val avgKmPerL = analysis.avgKmPerL
            if (avgKmPerL != null) {
                HorizontalDivider(color = palette.border)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    FuelMetric(
                        label = "Avg mileage",
                        value = String.format(
                            Locale.US,
                            "%.1f %s",
                            FuelLogCalculator.kmPerLToDisplayEfficiency(avgKmPerL, unitSystem),
                            effUnit
                        ),
                        valueColor = palette.normal
                    )
                    FuelMetric(
                        label = "Last fill",
                        value = analysis.lastIntervalKmPerL?.let {
                            String.format(
                                Locale.US,
                                "%.1f %s",
                                FuelLogCalculator.kmPerLToDisplayEfficiency(it, unitSystem),
                                effUnit
                            )
                        } ?: "—",
                        valueColor = palette.textPrimary
                    )
                    FuelMetric(
                        label = "Cost / $distUnit",
                        value = analysis.avgCostPerKm?.let {
                            String.format(
                                Locale.US,
                                "%.2f",
                                FuelLogCalculator.costPerKmToDisplayCostPerDist(it, unitSystem)
                            )
                        } ?: "—",
                        valueColor = palette.textPrimary
                    )
                }

                // Range Prediction
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = predictFuelText,
                            onValueChange = { predictFuelText = it },
                            label = { Text("Predict for ($volUnit)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(0.45f),
                            singleLine = true
                        )
                        val predictVolDisplay = predictFuelText.trim().toDoubleOrNull()
                        val prediction = predictVolDisplay?.let {
                            analysis.predictRange(FuelLogCalculator.displayVolumeToLiters(it, unitSystem))
                        }
                        Column(modifier = Modifier.weight(0.55f)) {
                            Text(
                                text = "EST. RANGE",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary
                            )
                            Text(
                                text = prediction?.let {
                                    String.format(
                                        Locale.US,
                                        "~%.0f %s",
                                        FuelLogCalculator.kmToDisplayDistance(it.estimatedDistanceKm, unitSystem),
                                        distUnit
                                    )
                                } ?: "—",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = palette.accent
                            )
                            prediction?.predictedNextOdoKm?.let { nextOdoKm ->
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Next fill ~%.0f %s",
                                        FuelLogCalculator.kmToDisplayDistance(nextOdoKm, unitSystem),
                                        distUnit
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.textSecondary
                                )
                            }
                        }
                    }
                    Text(
                        text = buildString {
                            val trackedDist = FuelLogCalculator.kmToDisplayDistance(analysis.totalTrackedDistanceKm, unitSystem)
                            val n = analysis.validIntervalCount
                            append("Based on your fuel-weighted average across $n full-tank ")
                            append(if (n == 1) "interval" else "intervals")
                            append(String.format(Locale.US, " (%.0f %s).", trackedDist, distUnit))
                            if (analysis.pendingPartialLiters > 0.0) {
                                val pendingDisp = FuelLogCalculator.litersToDisplayVolume(analysis.pendingPartialLiters, unitSystem)
                                append(String.format(Locale.US, " %.1f %s partial logged since last full fill.", pendingDisp, volUnit))
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            } else if (fuelLogs.isNotEmpty()) {
                HorizontalDivider(color = palette.border)
                Text(
                    text = "Baseline saved. Log your next full-tank fill-up at a higher odometer reading to calculate mileage and range predictions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.accent
                )
            }

            HorizontalDivider(color = palette.border)

            // Add Fill-Up Form
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = isFullTank,
                    onClick = { isFullTank = true },
                    label = { Text("Full tank") }
                )
                FilterChip(
                    selected = !isFullTank,
                    onClick = { isFullTank = false },
                    label = { Text("Partial fill") }
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = odoText,
                    onValueChange = { odoText = it; errorMessage = null },
                    label = { Text("Odometer ($distUnit)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fuelText,
                    onValueChange = { fuelText = it; errorMessage = null },
                    label = { Text("Fuel ($volUnit)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = costText,
                    onValueChange = { costText = it; errorMessage = null },
                    label = { Text("Total cost (opt.)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                OutlinedTextField(
                    value = noteText,
                    onValueChange = { noteText = it },
                    label = { Text("Note (opt.)") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
            }

            errorMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.critical
                )
            }

            Button(
                onClick = {
                    when (val result = FuelLogCalculator.validateAndBuildEntry(
                        odometerInput = odoText,
                        fuelInput = fuelText,
                        totalCostInput = costText,
                        isFullTank = isFullTank,
                        noteInput = noteText,
                        unitSystem = unitSystem,
                        existingLogs = fuelLogs
                    )) {
                        is FuelLogCalculator.ValidationResult.Error -> {
                            errorMessage = result.message
                        }
                        is FuelLogCalculator.ValidationResult.Valid -> {
                            val entity = result.entity
                            scope.launch(Dispatchers.IO) {
                                container.database.fuelLogDao().insertFuelLog(entity)
                            }
                            predictFuelText = String.format(
                                Locale.US,
                                "%.1f",
                                FuelLogCalculator.litersToDisplayVolume(entity.liters.toDouble(), unitSystem)
                            )
                            odoText = ""
                            fuelText = ""
                            costText = ""
                            noteText = ""
                            isFullTank = true
                            errorMessage = null
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Save Fill-Up", fontWeight = FontWeight.Bold)
            }

            // Fill-Up History List
            if (analysis.entries.isNotEmpty()) {
                HorizontalDivider(color = palette.border)
                Text(
                    text = "RECENT FILL-UPS (${analysis.entries.size})",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary
                )
                val visibleEntries = if (showAllEntries) analysis.entries else analysis.entries.take(5)
                val dateFmt = remember { SimpleDateFormat("dd MMM", Locale.getDefault()) }

                visibleEntries.forEach { summary ->
                    val entry = summary.entity
                    val odoDisp = FuelLogCalculator.kmToDisplayDistance(entry.odometerKm, unitSystem)
                    val fuelDisp = FuelLogCalculator.litersToDisplayVolume(entry.liters.toDouble(), unitSystem)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = String.format(Locale.US, "%.1f %s • %.2f %s", odoDisp, distUnit, fuelDisp, volUnit),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    color = palette.textPrimary
                                )
                                Text(
                                    text = if (summary.isFullTank) "FULL" else "PARTIAL",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (summary.isFullTank) palette.accent else palette.textSecondary
                                )
                            }
                            val statusText = when {
                                summary.intervalKmPerL != null && summary.intervalDistanceKm != null -> {
                                    val eff = FuelLogCalculator.kmPerLToDisplayEfficiency(summary.intervalKmPerL, unitSystem)
                                    val d = FuelLogCalculator.kmToDisplayDistance(summary.intervalDistanceKm, unitSystem)
                                    String.format(Locale.US, "%.1f %s over %.1f %s", eff, effUnit, d, distUnit)
                                }
                                summary.isBaseline -> "Baseline full tank"
                                summary.isPendingPartial -> "Counted on next full fill"
                                summary.isInvalidOrder -> "Skipped (invalid reading)"
                                else -> "Logged"
                            }
                            Text(
                                text = buildString {
                                    append(dateFmt.format(Date(entry.timestampMs)))
                                    append(" • ")
                                    append(statusText)
                                    if (entry.totalCost > 0f) {
                                        append(String.format(Locale.US, " • %.2f", entry.totalCost))
                                    }
                                    if (summary.displayNote.isNotEmpty()) {
                                        append(" • ")
                                        append(summary.displayNote)
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (summary.intervalKmPerL != null) palette.normal else palette.textSecondary
                            )
                        }
                        IconButton(
                            onClick = { pendingDelete = entry },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Delete,
                                contentDescription = "Delete fuel entry",
                                tint = palette.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                if (analysis.entries.size > 5) {
                    TextButton(onClick = { showAllEntries = !showAllEntries }) {
                        Text(
                            text = if (showAllEntries) "Show fewer" else "Show all ${analysis.entries.size} entries",
                            color = palette.accent
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete fuel entry?") },
            text = {
                val odoDisp = FuelLogCalculator.kmToDisplayDistance(entry.odometerKm, unitSystem)
                val fuelDisp = FuelLogCalculator.litersToDisplayVolume(entry.liters.toDouble(), unitSystem)
                Text(
                    String.format(
                        Locale.US,
                        "Remove %.1f %s (%.2f %s)? Average mileage will be recalculated from the remaining entries.",
                        odoDisp,
                        distUnit,
                        fuelDisp,
                        volUnit
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = entry.id
                        pendingDelete = null
                        scope.launch(Dispatchers.IO) {
                            container.database.fuelLogDao().deleteFuelLog(id)
                        }
                    }
                ) {
                    Text("Delete", color = palette.critical)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun FuelMetric(
    label: String,
    value: String,
    valueColor: Color
) {
    val palette = LocalRoadSensePalette.current
    Column {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = valueColor
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary
        )
    }
}
