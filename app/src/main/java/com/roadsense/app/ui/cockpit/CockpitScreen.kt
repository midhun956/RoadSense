package com.roadsense.app.ui.cockpit

import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Landscape
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Terrain
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.RoadSenseApp
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.model.ActiveRideStats
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.BasicGnssTelemetry
import com.roadsense.app.core.model.CockpitMode
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.PowerHealthState
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.TelemetryCardType
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.core.model.VehicleDynamicsState
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.ui.components.CockpitStatusBar
import com.roadsense.app.ui.components.RoadSenseCard
import com.roadsense.app.ui.components.RoadSenseMapView
import com.roadsense.app.ui.navigation.NavigationBottomEtaPill
import com.roadsense.app.ui.navigation.NavigationTopOverlay
import com.roadsense.app.ui.components.SpeedometerGauge
import com.roadsense.app.ui.components.TelemetryCard
import com.roadsense.app.ui.components.cardinalHeading
import com.roadsense.app.ui.components.formatDuration
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import com.roadsense.app.ui.theme.RoadSenseColors
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun CockpitScreen(
    onImportDestination: (String) -> Unit,
    mode: CockpitMode,
    onModeChange: (CockpitMode) -> Unit,
    settings: UserSettings,
    gnss: GnssState,
    basicGnss: BasicGnssTelemetry = BasicGnssTelemetry(),
    dynamics: VehicleDynamicsState,
    powerHealth: PowerHealthState,
    rideStats: ActiveRideStats,
    routePoints: List<Triple<Double, Double, RoadSurfaceQuality>> = emptyList(),
    allow3dMap: Boolean,
    maxMapFps: Int,
    onStartRide: () -> Unit,
    onPauseResumeRide: () -> Unit,
    onStopRide: () -> Unit,
    onToggleImmersive: () -> Unit,
    onOpenPowerScreen: () -> Unit
) {
    val palette = LocalRoadSensePalette.current
    val context = LocalContext.current
    val container = remember(context) { (context.applicationContext as RoadSenseApp).container }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val navState by container.navigationEngine.uiState.collectAsStateWithLifecycle()

    val isMinimal = mode == CockpitMode.MINIMAL
    val bgColor = if (isMinimal) Color.Black else palette.background

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
    ) {
        if (!isMinimal) {
            CockpitStatusBar(
                gnss = gnss,
                recordingState = rideStats.state,
                powerHealth = powerHealth,
                onPowerClick = onOpenPowerScreen
            )
        }

        // Mode switcher pills + spacious Immersive toggle
        CockpitModeSwitcher(
            selected = mode,
            onSelect = onModeChange,
            isImmersive = settings.immersiveMode,
            onToggleImmersive = onToggleImmersive,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )

        if (dynamics.mountShiftedWarning && !isMinimal) {
            Text(
                text = "Mount shift detected — recalibrate in Settings when parked",
                style = MaterialTheme.typography.labelSmall,
                color = palette.warning,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (mode) {
                CockpitMode.TELEMETRY -> TelemetryDashboard(
                    settings = settings,
                    gnss = gnss,
                    basicGnss = basicGnss,
                    dynamics = dynamics,
                    rideStats = rideStats,
                    isLandscape = isLandscape
                )
                CockpitMode.ROAD -> RoadViewDashboard(
                    onImportDestination = onImportDestination,
                    container = container,
                    settings = settings,
                    gnss = gnss,
                    basicGnss = basicGnss,
                    dynamics = dynamics,
                    navState = navState,
                    routePoints = routePoints,
                    allow3dMap = allow3dMap,
                    maxMapFps = maxMapFps
                )
                CockpitMode.HYBRID -> HybridDashboard(
                    container = container,
                    settings = settings,
                    gnss = gnss,
                    basicGnss = basicGnss,
                    dynamics = dynamics,
                    rideStats = rideStats,
                    navState = navState,
                    routePoints = routePoints,
                    allow3dMap = allow3dMap,
                    maxMapFps = maxMapFps,
                    isLandscape = isLandscape
                )
                CockpitMode.MINIMAL -> MinimalDashboard(
                    settings = settings,
                    gnss = gnss,
                    basicGnss = basicGnss,
                    dynamics = dynamics,
                    rideStats = rideStats,
                    isLandscape = isLandscape
                )
            }
        }

        // Large accessible Ride Recording Control Bar
        RideControlBar(
            recordingState = rideStats.state,
            isCompact = isLandscape,
            onStart = onStartRide,
            onPauseResume = onPauseResumeRide,
            onStop = onStopRide,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = if (isLandscape) 4.dp else 8.dp)
        )
    }
}

