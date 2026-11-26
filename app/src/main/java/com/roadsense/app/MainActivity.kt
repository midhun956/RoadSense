package com.roadsense.app

import android.Manifest
import android.content.Intent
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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.core.model.CockpitMode
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.service.RideRecordingService
import com.roadsense.app.ui.cockpit.CockpitScreen
import com.roadsense.app.ui.lab.LabScreen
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as RoadSenseApp).container

        setContent {
            val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(UserSettings())
            val gnss by container.gnssEngine.gnssState.collectAsStateWithLifecycle()
            val dynamics by container.sensorFusionEngine.dynamics.collectAsStateWithLifecycle()
            val powerHealth by container.powerProfileManager.state.collectAsStateWithLifecycle()
            val rideStats by RideRecordingService.stats.collectAsStateWithLifecycle()
            val roadSummary by container.roadIntelligenceEngine.summary.collectAsStateWithLifecycle()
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
            val liveDynamics = remember(dynamics, roadSummary.currentSurface) {
                dynamics.copy(roadSurface = roadSummary.currentSurface)
            }

            var currentTab by rememberSaveable { mutableStateOf(RoadSenseTab.COCKPIT) }
            var cockpitMode by rememberSaveable(settings.defaultCockpitMode) {
                mutableStateOf(settings.defaultCockpitMode)
            }
            val scope = rememberCoroutineScope()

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
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) {
                container.gnssEngine.addConsumer("MainActivity")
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

            // Demand-based sensor activation: Cockpit Minimal only needs GNSS; Telemetry/Road/Hybrid use fusion (compass + dynamics)
            DisposableEffect(currentTab, cockpitMode) {
                val uiId = "UiCockpit"
                container.gnssEngine.addConsumer(uiId)
                val needsMotion = currentTab == RoadSenseTab.COCKPIT &&
                    cockpitMode != CockpitMode.MINIMAL
                if (needsMotion) {
                    container.sensorFusionEngine.start(requireMotionSensors = true)
                }
                onDispose {
                    container.gnssEngine.removeConsumer(uiId)
                    if (needsMotion) {
                        container.sensorFusionEngine.stop()
                    }
                }
            }

            // Forward telemetry ticks to Performance Lab when active
            LaunchedEffect(dynamics.speedKmh, dynamics.longitudinalG) {
                container.performanceLabEngine.onTelemetryTick(
                    speedKmh = dynamics.speedKmh,
                    longG = dynamics.longitudinalG,
                    timestampMs = System.currentTimeMillis()
                )
            }

            RoadSenseTheme(themeMode = settings.themeMode) {
                val palette = LocalRoadSensePalette.current
                Scaffold(
                    containerColor = palette.background,
                    bottomBar = {
                        if (!settings.immersiveMode || currentTab != RoadSenseTab.COCKPIT) {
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
                    Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                        when (currentTab) {
                            RoadSenseTab.COCKPIT -> CockpitScreen(
                                mode = cockpitMode,
                                onModeChange = { cockpitMode = it },
                                settings = settings,
                                gnss = gnss,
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
                            RoadSenseTab.ROAD -> RoadScreen(
                                gnss = gnss,
                                dynamics = liveDynamics,
                                roadSummary = roadSummary,
                                routePoints = liveRoutePoints,
                                allow3dMap = container.powerProfileManager.allow3dMap(),
                                maxMapFps = container.powerProfileManager.maxMapFps()
                            )
                            RoadSenseTab.LAB -> LabScreen(
                                container = container,
                                vehicleType = settings.vehicleType,
                                gnss = gnss,
                                dynamics = dynamics,
                                perfState = perfState,
                                activeSensors = activeSensors
                            )
                            RoadSenseTab.RIDES -> RidesScreen(
                                container = container,
                                rides = rides,
                                fuelLogs = fuelLogs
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
            }
        }
    }
}
