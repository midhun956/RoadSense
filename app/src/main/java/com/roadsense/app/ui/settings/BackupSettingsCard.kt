package com.roadsense.app.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.data.backup.RoadSenseBackup
import com.roadsense.app.service.RideRecordingService
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

@Composable
internal fun BackupSettingsCard(backup: RoadSenseBackup) {
    val palette = LocalRoadSensePalette.current
    val scope = rememberCoroutineScope()
    val ride by RideRecordingService.stats.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingRestore by rememberSaveable { mutableStateOf<String?>(null) }

    fun runOperation(progress: String, success: String, failure: String, operation: suspend () -> Unit) {
        busy = true
        message = progress
        scope.launch {
            try {
                operation()
                message = success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message = failure
            } finally {
                busy = false
            }
        }
    }

    val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runOperation(
            "Creating backup…",
            "Backup saved.",
            "Could not save the backup. Try another destination."
        ) { backup.save(uri) }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pendingRestore = uri?.toString()
    }

    val ready = !busy && ride.state == RecordingState.IDLE
    RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("BACKUP & RESTORE", style = MaterialTheme.typography.labelSmall, color = palette.accent)
            Text(
                "Save your rides, routes, road events, fuel logs, and settings in a ZIP file. " +
                    "The file contains location history. Keep it somewhere you trust.",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = ready,
                    onClick = { createFile.launch("RoadSense-backup-${LocalDate.now()}.zip") }
                ) { Text("Create backup") }
                OutlinedButton(
                    enabled = ready,
                    onClick = { openFile.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
                ) { Text("Restore backup") }
            }
            if (ride.state != RecordingState.IDLE) {
                Text("Finish your ride to use backup or restore.", color = palette.textSecondary)
            }
            message?.let { Text(it, color = palette.textPrimary, style = MaterialTheme.typography.bodySmall) }
        }
    }

    pendingRestore?.let { selected ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Replace RoadSense data?") },
            text = {
                Text(
                    "Restoring replaces the rides, routes, road events, fuel logs, and settings on this device. " +
                        "Create a backup first if you want to keep your current data."
                )
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } },
            confirmButton = {
                TextButton(
                    enabled = ready,
                    onClick = {
                        pendingRestore = null
                        runOperation(
                            "Restoring backup…",
                            "Backup restored.",
                            "Could not restore this ZIP. Check that it is a complete RoadSense backup."
                        ) { backup.restore(Uri.parse(selected)) }
                    }
                ) { Text("Replace data") }
            }
        )
    }
}
