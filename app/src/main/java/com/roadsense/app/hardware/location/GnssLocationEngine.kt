package com.roadsense.app.hardware.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.hardware.power.PowerProfileManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Pure Android [LocationManager] + [GnssStatus] engine (zero Play Services dependency).
 * Supports demand-based consumer tracking and adaptive power-profile intervals.
 */
class GnssLocationEngine(
    private val context: Context,
    private val powerProfileManager: PowerProfileManager
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val consumers = CopyOnWriteArraySet<String>()
    private var isListening = false
    private var currentIntervalMs = 1000L
    private var currentMinDistM = 0f

    private val _gnssState = MutableStateFlow(GnssState())
    val gnssState: StateFlow<GnssState> = _gnssState.asStateFlow()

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
            _gnssState.update { it.copy(fixStatus = GnssFixStatus.NO_PERMISSION) }
            stopUpdates()
            return
        }
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            _gnssState.update { it.copy(fixStatus = GnssFixStatus.DISABLED) }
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
        _gnssState.update { it.copy(fixStatus = GnssFixStatus.SEARCHING) }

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
    }

    private fun stopUpdates() {
        if (!isListening) return
        isListening = false
        runCatching { locationManager.removeUpdates(locationListener) }
        runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
    }

    private fun onNewLocation(loc: Location) {
        val fix = if (loc.hasAltitude()) GnssFixStatus.FIX_3D else GnssFixStatus.FIX_2D
        _gnssState.value = _gnssState.value.copy(
            fixStatus = fix,
            latitude = loc.latitude,
            longitude = loc.longitude,
            altitudeM = if (loc.hasAltitude()) loc.altitude else _gnssState.value.altitudeM,
            hasAltitude = loc.hasAltitude(),
            speedMs = if (loc.hasSpeed()) loc.speed else 0f,
            bearingDeg = if (loc.hasBearing()) loc.bearing else _gnssState.value.bearingDeg,
            hasBearing = loc.hasBearing(),
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else 999f,
            timestampMs = loc.time,
            elapsedRealtimeNanos = loc.elapsedRealtimeNanos
        )
    }
}