@Composable
private fun CockpitModeSwitcher(
    selected: CockpitMode,
    onSelect: (CockpitMode) -> Unit,
    isImmersive: Boolean,
    onToggleImmersive: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val items = listOf(
                CockpitMode.TELEMETRY to "Telemetry",
                CockpitMode.ROAD to "Road",
                CockpitMode.HYBRID to "Hybrid",
                CockpitMode.MINIMAL to "Minimal"
            )
            items.forEach { (mode, label) ->
                val active = mode == selected
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (active) palette.surfaceElevated else Color.Transparent)
                        .border(
                            width = 1.dp,
                            color = if (active) palette.accent else palette.border.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(10.dp)
                        )
                        .clickable { onSelect(mode) }
                        .padding(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                        ),
                        color = if (active) palette.textPrimary else palette.textSecondary
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isImmersive) palette.accentDim else palette.surface)
                .border(
                    width = 1.dp,
                    color = if (isImmersive) palette.accent else palette.border.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(10.dp)
                )
                .clickable(onClick = onToggleImmersive),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isImmersive) Icons.Outlined.FullscreenExit else Icons.Outlined.Fullscreen,
                contentDescription = "Immersive mode",
                tint = if (isImmersive) palette.accent else palette.textSecondary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun TelemetryDashboard(
    settings: UserSettings,
    gnss: GnssState,
    basicGnss: BasicGnssTelemetry = BasicGnssTelemetry(),
    dynamics: VehicleDynamicsState,
    rideStats: ActiveRideStats,
    isLandscape: Boolean
) {
    val isImperial = settings.unitSystem == UnitSystem.IMPERIAL
    val rawSpeedKmh = basicGnss.speedKmh.takeIf { basicGnss.freshness == com.roadsense.app.core.model.GnssFreshness.FRESH }
    val speedVal = rawSpeedKmh?.let { if (isImperial) it * 0.621371f else it }
    val maxGauge = if (isImperial) 120f else 180f
    val unitLabel = if (isImperial) "MPH" else "KM/H"
    val accText = when (gnss.fixStatus) {
        GnssFixStatus.FIX_3D -> String.format(Locale.US, "3D FIX • ±%.1f m", gnss.accuracyM)
        GnssFixStatus.FIX_2D -> String.format(Locale.US, "2D FIX • ±%.1f m", gnss.accuracyM)
        GnssFixStatus.STALE -> "GNSS STALE"
        GnssFixStatus.LOST -> "GNSS LOST"
        GnssFixStatus.SEARCHING -> "SEARCHING (${gnss.satellitesUsed}/${gnss.satellitesInView})"
        GnssFixStatus.INERTIAL_SPEED_ESTIMATE -> String.format(Locale.US, "INERTIAL ±%.0f km/h", dynamics.inertialUncertaintyKmh)
        GnssFixStatus.DISABLED -> "GNSS OFF"
        GnssFixStatus.NO_PERMISSION -> "NO PERMISSION"
    }

    val visibleCards = settings.enabledTelemetryCards.filter { card ->
        !(card.twoWheelerOnly && settings.vehicleType == VehicleType.FOUR_WHEELER)
    }

    if (isLandscape) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SpeedometerGauge(
                speedValue = speedVal,
                maxSpeed = maxGauge,
                unitLabel = unitLabel,
                accuracyText = accText,
                modifier = Modifier.weight(0.45f)
            )
            TelemetryCardGrid(
                cards = visibleCards,
                settings = settings,
                gnss = gnss,
                dynamics = dynamics,
                rideStats = rideStats,
                modifier = Modifier.weight(0.55f).fillMaxHeight()
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            SpeedometerGauge(
                speedValue = speedVal,
                maxSpeed = maxGauge,
                unitLabel = unitLabel,
                accuracyText = accText,
                modifier = Modifier.fillMaxWidth(0.86f)
            )
            TelemetryCardGrid(
                cards = visibleCards,
                settings = settings,
                gnss = gnss,
                dynamics = dynamics,
                rideStats = rideStats,
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        }
    }
}

