package com.roadsense.app.core.fusion

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Lightweight 2-state adaptive GNSS-IMU longitudinal Kalman filter.
 *
 * State vector x = [v, b_a]^T:
 *   v   : longitudinal speed (m/s)
 *   b_a : effective longitudinal inertial acceleration bias (m/s^2),
 *         absorbing residual pitch/grade/accelerometer bias.
 *
 * Prediction (IMU step dt):
 *   v_{k|k-1}   = v_{k-1} + (a_imu - b_a) * dt
 *   b_a_{k|k-1} = b_a_{k-1}
 *
 * Measurement Update (GNSS speed v_gnss with accuracy sigma_v):
 *   z_k = v_gnss, H = [1, 0], R_k = max(sigma_v^2, 0.15^2)
 *   Innovation gating rejects GNSS spikes > max(3.0 m/s, 3.5 * sqrt(S))
 */
class LongitudinalFusionFilter {

    companion object {
        private const val MAX_GNSS_OUTAGE_SEC = 12.0f
    }

    var velocityMs: Float = 0f
        private set
    var biasMps2: Float = 0f
        private set

    // 2x2 symmetric covariance matrix P = [[p00, p01], [p01, p11]]
    private var p00 = 4.0f
    private var p01 = 0.0f
    private var p11 = 0.5f

    var isInitialized: Boolean = false
        private set
    private var timeSinceGnssSec: Float = 0f
    var lastFusedAccelMps2: Float = 0f
        private set

    fun reset() {
        velocityMs = 0f
        biasMps2 = 0f
        p00 = 4.0f
        p01 = 0.0f
        p11 = 0.5f
        isInitialized = false
        timeSinceGnssSec = 0f
        lastFusedAccelMps2 = 0f
    }

    /**
     * Prediction step driven by gravity-compensated longitudinal IMU acceleration (m/s^2).
     * [imuTrustScale] in [0.1, 1.0] adapts process noise for handlebar steering, vibration, or impacts.
     */
    fun predict(aImuMps2: Float, dtSec: Float, imuTrustScale: Float = 1.0f) {
        if (!isInitialized) return
        val dt = dtSec.coerceIn(0.002f, 0.25f)
        timeSinceGnssSec += dt

        val unbiasedAccel = aImuMps2 - biasMps2
        lastFusedAccelMps2 = unbiasedAccel
        velocityMs = (velocityMs + unbiasedAccel * dt).coerceIn(0f, 90f)

        // State transition F = [[1, -dt], [0, 1]]
        val np00 = p00 - 2f * dt * p01 + dt * dt * p11
        val np01 = p01 - dt * p11
        val np11 = p11

        // Adaptive process noise: keep bias adaptation gentle so lagged GNSS never absorbs real braking.
        val trust = imuTrustScale.coerceIn(0.1f, 1.0f)
        val qVel = (0.35f / trust) * dt
        val qBias = (0.008f / trust) * dt

        p00 = np00 + qVel
        p01 = np01
        p11 = (np11 + qBias).coerceAtMost(0.6f)
    }

    /**
     * Measurement update driven by fresh GNSS speed (m/s) and optional speed accuracy (m/s).
     * Returns true if the measurement passed innovation gating.
     */
    fun updateGnss(gnssSpeedMs: Float, speedAccuracyMps: Float?): Boolean {
        val vMeas = gnssSpeedMs.coerceAtLeast(0f)
        if (!isInitialized) {
            velocityMs = vMeas
            biasMps2 = 0f
            p00 = 1.0f
            p01 = 0f
            p11 = 0.25f
            isInitialized = true
            timeSinceGnssSec = 0f
            return true
        }

        val sigmaV = (speedAccuracyMps ?: 0.8f).coerceIn(0.15f, 6.0f)
        val r = sigmaV * sigmaV
        val y = vMeas - velocityMs
        val s = p00 + r

        // Innovation gate: reject isolated GNSS speed glitches
        val gateThreshold = max(3.0f, 3.5f * sqrt(s))
        if (abs(y) > gateThreshold && timeSinceGnssSec < 5.0f) {
            return false
        }

        val k0 = p00 / s
        // Attenuate bias gain during strong braking/accel where GNSS speed latency lags true velocity.
        val biasDamping = if (abs(lastFusedAccelMps2) > 1.8f) 0.15f else 1.0f
        val k1 = (p01 / s) * biasDamping

        velocityMs = (velocityMs + k0 * y).coerceIn(0f, 90f)
        biasMps2 = (biasMps2 + k1 * y).coerceIn(-2.0f, 2.0f)

        val newP00 = (1f - k0) * p00
        val newP01 = (1f - k0) * p01
        val newP11 = (p11 - k1 * p01).coerceAtLeast(1e-4f)
        p00 = newP00
        p01 = newP01
        p11 = newP11

        timeSinceGnssSec = 0f
        return true
    }

    fun speedUncertaintyMps(): Float = sqrt(p00.coerceAtLeast(0f))

    fun isOutageExceeded(): Boolean = timeSinceGnssSec > MAX_GNSS_OUTAGE_SEC
}
