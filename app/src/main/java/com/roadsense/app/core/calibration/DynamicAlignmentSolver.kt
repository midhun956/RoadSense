package com.roadsense.app.core.calibration

import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.MountingCalibration
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Online dynamic forward-axis alignment solver.
 *
 * During ordinary straight-line driving (low yaw rate, low vibration, valid GNSS speed & course),
 * correlates gravity-compensated acceleration projected onto the horizontal plane (perp. to Earth up)
 * with signed GNSS longitudinal acceleration to automatically resolve the vehicle forward vector
 * without requiring aggressive maneuvers or assuming the vehicle was parked on level ground.
 */
class DynamicAlignmentSolver {

    companion object {
        private const val MIN_ACCUMULATED_WEIGHT = 6.0f
        private const val MIN_EXCITED_ACCEL_MPS2 = 0.45f
    }

    private var sumForwardX = 0f
    private var sumForwardY = 0f
    private var sumForwardZ = 0f
    private var accumulatedWeight = 0f
    var isAligned: Boolean = false
        private set

    fun reset() {
        sumForwardX = 0f
        sumForwardY = 0f
        sumForwardZ = 0f
        accumulatedWeight = 0f
        isAligned = false
    }

    /**
     * Feeds a clean straight-line sample:
     * - [linearAccelDevice]: gravity-compensated linear acceleration in Device frame (m/s^2)
     * - [earthUpInDevice]: unit Earth-up vector in Device frame
     * - [gnssAccelMps2]: signed GNSS-derived longitudinal acceleration (m/s^2)
     * - [gnssSpeedMs]: current GNSS speed (m/s)
     * - [yawRateRadSec]: vehicle yaw rate magnitude (rad/s)
     * - [impactActive]: true if a mechanical road shock is currently active
     */
    fun addSample(
        linearAccelDevice: Vec3,
        earthUpInDevice: Vec3,
        gnssAccelMps2: Float,
        gnssSpeedMs: Float,
        yawRateRadSec: Float,
        impactActive: Boolean
    ): Boolean {
        if (impactActive) return false
        if (gnssSpeedMs < 3.5f || abs(yawRateRadSec) > 0.09f) return false
        if (abs(gnssAccelMps2) < MIN_EXCITED_ACCEL_MPS2) return false

        val up = earthUpInDevice.normalized()
        // Project device linear acceleration onto the horizontal plane perpendicular to Earth Up
        val horizDev = linearAccelDevice - up * linearAccelDevice.dot(up)
        val horizNorm = horizDev.norm()
        if (horizNorm < MIN_EXCITED_ACCEL_MPS2 || horizNorm > 8.0f) return false

        // Resolve forward/backward sign using signed GNSS speed change
        val sign = if (gnssAccelMps2 >= 0f) 1f else -1f
        val dirDev = (horizDev / horizNorm) * sign
        val w = abs(gnssAccelMps2).coerceIn(0.45f, 3.0f)

        sumForwardX += dirDev.x * w
        sumForwardY += dirDev.y * w
        sumForwardZ += dirDev.z * w
        accumulatedWeight += w

        if (accumulatedWeight >= MIN_ACCUMULATED_WEIGHT) {
            isAligned = true
        }
        return isAligned
    }

    /**
     * Computes refined device-to-vehicle quaternion if dynamic alignment has sufficient excitation
     * and directional consistency (>= 0.65 coherence).
     */
    fun applyRefinement(current: MountingCalibration, earthUpInDevice: Vec3): MountingCalibration? {
        if (!isAligned || accumulatedWeight < MIN_ACCUMULATED_WEIGHT) return null
        val net = Vec3(sumForwardX, sumForwardY, sumForwardZ)
        val coherence = net.norm() / accumulatedWeight
        if (coherence < 0.65f) return null

        val up = earthUpInDevice.normalized()
        val horizForward = (net - up * net.dot(up))
        if (horizForward.norm() < 1e-3f) return null

        val forward = horizForward.normalized()
        val right = forward.cross(up).normalized()
        if (right.norm() < 1e-3f) return null
        val refinedUp = right.cross(forward).normalized()
        val q = Quaternion.fromBasis(right = right, forward = forward, up = refinedUp)

        return current.copy(
            qx = q.x,
            qy = q.y,
            qz = q.z,
            qw = q.w
        )
    }

    fun currentCoherence(): Float =
        if (accumulatedWeight > 1e-3f) sqrt(sumForwardX * sumForwardX + sumForwardY * sumForwardY + sumForwardZ * sumForwardZ) / accumulatedWeight else 0f
}
