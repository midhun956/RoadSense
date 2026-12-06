package com.roadsense.app.core.navigation

import android.os.SystemClock
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.location.GnssLocationSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class NavigationStatus {
    IDLE,
    COMPUTING_ROUTE,
    NAVIGATING,
    REROUTING,
    ARRIVED,
    ERROR_FALLBACK
}

data class NavigationUiState(
    val status: NavigationStatus = NavigationStatus.IDLE,
    val activeRoute: NavRoute? = null,
    val currentStepIndex: Int = 0,
    val currentManeuver: NavManeuver = NavManeuver.UNKNOWN,
    val currentInstruction: String = "",
    val nextManeuver: NavManeuver? = null,
    val distanceToNextTurnMeters: Int = 0,
    val remainingDistanceMeters: Int = 0,
    val remainingDurationSeconds: Int = 0,
    val trafficDelaySeconds: Int = 0,
    val isTwoWheelerRoute: Boolean = true,
    val isOffRoute: Boolean = false,
    val rerouteCount: Int = 0,
    val statusMessage: String? = null,
    val nearbyPlaces: List<PlaceSuggestion> = emptyList()
)

/**
 * Pure-Kotlin geometry helpers for route snapping, remaining distance, and off-route detection.
 */
object RouteGeometry {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2.0 * EARTH_RADIUS_M * atan2(sqrt(a), sqrt(1.0 - a))
    }

    /**
     * Approximate distance in meters from point P to segment AB using local equirectangular projection.
     */
    fun distanceToSegmentMeters(
        pLat: Double,
        pLon: Double,
        aLat: Double,
        aLon: Double,
        bLat: Double,
        bLon: Double
    ): Double {
        val cosLat = cos(pLat * PI / 180.0)
        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cosLat
        val ax = (aLon - pLon) * mPerDegLon
        val ay = (aLat - pLat) * mPerDegLat
        val bx = (bLon - pLon) * mPerDegLon
        val by = (bLat - pLat) * mPerDegLat
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-6) return sqrt(ax * ax + ay * ay)
        val t = (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
        val cx = ax + t * dx
        val cy = ay + t * dy
        return sqrt(cx * cx + cy * cy)
    }

    fun minDistanceToPolylineMeters(lat: Double, lon: Double, poly: List<NavLatLng>): Double {
        if (poly.isEmpty()) return Double.MAX_VALUE
        if (poly.size == 1) return haversineMeters(lat, lon, poly[0].lat, poly[0].lon)
        var best = Double.MAX_VALUE
        for (i in 0 until poly.size - 1) {
            val d = distanceToSegmentMeters(lat, lon, poly[i].lat, poly[i].lon, poly[i + 1].lat, poly[i + 1].lon)
            if (d < best) best = d
        }
        return best
    }

    /** Project the fix onto the closest segment and measure the road still ahead of it. */
    fun remainingMeters(lat: Double, lon: Double, poly: List<NavLatLng>, fallback: Int): Int {
        if (poly.size < 2) return poly.firstOrNull()?.let {
            haversineMeters(lat, lon, it.lat, it.lon).toInt()
        } ?: fallback
        val lonScale = cos(Math.toRadians(lat))
        var length = 0.0
        var along = 0.0
        var best = Double.POSITIVE_INFINITY
        for (i in 1 until poly.size) {
            val a = poly[i - 1]
            val b = poly[i]
            val dx = Math.IEEEremainder(b.lon - a.lon, 360.0) * lonScale
            val dy = b.lat - a.lat
            val squared = dx * dx + dy * dy
            if (squared == 0.0) continue
            val x = Math.IEEEremainder(lon - a.lon, 360.0) * lonScale
            val y = lat - a.lat
            val fraction = ((x * dx + y * dy) / squared).coerceIn(0.0, 1.0)
            val offsetX = x - fraction * dx
            val offsetY = y - fraction * dy
            val distance = offsetX * offsetX + offsetY * offsetY
            val segment = haversineMeters(a.lat, a.lon, b.lat, b.lon)
            if (distance < best) {
                best = distance
                along = length + fraction * segment
            }
            length += segment
        }
        return (length - along).toInt()
    }
}

