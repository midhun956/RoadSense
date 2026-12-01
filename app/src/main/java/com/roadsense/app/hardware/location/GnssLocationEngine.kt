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
        private const val MAX_ACCEPTED_ACCURACY_M = 100f
    }

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val consumers = CopyOnWriteArraySet<String>()
    private var isListening = false
    private var currentIntervalMs = 1000L
    private var currentMinDistM = 0f
    private var lastFixElapsedNanos = 0L
    @Volatile
    private var lastPublishedElapsedNanos = 0L
    private var stationarySinceElapsedMs = 0L
    private var isStationaryThrottled = false
    private var watchdogJob: Job? = null

    private val _gnssState = MutableStateFlow(GnssState())
    val gnssState: StateFlow<GnssState> = _gnssState.asStateFlow()

    private val _basicTelemetry = MutableStateFlow(BasicGnssTelemetry())
    val basicTelemetry: StateFlow<BasicGnssTelemetry> = _basicTelemetry.asStateFlow()

    private val _locationSamples = MutableSharedFlow<GnssLocationSample>(extraBufferCapacity = 64)
    val locationSamples: SharedFlow<GnssLocationSample> = _locationSamples.asSharedFlow()

    private val locationListener = LocationListener { location ->
        onNewLocation(location)
    }

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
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

    fun addConsumer(consumerId: String) {
        consumers.add(consumerId)
        reconcile()
    }

    fun removeConsumer(consumerId: String) {
        consumers.remove(consumerId)
        reconcile()
    }

    fun refreshProfile(isStationary: Boolean = false) {
        if (isListening) {
            val (intervalMs, minDist) = powerProfileManager.effectiveGnssParams(isStationary)
            if (intervalMs != currentIntervalMs || minDist != currentMinDistM) {
                stopUpdates()
                startUpdates(intervalMs, minDist)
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
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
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
        lastFixElapsedNanos = 0L
        _gnssState.update { it.copy(fixStatus = GnssFixStatus.SEARCHING, freshness = GnssFreshness.ACQUIRING) }

        runCatching {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                intervalMs,
                minDistM,
                locationListener,
                Looper.getMainLooper()
            )
            locationManager.registerGnssStatusCallback(gnssStatusCallback, null)
        }
        startWatchdog()
    }

    private fun stopUpdates() {
        if (!isListening) return
        isListening = false
        watchdogJob?.cancel()
        watchdogJob = null
        runCatching { locationManager.removeUpdates(locationListener) }
        runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.Default) {
            while (isListening) {
                delay(1_000L)
                val lastNanos = lastFixElapsedNanos
                if (lastNanos == 0L) continue
                val ageMs = ((SystemClock.elapsedRealtimeNanos() - lastNanos) / 1_000_000L).coerceAtLeast(0L)
                when {
                    ageMs >= LOST_THRESHOLD_MS -> {
                        _gnssState.update {
                            it.copy(
                                fixStatus = GnssFixStatus.LOST,
                                freshness = GnssFreshness.LOST,
                                sampleAgeMs = ageMs,
                                speedMs = 0f
                            )
                        }
                        _basicTelemetry.update {
                            it.copy(
                                speedKmh = null,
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
                                sampleAgeMs = ageMs
                            )
                        }
                        _basicTelemetry.update {
                            it.copy(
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

    private fun onNewLocation(loc: Location) {
        val fixNanos = loc.elapsedRealtimeNanos
        // Deduplicate identical or out-of-order fixes
        if (fixNanos <= 0L || fixNanos <= lastFixElapsedNanos) return
        val horizAcc = if (loc.hasAccuracy()) loc.accuracy else 999f
        if (horizAcc > MAX_ACCEPTED_ACCURACY_M) return

        lastFixElapsedNanos = fixNanos
        val fix = if (loc.hasAltitude()) GnssFixStatus.FIX_3D else GnssFixStatus.FIX_2D
        val altM = if (loc.hasAltitude()) loc.altitude else null
        val vertAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasVerticalAccuracy()) {
            loc.verticalAccuracyMeters
        } else null
        val speedAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasSpeedAccuracy()) {
            loc.speedAccuracyMetersPerSecond
        } else null
        val bearingAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasBearingAccuracy()) {
            loc.bearingAccuracyDegrees
        } else null

        val speedMs = if (loc.hasSpeed()) loc.speed.coerceAtLeast(0f) else 0f

        // Stationary GNSS interval optimization without breaking ride start detection
        val nowMonoMs = SystemClock.elapsedRealtime()
        if (speedMs < 0.8f) {
            if (stationarySinceElapsedMs == 0L) {
                stationarySinceElapsedMs = nowMonoMs
            } else if (!isStationaryThrottled && (nowMonoMs - stationarySinceElapsedMs) >= 15_000L) {
                isStationaryThrottled = true
                refreshProfile(isStationary = true)
            }
        } else {
            stationarySinceElapsedMs = 0L
            if (isStationaryThrottled && speedMs >= 1.2f) {
                isStationaryThrottled = false
                refreshProfile(isStationary = false)
            }
        }

        val locCopy = Location(loc)
        val hasSpeed = loc.hasSpeed()
        val hasBearing = loc.hasBearing()
        val bearingDeg = if (hasBearing) loc.bearing else 0f
        val lat = loc.latitude
        val lon = loc.longitude
        val timeMs = loc.time

        scope.launch(Dispatchers.Default) {
            val altEstimate = altitudeEstimator.estimateFromLocation(locCopy)
            if (fixNanos < lastPublishedElapsedNanos) return@launch
            lastPublishedElapsedNanos = fixNanos

            val primaryAlt = altEstimate.primaryAltitudeM
            val effectiveVertAcc = altEstimate.primaryVerticalAccuracyM ?: vertAcc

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
                speedMs = speedMs,
                hasSpeed = hasSpeed,
                speedAccuracyMps = speedAcc,
                bearingDeg = bearingDeg,
                hasBearing = hasBearing,
                bearingAccuracyDeg = bearingAcc,
                horizontalAccuracyM = horizAcc,
                timestampMs = timeMs,
                elapsedRealtimeNanos = fixNanos
            )
            _locationSamples.tryEmit(sample)

            _gnssState.value = _gnssState.value.copy(
                fixStatus = fix,
                freshness = GnssFreshness.FRESH,
                latitude = lat,
                longitude = lon,
                hasPosition = true,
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
                speedMs = speedMs,
                hasSpeed = hasSpeed,
                speedAccuracyMps = speedAcc,
                bearingDeg = if (hasBearing) bearingDeg else _gnssState.value.bearingDeg,
                hasBearing = hasBearing,
                bearingAccuracyDeg = bearingAcc,
                accuracyM = horizAcc,
                timestampMs = timeMs,
                elapsedRealtimeNanos = fixNanos,
                sampleAgeMs = 0L
            )

            _basicTelemetry.value = BasicGnssTelemetry(
                speedKmh = if (hasSpeed) speedMs * 3.6f else null,
                speedAvailability = if (hasSpeed) AvailabilityState.AVAILABLE else AvailabilityState.UNAVAILABLE,
                courseDeg = if (hasBearing) bearingDeg else null,
                altitudeM = primaryAlt,
                altitudeReferenceSystem = altEstimate.referenceSystem,
                accuracyM = horizAcc,
                speedAccuracyKmh = speedAcc?.let { it * 3.6f },
                freshness = GnssFreshness.FRESH,
                sampleAgeMs = 0L
            )
        }
    }
}