@Composable
private fun TelemetryCardGrid(
    cards: List<TelemetryCardType>,
    settings: UserSettings,
    gnss: GnssState,
    basicGnss: BasicGnssTelemetry = BasicGnssTelemetry(),
    dynamics: VehicleDynamicsState,
    rideStats: ActiveRideStats,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    val isImperial = settings.unitSystem == UnitSystem.IMPERIAL

    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(cards, key = { it.name }) { card ->
            when (card) {
                TelemetryCardType.LEAN_ANGLE -> TelemetryCard(
                    label = card.label,
                    value = dynamics.leanAngleDeg?.let { String.format(Locale.US, "%.1f°", abs(it)) } ?: "—",
                    subtitle = if (dynamics.leanAngleDeg == null) availabilityLabel(dynamics.leanAvailability) else null,
                    icon = Icons.Outlined.Explore,
                    confidence = dynamics.leanConfidence
                )
                TelemetryCardType.G_FORCE -> TelemetryCard(
                    label = card.label,
                    value = dynamics.combinedG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—",
                    subtitle = if (dynamics.combinedG == null) availabilityLabel(dynamics.gForceAvailability) else null,
                    icon = Icons.Outlined.Speed
                )
                TelemetryCardType.LONGITUDINAL_G -> TelemetryCard(
                    label = card.label,
                    value = dynamics.longitudinalG?.let { String.format(Locale.US, "%+.2f G", it) } ?: "—",
                    subtitle = if (dynamics.longitudinalG == null) availabilityLabel(dynamics.gForceAvailability) else null,
                    icon = Icons.Outlined.Speed
                )
                TelemetryCardType.LATERAL_G -> TelemetryCard(
                    label = card.label,
                    value = dynamics.lateralG?.let { String.format(Locale.US, "%.2f G", abs(it)) } ?: "—",
                    subtitle = if (dynamics.lateralG == null) availabilityLabel(dynamics.gForceAvailability) else null,
                    icon = Icons.Outlined.Explore
                )
                TelemetryCardType.ALTITUDE -> {
                    val altM = gnss.altitudeM
                    val altVal = altM?.let { if (isImperial) it * 3.28084 else it }
                    val unit = if (isImperial) "ft" else "m"
                    val refLabel = when (gnss.altitudeReferenceSystem) {
                        com.roadsense.app.core.model.AltitudeReferenceSystem.MSL_ORTHOMETRIC -> "MSL"
                        com.roadsense.app.core.model.AltitudeReferenceSystem.WGS84_ELLIPSOID -> "WGS84"
                        else -> null
                    }
                    TelemetryCard(
                        label = card.label,
                        value = altVal?.let { String.format(Locale.US, "%.0f %s", it, unit) } ?: "—",
                        subtitle = if (altVal == null) "Unavailable" else refLabel,
                        icon = Icons.Outlined.Terrain
                    )
                }
                TelemetryCardType.ROAD_GRADIENT -> TelemetryCard(
                    label = card.label,
                    value = dynamics.roadGradientPct?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "—",
                    subtitle = if (dynamics.roadGradientPct == null) availabilityLabel(dynamics.gradientAvailability) else null,
                    icon = Icons.Outlined.Landscape,
                    confidence = dynamics.gradientConfidence
                )
                TelemetryCardType.ROAD_SURFACE -> {
                    val fixedMounted = settings.calibration.isFixedMount && settings.calibration.isCalibrated
                    val color = when (dynamics.roadSurface) {
                        RoadSurfaceQuality.SMOOTH -> palette.normal
                        RoadSurfaceQuality.MODERATE -> palette.warning
                        RoadSurfaceQuality.ROUGH -> palette.critical
                        RoadSurfaceQuality.UNKNOWN -> palette.textSecondary
                    }
                    TelemetryCard(
                        label = card.label,
                        value = if (!fixedMounted) "—" else dynamics.roadSurface.name.lowercase().replaceFirstChar { it.uppercase() },
                        subtitle = if (!fixedMounted) "Requires fixed mount" else null,
                        icon = Icons.Outlined.Vibration,
                        valueColor = if (fixedMounted) color else palette.textSecondary
                    )
                }
                TelemetryCardType.AVG_SPEED -> {
                    val v = if (isImperial) rideStats.avgSpeedKmh * 0.621371f else rideStats.avgSpeedKmh
                    val u = if (isImperial) "mph" else "km/h"
                    TelemetryCard(
                        label = card.label,
                        value = String.format(Locale.US, "%.0f %s", v, u),
                        icon = Icons.Outlined.Speed
                    )
                }
                TelemetryCardType.MAX_SPEED -> {
                    val v = if (isImperial) rideStats.maxSpeedKmh * 0.621371f else rideStats.maxSpeedKmh
                    val u = if (isImperial) "mph" else "km/h"
                    TelemetryCard(
                        label = card.label,
                        value = String.format(Locale.US, "%.0f %s", v, u),
                        icon = Icons.Outlined.Speed
                    )
                }
                TelemetryCardType.TRIP_DISTANCE -> {
                    val d = if (isImperial) rideStats.distanceMeters / 1609.34 else rideStats.distanceMeters / 1000.0
                    val u = if (isImperial) "mi" else "km"
                    TelemetryCard(
                        label = card.label,
                        value = String.format(Locale.US, "%.2f %s", d, u),
                        icon = Icons.Outlined.Route
                    )
                }
                TelemetryCardType.RIDE_DURATION -> TelemetryCard(
                    label = card.label,
                    value = formatDuration(rideStats.totalDurationMs),
                    icon = Icons.Outlined.Timer
                )
                TelemetryCardType.MOVING_DURATION -> TelemetryCard(
                    label = card.label,
                    value = formatDuration(rideStats.movingDurationMs),
                    icon = Icons.Outlined.Timer
                )
            }
        }
    }
}

