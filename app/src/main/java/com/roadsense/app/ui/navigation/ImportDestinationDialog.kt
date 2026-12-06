package com.roadsense.app.ui.navigation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import com.roadsense.app.core.navigation.DestinationInput
import com.roadsense.app.core.navigation.SharedDestination
import kotlinx.coroutines.delay

@Composable
internal fun ImportDestinationDialog(
    initialText: String, hasOrigin: Boolean, replacing: Boolean,
    onStart: (DestinationInput.Pin) -> Unit, onDismiss: () -> Unit
) {
    var input by rememberSaveable { mutableStateOf(initialText) }
    var attempt by remember { mutableIntStateOf(0) }
    val parsed = remember(input) { SharedDestination.parse(input) }
    val needsLookup = parsed is DestinationInput.ShortLink || parsed is DestinationInput.PlaceLink
    var result by remember(input, attempt) { mutableStateOf(parsed) }
    LaunchedEffect(input, attempt) {
        if (needsLookup) {
            delay(300)
            result = SharedDestination.resolve(input)
        }
    }
    val pin = result as? DestinationInput.Pin
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import destination") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input, onValueChange = { input = it.take(SharedDestination.MAX_LENGTH) },
                    label = { Text("Maps link or coordinates") }, maxLines = 3,
                    placeholder = { Text("12.9716, 77.5946") }
                )
                when (val resolved = result) {
                    is DestinationInput.Pin -> {
                        Text(resolved.name, style = MaterialTheme.typography.titleMedium)
                        Text("${resolved.point.lat}, ${resolved.point.lon}")
                        if (!hasOrigin) Text("Waiting for your location to start directions.")
                    }
                    is DestinationInput.ShortLink, is DestinationInput.PlaceLink -> {
                        LinearProgressIndicator()
                        Text("Finding the shared pin…")
                    }
                    is DestinationInput.Invalid -> if (input.isNotBlank()) {
                        Text(resolved.message)
                        if (needsLookup) {
                            TextButton(onClick = { attempt++ }) { Text("Retry link") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = pin != null && hasOrigin, onClick = { pin?.let(onStart) }) {
                Text(if (replacing) "Replace route" else "Start route")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
