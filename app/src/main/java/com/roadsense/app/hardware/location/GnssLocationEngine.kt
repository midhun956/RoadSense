package com.roadsense.app.hardware.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.roadsense.app.core.altitude.AltitudeEstimator
import com.roadsense.app.core.model.AltitudeConversionStatus
import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.BasicGnssTelemetry
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MeasurementSource
import com.roadsense.app.hardware.power.PowerProfileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArraySet

data class GnssLocationSample(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double?,
    val ellipsoidalAltitudeM: Double? = altitudeM,
    val mslAltitudeM: Double? = null,
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val verticalAccuracyM: Float?,
    val mslVerticalAccuracyM: Float? = null,
    val altitudeSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val altitudeReferenceSystem: AltitudeReferenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID,
    val altitudeConversionStatus: AltitudeConversionStatus = AltitudeConversionStatus.UNAVAILABLE,
    val geoidModelName: String? = null,
    val speedMs: Float,
    val hasSpeed: Boolean,
    val estimatedSpeedMs: Float? = null,
    val isSpeedEstimated: Boolean = false,
    val speedAccuracyMps: Float?,
    val bearingDeg: Float,
    val hasBearing: Boolean,
    val bearingAccuracyDeg: Float?,
    val horizontalAccuracyM: Float,
    val timestampMs: Long,
    val elapsedRealtimeNanos: Long
)

/**
 * Pure Android [LocationManager] + [GnssStatus] engine.
 * - Separates location fixes from satellite status updates (satellite updates never trigger track points).
 * - Deduplicates fixes by monotonic [elapsedRealtimeNanos].
 * - Tracks fix freshness (FRESH -> STALE -> LOST) and exposes an independent [basicTelemetry] pipeline.
 * - Provides validated coordinate-based speed fallback when GNSS Doppler speed is missing.
 */
