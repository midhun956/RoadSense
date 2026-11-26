package com.roadsense.app.core.calibration

import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.math.angleBetweenVectorsDeg
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.VehicleType
import kotlin.math.sqrt

/**
 * Computes device-to-vehicle orientation quaternion, stationary gyro bias,
 * and baseline idle vibration RMS using robust trimmed-mean filtering so
 * normal engine idling / chassis vibration does not corrupt calibration.
 */
object MountingCalibrationSolver {

    /**
     * Computes a trimmed mean (discards top/bottom 15% by magnitude deviation)
     * of accelerometer & gyro samples collected while parked.
     */
    fun solveStationaryCalibration(
        vehicleType: VehicleType,
        mountType: MountType,
        accelSamples: List<Vec3>,
        gyroSamples: List<Vec3>,
        timestampMs: Long
    ): MountingCalibration {
        if (accelSamples.isEmpty()) {
            return MountingCalibration(
                isCalibrated = false,
                vehicleType = vehicleType,
                mountType = mountType
            )
        }

        val robustGravity = trimmedMeanVec3(accelSamples, trimFraction = 0.15f)
        val idleVibrationRms = computeVibrationRms(accelSamples, robustGravity)
        val robustGyroBias = if (gyroSamples.isNotEmpty()) {
            trimmedMeanVec3(gyroSamples, trimFraction = 0.15f)
        } else {
            Vec3.ZERO
        }

        // Align device gravity vector to vehicle +Z (up)
        val upDevice = robustGravity.normalized()
        // Approximate forward axis from mount type until dynamic forward-accel alignment refines it
        val approxForwardDevice = when (mountType) {
            MountType.LANDSCAPE -> Vec3(-1f, 0f, 0f)
            MountType.PORTRAIT, MountType.ANGLED, MountType.HANDLEBAR, MountType.DASHBOARD -> Vec3(0f, 0f, -1f)
            MountType.POCKET -> Vec3(0f, 1f, 0f)
        }

        val rightVehicleInDevice = approxForwardDevice.cross(upDevice).let {
            if (it.norm() < 1e-3f) Vec3.UNIT_X.cross(upDevice) else it
        }.normalized()
        val forwardVehicleInDevice = upDevice.cross(rightVehicleInDevice).normalized()

        // Build quaternion mapping device coordinates -> vehicle coordinates
        // Vehicle frame: X = Right, Y = Forward, Z = Up
        val qDevToVeh = Quaternion.fromBasis(
            right = rightVehicleInDevice,
            forward = forwardVehicleInDevice,
            up = upDevice
        )

        return MountingCalibration(
            isCalibrated = mountType != MountType.POCKET,
            vehicleType = vehicleType,
            mountType = mountType,
            qx = qDevToVeh.x,
            qy = qDevToVeh.y,
            qz = qDevToVeh.z,
            qw = qDevToVeh.w,
            gyroBiasX = robustGyroBias.x,
            gyroBiasY = robustGyroBias.y,
            gyroBiasZ = robustGyroBias.z,
            baselineGravityX = robustGravity.x,
            baselineGravityY = robustGravity.y,
            baselineGravityZ = robustGravity.z,
            idleVibrationRms = idleVibrationRms,
            calibratedAtMs = timestampMs
        )
    }

    /**
     * Refines the yaw (forward axis) of an existing calibration using a clean
     * straight-line acceleration vector observed in device coordinates.
     */
    fun refineForwardAxis(
        current: MountingCalibration,
        linearAccelDevice: Vec3
    ): MountingCalibration {
        val gravity = Vec3(current.baselineGravityX, current.baselineGravityY, current.baselineGravityZ)
        val up = gravity.normalized()
        // Project linear acceleration onto horizontal plane perpendicular to gravity
        val horiz = linearAccelDevice - up * linearAccelDevice.dot(up)
        if (horiz.norm() < 1.0f) return current

        val forward = horiz.normalized()
        val right = forward.cross(up).normalized()
        val refinedUp = right.cross(forward).normalized()
        val q = Quaternion.fromBasis(right = right, forward = forward, up = refinedUp)

        return current.copy(
            qx = q.x,
            qy = q.y,
            qz = q.z,
            qw = q.w
        )
    }

    fun isMountShifted(calibration: MountingCalibration, currentStationaryGravity: Vec3): Boolean {
        if (!calibration.isCalibrated || !calibration.isFixedMount) return false
        val baseline = Vec3(
            calibration.baselineGravityX,
            calibration.baselineGravityY,
            calibration.baselineGravityZ
        )
        return angleBetweenVectorsDeg(baseline, currentStationaryGravity) > 12f
    }

    private fun trimmedMeanVec3(samples: List<Vec3>, trimFraction: Float): Vec3 {
        if (samples.size <= 4) {
            var sx = 0f; var sy = 0f; var sz = 0f
            for (v in samples) { sx += v.x; sy += v.y; sz += v.z }
            val n = samples.size.toFloat()
            return Vec3(sx / n, sy / n, sz / n)
        }
        // Compute initial median-like center via simple mean, then sort by distance from center
        var mx = 0f; var my = 0f; var mz = 0f
        for (v in samples) { mx += v.x; my += v.y; mz += v.z }
        val center = Vec3(mx / samples.size, my / samples.size, mz / samples.size)

        val sorted = samples.sortedBy { (it - center).norm() }
        val keepCount = (samples.size * (1f - trimFraction)).toInt().coerceAtLeast(1)
        var sx = 0f; var sy = 0f; var sz = 0f
        for (i in 0 until keepCount) {
            sx += sorted[i].x
            sy += sorted[i].y
            sz += sorted[i].z
        }
        val n = keepCount.toFloat()
        return Vec3(sx / n, sy / n, sz / n)
    }

    private fun computeVibrationRms(samples: List<Vec3>, meanGravity: Vec3): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0f
        for (v in samples) {
            val diff = (v - meanGravity).norm()
            sumSq += diff * diff
        }
        return sqrt(sumSq / samples.size)
    }
}
