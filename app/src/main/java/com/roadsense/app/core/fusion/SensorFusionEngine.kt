package com.roadsense.app.core.fusion

import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorManager
import com.roadsense.app.core.calibration.MountingCalibrationSolver
import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.core.math.LowPassFilter
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.math.toDegrees
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MeasurementConfidence
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.VehicleDynamicsState
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.sensor.CentralizedSensorManager
import com.roadsense.app.hardware.sensor.SensorSample
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Reusable vehicle dynamics & sensor fusion engine.
 * Converts raw device-frame sensor streams into vehicle-relative dynamics
 * (compass heading, lean angle, smoothed G-forces, horizon pitch/roll, yaw rate, gradient, and short-term DR).
 */
class SensorFusionEngine(
    private val sensorManager: CentralizedSensorManager,
    private val gnssEngine: GnssLocationEngine,
    private val scope: CoroutineScope
) {
    companion object {
        private const val GRAVITY = 9.80665f
        private const val CONSUMER_ID = "SensorFusionEngine"
        private const val UI_PUBLISH_INTERVAL_MS = 40L // ~25 Hz fluid compass & dynamics updates
    }

    private val _dynamics = MutableStateFlow(VehicleDynamicsState())
    val dynamics: StateFlow<VehicleDynamicsState> = _dynamics.asStateFlow()

    val leanHistoryBuffer = FloatRingBuffer(180)
    val gForceTrail = ArrayDeque<Pair<Float, Float>>(24)

    private var calibration = MountingCalibration()
    private var qDevToVeh = Quaternion.IDENTITY

    private var collectionJob: Job? = null
    private var gnssJob: Job? = null
    private var activeConsumers = 0

    // Smoothed filters for stable, readable telemetry
    private val accelLPX = LowPassFilter(1.8f)
    private val accelLPY = LowPassFilter(1.8f)
    private val accelLPZ = LowPassFilter(2.0f)
    private val gravLPX = LowPassFilter(0.35f)
    private val gravLPY = LowPassFilter(0.35f)
    private val gravLPZ = LowPassFilter(0.35f)
    private val leanLP = LowPassFilter(3.0f)
    private val yawRateLP = LowPassFilter(3.0f)
    private val horizonRollLP = LowPassFilter(4.0f)
    private val horizonPitchLP = LowPassFilter(4.0f)

    private var lastAccelTsNs = 0L
    private var lastGyroTsNs = 0L
    private var lastPublishMs = 0L

    private var fusedLeanDeg = 0f
    private var displayLeanDeg = 0f
    private var currentRollDeg = 0f
    private var currentPitchDeg = 0f
    private var currentCompassHeadingDeg = 0f
    private var magneticDeclinationDeg = 0f
    private var compassSinAvg = 0f
    private var compassCosAvg = 1f
    private var compassInitialized = false
    private var currentYawRateDegSec = 0f

    private var latG = 0f
    private var longG = 0f
    private var vertG = 0f
    private var combinedG = 0f
    private var peakAccelG = 0f
    private var peakBrakingG = 0f
    private var peakLateralG = 0f
    private var maxLeftLean = 0f
    private var maxRightLean = 0f
    private var mountShifted = false

    // Gradient estimation state
    private var lastGradAltM = Double.NaN
    private var lastGradLat = Double.NaN
    private var lastGradLon = Double.NaN
    private var smoothedGradPct = 0f

    // Dead reckoning state
    private var lastValidGnssMs = 0L
    private var drSpeedMs = 0f

    fun updateCalibration(newCalibration: MountingCalibration) {
        calibration = newCalibration
        qDevToVeh = Quaternion(
            newCalibration.qx,
            newCalibration.qy,
            newCalibration.qz,
            newCalibration.qw
        ).normalized()
    }

    fun start(requireMotionSensors: Boolean) {
        activeConsumers++
        if (requireMotionSensors) {
            sensorManager.subscribe(
                SensorSubscriptionRequest(
                    consumerId = CONSUMER_ID,
                    reason = "Vehicle dynamics fusion",
                    sensorType = Sensor.TYPE_ACCELEROMETER,
                    requestedHz = 50
                )
            )
            if (sensorManager.isSensorAvailable(Sensor.TYPE_GYROSCOPE)) {
                sensorManager.subscribe(
                    SensorSubscriptionRequest(
                        consumerId = CONSUMER_ID,
                        reason = "Lean & yaw rate",
                        sensorType = Sensor.TYPE_GYROSCOPE,
                        requestedHz = 50
                    )
                )
            }
            // Prefer TYPE_ROTATION_VECTOR (uses magnetometer for true/magnetic north compass)
            val rotType = if (sensorManager.isSensorAvailable(Sensor.TYPE_ROTATION_VECTOR)) {
                Sensor.TYPE_ROTATION_VECTOR
            } else {
                Sensor.TYPE_GAME_ROTATION_VECTOR
            }
            if (sensorManager.isSensorAvailable(rotType)) {
                sensorManager.subscribe(
                    SensorSubscriptionRequest(
                        consumerId = CONSUMER_ID,
                        reason = "Compass & horizon pitch/roll",
                        sensorType = rotType,
                        requestedHz = 20
                    )
                )
            }
        }

        if (collectionJob == null) {
            collectionJob = scope.launch(Dispatchers.Default) {
                sensorManager.samples.collect { sample -> processSensorSample(sample) }
            }
        }
        if (gnssJob == null) {
            gnssJob = scope.launch(Dispatchers.Default) {
                gnssEngine.gnssState.collect { gnss -> processGnssUpdate(gnss) }
            }
        }
    }

    fun stop() {
        activeConsumers = (activeConsumers - 1).coerceAtLeast(0)
        if (activeConsumers == 0) {
            sensorManager.unsubscribeAllForConsumer(CONSUMER_ID)
            collectionJob?.cancel()
            collectionJob = null
            gnssJob?.cancel()
            gnssJob = null
        }
    }

    fun resetSessionPeaks() {
        fusedLeanDeg = 0f
        displayLeanDeg = 0f
        peakAccelG = 0f
        peakBrakingG = 0f
        peakLateralG = 0f
        maxLeftLean = 0f
        maxRightLean = 0f
        leanHistoryBuffer.clear()
        synchronized(gForceTrail) { gForceTrail.clear() }
        publishState(force = true)
    }

    private fun processGnssUpdate(gnss: GnssState) {
        val nowMs = System.currentTimeMillis()
        if (gnss.fixStatus == GnssFixStatus.FIX_2D || gnss.fixStatus == GnssFixStatus.FIX_3D) {
            lastValidGnssMs = nowMs
            drSpeedMs = gnss.speedMs
            val speedKmh = gnss.speedMs * 3.6f

            // Update True North magnetic declination from GNSS position
            runCatching {
                val geo = GeomagneticField(
                    gnss.latitude.toFloat(),
                    gnss.longitude.toFloat(),
                    gnss.altitudeM.toFloat(),
                    nowMs
                )
                magneticDeclinationDeg = geo.declination
            }

            if (gnss.hasAltitude && gnss.speedMs > 2.5f) {
                if (!lastGradAltM.isNaN()) {
                    val dist = haversineMeters(lastGradLat, lastGradLon, gnss.latitude, gnss.longitude)
                    if (dist >= 20.0) {
                        val dAlt = gnss.altitudeM - lastGradAltM
                        val rawGrad = ((dAlt / dist) * 100.0).toFloat().coerceIn(-35f, 35f)
                        smoothedGradPct = smoothedGradPct * 0.7f + rawGrad * 0.3f
                        lastGradAltM = gnss.altitudeM
                        lastGradLat = gnss.latitude
                        lastGradLon = gnss.longitude
                    }
                } else {
                    lastGradAltM = gnss.altitudeM
                    lastGradLat = gnss.latitude
                    lastGradLon = gnss.longitude
                }
            }

            _dynamics.update {
                it.copy(
                    speedKmh = speedKmh,
                    headingDeg = if (gnss.speedMs > 1.5f && gnss.hasBearing) gnss.bearingDeg else currentCompassHeadingDeg,
                    roadGradientPct = smoothedGradPct,
                    gradientConfidence = if (gnss.hasAltitude && gnss.accuracyM < 15f) {
                        MeasurementConfidence.MEDIUM
                    } else {
                        MeasurementConfidence.LOW
                    },
                    isDeadReckoned = false,
                    deadReckoningDriftM = 0f
                )
            }
        } else if (lastValidGnssMs > 0L && drSpeedMs > 2.0f) {
            val outageSec = ((nowMs - lastValidGnssMs) / 1000f).coerceIn(0f, 30f)
            if (outageSec in 2f..20f) {
                val drift = 0.5f * 0.35f * outageSec * outageSec
                _dynamics.update {
                    it.copy(
                        speedKmh = (drSpeedMs * 3.6f).coerceAtLeast(0f),
                        isDeadReckoned = true,
                        deadReckoningDriftM = drift
                    )
                }
            }
        }
    }

    private fun processSensorSample(sample: SensorSample) {
        when (sample.sensorType) {
            Sensor.TYPE_ACCELEROMETER -> handleAccel(sample)
            Sensor.TYPE_GYROSCOPE -> handleGyro(sample)
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> handleRotationVector(sample)
        }
    }

    private fun handleAccel(sample: SensorSample) {
        val dt = if (lastAccelTsNs > 0L) (sample.timestampNs - lastAccelTsNs) / 1_000_000_000f else 0.02f
        lastAccelTsNs = sample.timestampNs
        if (dt <= 0f || dt > 0.5f) return

        val rawDev = Vec3(sample.x, sample.y, sample.z)
        val gx = gravLPX.update(rawDev.x, dt)
        val gy = gravLPY.update(rawDev.y, dt)
        val gz = gravLPZ.update(rawDev.z, dt)
        val gravityDev = Vec3(gx, gy, gz)

        val gnss = gnssEngine.gnssState.value
        mountShifted = if (gnss.speedMs < 0.5f && calibration.isFixedMount) {
            MountingCalibrationSolver.isMountShifted(calibration, gravityDev)
        } else false

        val linearDev = rawDev - gravityDev
        val linearVeh = qDevToVeh.rotate(linearDev)

        val rawLatG = accelLPX.update(linearVeh.x / GRAVITY, dt)
        val rawLongG = accelLPY.update(linearVeh.y / GRAVITY, dt)
        val rawVertG = accelLPZ.update(linearVeh.z / GRAVITY, dt)

        // Apply 0.025 G deadzone to eliminate stationary sensor noise flicker
        latG = if (abs(rawLatG) < 0.025f) 0f else rawLatG
        longG = if (abs(rawLongG) < 0.025f) 0f else rawLongG
        vertG = if (abs(rawVertG) < 0.025f) 0f else rawVertG
        combinedG = sqrt(latG * latG + longG * longG)

        if (calibration.isFixedMount) {
            synchronized(gForceTrail) {
                if (gForceTrail.size >= 24) gForceTrail.removeFirst()
                gForceTrail.addLast(latG to longG)
            }
        }

        if (_dynamics.value.isDeadReckoned) {
            drSpeedMs = (drSpeedMs + longG * GRAVITY * dt).coerceIn(0f, 80f)
        }

        if (longG > peakAccelG) peakAccelG = longG
        if (-longG > peakBrakingG) peakBrakingG = -longG
        if (abs(latG) > peakLateralG) peakLateralG = abs(latG)

        publishState(force = false)
    }

    private fun handleGyro(sample: SensorSample) {
        val dt = if (lastGyroTsNs > 0L) (sample.timestampNs - lastGyroTsNs) / 1_000_000_000f else 0.02f
        lastGyroTsNs = sample.timestampNs
        if (dt <= 0f || dt > 0.5f) return

        val unbiasedDev = Vec3(
            sample.x - calibration.gyroBiasX,
            sample.y - calibration.gyroBiasY,
            sample.z - calibration.gyroBiasZ
        )
        val vehGyro = qDevToVeh.rotate(unbiasedDev)
        val rollRateDegSec = vehGyro.y.toDegrees()
        val rawYawDegSec = vehGyro.z.toDegrees()
        val filteredYaw = yawRateLP.update(rawYawDegSec, dt)
        currentYawRateDegSec = if (abs(filteredYaw) < 0.6f) 0f else filteredYaw

        // Instantaneous gyro-driven heading integration (compass corrects drift in handleRotationVector)
        if (compassInitialized) {
            // Clockwise turn viewed from above is negative Z rotation => +heading
            currentCompassHeadingDeg = ((currentCompassHeadingDeg - currentYawRateDegSec * dt) + 360f) % 360f
        }

        val gnss = gnssEngine.gnssState.value
        val canComputeLean = calibration.vehicleType == VehicleType.TWO_WHEELER &&
            calibration.isCalibrated &&
            calibration.isFixedMount

        if (!canComputeLean) {
            fusedLeanDeg = 0f
            displayLeanDeg = 0f
        } else if (gnss.speedMs < 2.2f) {
            // Smoothly decay toward 0 when stationary/walking
            fusedLeanDeg *= 0.92f
            displayLeanDeg = leanLP.update(fusedLeanDeg, dt)
        } else {
            // Right turn = clockwise around +Z (up) => negative vehGyro.z => positive right lean
            val centripetalRad = atan2(-gnss.speedMs * vehGyro.z, GRAVITY)
            val centripetalDeg = centripetalRad.toDegrees().coerceIn(-60f, 60f)
            fusedLeanDeg = ((fusedLeanDeg + rollRateDegSec * dt) * 0.94f + centripetalDeg * 0.06f)
                .coerceIn(-60f, 60f)
            val filtered = leanLP.update(fusedLeanDeg, dt)
            displayLeanDeg = if (abs(filtered) < 0.8f) 0f else filtered
        }

        if (canComputeLean) {
            leanHistoryBuffer.push(displayLeanDeg)
            if (displayLeanDeg < 0f && -displayLeanDeg > maxLeftLean) maxLeftLean = -displayLeanDeg
            if (displayLeanDeg > 0f && displayLeanDeg > maxRightLean) maxRightLean = displayLeanDeg
        }

        publishState(force = false)
    }

    private fun handleRotationVector(sample: SensorSample) {
        val rotMatrix = FloatArray(9)
        val rotVec = floatArrayOf(sample.x, sample.y, sample.z, sample.w)
        SensorManager.getRotationMatrixFromVector(rotMatrix, rotVec)

        // Remap coordinate system when device is held upright (e.g. portrait mount) to avoid gimbal-lock jumps
        val remapped = FloatArray(9)
        // rotMatrix[8] is the Z-component of device Z in world frame (cos of tilt from flat)
        if (abs(rotMatrix[8]) < 0.5f) {
            SensorManager.remapCoordinateSystem(
                rotMatrix,
                SensorManager.AXIS_X,
                SensorManager.AXIS_Z,
                remapped
            )
        } else {
            System.arraycopy(rotMatrix, 0, remapped, 0, 9)
        }

        val orientation = FloatArray(3)
        SensorManager.getOrientation(remapped, orientation)

        // Apply True North declination + complementary correction against gyro-integrated heading
        val rawAzimuthRad = orientation[0] + (magneticDeclinationDeg * PI.toFloat() / 180f)
        val s = kotlin.math.sin(rawAzimuthRad)
        val c = kotlin.math.cos(rawAzimuthRad)
        if (!compassInitialized) {
            compassSinAvg = s
            compassCosAvg = c
            compassInitialized = true
            currentCompassHeadingDeg = ((atan2(s, c).toDegrees()) + 360f) % 360f
        } else {
            val alpha = 0.14f
            compassSinAvg += alpha * (s - compassSinAvg)
            compassCosAvg += alpha * (c - compassCosAvg)
            val magTrueDeg = ((atan2(compassSinAvg, compassCosAvg).toDegrees()) + 360f) % 360f
            // Gently pull gyro-integrated heading toward True North magnetometer (0.12 weight)
            val err = ((magTrueDeg - currentCompassHeadingDeg + 540f) % 360f) - 180f
            currentCompassHeadingDeg = ((currentCompassHeadingDeg + err * 0.12f) + 360f) % 360f
        }

        if (calibration.isFixedMount) {
            // World +Z (Up / opposite gravity) in device coordinates is row 2 of rotMatrix: (rotMatrix[6], rotMatrix[7], rotMatrix[8])
            val upInDevice = Vec3(rotMatrix[6], rotMatrix[7], rotMatrix[8])
            val upInVehicle = qDevToVeh.rotate(upInDevice).normalized()
            // Vehicle frame: X = Right, Y = Forward, Z = Up
            val rawRollDeg = atan2(upInVehicle.x, upInVehicle.z).toDegrees()
            val rawPitchDeg = atan2(
                -upInVehicle.y,
                sqrt(upInVehicle.x * upInVehicle.x + upInVehicle.z * upInVehicle.z)
            ).toDegrees()
            currentRollDeg = horizonRollLP.update(rawRollDeg, 0.05f)
            currentPitchDeg = horizonPitchLP.update(rawPitchDeg, 0.05f)
        }

        publishState(force = false)
    }

    private fun publishState(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastPublishMs) < UI_PUBLISH_INTERVAL_MS) return
        lastPublishMs = now

        val gnss = gnssEngine.gnssState.value
        val canComputeLean = calibration.vehicleType == VehicleType.TWO_WHEELER &&
            calibration.isCalibrated &&
            calibration.isFixedMount
        val leanConf = when {
            !canComputeLean -> MeasurementConfidence.UNAVAILABLE
            gnss.speedMs < 2.2f -> MeasurementConfidence.LOW
            gnss.accuracyM < 12f -> MeasurementConfidence.MEDIUM
            else -> MeasurementConfidence.LOW
        }
        val heading = if (gnss.speedMs > 1.5f && gnss.hasBearing) gnss.bearingDeg else currentCompassHeadingDeg

        _dynamics.update { cur ->
            cur.copy(
                headingDeg = heading,
                leanAngleDeg = displayLeanDeg,
                maxLeftLeanDeg = maxLeftLean,
                maxRightLeanDeg = maxRightLean,
                leanConfidence = leanConf,
                rollDeg = currentRollDeg,
                pitchDeg = currentPitchDeg,
                yawRateDegPerSec = currentYawRateDegSec,
                lateralG = if (calibration.isFixedMount) latG else 0f,
                longitudinalG = if (calibration.isFixedMount) longG else 0f,
                verticalG = if (calibration.isFixedMount) vertG else 0f,
                combinedG = if (calibration.isFixedMount) combinedG else 0f,
                peakAccelG = peakAccelG,
                peakBrakingG = peakBrakingG,
                peakLateralG = peakLateralG,
                mountShiftedWarning = mountShifted
            )
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(lat1 * PI / 180.0) * kotlin.math.cos(lat2 * PI / 180.0) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
        return 2.0 * r * kotlin.math.atan2(sqrt(a), sqrt(1.0 - a))
    }
}