@Composable
private fun RoadViewDashboard(
    onImportDestination: (String) -> Unit,
    container: RoadSenseContainer,
    settings: UserSettings,
    gnss: GnssState,
    basicGnss: BasicGnssTelemetry = BasicGnssTelemetry(),
    dynamics: VehicleDynamicsState,
    navState: com.roadsense.app.core.navigation.NavigationUiState,
    routePoints: List<Triple<Double, Double, RoadSurfaceQuality>>,
    allow3dMap: Boolean,
    maxMapFps: Int
) {
    val palette = LocalRoadSensePalette.current
    var is3d by remember(allow3dMap, settings.prefer3dMap) { mutableStateOf(allow3dMap && settings.prefer3dMap) }
    var headingUp by rememberSaveable { mutableStateOf(true) }
    var follow by remember { mutableStateOf(true) }
    var zoomCounter by remember { mutableIntStateOf(0) }
    var zoomRequest by remember { mutableStateOf<Pair<Int, Double>?>(null) }
    var recenterTrigger by remember { mutableIntStateOf(0) }
    var overviewTrigger by remember { mutableIntStateOf(0) }
    val hasGoogleKey by container.apiKeyVault.hasKey.collectAsStateWithLifecycle()

    // Start guidance following the rider. The overview control explicitly pauses follow.
    LaunchedEffect(navState.activeRoute?.destination) {
        if (navState.activeRoute != null) {
            follow = true
            recenterTrigger++
        }
    }

    val isImperial = settings.unitSystem == UnitSystem.IMPERIAL
    val rawSpeedKmh = basicGnss.speedKmh.takeIf { basicGnss.freshness == com.roadsense.app.core.model.GnssFreshness.FRESH }
    val speedVal = rawSpeedKmh?.let { if (isImperial) it * 0.621371f else it }

    Box(modifier = Modifier.fillMaxSize()) {
        RoadSenseMapView(
            latitude = gnss.latitude,
            longitude = gnss.longitude,
            hasPosition = gnss.hasPosition,
            lastKnown = gnss.freshness != com.roadsense.app.core.model.GnssFreshness.FRESH,
            fixTimeMs = gnss.elapsedRealtimeNanos / 1_000_000,
            speedErrorKmh = gnss.speedAccuracyMps?.times(3.6f),
            bearingDeg = gnss.bearingDeg.takeIf { gnss.hasBearing },
            speedKmh = gnss.speedMs.takeIf { gnss.hasSpeed }?.times(3.6f),
            is3dEnabled = is3d,
            headingUp = headingUp,
            followVehicle = follow,
            isDarkStyle = palette.isDark,
            maxFps = maxMapFps,
            accuracyM = gnss.accuracyM,
            routePoints = routePoints,
            navRoute = navState.activeRoute,
            nearbyPlaces = navState.nearbyPlaces,
            googleIdleMap = settings.googleNavigationEnabled && hasGoogleKey && container.googleMapAvailable,
            zoomRequest = zoomRequest,
            recenterTrigger = recenterTrigger,
            overviewTrigger = overviewTrigger,
            onUserMapInteraction = { follow = false },
            modifier = Modifier.fillMaxSize()
        )

        // Top Stack: Navigation Banner / Search + Floating Speed & Heading Cards (never overlaps)
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
        ) {
            NavigationTopOverlay(
                onImportDestination = onImportDestination,
                container = container,
                gnss = gnss,
                settings = settings,
                navState = navState
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                // Floating Speed Instrument Card (Top-Left)
                RoadSenseCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = speedVal?.toInt()?.toString() ?: "—",
                            style = MaterialTheme.typography.displayMedium,
                            color = palette.textPrimary
                        )
                        Text(
                            text = if (isImperial) "mph" else "km/h",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary
                        )
                        GpsFixIndicator(gnss, isImperial)
                    }
                }

                // Compass / Heading-Up Toggle (Top-Right) — always active, even during navigation or when stationary
                RoadSenseCard(onClick = {
                    headingUp = !headingUp
                    follow = true
                }) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Explore,
                            contentDescription = "Heading mode",
                            tint = if (headingUp) palette.accent else palette.textPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = if (headingUp) "HDG" else "N",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textPrimary
                        )
                    }
                }
            }
        }

        // Smooth Zoom +/- + Route Overview + 2D/3D + Recenter Controls (Bottom-Right)
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            RoadSenseCard(onClick = {
                zoomCounter++
                zoomRequest = zoomCounter to 1.0
            }) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = "Zoom in",
                    tint = palette.textPrimary,
                    modifier = Modifier.padding(11.dp).size(20.dp)
                )
            }
            RoadSenseCard(onClick = {
                zoomCounter++
                zoomRequest = zoomCounter to -1.0
            }) {
                Icon(
                    imageVector = Icons.Outlined.Remove,
                    contentDescription = "Zoom out",
                    tint = palette.textPrimary,
                    modifier = Modifier.padding(11.dp).size(20.dp)
                )
            }
            if (navState.activeRoute != null) {
                RoadSenseCard(onClick = {
                    follow = false
                    overviewTrigger++
                }) {
                    Icon(
                        imageVector = Icons.Outlined.Route,
                        contentDescription = "Route overview",
                        tint = palette.accent,
                        modifier = Modifier.padding(11.dp).size(20.dp)
                    )
                }
            }
            RoadSenseCard(onClick = { is3d = !is3d }) {
                Text(
                    text = if (is3d) "3D" else "2D",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = palette.accent,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp)
                )
            }
            RoadSenseCard(onClick = {
                follow = true
                recenterTrigger++
            }) {
                Icon(
                    imageVector = Icons.Outlined.MyLocation,
                    contentDescription = if (follow) "Recenter on vehicle" else "Resume following vehicle",
                    tint = if (follow) palette.accent else palette.textPrimary,
                    modifier = Modifier.padding(11.dp).size(22.dp)
                )
            }
        }

        NavigationBottomEtaPill(
            navState = navState,
            unitSystem = settings.unitSystem,
            onStop = { container.navigationEngine.stopNavigation() },
            modifier = Modifier.align(Alignment.BottomStart).padding(end = 76.dp)
        )
    }
}

