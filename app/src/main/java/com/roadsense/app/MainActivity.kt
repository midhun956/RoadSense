package com.roadsense.app

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.core.model.CockpitMode
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.RecordingConfig
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.service.RideRecordingService
import com.roadsense.app.ui.cockpit.CockpitScreen
import com.roadsense.app.ui.lab.LabScreen
import com.roadsense.app.ui.navigation.ImportDestinationDialog
import com.roadsense.app.core.navigation.PlaceSuggestion
import com.roadsense.app.core.navigation.SharedDestination
import com.roadsense.app.core.navigation.NavigationStatus
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.ui.rides.RidesScreen
import com.roadsense.app.ui.road.RoadScreen
import com.roadsense.app.ui.settings.SettingsScreen
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import com.roadsense.app.ui.theme.RoadSenseTheme

enum class RoadSenseTab(val label: String, val icon: ImageVector) {
    COCKPIT("Cockpit", Icons.Outlined.Speed),
    ROAD("Road", Icons.Outlined.Map),
    LAB("Lab", Icons.Outlined.Science),
    RIDES("Rides", Icons.Outlined.History),
    SETTINGS("Settings", Icons.Outlined.Settings)
}

class MainActivity : ComponentActivity() {
    private var pendingDestination by mutableStateOf<String?>(null)
    private var importVersion by mutableStateOf(0)

    private fun openImport(text: String) {
        pendingDestination = text.take(SharedDestination.MAX_LENGTH + 1)
        importVersion++
    }

    private fun receiveDestination(source: Intent) {
        val text = when (source.action) {
            Intent.ACTION_SEND -> if (source.type?.startsWith("text/") == true) {
                source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    ?: source.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.let { it.text?.toString() ?: it.uri?.toString() }
            } else null
            Intent.ACTION_VIEW -> source.dataString?.takeIf { it.startsWith("geo:", true) }
            else -> null
        }
        text?.let(::openImport)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveDestination(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingDestination", pendingDestination)
        outState.putInt("importVersion", importVersion)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pendingDestination = savedInstanceState.getString("pendingDestination")
            importVersion = savedInstanceState.getInt("importVersion")
        } else if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            receiveDestination(intent)
        }
        enableEdgeToEdge()
        val container = (application as RoadSenseApp).container

        setContent {
            val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(UserSettings())
            val powerHealth by container.powerProfileManager.state.collectAsStateWithLifecycle()
            val rideStats by RideRecordingService.stats.collectAsStateWithLifecycle()
            val perfState by container.performanceLabEngine.state.collectAsStateWithLifecycle()
            val activeSensors by container.sensorManager.activeSensorStatuses.collectAsStateWithLifecycle()
            val rides by container.database.rideDao().observeCompletedRides().collectAsStateWithLifecycle(emptyList())
            val fuelLogs by container.database.fuelLogDao().observeAllFuelLogs().collectAsStateWithLifecycle(emptyList())
            val activePoints by remember(rideStats.rideId) {
                if (rideStats.rideId > 0L) {
                    container.database.trackPointDao().observePointsForRide(rideStats.rideId)
                } else {
                    kotlinx.coroutines.flow.flowOf(emptyList())
                }
            }.collectAsStateWithLifecycle(emptyList())
            val liveRoutePoints = remember(activePoints) {
                activePoints.map { pt ->
                    val surface = runCatching {
                        com.roadsense.app.core.model.RoadSurfaceQuality.valueOf(pt.roadQuality)
                    }.getOrDefault(com.roadsense.app.core.model.RoadSurfaceQuality.UNKNOWN)
                    Triple(pt.lat, pt.lon, surface)
                }
            }
            var currentTab by rememberSaveable { mutableStateOf(RoadSenseTab.COCKPIT) }
            var cockpitMode by rememberSaveable(settings.defaultCockpitMode) {
                mutableStateOf(settings.defaultCockpitMode)
            }
            val scope = rememberCoroutineScope()
            var interruptedRide by remember { mutableStateOf<RideEntity?>(null) }

            // Check for interrupted ride on startup (only if service is not currently active)
            LaunchedEffect(Unit) {
                if (rideStats.state == RecordingState.IDLE) {
                    interruptedRide = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        container.database.rideDao().getInterruptedOrActiveRide()
                    }
                }
            }

