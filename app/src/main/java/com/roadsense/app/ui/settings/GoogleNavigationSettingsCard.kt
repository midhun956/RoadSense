package com.roadsense.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.data.security.ApiKeyVault
import com.roadsense.app.data.security.ApiUsageSnapshot
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GoogleNavigationSettingsCard(
    container: RoadSenseContainer,
    settings: UserSettings
) {
    val palette = LocalRoadSensePalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val hasKey by container.apiKeyVault.hasKey.collectAsStateWithLifecycle()
    val usage by container.apiUsageTracker.usage.collectAsStateWithLifecycle(initialValue = ApiUsageSnapshot())
    val appIdentity = remember { ApiKeyVault.readAppIdentity(context) }

    var maskedPreview by remember { mutableStateOf("Not configured") }
    var keyInput by remember { mutableStateOf("") }
    var showCreateGuide by remember { mutableStateOf(false) }
    var showDisclosureDialog by remember { mutableStateOf(false) }

    LaunchedEffect(hasKey) {
        maskedPreview = container.apiKeyVault.getMaskedPreview()
    }

    RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("GOOGLE NAVIGATION & PLACES (PERSONAL KEY)", style = MaterialTheme.typography.labelSmall, color = palette.accent)
            Text(
                text = "Free navigation uses ${if (com.roadsense.app.BuildConfig.SEARCH_URL.isEmpty()) "Android place search" else "the shared OpenStreetMap search service"} and OSRM driving routes. OSRM uses the car profile for all vehicles.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Enable Google Navigation", color = palette.textPrimary, fontWeight = FontWeight.Medium)
                    Text(
                        text = when {
                            !container.googleMapAvailable -> "Google map display requires a configured Maps SDK key in the build and Google Play services."
                            hasKey -> "Personal Routes and Places key saved ($maskedPreview)"
                            else -> "Requires a personal Routes and Places key"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
                Switch(
                    checked = settings.googleNavigationEnabled && hasKey && container.googleMapAvailable,
                    enabled = hasKey && container.googleMapAvailable,
                    onCheckedChange = { wantEnable ->
                        if (wantEnable && !settings.googleDisclosureAccepted) {
                            showDisclosureDialog = true
                        } else {
                            if (!wantEnable) {
                                container.navigationEngine.stopNavigation()
                                container.navigationEngine.clearNearbyPlaces()
                            }
                            scope.launch { container.settingsRepository.setGoogleNavigationEnabled(wantEnable) }
                        }
                    }
                )
            }

            OutlinedTextField(
                value = keyInput,
                onValueChange = { keyInput = it },
                label = { Text("Personal Google API Key") },
                placeholder = { Text(if (hasKey) "Enter new key to replace $maskedPreview" else "AIza...") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val trimmed = keyInput.trim()
                        if (trimmed.isNotEmpty()) {
                            scope.launch {
                                container.apiKeyVault.saveKey(trimmed)
                                keyInput = ""
                                Toast.makeText(context, "API key encrypted in Android Keystore", Toast.LENGTH_SHORT).show()
                                if (!container.googleMapAvailable) return@launch
                                if (!settings.googleDisclosureAccepted) {
                                    showDisclosureDialog = true
                                } else {
                                    container.settingsRepository.setGoogleNavigationEnabled(true)
                                }
                            }
                        }
                    },
                    enabled = keyInput.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.Black),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Key", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            container.apiKeyVault.clearKey()
                            container.settingsRepository.setGoogleNavigationEnabled(false)
                            container.navigationEngine.stopNavigation()
                            Toast.makeText(context, "API key removed", Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = hasKey,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Remove Key")
                }
            }

            OutlinedButton(
                onClick = { showCreateGuide = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(Icons.Outlined.Key, contentDescription = null)
                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                Text("Create & Restrict Personal API Key")
            }

            // Package name & SHA-1 for key restriction
            Text("APP RESTRICTION DETAILS", style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            IdentityCopyRow(
                label = "Package",
                value = appIdentity.packageName,
                onCopy = { copyToClipboard(context, "Package Name", appIdentity.packageName) }
            )
            IdentityCopyRow(
                label = "SHA-1",
                value = appIdentity.sha1ColonFormatted,
                onCopy = { copyToClipboard(context, "SHA-1 Certificate", appIdentity.sha1ColonFormatted) }
            )

            // Usage Limit Left
            Spacer(modifier = Modifier.height(2.dp))
            Text("ESTIMATED USAGE LIMIT LEFT (LOCAL)", style = MaterialTheme.typography.labelSmall, color = palette.accent)
            Text(
                text = "${usage.remainingMonthlyCalls} / ${usage.monthlyLimit} requests remaining this month (Today: ${usage.dailyTotalCalls})",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textPrimary
            )
            LinearProgressIndicator(
                progress = { (1f - usage.usageFraction).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = if (usage.isLimitReached) palette.critical else palette.accent
            )
            Text(
                text = "Routes: ${usage.monthlyRoutesCalls} • Places: ${usage.monthlyPlacesCalls}. Local estimate only — check Google Cloud Console for authoritative billing.",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1_000, 5_000, 10_000, 25_000).forEach { cap ->
                    FilterChip(
                        selected = usage.monthlyLimit == cap,
                        onClick = { scope.launch { container.apiUsageTracker.setMonthlyLimit(cap) } },
                        label = { Text("${cap / 1000}k/mo") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = palette.accent.copy(alpha = 0.2f),
                            selectedLabelColor = palette.accent
                        )
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Pause API calls at limit", style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                Switch(
                    checked = usage.stopAtLimit,
                    onCheckedChange = { scope.launch { container.apiUsageTracker.setStopAtLimit(it) } }
                )
            }

            usage.lastErrorSummary?.let { err ->
                Text("Last API notice: $err", style = MaterialTheme.typography.labelSmall, color = palette.warning)
            }

            TextButton(onClick = { scope.launch { container.apiUsageTracker.resetUsage() } }) {
                Text("Reset Local Usage Counter")
            }

            Text(
                text = "Disclosure: When navigation or place search is active, your coordinates and search query are sent to Google LLC using your personal API key. Google Maps Platform requires a billing-enabled Cloud project.",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary
            )
        }
    }

    if (showDisclosureDialog) {
        AlertDialog(
            onDismissRequest = { showDisclosureDialog = false },
            title = { Text("Google Location & Billing Notice") },
            text = {
                Text(
                    "Google Maps uses this build’s Maps SDK key for map display. Google Routes and Places use your personal key for directions and place searches. Google receives your search queries and route coordinates.\n\n" +
                        "Google Maps Platform requires a billing-enabled Google Cloud account and may charge beyond free monthly tiers. Your key is stored encrypted in Android Keystore and is never sent to RoadSense servers or included in exports."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            container.settingsRepository.setGoogleDisclosureAccepted(true)
                            container.settingsRepository.setGoogleNavigationEnabled(true)
                        }
                        showDisclosureDialog = false
                    }
                ) { Text("Accept & Enable") }
            },
            dismissButton = {
                TextButton(onClick = { showDisclosureDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showCreateGuide) {
        AlertDialog(
            onDismissRequest = { showCreateGuide = false },
            title = { Text("Create Personal Google API Key") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("1. Open Google Cloud Console → APIs & Services → Credentials.")
                    Text("2. Enable BOTH 'Routes API' and 'Places API (New)' (not just legacy Places API).")
                    Text("3. Create an API Key, choose 'Android apps' restriction, and add:")
                    Text("Package: ${appIdentity.packageName}", fontWeight = FontWeight.SemiBold)
                    Text("SHA-1: ${appIdentity.sha1ColonFormatted}", fontWeight = FontWeight.SemiBold)
                    Text("4. Set a monthly quota/budget in Google Cloud Billing, then paste the key in RoadSense Settings.")
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://console.cloud.google.com/apis/credentials"))
                        runCatching { context.startActivity(intent) }
                        showCreateGuide = false
                    }
                ) {
                    Icon(Icons.Outlined.OpenInNew, contentDescription = null)
                    Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                    Text("Open Cloud Console")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateGuide = false }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun IdentityCopyRow(label: String, value: String, onCopy: () -> Unit) {
    val palette = LocalRoadSensePalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            Text(value, style = MaterialTheme.typography.bodySmall, color = palette.textPrimary, maxLines = 1)
        }
        IconButton(onClick = onCopy) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy $label", tint = palette.accent)
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
}
