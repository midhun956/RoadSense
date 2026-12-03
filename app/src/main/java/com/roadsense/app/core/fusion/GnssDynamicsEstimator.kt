package com.roadsense.app.core.fusion

import com.roadsense.app.core.math.toDegrees
import com.roadsense.app.core.math.toRadians
import com.roadsense.app.hardware.location.GnssLocationSample
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

data class GnssDerivedDynamics(
    val longitudinalG: Float,
    val lateralG: Float?,
    val combinedG: Float?,
    val turnRadiusM: Float?,
    val idealizedCornerLeanDeg: Float?,
    val windowSampleCount: Int = 2
)

/**
 * Pure-Kotlin GNSS-derived dynamics estimator.
 *
 * Uses accuracy-weighted linear regression over a bounded 1.5–3.0 second timestamped
 * GNSS velocity window (instead of noisy consecutive-sample finite differences) to estimate:
 * - Longitudinal acceleration (m/s^2 -> G) from Location.getSpeed()
 * - Lateral acceleration (v * d_bearing/dt) from GNSS course rate
 * - Turn radius (v / |omega|)
 * - Idealized steady-turn cornering lean atan(a_lat / g) (explicitly labelled as idealized GNSS estimate)
 */
class GnssDynamicsEstimator {

    companion object {
        private const val GRAVITY = 9.80665f
        private const val WINDOW_NS = 2_600_000_000L // 2.6 s regression window
        private const val MIN_SPAN_SEC = 0.8f
        private const val MIN_SPEED_FOR_CORNER_MS = 4.0f // ~14.4 km/h
        private const val MIN_OMEGA_FOR_RADIUS_RAD_S = 0.03f
        private const val MAX_ACCURACY_M = 25f
        private const val MAX_SAMPLES = 12
    }

    private val window = ArrayDeque<GnssLocationSample>(MAX_SAMPLES)

    fun reset() {
        window.clear()
    }

    fun update(sample: GnssLocationSample, isTwoWheeler: Boolean): GnssDerivedDynamics? {
        if (!sample.hasSpeed || !sample.speedMs.isFinite() ||
            sample.horizontalAccuracyM !in 0f..MAX_ACCURACY_M || (sample.speedAccuracyMps ?: 0.8f) !in 0f..2f
        ) {
            reset()
            return null
        }

        val prev = window.lastOrNull()
        if (prev != null && sample.elapsedRealtimeNanos <= prev.elapsedRealtimeNanos) {
            return null
        }

        if (prev != null && sample.elapsedRealtimeNanos - prev.elapsedRealtimeNanos > WINDOW_NS) reset()
        window.addLast(sample)
        while (window.size > MAX_SAMPLES) window.removeFirst()
        while (window.size > 1 && (sample.elapsedRealtimeNanos - window.first().elapsedRealtimeNanos) > WINDOW_NS) {
            window.removeFirst()
        }

        if (window.size < 2) return null
        val spanSec = (window.last().elapsedRealtimeNanos - window.first().elapsedRealtimeNanos) / 1_000_000_000f
        if (spanSec < MIN_SPAN_SEC) return null

        // Accuracy-weighted linear regression of speed(t) over the window
        val t0 = window.first().elapsedRealtimeNanos
        var sumW = 0.0
        var sumWt = 0.0
        var sumWv = 0.0
        for (s in window) {
            val sigma = (s.speedAccuracyMps ?: 0.8f).coerceIn(0.15f, 5.0f).toDouble()
            val w = 1.0 / (sigma * sigma)
            val t = (s.elapsedRealtimeNanos - t0) / 1_000_000_000.0
            sumW += w
            sumWt += w * t
            sumWv += w * s.speedMs
        }
        if (sumW <= 1e-9) return null
        val meanT = sumWt / sumW
        val meanV = sumWv / sumW

        var num = 0.0
        var den = 0.0
        for (s in window) {
            val sigma = (s.speedAccuracyMps ?: 0.8f).coerceIn(0.15f, 5.0f).toDouble()
            val w = 1.0 / (sigma * sigma)
            val dt = (s.elapsedRealtimeNanos - t0) / 1_000_000_000.0 - meanT
            num += w * dt * (s.speedMs - meanV)
            den += w * dt * dt
        }
        if (den <= 1e-6) return null

        val aLongMs2 = (num / den).toFloat()
        val longG = (aLongMs2 / GRAVITY).coerceIn(-1.5f, 1.5f)

        // Course-rate lateral acceleration over the most recent valid pair with bearing
        var latG: Float? = null
        var radiusM: Float? = null
        var idealizedLeanDeg: Float? = null

        val recent = window.last()
        val older = window.dropLast(1).lastOrNull { it.hasBearing && it.bearingDeg.isFinite() && (it.bearingAccuracyDeg ?: 15f) in 0f..35f }
        if (older != null && recent.hasBearing) {
            val dtCourse = (recent.elapsedRealtimeNanos - older.elapsedRealtimeNanos) / 1_000_000_000f
            val avgSpeedMs = (recent.speedMs + older.speedMs) * 0.5f
            val bearingAccOk = (recent.bearingAccuracyDeg ?: 15f) < 35f
            if (dtCourse in 0.3f..3.2f && avgSpeedMs >= MIN_SPEED_FOR_CORNER_MS && bearingAccOk) {
                val deltaDeg = (((recent.bearingDeg - older.bearingDeg) + 540f) % 360f) - 180f
                val omegaRad = deltaDeg.toRadians() / dtCourse
                val aLatMs2 = avgSpeedMs * omegaRad
                latG = (aLatMs2 / GRAVITY).coerceIn(-1.5f, 1.5f)

                if (abs(omegaRad) >= MIN_OMEGA_FOR_RADIUS_RAD_S) {
                    radiusM = (avgSpeedMs / abs(omegaRad)).coerceIn(3f, 2000f)
                }
                if (isTwoWheeler) {
                    idealizedLeanDeg = atan2(aLatMs2, GRAVITY).toDegrees().coerceIn(-55f, 55f)
                }
            }
        }

        return GnssDerivedDynamics(
            longitudinalG = longG,
            lateralG = latG,
            combinedG = latG?.let { sqrt(longG * longG + it * it) },
            turnRadiusM = radiusM,
            idealizedCornerLeanDeg = idealizedLeanDeg,
            windowSampleCount = window.size
        )
    }
}