            // Back navigation: exit immersive first, else return to Cockpit before exiting app
            BackHandler(enabled = settings.immersiveMode || currentTab != RoadSenseTab.COCKPIT) {
                if (settings.immersiveMode) {
                    scope.launch { container.settingsRepository.setImmersiveMode(false) }
                } else if (currentTab != RoadSenseTab.COCKPIT) {
                    currentTab = RoadSenseTab.COCKPIT
                }
            }

            // Immersive mode: hide Android status bar & navigation bar
            LaunchedEffect(settings.immersiveMode) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (settings.immersiveMode) {
                    controller.hide(WindowInsetsCompat.Type.systemBars())
                } else {
                    controller.show(WindowInsetsCompat.Type.systemBars())
                }
            }

            // Keep screen on only when Cockpit is active and user opted in
            LaunchedEffect(currentTab, settings.keepScreenOn) {
                if (currentTab == RoadSenseTab.COCKPIT && settings.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            // Request location & notification permissions
            var permissionResult by remember { mutableStateOf(0) }
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) {
                permissionResult++
            }

            LaunchedEffect(Unit) {
                val perms = buildList {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                permissionLauncher.launch(perms)
            }

            // Keep GNSS active across all UI tabs/modes while app is in foreground so switching screens never drops GPS lock
            val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
            val foreground = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            DisposableEffect(foreground, permissionResult) {
                val fgId = "AppForeground"
                if (foreground) container.gnssEngine.addConsumer(fgId)
                onDispose {
                    if (foreground) container.gnssEngine.removeConsumer(fgId)
                }
            }

            // Demand-based motion sensor activation: Minimal & Pocket Basic use GNSS ONLY (0 motion sensors)
            DisposableEffect(currentTab, cockpitMode, settings.calibration.mountType, settings.recordingConfig, foreground) {
                val uiId = "UiCockpit"
                val isFixedMount = settings.calibration.mountType != MountType.POCKET &&
                    settings.recordingConfig == RecordingConfig.FIXED_MOUNT
                val needsMotion = foreground && currentTab == RoadSenseTab.COCKPIT &&
                    cockpitMode != CockpitMode.MINIMAL &&
                    (isFixedMount || cockpitMode == CockpitMode.ROAD)
                if (needsMotion) {
                    container.sensorFusionEngine.start(uiId)
                }
                onDispose {
                    if (needsMotion) {
                        container.sensorFusionEngine.stop(uiId)
                    }
                }
            }

            // PerformanceLabEngine now subscribes directly to GnssLocationEngine when armed/running

            RoadSenseTheme {
                val palette = LocalRoadSensePalette.current
                val isLandscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
                    Configuration.ORIENTATION_LANDSCAPE
                val showNav = !settings.immersiveMode || currentTab != RoadSenseTab.COCKPIT

                Scaffold(
                    containerColor = palette.background,
                    bottomBar = {
                        if (showNav && !isLandscape) {
                            NavigationBar(containerColor = palette.surface) {
                                RoadSenseTab.entries.forEach { tab ->
                                    val selected = tab == currentTab
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { currentTab = tab },
                                        icon = {
                                            Icon(
                                                imageVector = tab.icon,
                                                contentDescription = tab.label
                                            )
                                        },
                                        label = { Text(tab.label) },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = palette.accent,
                                            selectedTextColor = palette.accent,
                                            indicatorColor = palette.accentDim,
                                            unselectedIconColor = palette.textSecondary,
                                            unselectedTextColor = palette.textSecondary
                                        )
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Row(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                        if (showNav && isLandscape) {
                            NavigationRail(
                                containerColor = palette.surface,
                                modifier = Modifier.fillMaxHeight().width(72.dp)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.SpaceEvenly,
                                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
                                ) {
                                    RoadSenseTab.entries.forEach { tab ->
                                        val selected = tab == currentTab
                                        NavigationRailItem(
                                            selected = selected,
                                            onClick = { currentTab = tab },
                                            icon = {
                                                Icon(
                                                    imageVector = tab.icon,
                                                    contentDescription = tab.label
                                                )
                                            },
                                            label = { Text(tab.label, maxLines = 1) },
                                            alwaysShowLabel = false,
                                            colors = NavigationRailItemDefaults.colors(
                                                selectedIconColor = palette.accent,
                                                selectedTextColor = palette.accent,
                                                indicatorColor = palette.accentDim,
                                                unselectedIconColor = palette.textSecondary,
                                                unselectedTextColor = palette.textSecondary
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        when (currentTab) {
                            RoadSenseTab.COCKPIT -> {
                                val gnss by container.gnssEngine.gnssState.collectAsStateWithLifecycle()
                                val basicGnss by container.gnssEngine.basicTelemetry.collectAsStateWithLifecycle()
                                val dynamics by container.sensorFusionEngine.dynamics.collectAsStateWithLifecycle()
                                val roadSummary by container.roadIntelligenceEngine.summary.collectAsStateWithLifecycle()
                                val liveDynamics = dynamics.copy(
                                    roadSurface = roadSummary.currentSurface,
                                    roadSurfaceAvailability = if (roadSummary.currentSurface != com.roadsense.app.core.model.RoadSurfaceQuality.UNKNOWN) {
                                        com.roadsense.app.core.model.AvailabilityState.ESTIMATED
                                    } else {
                                        dynamics.roadSurfaceAvailability
                                    }
                                )
                                CockpitScreen(
                                    onImportDestination = ::openImport,
                                    mode = cockpitMode,
                                    onModeChange = { cockpitMode = it },
                                    settings = settings,
                                    gnss = gnss,
                                    basicGnss = basicGnss,
                                    dynamics = liveDynamics,
                                    powerHealth = powerHealth,
                                    rideStats = rideStats,
                                    routePoints = liveRoutePoints,
                                    allow3dMap = container.powerProfileManager.allow3dMap(),
                                    maxMapFps = container.powerProfileManager.maxMapFps(),
                                    onStartRide = {
                                        startForegroundService(
                                            Intent(this@MainActivity, RideRecordingService::class.java)
                                                .setAction(RideRecordingService.ACTION_START)
                                        )
                                    },
                                    onPauseResumeRide = {
                                        val action = if (rideStats.state == RecordingState.RECORDING) {
                                            RideRecordingService.ACTION_PAUSE
                                        } else {
                                            RideRecordingService.ACTION_RESUME
                                        }
                                        startService(Intent(this@MainActivity, RideRecordingService::class.java).setAction(action))
                                    },
                                    onStopRide = {
                                        startService(
                                            Intent(this@MainActivity, RideRecordingService::class.java)
                                                .setAction(RideRecordingService.ACTION_STOP)
                                        )
                                    },
                                    onToggleImmersive = {
                                        scope.launch {
                                            container.settingsRepository.setImmersiveMode(!settings.immersiveMode)
                                        }
                                    },
                                    onOpenPowerScreen = { currentTab = RoadSenseTab.SETTINGS }
                                )
                            }
                            RoadSenseTab.ROAD -> {
                                val gnss by container.gnssEngine.gnssState.collectAsStateWithLifecycle()
                                val dynamics by container.sensorFusionEngine.dynamics.collectAsStateWithLifecycle()
                                val roadSummary by container.roadIntelligenceEngine.summary.collectAsStateWithLifecycle()
                                val liveDynamics = dynamics.copy(
                                    roadSurface = roadSummary.currentSurface,
                                    roadSurfaceAvailability = if (roadSummary.currentSurface != com.roadsense.app.core.model.RoadSurfaceQuality.UNKNOWN) {
                                        com.roadsense.app.core.model.AvailabilityState.ESTIMATED
                                    } else {
                                        dynamics.roadSurfaceAvailability
                                    }
                                )
                                RoadScreen(
                                    gnss = gnss,
                                    dynamics = liveDynamics,
                                    roadSummary = roadSummary,
                                    routePoints = liveRoutePoints,
                                    allow3dMap = container.powerProfileManager.allow3dMap(),
                                    maxMapFps = container.powerProfileManager.maxMapFps()
                                )
                            }
                            RoadSenseTab.LAB -> {
                                val gnss by container.gnssEngine.gnssState.collectAsStateWithLifecycle()
                                val dynamics by container.sensorFusionEngine.dynamics.collectAsStateWithLifecycle()
                                LabScreen(
                                    container = container,
                                    vehicleType = settings.vehicleType,
                                    gnss = gnss,
                                    dynamics = dynamics,
                                    perfState = perfState,
                                    activeSensors = activeSensors
                                )
                            }
                            RoadSenseTab.RIDES -> RidesScreen(
                                container = container,
                                rides = rides,
                                fuelLogs = fuelLogs,
                                unitSystem = settings.unitSystem
                            )
                            RoadSenseTab.SETTINGS -> SettingsScreen(
                                container = container,
                                settings = settings,
                                powerHealth = powerHealth,
                                activeSensors = activeSensors
                            )
                        }
                    }
                }

                pendingDestination?.let { shared -> key(importVersion) {
                    val origin by container.gnssEngine.gnssState.collectAsStateWithLifecycle()
                    val nav by container.navigationEngine.uiState.collectAsStateWithLifecycle()
                    val hasKey by container.apiKeyVault.hasKey.collectAsStateWithLifecycle()
                    ImportDestinationDialog(
                        shared, origin.hasPosition,
                        replacing = nav.activeRoute != null || nav.status == NavigationStatus.COMPUTING_ROUTE,
                        onDismiss = { pendingDestination = null },
                        onStart = { pin ->
                            val (lat, lon) = pin.point
                            container.navigationEngine.startNavigationTo(lat, lon, pin.name,
                                settings.vehicleType == VehicleType.TWO_WHEELER,
                                settings.googleNavigationEnabled && hasKey && container.googleMapAvailable)
                            scope.launch {
                                container.settingsRepository.addRecentSearch(PlaceSuggestion(
                                    "pin_${lat}_$lon", pin.name, "$lat, $lon", lat, lon))
                            }
                            currentTab = RoadSenseTab.COCKPIT
                            cockpitMode = CockpitMode.ROAD
                            pendingDestination = null
                        }
                    )
                } }
                if (pendingDestination == null) interruptedRide?.let { unfinished ->
                    AlertDialog(
                        onDismissRequest = { interruptedRide = null },
                        title = { Text("Unfinished Ride Found") },
                        text = {
                            Text(
                                "\"${unfinished.name}\" (${String.format(java.util.Locale.US, "%.2f km", unfinished.distanceMeters / 1000.0)}) was interrupted. Resume recording, finalize and save it, or discard?"
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    interruptedRide = null
                                    startForegroundService(
                                        Intent(this@MainActivity, RideRecordingService::class.java)
                                            .setAction(RideRecordingService.ACTION_RECOVER)
                                            .putExtra(RideRecordingService.EXTRA_RIDE_ID, unfinished.id)
                                    )
                                }
                            ) { Text("Resume") }
                        },
                        dismissButton = {
                            Row {
                                TextButton(
                                    onClick = {
                                        val rideToFinalize = unfinished
                                        interruptedRide = null
                                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            container.database.rideDao().updateRide(
                                                rideToFinalize.copy(
                                                    isActive = false,
                                                    recoveryState = "FINALIZED",
                                                    endTimeMs = rideToFinalize.lastCheckpointMs.takeIf { it > 0L }
                                                        ?: System.currentTimeMillis()
                                                )
                                            )
                                        }
                                    }
                                ) { Text("Finalize") }
                                TextButton(
                                    onClick = {
                                        val rideToDelete = unfinished
                                        interruptedRide = null
                                        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            container.database.rideDao().deleteRide(rideToDelete.id)
                                        }
                                    }
                                ) { Text("Discard") }
                            }
                        }
                    )
                }
            }
        }
    }
}
}