@Composable
private fun HybridDashboard(
    container: RoadSenseContainer,
    settings: UserSettings,
    gnss: GnssState,
    basicGnss: BasicGnssTelemetry = BasicGnssTelemetry(),
    dynamics: VehicleDynamicsState,
    rideStats: ActiveRideStats,
    navState: com.roadsense.app.core.navigation.NavigationUiState = com.roadsense.app.core.navigation.NavigationUiState(),
    routePoints: List<Triple<Double, Double, RoadSurfaceQuality>>,
    allow3dMap: Boolean,
    maxMapFps: Int,
    isLandscape: Boolean
) {
    val palette = LocalRoadSensePalette.current
    val hasGoogleKey by container.apiKeyVault.hasKey.collectAsStateWithLifecycle()
    val useGoogleIdleMap = settings.googleNavigationEnabled && hasGoogleKey && container.googleMapAvailable
    val isImperial = settings.unitSystem == UnitSystem.IMPERIAL
    val rawSpeedKmh = basicGnss.speedKmh.takeIf { basicGnss.freshness == com.roadsense.app.core.model.GnssFreshness.FRESH }
    val speedVal = rawSpeedKmh?.let { if (isImperial) it * 0.621371f else it }
    val distVal = if (isImperial) rideStats.distanceMeters / 1609.34 else rideStats.distanceMeters / 1000.0
    val distUnit = if (isImperial) "mi" else "km"
    val headingDeg = absoluteHeading(basicGnss, dynamics)

    if (isLandscape) {
        // Dedicated Landscape Hybrid: Left = Speedometer + Telemetry, Right = Large Map
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(0.42f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RoadSenseCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = speedVal?.toInt()?.toString() ?: "—",
                                style = MaterialTheme.typography.displayMedium,
                                color = palette.textPrimary
                            )
                            Text(
                                text = if (isImperial) "MPH" else "KM/H",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary
                            )
                        }
                        Text(
                            text = headingDeg?.let(::cardinalHeading) ?: "—",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.accent
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TelemetryCard(
                        label = if (settings.vehicleType == VehicleType.TWO_WHEELER) "Lean" else "Lat G",
                        value = if (settings.vehicleType == VehicleType.TWO_WHEELER) {
                            dynamics.leanAngleDeg?.let { String.format(Locale.US, "%.1f°", abs(it)) } ?: "—"
                        } else {
                            dynamics.lateralG?.let { String.format(Locale.US, "%.2f G", abs(it)) } ?: "—"
                        },
                        modifier = Modifier.weight(1f)
                    )
                    TelemetryCard(
                        label = "G-Force",
                        value = dynamics.combinedG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—",
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TelemetryCard(
                        label = "Distance",
                        value = String.format(Locale.US, "%.2f %s", distVal, distUnit),
                        modifier = Modifier.weight(1f)
                    )
                    TelemetryCard(
                        label = "Ride Time",
                        value = formatDuration(rideStats.totalDurationMs),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            RoadSenseMapView(
                latitude = gnss.latitude,
                longitude = gnss.longitude,
                hasPosition = gnss.hasPosition,
                lastKnown = gnss.freshness != com.roadsense.app.core.model.GnssFreshness.FRESH,
                fixTimeMs = gnss.elapsedRealtimeNanos / 1_000_000,
                speedErrorKmh = gnss.speedAccuracyMps?.times(3.6f),
                bearingDeg = gnss.bearingDeg.takeIf { gnss.hasBearing },
                speedKmh = gnss.speedMs.takeIf { gnss.hasSpeed }?.times(3.6f),
                is3dEnabled = allow3dMap && settings.prefer3dMap,
                headingUp = true,
                followVehicle = true,
                isDarkStyle = palette.isDark,
                maxFps = maxMapFps,
                accuracyM = gnss.accuracyM,
                routePoints = routePoints,
                navRoute = navState.activeRoute,
                nearbyPlaces = navState.nearbyPlaces,
                googleIdleMap = useGoogleIdleMap,
                modifier = Modifier
                    .weight(0.58f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, palette.border, RoundedCornerShape(14.dp))
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, palette.border, RoundedCornerShape(14.dp))
            ) {
                RoadSenseMapView(
                    latitude = gnss.latitude,
                    longitude = gnss.longitude,
                    hasPosition = gnss.hasPosition,
                    lastKnown = gnss.freshness != com.roadsense.app.core.model.GnssFreshness.FRESH,
                    fixTimeMs = gnss.elapsedRealtimeNanos / 1_000_000,
                    speedErrorKmh = gnss.speedAccuracyMps?.times(3.6f),
                    bearingDeg = gnss.bearingDeg.takeIf { gnss.hasBearing },
                    speedKmh = gnss.speedMs.takeIf { gnss.hasSpeed }?.times(3.6f),
                    is3dEnabled = allow3dMap && settings.prefer3dMap,
                    headingUp = true,
                    followVehicle = true,
                    isDarkStyle = palette.isDark,
                    maxFps = maxMapFps,
                    accuracyM = gnss.accuracyM,
                    routePoints = routePoints,
                    navRoute = navState.activeRoute,
                    nearbyPlaces = navState.nearbyPlaces,
                    googleIdleMap = useGoogleIdleMap,
                    modifier = Modifier.fillMaxSize()
                )
                RoadSenseCard(modifier = Modifier.align(Alignment.TopStart).padding(12.dp)) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = speedVal?.toInt()?.toString() ?: "—",
                            style = MaterialTheme.typography.displayMedium,
                            color = palette.textPrimary
                        )
                        Text(
                            text = if (isImperial) "mph" else "km/h",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryCard(
                    label = if (settings.vehicleType == VehicleType.TWO_WHEELER) "Lean angle" else "G-Force",
                    value = if (settings.vehicleType == VehicleType.TWO_WHEELER) {
                        dynamics.leanAngleDeg?.let { String.format(Locale.US, "%.1f°", abs(it)) } ?: "—"
                    } else {
                        dynamics.combinedG?.let { String.format(Locale.US, "%.2f G", it) } ?: "—"
                    },
                    modifier = Modifier.weight(1f)
                )
                TelemetryCard(
                    label = "Altitude",
                    value = gnss.altitudeM?.let {
                        val v = if (isImperial) it * 3.28084 else it
                        val u = if (isImperial) "ft" else "m"
                        String.format(Locale.US, "%.0f %s", v, u)
                    } ?: "—",
                    subtitle = if (gnss.altitudeM != null && gnss.altitudeReferenceSystem == com.roadsense.app.core.model.AltitudeReferenceSystem.MSL_ORTHOMETRIC) "MSL" else null,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryCard(
                    label = "Trip distance",
                    value = String.format(Locale.US, "%.2f %s", distVal, distUnit),
                    modifier = Modifier.weight(1f)
                )
                TelemetryCard(
                    label = "Ride duration",
                    value = formatDuration(rideStats.totalDurationMs),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun MinimalDashboard(
    settings: UserSettings,
    gnss: GnssState,
    basicGnss: BasicGnssTelemetry = BasicGnssTelemetry(),
    dynamics: VehicleDynamicsState,
    rideStats: ActiveRideStats,
    isLandscape: Boolean = false
) {
    val isImperial = settings.unitSystem == UnitSystem.IMPERIAL
    val rawSpeedKmh = basicGnss.speedKmh ?: 0f
    val speedVal = rawSpeedKmh?.let { if (isImperial) it * 0.621371f else it }
    val distVal = if (isImperial) rideStats.distanceMeters / 1609.34 else rideStats.distanceMeters / 1000.0
    val headingText = absoluteHeading(basicGnss, dynamics)?.let { cardinalHeading(it) } ?: "—"
    val gnssTime = if (gnss.timestampMs > 0L && (gnss.fixStatus == GnssFixStatus.FIX_2D || gnss.fixStatus == GnssFixStatus.FIX_3D)) {
        com.roadsense.app.ui.components.formatGnssTime(gnss.timestampMs)
    } else {
        when (gnss.fixStatus) {
            GnssFixStatus.SEARCHING -> "SEARCHING"
            GnssFixStatus.DISABLED -> "OFF"
            GnssFixStatus.NO_PERMISSION -> "NO PERM"
            GnssFixStatus.STALE -> "STALE"
            GnssFixStatus.LOST -> "LOST"
            else -> "EST"
        }
    }

    if (isLandscape) {
        Row(
            modifier = Modifier.fillMaxSize().background(Color.Black).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = speedVal?.toInt()?.toString() ?: "—",
                    style = MaterialTheme.typography.displayLarge.copy(fontSize = 86.sp, lineHeight = 88.sp),
                    color = RoadSenseColors.RacingOrange
                )
                Text(
                    text = if (isImperial) "MPH • $headingText" else "KM/H • $headingText",
                    style = MaterialTheme.typography.titleMedium,
                    color = RoadSenseColors.TextSecondaryDark
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = String.format(Locale.US, "%.2f", distVal),
                        style = MaterialTheme.typography.headlineLarge,
                        color = RoadSenseColors.TextPrimaryDark
                    )
                    Text(
                        text = if (isImperial) "MILES" else "KM",
                        style = MaterialTheme.typography.labelSmall,
                        color = RoadSenseColors.TextSecondaryDark
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = formatDuration(rideStats.totalDurationMs),
                        style = MaterialTheme.typography.headlineLarge,
                        color = RoadSenseColors.TextPrimaryDark
                    )
                    Text(
                        text = "DURATION",
                        style = MaterialTheme.typography.labelSmall,
                        color = RoadSenseColors.TextSecondaryDark
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = gnssTime,
                        style = MaterialTheme.typography.titleMedium,
                        color = RoadSenseColors.NormalGreen
                    )
                    Text(
                        text = if (gnss.timestampMs > 0L) "GNSS TIME" else "GNSS",
                        style = MaterialTheme.typography.labelSmall,
                        color = RoadSenseColors.TextSecondaryDark
                    )
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().background(Color.Black).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = speedVal?.toInt()?.toString() ?: "—",
                style = MaterialTheme.typography.displayLarge.copy(fontSize = 112.sp, lineHeight = 116.sp),
                color = RoadSenseColors.RacingOrange
            )
            Text(
                text = if (isImperial) "MPH • $headingText" else "KM/H • $headingText",
                style = MaterialTheme.typography.titleMedium,
                color = RoadSenseColors.TextSecondaryDark
            )
            Spacer(modifier = Modifier.height(32.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = String.format(Locale.US, "%.2f", distVal),
                        style = MaterialTheme.typography.headlineLarge,
                        color = RoadSenseColors.TextPrimaryDark
                    )
                    Text(
                        text = if (isImperial) "MILES" else "KM",
                        style = MaterialTheme.typography.labelSmall,
                        color = RoadSenseColors.TextSecondaryDark
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = formatDuration(rideStats.totalDurationMs),
                        style = MaterialTheme.typography.headlineLarge,
                        color = RoadSenseColors.TextPrimaryDark
                    )
                    Text(
                        text = "DURATION",
                        style = MaterialTheme.typography.labelSmall,
                        color = RoadSenseColors.TextSecondaryDark
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = gnssTime,
                        style = MaterialTheme.typography.titleMedium,
                        color = RoadSenseColors.NormalGreen
                    )
                    Text(
                        text = if (gnss.timestampMs > 0L) "GNSS TIME" else "GNSS",
                        style = MaterialTheme.typography.labelSmall,
                        color = RoadSenseColors.TextSecondaryDark
                    )
                }
            }
        }
    }
}

@Composable
private fun RideControlBar(
    recordingState: RecordingState,
    isCompact: Boolean = false,
    onStart: () -> Unit,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    val btnHeight = if (isCompact) 42.dp else 54.dp
    var lastTapMonoMs by remember { mutableStateOf(0L) }

    fun guardTap(action: () -> Unit) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastTapMonoMs >= 900L) {
            lastTapMonoMs = now
            action()
        }
    }

    if (recordingState == RecordingState.IDLE) {
        Button(
            onClick = { guardTap(onStart) },
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accent,
                contentColor = Color.Black
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = modifier.fillMaxWidth().height(btnHeight)
        ) {
            Icon(Icons.Outlined.PlayArrow, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text("Start ride", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
        }
    } else {
        val activeHeight = if (isCompact) 42.dp else 52.dp
        val isTransitioning = recordingState == RecordingState.STARTING || recordingState == RecordingState.STOPPING
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = { guardTap(onPauseResume) },
                enabled = !isTransitioning,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.surfaceElevated,
                    contentColor = palette.textPrimary
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).height(activeHeight)
            ) {
                Icon(
                    imageVector = if (recordingState == RecordingState.RECORDING) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    contentDescription = null
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (recordingState == RecordingState.RECORDING) "Pause" else "Resume")
            }
            Button(
                onClick = { guardTap(onStop) },
                enabled = !isTransitioning,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = Color.Black
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).height(activeHeight)
            ) {
                Icon(Icons.Outlined.Stop, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("End ride", fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun availabilityLabel(state: AvailabilityState): String = when (state) {
    AvailabilityState.REQUIRES_FIXED_MOUNT -> "Requires fixed mount"
    AvailabilityState.UNCALIBRATED -> "Uncalibrated"
    AvailabilityState.STALE -> "Stale"
    AvailabilityState.INSUFFICIENT_DATA -> "Insufficient data"
    AvailabilityState.DISABLED_BY_POWER_POLICY -> "Power policy"
    AvailabilityState.DISABLED_BY_USER -> "Disabled"
    AvailabilityState.UNSUPPORTED_HARDWARE -> "Unsupported"
    AvailabilityState.LEGACY_UNKNOWN -> "Legacy ride"
    else -> "Unavailable"
}


@Composable
private fun GpsFixIndicator(gnss: GnssState, imperial: Boolean) {
    val palette = LocalRoadSensePalette.current
    val live = gnss.hasPosition && gnss.freshness == GnssFreshness.FRESH
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(gnss.elapsedRealtimeNanos, live) {
        if (live) {
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(420))
        } else pulse.snapTo(0f)
    }
    val color = if (live) palette.normal else palette.warning
    val label = when {
        live && gnss.accuracyM.isFinite() && gnss.accuracyM > 0 -> {
            val distance = if (imperial) gnss.accuracyM * 3.28084f else gnss.accuracyM
            "GPS ±${distance.roundToInt()} ${if (imperial) "ft" else "m"}"
        }
        live -> "GPS live"
        gnss.freshness == GnssFreshness.STALE -> "Last known"
        gnss.fixStatus == GnssFixStatus.DISABLED -> "Location off"
        gnss.fixStatus == GnssFixStatus.NO_PERMISSION -> "Location permission needed"
        gnss.freshness == GnssFreshness.LOST -> "GPS lost"
        else -> "Locating…"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(Modifier.size(12.dp)) {
            val intensity = pulse.value
            drawCircle(color.copy(alpha = intensity * 0.35f), radius = size.minDimension * (0.5f - intensity * 0.22f))
            drawCircle(color, radius = size.minDimension * 0.22f)
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
    }
}

private fun absoluteHeading(basic: BasicGnssTelemetry, dynamics: VehicleDynamicsState): Float? {
    val course = basic.courseDeg.takeIf {
        basic.freshness == com.roadsense.app.core.model.GnssFreshness.FRESH && (basic.speedKmh ?: 0f) > 5.4f
    }
    return course ?: dynamics.headingDeg.takeIf {
        dynamics.headingSource == com.roadsense.app.core.model.HeadingSource.MAGNETIC_NORTH
    }
}
