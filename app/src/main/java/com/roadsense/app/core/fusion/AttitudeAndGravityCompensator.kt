package com.roadsense.app.core.fusion

import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import kotlin.math.abs

/**
 * Adaptive Mahony-style quaternion attitude estimator & gravity compensator.
 *
 * Coordinate Conventions (all right-handed):
 * 1. Device Frame (D): Android standard (+X right, +Y top, +Z out of screen).
 * 2. Earth Navigation Frame (E, ENU): +X East, +Y North, +Z Up; gravity g_E = (0, 0, -9.80665) m/s^2.
 * 3. Vehicle Frame (V): +X Right, +Y Forward (direction of travel), +Z Up (road/chassis normal).
 *
 * Gravity Compensation Equation:
 * Raw accelerometer measures specific force f_D = a_D - g_D (so stationary f_E = (0, 0, +9.80665)).
 * Rotating into Earth frame: a_E = R_{D->E} * f_D + g_E = R_{D->E} * f_D - (0, 0, 9.80665).
 * Thus a stationary phone at ANY orientation or road incline yields a_E ~= (0, 0, 0).
 */
class AttitudeAndGravityCompensator {

    companion object {
        const val GRAVITY_MPS2 = 9.80665f
        private const val BASE_KP = 1.6f
        private const val BASE_KI = 0.04f
    }

    var qDevToEarth: Quaternion = Quaternion.IDENTITY
        private set

    private var integralErr = Vec3.ZERO
    private var initialized = false

    fun reset() {
        qDevToEarth = Quaternion.IDENTITY
        integralErr = Vec3.ZERO
        initialized = false
    }

    /**
     * Initializes attitude directly from the first stationary gravity vector in device coordinates.
     */
    fun initializeFromGravity(specificForceDev: Vec3) {
        val norm = specificForceDev.norm()
        if (norm < 5.0f || norm > 15.0f) return
        // Stationary specific force points along Earth +Z (Up)
        qDevToEarth = Quaternion.fromTwoVectors(specificForceDev.normalized(), Vec3.UNIT_Z)
        integralErr = Vec3.ZERO
        initialized = true
    }

    /**
     * Updates attitude quaternion with unbiased gyroscope (rad/s) and raw specific force (m/s^2),
     * then returns gravity-compensated linear acceleration in Earth ENU frame (m/s^2).
     *
     * Accelerometer attitude correction is dynamically gated down during:
     * - Magnitude deviation from 1 G (linear accel / road impacts)
     * - High yaw rate (cornering)
     * - High GNSS longitudinal acceleration
     */
    fun update(
        rawAccelDev: Vec3,
        unbiasedGyroDev: Vec3,
        dtSec: Float,
        gnssAccelMps2: Float = 0f,
        impactActive: Boolean = false
    ): Vec3 {
        if (!initialized) {
            initializeFromGravity(rawAccelDev)
        }
        val dt = dtSec.coerceIn(0.001f, 0.25f)
        val accelNorm = rawAccelDev.norm()

        val magDeviation = abs(accelNorm - GRAVITY_MPS2)
        val gyroNorm = unbiasedGyroDev.norm()
        val estUpDev = qDevToEarth.conjugate().rotate(Vec3.UNIT_Z)
        val fUnitDev = if (accelNorm > 3.0f) rawAccelDev / accelNorm else estUpDev
        val err = fUnitDev.cross(estUpDev)
        val sinErr = err.norm()

        // Gate attitude correction down during braking/acceleration tilts: even a 0.30 G brake
        // tilts specific force by ~17 deg (sinErr ~0.29) while |f|-g is only 0.43 m/s^2.
        val gate = when {
            impactActive || accelNorm < 3.0f -> 0f
            magDeviation > 1.5f || abs(gnssAccelMps2) > 1.0f -> 0.02f
            magDeviation > 0.35f || sinErr > 0.10f || gyroNorm > 0.20f || abs(gnssAccelMps2) > 0.35f -> 0.04f
            else -> 1.0f
        }

        var omegaCorrected = unbiasedGyroDev
        if (gate > 0f && accelNorm > 3.0f) {
            val kp = BASE_KP * gate
            val ki = BASE_KI * gate
            val nextIntegral = integralErr + err * (ki * dt)
            val intNorm = nextIntegral.norm()
            integralErr = if (intNorm > 0.08f) nextIntegral * (0.08f / intNorm) else nextIntegral
            omegaCorrected = omegaCorrected + err * kp + integralErr
        }

        // Quaternion kinematics: q_dot = 0.5 * q * (0, omega)
        val halfDt = 0.5f * dt
        val dq = Quaternion(
            x = omegaCorrected.x * halfDt,
            y = omegaCorrected.y * halfDt,
            z = omegaCorrected.z * halfDt,
            w = 1.0f
        )
        qDevToEarth = (qDevToEarth * dq).normalized()

        // Gravity compensation in Earth ENU frame: a_E = R_{D->E} * f_D + g_E
        val fEarth = qDevToEarth.rotate(rawAccelDev)
        return Vec3(fEarth.x, fEarth.y, fEarth.z - GRAVITY_MPS2)
    }

    /**
     * Current Earth +Z (Up) unit vector expressed in Device frame.
     */
    fun earthUpInDevice(): Vec3 = qDevToEarth.conjugate().rotate(Vec3.UNIT_Z).normalized()
}