/**
 * Turn-by-turn navigation state machine driven by [GnssLocationEngine] and [GoogleRoutesAndPlacesClient].
 * Completely decoupled from [com.roadsense.app.service.RideRecordingService] so any API/network/key failure
 * falls back cleanly to MapLibre free-drive without ever interrupting ride recording.
 */
class NavigationEngine(
    private val client: GoogleRoutesAndPlacesClient,
    private val gnssEngine: GnssLocationEngine,
    private val scope: CoroutineScope,
    private val freeOsmClient: FreeOsmRoutingClient = FreeOsmRoutingClient()
) {
    companion object {
        private const val CONSUMER_ID = "NavigationEngine"
        private const val OFF_ROUTE_THRESHOLD_M = 45.0
        private const val OFF_ROUTE_CONSECUTIVE_FIXES = 4
        private const val REROUTE_COOLDOWN_MS = 15_000L
        private const val ARRIVAL_THRESHOLD_M = 30.0
        private const val STEP_ADVANCE_THRESHOLD_M = 28.0
    }

    private val _uiState = MutableStateFlow(NavigationUiState())
    val uiState: StateFlow<NavigationUiState> = _uiState.asStateFlow()

    private var gnssJob: Job? = null
    private var routeJob: Job? = null
    private var offRouteCount = 0
    private var lastRerouteMonoMs = 0L

    @Synchronized
    fun startNavigationTo(
        destLat: Double,
        destLon: Double,
        destName: String,
        isTwoWheeler: Boolean,
        preferGoogle: Boolean = true
    ) {
        stopNavigation()
        val gnss = gnssEngine.gnssState.value
        if (!gnss.hasPosition || gnss.freshness == GnssFreshness.UNAVAILABLE) {
            _uiState.update {
                it.copy(
                    status = NavigationStatus.ERROR_FALLBACK,
                    statusMessage = "Waiting for live GPS position before starting route"
                )
            }
            return
        }

        val staleNote = if (gnss.freshness != GnssFreshness.FRESH) " (using last known fix)" else ""
        _uiState.update {
            it.copy(
                status = NavigationStatus.COMPUTING_ROUTE,
                isTwoWheelerRoute = isTwoWheeler,
                statusMessage = "Calculating ${if (isTwoWheeler) "two-wheeler" else "car"} route$staleNote…"
            )
        }

        routeJob = scope.launch(Dispatchers.Default) {
            val res = computeRouteWithFallback(gnss.latitude, gnss.longitude, destLat, destLon, destName, isTwoWheeler, preferGoogle)
            synchronized(this@NavigationEngine) {
                if (!isActive) return@launch
                when (res) {
                    is NavApiResult.Success -> applyNewRoute(res.data, isReroute = false)
                    is NavApiResult.InvalidKey -> fallbackError(res.message)
                    is NavApiResult.QuotaExhausted -> fallbackError(res.message)
                    is NavApiResult.NetworkError -> fallbackError(res.message)
                    is NavApiResult.NoRoute -> fallbackError(res.message)
                }
            }
        }
    }

    private suspend fun computeRouteWithFallback(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double,
        destName: String,
        isTwoWheeler: Boolean,
        preferGoogle: Boolean
    ): NavApiResult<NavRoute> {
        if (preferGoogle) {
            val gRes = client.computeRoute(originLat, originLon, destLat, destLon, destName, isTwoWheeler)
            if (gRes is NavApiResult.Success || gRes is NavApiResult.NoRoute) return gRes
            // Fall back automatically to free OSRM on InvalidKey / QuotaExhausted / NetworkError
        }
        return freeOsmClient.computeRoute(originLat, originLon, destLat, destLon, destName)
    }

    fun loadNearbyPlaces(lat: Double, lon: Double) {
        scope.launch(Dispatchers.Default) {
            when (val res = client.searchNearbyPlaces(lat, lon)) {
                is NavApiResult.Success -> _uiState.update { it.copy(nearbyPlaces = res.data) }
                else -> Unit // Silently fall back to default OpenFreeMap without disrupting map
            }
        }
    }

    fun clearNearbyPlaces() {
        _uiState.update { it.copy(nearbyPlaces = emptyList()) }
    }

    @Synchronized
    fun stopNavigation() {
        routeJob?.cancel()
        routeJob = null
        gnssJob?.cancel()
        gnssJob = null
        gnssEngine.removeConsumer(CONSUMER_ID)
        offRouteCount = 0
        _uiState.value = NavigationUiState(nearbyPlaces = _uiState.value.nearbyPlaces)
    }

    private fun applyNewRoute(route: NavRoute, isReroute: Boolean) {
        offRouteCount = 0
        val firstStep = route.steps.firstOrNull()
        val secondStep = route.steps.getOrNull(1)
        val delaySec = (route.totalDurationSeconds - route.staticDurationSeconds).coerceAtLeast(0)

        _uiState.update { cur ->
            cur.copy(
                status = NavigationStatus.NAVIGATING,
                activeRoute = route,
                currentStepIndex = 0,
                currentManeuver = secondStep?.maneuver ?: NavManeuver.ARRIVE,
                currentInstruction = secondStep?.instruction ?: "Arrive at ${route.destinationName}",
                nextManeuver = route.steps.getOrNull(2)?.maneuver,
                distanceToNextTurnMeters = firstStep?.distanceMeters ?: route.totalDistanceMeters,
                remainingDistanceMeters = route.totalDistanceMeters,
                remainingDurationSeconds = route.totalDurationSeconds,
                trafficDelaySeconds = delaySec,
                isOffRoute = false,
                rerouteCount = if (isReroute) cur.rerouteCount + 1 else 0,
                statusMessage = if (isReroute) "Route updated" else null
            )
        }

        if (gnssJob == null) {
            gnssEngine.addConsumer(CONSUMER_ID)
            gnssJob = scope.launch(Dispatchers.Default) {
                gnssEngine.locationSamples.collect { sample ->
                    onLocationSample(sample)
                }
            }
        }
    }

    /**
     * Advances active step, updates remaining distance/ETA, checks arrival & off-route rerouting.
     * Exposed internally for deterministic JVM unit testing.
     */
    @Synchronized
    internal fun onLocationSample(sample: GnssLocationSample) {
        val state = _uiState.value
        val route = state.activeRoute ?: return
        if (state.status != NavigationStatus.NAVIGATING && state.status != NavigationStatus.REROUTING) return

        val destDist = RouteGeometry.haversineMeters(
            sample.latitude, sample.longitude,
            route.roadEndpoint.lat, route.roadEndpoint.lon
        )
        var stepIdx = state.currentStepIndex.coerceIn(0, route.steps.lastIndex.coerceAtLeast(0))
        fun distanceAhead(index: Int): Int {
            val step = route.steps.getOrNull(index)
            return RouteGeometry.remainingMeters(sample.latitude, sample.longitude,
                step?.polyline ?: route.fullPolyline, step?.distanceMeters ?: destDist.toInt())
        }
        var updatedTurnDist = distanceAhead(stepIdx)
        val currentEnd = route.steps.getOrNull(stepIdx)?.polyline?.lastOrNull()
        if (stepIdx < route.steps.lastIndex && updatedTurnDist <= STEP_ADVANCE_THRESHOLD_M &&
            currentEnd != null && RouteGeometry.haversineMeters(
                sample.latitude, sample.longitude, currentEnd.lat, currentEnd.lon
            ) <= STEP_ADVANCE_THRESHOLD_M
        ) {
            stepIdx++
            updatedTurnDist = distanceAhead(stepIdx)
        }
        val activeStep = route.steps.getOrNull(stepIdx)
        val nextStep = route.steps.getOrNull(stepIdx + 1)
        var remDist = updatedTurnDist
        var remDur = if (activeStep != null && activeStep.distanceMeters > 0) {
            (activeStep.durationSeconds * (updatedTurnDist.toDouble() / activeStep.distanceMeters).coerceIn(0.0, 1.0)).toInt()
        } else 0
        for (i in (stepIdx + 1) until route.steps.size) {
            remDist += route.steps[i].distanceMeters
            remDur += route.steps[i].durationSeconds
        }
        if (destDist <= ARRIVAL_THRESHOLD_M && remDist <= ARRIVAL_THRESHOLD_M) {
            routeJob?.cancel()
            _uiState.update {
                it.copy(
                    status = NavigationStatus.ARRIVED,
                    currentManeuver = NavManeuver.ARRIVE,
                    currentInstruction = if (route.accessDistanceMeters >= 50) "Reached road access for ${route.destinationName}"
                        else "Arrived at ${route.destinationName}",
                    distanceToNextTurnMeters = 0,
                    remainingDistanceMeters = 0,
                    remainingDurationSeconds = 0,
                    isOffRoute = false,
                    statusMessage = "You have arrived"
                )
            }
            gnssJob?.cancel()
            gnssJob = null
            gnssEngine.removeConsumer(CONSUMER_ID)
            return
        }

        // Off-route check
        val distFromRoute = RouteGeometry.minDistanceToPolylineMeters(
            sample.latitude, sample.longitude, route.fullPolyline
        )
        val accurateFix = sample.horizontalAccuracyM < 25f
        val offRouteNow = accurateFix && distFromRoute > OFF_ROUTE_THRESHOLD_M
        if (offRouteNow) {
            offRouteCount++
        } else if (accurateFix) {
            offRouteCount = 0
        }

        _uiState.update {
            it.copy(
                currentStepIndex = stepIdx,
                currentManeuver = nextStep?.maneuver ?: NavManeuver.ARRIVE,
                currentInstruction = nextStep?.instruction ?: "Arrive at ${route.destinationName}",
                nextManeuver = route.steps.getOrNull(stepIdx + 2)?.maneuver,
                distanceToNextTurnMeters = updatedTurnDist.coerceAtLeast(0),
                remainingDistanceMeters = remDist.coerceAtLeast(0),
                remainingDurationSeconds = remDur.coerceAtLeast(0),
                isOffRoute = offRouteNow
            )
        }

        val nowMono = SystemClock.elapsedRealtime()
        if (offRouteCount >= OFF_ROUTE_CONSECUTIVE_FIXES &&
            state.status == NavigationStatus.NAVIGATING &&
            (nowMono - lastRerouteMonoMs) >= REROUTE_COOLDOWN_MS
        ) {
            lastRerouteMonoMs = nowMono
            triggerReroute(sample.latitude, sample.longitude, route)
        }
    }

    private fun triggerReroute(lat: Double, lon: Double, oldRoute: NavRoute) {
        _uiState.update { it.copy(status = NavigationStatus.REROUTING, statusMessage = "Rerouting…") }
        val preferGoogle = !oldRoute.travelMode.startsWith("OSM_")
        val isTwoWheeler = oldRoute.travelMode.contains("TWO_WHEELER")
        routeJob = scope.launch(Dispatchers.Default) {
            val res = computeRouteWithFallback(
                lat, lon,
                oldRoute.destination.lat, oldRoute.destination.lon,
                oldRoute.destinationName,
                isTwoWheeler,
                preferGoogle
            )
            synchronized(this@NavigationEngine) {
                if (!isActive) return@launch
                finishReroute(res)
            }
        }
    }

    private fun finishReroute(res: NavApiResult<NavRoute>) {
        val message = when (res) {
            is NavApiResult.Success -> return applyNewRoute(res.data, isReroute = true)
            is NavApiResult.InvalidKey -> res.message
            is NavApiResult.QuotaExhausted -> res.message
            is NavApiResult.NetworkError -> "Rerouting unavailable. Showing previous route."
            is NavApiResult.NoRoute -> "No alternate route found"
        }
        _uiState.update { it.copy(status = NavigationStatus.NAVIGATING, statusMessage = message) }
    }

    private fun fallbackError(message: String) {
        gnssJob?.cancel()
        gnssJob = null
        gnssEngine.removeConsumer(CONSUMER_ID)
        _uiState.update {
            it.copy(
                status = NavigationStatus.ERROR_FALLBACK,
                activeRoute = null,
                statusMessage = "$message (Free-drive map active)"
            )
        }
    }
}
