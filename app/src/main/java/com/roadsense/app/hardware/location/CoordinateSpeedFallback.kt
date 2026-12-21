package com.roadsense.app.hardware.location

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class SpeedEstimate(
    val speedMs: Float,
    val isEstimated: Boolean
)

/**
 * Pure-Kotlin coordinate-based speed fallback using monotonic GNSS timestamps.
 *
 * Distinguishes:
 * - Measured Doppler speed ([SpeedEstimate.isEstimated] == false)
 * - Validated coordinate-derived speed fallback ([SpeedEstimate.isEstimated] == true)
 * - Unavailable speed (returns null when insufficient displacement/time/accuracy)
 *
 * Rejects GPS jumps and stationary drift without masking genuine movement.
 */
class CoordinateSpeedFallback {

    companion object {
        const val MAX_ACCURACY_M = 50f
        const val MAX_GAP_NS = 10_000_000_000L
        const val MIN_DT_SEC = 0.25
        const val MAX_PLAUSIBLE_SPEED_MS = 65.0 // 234 km/h
        const val MAX_MEASURED_SPEED_MS = 85.0  // 306 km/h
        const val MAX_IMPLIED_ACCEL_MPS2 = 18.0
        const val MAX_CONSECUTIVE_JUMPS = 3

        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = (lat2 - lat1) * PI / 180.0
            val dLon = (lon2 - lon1) * PI / 180.0
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) *
                sin(dLon / 2) * sin(dLon / 2)
            return 2.0 * r * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
        }
    }

    private var anchorLat = Double.NaN
    private var anchorLon = Double.NaN
    private var anchorAccM = 0f
    private var anchorElapsedNs = 0L
    private var lastSpeedMs: Float? = null
    private var lastSpeedElapsedNs = 0L
    private var consecutiveJumps = 0

    fun reset() {
        anchorLat = Double.NaN
        anchorLon = Double.NaN
        anchorAccM = 0f
        anchorElapsedNs = 0L
        lastSpeedMs = null
        lastSpeedElapsedNs = 0L
        consecutiveJumps = 0
    }

    fun update(
        latitude: Double,
        longitude: Double,
        horizontalAccuracyM: Float,
        elapsedRealtimeNanos: Long,
        hasMeasuredSpeed: Boolean,
        measuredSpeedMs: Float,
        speedAccuracyMps: Float?
    ): SpeedEstimate? {
        if (!latitude.isFinite() || !longitude.isFinite() ||
            latitude !in -90.0..90.0 || longitude !in -180.0..180.0 ||
            !horizontalAccuracyM.isFinite() || horizontalAccuracyM !in 0f..MAX_ACCURACY_M ||
            elapsedRealtimeNanos <= 0L
        ) {
            return null
        }

        // Valid measured Doppler speed takes precedence immediately.
        val validMeasured = hasMeasuredSpeed &&
            measuredSpeedMs.isFinite() &&
            measuredSpeedMs >= 0f &&
            measuredSpeedMs <= MAX_MEASURED_SPEED_MS &&
            (speedAccuracyMps == null || (speedAccuracyMps.isFinite() && speedAccuracyMps in 0f..4.0f))

        if (validMeasured) {
            setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            lastSpeedMs = measuredSpeedMs
            lastSpeedElapsedNs = elapsedRealtimeNanos
            consecutiveJumps = 0
            return SpeedEstimate(measuredSpeedMs, isEstimated = false)
        }

        if (anchorLat.isNaN() || anchorElapsedNs <= 0L) {
            setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            return null
        }

        val dtNs = elapsedRealtimeNanos - anchorElapsedNs
        if (dtNs <= 0L) return null

        if (dtNs > MAX_GAP_NS) {
            // Long GPS interruption: re-anchor cleanly without fabricating speed.
            setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            lastSpeedMs = null
            lastSpeedElapsedNs = 0L
            consecutiveJumps = 0
            return null
        }

        val dtSec = dtNs / 1_000_000_000.0
        if (dtSec < MIN_DT_SEC) {
            return lastSpeedMs?.takeIf { elapsedRealtimeNanos - lastSpeedElapsedNs in 0L..3_000_000_000L }
                ?.let { SpeedEstimate(it, isEstimated = true) }
        }

        val distM = haversineMeters(anchorLat, anchorLon, latitude, longitude)
        val noiseFloorM = maxOf(3.0, (anchorAccM + horizontalAccuracyM) * 0.65)
        val impliedMs = distM / dtSec

        // Reject implausible GPS jumps while avoiding permanent lockout if receiver relocated.
        if (impliedMs > MAX_PLAUSIBLE_SPEED_MS || (dtSec < 4.0 && distM > 250.0)) {
            consecutiveJumps++
            if (consecutiveJumps >= MAX_CONSECUTIVE_JUMPS) {
                setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
                lastSpeedMs = null
                lastSpeedElapsedNs = 0L
                consecutiveJumps = 0
            }
            return null
        }
        consecutiveJumps = 0

        if (distM < noiseFloorM) {
            // Wait longer so slow steady riding clears the accuracy noise floor.
            if (dtSec < 3.0) {
                return lastSpeedMs?.takeIf { elapsedRealtimeNanos - lastSpeedElapsedNs in 0L..3_000_000_000L }
                    ?.let { SpeedEstimate(it, isEstimated = true) }
            }
            // Only report estimated 0 m/s when accuracy is sharp enough to rule out slow riding.
            if (horizontalAccuracyM < anchorAccM * 0.7f) {
                setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            } else {
                anchorElapsedNs = elapsedRealtimeNanos
            }
            return if (noiseFloorM / dtSec < 2.0) {
                lastSpeedMs = 0f
                lastSpeedElapsedNs = elapsedRealtimeNanos
                SpeedEstimate(0f, isEstimated = true)
            } else {
                lastSpeedMs = null
                lastSpeedElapsedNs = 0L
                null
            }
        }

        // Reject isolated acceleration spikes between consecutive coordinate estimates.
        val prev = lastSpeedMs
        val prevAgeSec = if (lastSpeedElapsedNs > 0L) (elapsedRealtimeNanos - lastSpeedElapsedNs) / 1_000_000_000.0 else Double.MAX_VALUE
        if (prev != null && prevAgeSec in 0.2..1.5) {
            val impliedAccel = abs(impliedMs - prev) / prevAgeSec
            if (impliedAccel > MAX_IMPLIED_ACCEL_MPS2 && impliedMs > prev + 8.0) {
                return SpeedEstimate(prev, isEstimated = true)
            }
        }

        val smoothedMs = if (prev != null && prevAgeSec in 0.2..3.0 && prev > 0f) {
            (impliedMs * 0.65 + prev * 0.35).toFloat()
        } else {
            impliedMs.toFloat()
        }

        setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
        lastSpeedMs = smoothedMs
        lastSpeedElapsedNs = elapsedRealtimeNanos
        return SpeedEstimate(smoothedMs, isEstimated = true)
    }

    private fun setAnchor(lat: Double, lon: Double, accM: Float, elapsedNs: Long) {
        anchorLat = lat
        anchorLon = lon
        anchorAccM = accM
        anchorElapsedNs = elapsedNs
    }
}