class GnssLocationEngine(
    private val context: Context,
    private val powerProfileManager: PowerProfileManager,
    private val scope: CoroutineScope,
    private val altitudeEstimator: AltitudeEstimator = AltitudeEstimator(context)
) {
    companion object {
        private const val STALE_THRESHOLD_MS = 3_500L
        private const val LOST_THRESHOLD_MS = 8_500L
        private const val MAX_BATCH_AGE_MS = 10_000L
        private const val CLOCK_SKEW_TOLERANCE_NS = 1_000_000_000L
        private const val RECOVERY_INTERVAL_MS = 20_000L
        private const val MAX_ACCEPTED_ACCURACY_M = 100f
    }

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val consumers = CopyOnWriteArraySet<String>()
    private val speedFallback = CoordinateSpeedFallback()
    @Volatile private var isListening = false
    @Volatile private var lastFixElapsedNanos = 0L
    @Volatile private var lastGpsFixElapsedNanos = 0L
    @Volatile var droppedSampleCount = 0L
        private set
    private var currentIntervalMs = 1000L
    private var currentMinDistM = 0f
    private var acquisitionGeneration = 0L
    private var lastPublishedElapsedNanos = 0L
    private var stationarySinceElapsedMs = 0L
    private var lastRecoveryAttemptMs = 0L
    private var isStationaryThrottled = false
    private var watchdogJob: Job? = null

    private val _gnssState = MutableStateFlow(GnssState())
    val gnssState: StateFlow<GnssState> = _gnssState.asStateFlow()

    private val _basicTelemetry = MutableStateFlow(BasicGnssTelemetry())
    val basicTelemetry: StateFlow<BasicGnssTelemetry> = _basicTelemetry.asStateFlow()

    private val _locationSamples = MutableSharedFlow<GnssLocationSample>(extraBufferCapacity = 64)
    val locationSamples: SharedFlow<GnssLocationSample> = _locationSamples.asSharedFlow()

    private val locationListener = LocationListener { location ->
        onNewLocation(location, isPrimaryGps = true)
    }

    private val fallbackLocationListener = LocationListener { location ->
        onNewLocation(location, isPrimaryGps = false)
    }

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            if (!isListening) return
            var used = 0
            val total = status.satelliteCount
            for (i in 0 until total) {
                if (status.usedInFix(i)) used++
            }
            _gnssState.update { it.copy(satellitesUsed = used, satellitesInView = total) }
        }
    }

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun addConsumer(consumerId: String) {
        consumers.add(consumerId)
        reconcile()
    }

    @Synchronized
    fun removeConsumer(consumerId: String) {
        consumers.remove(consumerId)
        reconcile()
    }

    @Synchronized
    fun refreshProfile(isStationary: Boolean = isStationaryThrottled) {
        if (isListening) {
            val (intervalMs, minDist) = powerProfileManager.effectiveGnssParams(isStationary)
            if (intervalMs != currentIntervalMs || minDist != currentMinDistM) {
                requestUpdates(intervalMs, minDist)
            }
        }
    }

    private fun reconcile() {
        if (!hasLocationPermission()) {
            _gnssState.update { it.copy(fixStatus = GnssFixStatus.NO_PERMISSION, freshness = GnssFreshness.UNAVAILABLE) }
            _basicTelemetry.value = BasicGnssTelemetry(
                speedAvailability = AvailabilityState.UNAVAILABLE,
                freshness = GnssFreshness.UNAVAILABLE
            )
            stopUpdates()
            return
        }
        val gpsEnabled = runCatching { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
        val netEnabled = runCatching { locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
        if (!gpsEnabled && !netEnabled) {
            _gnssState.update { it.copy(fixStatus = GnssFixStatus.DISABLED, freshness = GnssFreshness.UNAVAILABLE) }
            _basicTelemetry.value = BasicGnssTelemetry(
                speedAvailability = AvailabilityState.UNAVAILABLE,
                freshness = GnssFreshness.UNAVAILABLE
            )
            stopUpdates()
            return
        }
        if (consumers.isEmpty()) {
            stopUpdates()
        } else if (!isListening) {
            val (intervalMs, minDist) = powerProfileManager.effectiveGnssParams(isStationary = false)
            startUpdates(intervalMs, minDist)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startUpdates(intervalMs: Long, minDistM: Float) {
        if (!hasLocationPermission()) return
        currentIntervalMs = intervalMs
        currentMinDistM = minDistM
        isListening = true
        isStationaryThrottled = false
        stationarySinceElapsedMs = 0L
        lastRecoveryAttemptMs = SystemClock.elapsedRealtime()
        lastFixElapsedNanos = 0L
        lastGpsFixElapsedNanos = 0L
        speedFallback.reset()
        _gnssState.update { it.copy(fixStatus = GnssFixStatus.SEARCHING, freshness = GnssFreshness.ACQUIRING) }

        seedLastKnownLocation()
        requestUpdates(intervalMs, minDistM)
        runCatching { locationManager.registerGnssStatusCallback(gnssStatusCallback, null) }
        startWatchdog()
    }

    @SuppressLint("MissingPermission")
    private fun seedLastKnownLocation() {
        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val best = providers.mapNotNull { p ->
            runCatching { locationManager.getLastKnownLocation(p) }.getOrNull()
        }.filter { loc ->
            val ageSec = (nowNanos - loc.elapsedRealtimeNanos) / 1_000_000_000L
            ageSec in 0L..600L && loc.latitude in -90.0..90.0 && loc.longitude in -180.0..180.0
        }.maxByOrNull { it.elapsedRealtimeNanos }

        if (best != null) {
            _gnssState.update {
                it.copy(
                    fixStatus = GnssFixStatus.FIX_2D,
                    freshness = GnssFreshness.STALE,
                    latitude = best.latitude,
                    longitude = best.longitude,
                    hasPosition = true,
                    elapsedRealtimeNanos = best.elapsedRealtimeNanos,
                    sampleAgeMs = (nowNanos - best.elapsedRealtimeNanos) / 1_000_000L,
                    accuracyM = if (best.hasAccuracy()) best.accuracy else 50f
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestUpdates(intervalMs: Long, minDistM: Float) {
        currentIntervalMs = intervalMs
        currentMinDistM = minDistM
        runCatching {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, intervalMs, minDistM, locationListener, Looper.getMainLooper()
                )
            }
        }
        val fallbackProvider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            locationManager.allProviders.contains(LocationManager.FUSED_PROVIDER)
        ) {
            LocationManager.FUSED_PROVIDER
        } else {
            LocationManager.NETWORK_PROVIDER
        }
        runCatching {
            if (locationManager.isProviderEnabled(fallbackProvider)) {
                locationManager.requestLocationUpdates(
                    fallbackProvider, maxOf(intervalMs, 2000L), minDistM, fallbackLocationListener, Looper.getMainLooper()
                )
            }
        }
    }

    private fun stopUpdates() {
        isListening = false
        acquisitionGeneration++
        lastFixElapsedNanos = 0L
        lastGpsFixElapsedNanos = 0L
        lastPublishedElapsedNanos = 0L
        speedFallback.reset()
        val status = _gnssState.value.fixStatus
        _gnssState.value = GnssState(fixStatus = when (status) {
            GnssFixStatus.NO_PERMISSION, GnssFixStatus.DISABLED -> status
            else -> GnssState().fixStatus
        })
        _basicTelemetry.value = BasicGnssTelemetry()
        watchdogJob?.cancel()
        watchdogJob = null
        runCatching { locationManager.removeUpdates(locationListener) }
        runCatching { locationManager.removeUpdates(fallbackLocationListener) }
        runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.Main.immediate) {
            while (isListening) {
                delay(1_000L)
                val nowNanos = SystemClock.elapsedRealtimeNanos()
                val nowMonoMs = SystemClock.elapsedRealtime()
                val lastNanos = lastFixElapsedNanos.takeIf { it > 0 } ?: _gnssState.value.elapsedRealtimeNanos
                val ageMs = if (lastNanos > 0L) ((nowNanos - lastNanos) / 1_000_000L).coerceAtLeast(0L) else Long.MAX_VALUE

                // Attempt low-frequency re-registration if enabled providers go silently stalled.
                if (ageMs >= RECOVERY_INTERVAL_MS && (nowMonoMs - lastRecoveryAttemptMs) >= RECOVERY_INTERVAL_MS && hasLocationPermission()) {
                    lastRecoveryAttemptMs = nowMonoMs
                    val gpsOn = runCatching { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
                    val netOn = runCatching { locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)
                    if (gpsOn || netOn) {
                        requestUpdates(currentIntervalMs, currentMinDistM)
                    }
                }

                if (lastNanos == 0L) continue
                when {
                    ageMs >= maxOf(LOST_THRESHOLD_MS, currentIntervalMs * 2 + 1_000L) -> {
                        synchronized(this@GnssLocationEngine) { speedFallback.reset() }
                        _gnssState.update {
                            it.copy(
                                fixStatus = GnssFixStatus.LOST,
                                freshness = GnssFreshness.LOST,
                                sampleAgeMs = ageMs,
                                speedMs = 0f, hasSpeed = false, estimatedSpeedMs = null, isSpeedEstimated = false,
                                hasBearing = false, hasPosition = false,
                                altitudeM = null, ellipsoidalAltitudeM = null, mslAltitudeM = null
                            )
                        }
                        _basicTelemetry.update {
                            it.copy(
                                speedKmh = null,
                                isSpeedEstimated = false,
                                speedAvailability = AvailabilityState.STALE,
                                freshness = GnssFreshness.LOST,
                                sampleAgeMs = ageMs
                            )
                        }
                    }
                    ageMs >= STALE_THRESHOLD_MS -> {
                        _gnssState.update {
                            it.copy(
                                fixStatus = GnssFixStatus.STALE,
                                freshness = GnssFreshness.STALE,
                                sampleAgeMs = ageMs, hasSpeed = false, estimatedSpeedMs = null, isSpeedEstimated = false,
                                hasBearing = false, altitudeM = null,
                                ellipsoidalAltitudeM = null, mslAltitudeM = null
                            )
                        }
                        _basicTelemetry.update {
                            it.copy(
                                speedKmh = null, isSpeedEstimated = false, courseDeg = null, altitudeM = null,
                                speedAvailability = AvailabilityState.STALE,
                                freshness = GnssFreshness.STALE,
                                sampleAgeMs = ageMs
                            )
                        }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun onNewLocation(loc: Location, isPrimaryGps: Boolean) {
        if (!isListening) return
        if (loc.latitude !in -90.0..90.0 || loc.longitude !in -180.0..180.0) return
        val fixNanos = loc.elapsedRealtimeNanos
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val ageNs = nowNanos - fixNanos
        // Tolerate minor clock skew (-1s) and allow delayed background batch fixes up to MAX_BATCH_AGE_MS.
        if (ageNs < -CLOCK_SKEW_TOLERANCE_NS || ageNs > MAX_BATCH_AGE_MS * 1_000_000L || fixNanos <= lastFixElapsedNanos) return
        // Prefer primary GPS whenever a fresh GPS fix arrived within STALE_THRESHOLD_MS.
        if (!isPrimaryGps && lastGpsFixElapsedNanos > 0L && (nowNanos - lastGpsFixElapsedNanos) < STALE_THRESHOLD_MS * 1_000_000L) {
            return
        }
        val horizAcc = if (loc.hasAccuracy()) loc.accuracy else 999f
        if (horizAcc !in 0f..MAX_ACCEPTED_ACCURACY_M) return

        if (isPrimaryGps) {
            lastGpsFixElapsedNanos = fixNanos
        }
        val fix = if (loc.hasAltitude()) GnssFixStatus.FIX_3D else GnssFixStatus.FIX_2D
        val speedAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasSpeedAccuracy()) {
            loc.speedAccuracyMetersPerSecond.takeIf { it.isFinite() && it >= 0f }
        } else null
        val bearingAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasBearingAccuracy()) {
            loc.bearingAccuracyDegrees.takeIf { it.isFinite() && it >= 0f }
        } else null

        val hasMeasuredSpeed = loc.hasSpeed() && loc.speed.isFinite() && loc.speed >= 0f &&
            (speedAcc == null || speedAcc <= 4.0f)
        val measuredSpeedMs = if (hasMeasuredSpeed) loc.speed else 0f

        val speedEstimate = speedFallback.update(
            latitude = loc.latitude,
            longitude = loc.longitude,
            horizontalAccuracyM = horizAcc,
            elapsedRealtimeNanos = fixNanos,
            hasMeasuredSpeed = hasMeasuredSpeed,
            measuredSpeedMs = measuredSpeedMs,
            speedAccuracyMps = speedAcc
        )
        val estimatedSpeedMs = speedEstimate?.takeIf { it.isEstimated }?.speedMs
        val isSpeedEstimated = estimatedSpeedMs != null
        val resolvedSpeedMs = when {
            hasMeasuredSpeed -> measuredSpeedMs
            estimatedSpeedMs != null -> estimatedSpeedMs
            else -> null
        }

        // Stationary GNSS interval optimization: ONLY throttle when speed is explicitly known to be stationary.
        // Exit throttling on either measured or coordinate-estimated movement.
        val nowMonoMs = SystemClock.elapsedRealtime()
        if (resolvedSpeedMs != null && resolvedSpeedMs < 0.8f) {
            if (stationarySinceElapsedMs == 0L) {
                stationarySinceElapsedMs = nowMonoMs
            } else if (!isStationaryThrottled && (nowMonoMs - stationarySinceElapsedMs) >= 15_000L) {
                isStationaryThrottled = true
                refreshProfile(isStationary = true)
            }
        } else if (resolvedSpeedMs != null && resolvedSpeedMs >= 1.2f) {
            stationarySinceElapsedMs = 0L
            if (isStationaryThrottled) {
                isStationaryThrottled = false
                refreshProfile(isStationary = false)
            }
        } else {
            // Missing/uncertain speed: never enter stationary throttle.
            stationarySinceElapsedMs = 0L
        }

        val locCopy = Location(loc)
        val hasBearing = loc.hasBearing() && loc.bearing.isFinite() && (bearingAcc ?: 0f) < 35f
        val bearingDeg = if (hasBearing) loc.bearing else 0f
        val lat = loc.latitude
        val lon = loc.longitude
        val timeMs = loc.time
        val sampleAgeMs = (ageNs / 1_000_000L).coerceAtLeast(0L)
        val isFreshForUi = sampleAgeMs <= STALE_THRESHOLD_MS

        lastFixElapsedNanos = fixNanos
        val generation = acquisitionGeneration
        _gnssState.update {
            GnssState(
                fixStatus = if (isFreshForUi) fix else GnssFixStatus.STALE,
                freshness = if (isFreshForUi) GnssFreshness.FRESH else GnssFreshness.STALE,
                latitude = lat, longitude = lon, hasPosition = true,
                speedMs = measuredSpeedMs, hasSpeed = hasMeasuredSpeed,
                estimatedSpeedMs = estimatedSpeedMs, isSpeedEstimated = isSpeedEstimated,
                speedAccuracyMps = speedAcc,
                bearingDeg = bearingDeg, hasBearing = hasBearing, bearingAccuracyDeg = bearingAcc,
                accuracyM = horizAcc, timestampMs = timeMs, elapsedRealtimeNanos = fixNanos,
                sampleAgeMs = sampleAgeMs, satellitesUsed = it.satellitesUsed, satellitesInView = it.satellitesInView
            )
        }
        val basicSpeedAvail = when {
            !isFreshForUi -> AvailabilityState.STALE
            hasMeasuredSpeed -> AvailabilityState.AVAILABLE
            isSpeedEstimated -> AvailabilityState.ESTIMATED
            else -> AvailabilityState.UNAVAILABLE
        }
        _basicTelemetry.value = BasicGnssTelemetry(
            speedKmh = resolvedSpeedMs?.takeIf { isFreshForUi }?.times(3.6f),
            speedAvailability = basicSpeedAvail,
            isSpeedEstimated = isSpeedEstimated,
            courseDeg = if (hasBearing && isFreshForUi) bearingDeg else null,
            accuracyM = horizAcc, speedAccuracyKmh = speedAcc?.let { it * 3.6f },
            freshness = if (isFreshForUi) GnssFreshness.FRESH else GnssFreshness.STALE,
            sampleAgeMs = sampleAgeMs
        )
        scope.launch(Dispatchers.Main) {
            val altEstimate = altitudeEstimator.estimateFromLocation(locCopy)
            synchronized(this@GnssLocationEngine) {
                if (!isListening || generation != acquisitionGeneration || fixNanos <= lastPublishedElapsedNanos ||
                    SystemClock.elapsedRealtimeNanos() - fixNanos >= MAX_BATCH_AGE_MS * 1_000_000L
                ) return@launch
                lastPublishedElapsedNanos = fixNanos
                val primaryAlt = altEstimate.primaryAltitudeM
                val effectiveVertAcc = altEstimate.primaryVerticalAccuracyM
                val sample = GnssLocationSample(
                    latitude = lat,
                    longitude = lon,
                    altitudeM = primaryAlt,
                    ellipsoidalAltitudeM = altEstimate.ellipsoidalAltitudeM,
                    mslAltitudeM = altEstimate.mslAltitudeM,
                    geoidSeparationM = altEstimate.geoidSeparationM,
                    appliedGeoidCorrectionM = altEstimate.appliedGeoidCorrectionM,
                    verticalAccuracyM = effectiveVertAcc,
                    mslVerticalAccuracyM = altEstimate.mslVerticalAccuracyM,
                    altitudeSource = altEstimate.altitudeSource,
                    altitudeReferenceSystem = altEstimate.referenceSystem,
                    altitudeConversionStatus = altEstimate.conversionStatus,
                    geoidModelName = altEstimate.geoidModelName,
                    speedMs = measuredSpeedMs,
                    hasSpeed = hasMeasuredSpeed,
                    estimatedSpeedMs = estimatedSpeedMs,
                    isSpeedEstimated = isSpeedEstimated,
                    speedAccuracyMps = speedAcc,
                    bearingDeg = bearingDeg,
                    hasBearing = hasBearing,
                    bearingAccuracyDeg = bearingAcc,
                    horizontalAccuracyM = horizAcc,
                    timestampMs = timeMs,
                    elapsedRealtimeNanos = fixNanos
                )
                if (!_locationSamples.tryEmit(sample)) droppedSampleCount++

                _gnssState.update {
                    if (it.elapsedRealtimeNanos != fixNanos || it.freshness != GnssFreshness.FRESH) it
                    else it.copy(
                        altitudeM = primaryAlt,
                        ellipsoidalAltitudeM = altEstimate.ellipsoidalAltitudeM,
                        mslAltitudeM = altEstimate.mslAltitudeM,
                        geoidSeparationM = altEstimate.geoidSeparationM,
                        appliedGeoidCorrectionM = altEstimate.appliedGeoidCorrectionM,
                        verticalAccuracyM = effectiveVertAcc,
                        ellipsoidalVerticalAccuracyM = altEstimate.ellipsoidalVerticalAccuracyM,
                        mslVerticalAccuracyM = altEstimate.mslVerticalAccuracyM,
                        altitudeSource = altEstimate.altitudeSource,
                        altitudeReferenceSystem = altEstimate.referenceSystem,
                        altitudeConversionStatus = altEstimate.conversionStatus,
                        geoidModelName = altEstimate.geoidModelName
                    )
                }
                if (_gnssState.value.elapsedRealtimeNanos == fixNanos && _gnssState.value.freshness == GnssFreshness.FRESH) {
                    _basicTelemetry.update { it.copy(altitudeM = primaryAlt, altitudeReferenceSystem = altEstimate.referenceSystem) }
                }
            }
        }
    }
}
