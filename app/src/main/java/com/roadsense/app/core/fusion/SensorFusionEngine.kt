package com.roadsense.app.core.fusion

import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorManager
import com.roadsense.app.core.altitude.ElevationAndGradientEstimator
import com.roadsense.app.core.calibration.DynamicAlignmentSolver
import com.roadsense.app.core.calibration.MountingCalibrationSolver
import com.roadsense.app.core.diagnostics.DiagnosticRecorder
import com.roadsense.app.core.diagnostics.DiagnosticSnapshot
import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.core.math.LowPassFilter
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.math.toDegrees
import com.roadsense.app.core.math.toRadians
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.HeadingSource
import com.roadsense.app.core.model.MeasurementConfidence
import com.roadsense.app.core.model.MeasurementSource
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.VehicleDynamicsState
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.location.GnssLocationSample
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
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Reusable vehicle dynamics & adaptive GNSS-aided inertial estimator.
 *
 * Pipeline:
 * 1. Adaptive Mahony quaternion attitude & ENU gravity compensation ([AttitudeAndGravityCompensator]).
 * 2. Online dynamic forward-axis alignment ([DynamicAlignmentSolver]).
 * 3. 2-state adaptive GNSS-IMU longitudinal Kalman fusion ([LongitudinalFusionFilter]).
 * 4. Impact-gated sustained acceleration & time-windowed lean validation ([SustainedDynamicsTracker]).
 * 5. Vertical Kalman elevation & adaptive 30-100m regression gradient ([ElevationAndGradientEstimator]).
 */
class SensorFusionEngine(
    private val sensorManager: CentralizedSensorManager,
    private val gnssEngine: GnssLocationEngine,
    private val scope: CoroutineScope,
    private val diagnosticRecorder: DiagnosticRecorder? = null
) {
    companion object {
        private const val GRAVITY = 9.80665f
        private const val CONSUMER_ID = "SensorFusionEngine"
        private const val UI_PUBLISH_INTERVAL_MS = 40L
    }

    private val _dynamics = MutableStateFlow(VehicleDynamicsState())
    val dynamics: StateFlow<VehicleDynamicsState> = _dynamics.asStateFlow()

    val leanHistoryBuffer = FloatRingBuffer(180)
    val gForceTrail = ArrayDeque<Pair<Float, Float>>(24)

    private val attitudeCompensator = AttitudeAndGravityCompensator()
    private val dynamicAlignment = DynamicAlignmentSolver()
    private val longitudinalKalman = LongitudinalFusionFilter()
    private val sustainedTracker = SustainedDynamicsTracker()
    private val gnssDynamicsEstimator = GnssDynamicsEstimator()
    val elevationEstimator = ElevationAndGradientEstimator()

    private var calibration = MountingCalibration()
    private var qDevToVeh = Quaternion.IDENTITY

    private var collectionJob: Job? = null
    private var gnssJob: Job? = null
    private var gnssSampleJob: Job? = null
    private var activeConsumers = 0

    // Smoothed filters for display
    private val accelLPX = LowPassFilter(2.5f)
    private val accelLPY = LowPassFilter(2.5f)
    private val accelLPZ = LowPassFilter(3.0f)
    private val leanLP = LowPassFilter(3.0f)
    private val yawRateLP = LowPassFilter(3.0f)
    private val horizonRollLP = LowPassFilter(4.0f)
    private val horizonPitchLP = LowPassFilter(4.0f)

    private var lastAccelTsNs = 0L
    private var lastGyroTsNs = 0L
    private var lastRotTsNs = 0L
    private var lastPublishMs = 0L
    private var hasMagneticHeading = false

    private var latestRawAccelDev = Vec3.ZERO
    private var latestUnbiasedGyroDev = Vec3.ZERO
    private var latestGravCompEarth = Vec3.ZERO
    private var latestBaroPressureHpa: Float? = null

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
    private var currentYawRateRadSec = 0f

    private var latG = 0f
    private var longG = 0f
    private var vertG = 0f
    private var combinedG = 0f
    private var mountShifted = false
    private var mountShiftCounter = 0

    // Elevation & gradient state
    private var lastGradLat = Double.NaN
    private var lastGradLon = Double.NaN
    private var latestFilteredElevM: Double? = null
    private var latestVertSpeedMs: Float? = null
    private var latestGradPct: Float? = null
    private var latestGradConf = MeasurementConfidence.UNAVAILABLE
    private var latestGradAvail = AvailabilityState.INSUFFICIENT_DATA

    // GNSS aiding state
    private var lastValidGnssMs = 0L
    private var latestGnssAccelG: Float? = null
    private var latestTurnRadiusM: Float? = null

    fun updateCalibration(newCalibration: MountingCalibration) {
        val mountChanged = calibration.mountType != newCalibration.mountType ||
            calibration.calibratedAtMs != newCalibration.calibratedAtMs
        calibration = newCalibration
        qDevToVeh = Quaternion(
            newCalibration.qx,
            newCalibration.qy,
            newCalibration.qz,
            newCalibration.qw
        ).normalized()
        if (mountChanged) {
            dynamicAlignment.reset()
            mountShifted = false
            mountShiftCounter = 0
        }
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
                        reason = "Attitude, lean & yaw rate",
                        sensorType = Sensor.TYPE_GYROSCOPE,
                        requestedHz = 50
                    )
                )
            }
            val rotType = if (sensorManager.isSensorAvailable(Sensor.TYPE_ROTATION_VECTOR)) {
                hasMagneticHeading = true
                Sensor.TYPE_ROTATION_VECTOR
            } else {
                hasMagneticHeading = false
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
        if (gnssSampleJob == null) {
            gnssSampleJob = scope.launch(Dispatchers.Default) {
                gnssEngine.locationSamples.collect { sample -> processGnssLocationSample(sample) }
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
            gnssSampleJob?.cancel()
            gnssSampleJob = null
        }
    }

    fun resetSessionPeaks() {
        fusedLeanDeg = 0f
        displayLeanDeg = 0f
        sustainedTracker.reset()
        longitudinalKalman.reset()
        gnssDynamicsEstimator.reset()
        elevationEstimator.reset()
        lastGradLat = Double.NaN
        lastGradLon = Double.NaN
        latestFilteredElevM = null
        latestVertSpeedMs = null
        latestGradPct = null
        latestGradConf = MeasurementConfidence.UNAVAILABLE
        latestGradAvail = AvailabilityState.INSUFFICIENT_DATA
        leanHistoryBuffer.clear()
        synchronized(gForceTrail) { gForceTrail.clear() }
        publishState(force = true)
    }

    private fun processGnssLocationSample(sample: GnssLocationSample) {
        val segDist = if (!lastGradLat.isNaN() && sample.horizontalAccuracyM < 35f) {
            haversineMeters(lastGradLat, lastGradLon, sample.latitude, sample.longitude)
        } else 0.0
        if (sample.horizontalAccuracyM < 35f) {
            lastGradLat = sample.latitude
            lastGradLon = sample.longitude
        }

        val elevEst = elevationEstimator.onGnssSample(
            altitudeM = sample.altitudeM,
            verticalAccuracyM = sample.verticalAccuracyM,
            horizontalAccuracyM = sample.horizontalAccuracyM,
            speedMs = sample.speedMs,
            segmentDistM = segDist,
            tsNs = sample.elapsedRealtimeNanos
        )
        latestFilteredElevM = elevEst.filteredElevationM
        latestVertSpeedMs = elevEst.verticalSpeedMs
        latestGradPct = elevEst.roadGradientPct
        latestGradConf = elevEst.gradientConfidence
        latestGradAvail = elevEst.gradientAvailability

        val gnssDyn = gnssDynamicsEstimator.update(
            sample = sample,
            isTwoWheeler = calibration.vehicleType == VehicleType.TWO_WHEELER
        )
        if (gnssDyn != null) {
            latestGnssAccelG = gnssDyn.longitudinalG
            latestTurnRadiusM = gnssDyn.turnRadiusM
        }

        if (sample.hasSpeed && sample.horizontalAccuracyM < 35f) {
            longitudinalKalman.updateGnss(sample.speedMs, sample.speedAccuracyMps)
        }
    }

    private fun processGnssUpdate(gnss: GnssState) {
        val nowMs = System.currentTimeMillis()
        if (gnss.freshness == GnssFreshness.FRESH &&
            (gnss.fixStatus == GnssFixStatus.FIX_2D || gnss.fixStatus == GnssFixStatus.FIX_3D)
        ) {
            lastValidGnssMs = nowMs
            val altForGeo = gnss.altitudeM?.toFloat() ?: 0f
            runCatching {
                val geo = GeomagneticField(
                    gnss.latitude.toFloat(),
                    gnss.longitude.toFloat(),
                    altForGeo,
                    nowMs
                )
                magneticDeclinationDeg = geo.declination
            }

            val speedKmh = if (longitudinalKalman.isInitialized && calibration.isFixedMount && calibration.isCalibrated) {
                longitudinalKalman.velocityMs * 3.6f
            } else if (gnss.hasSpeed) {
                gnss.speedMs * 3.6f
            } else null

            _dynamics.update {
                it.copy(
                    speedKmh = speedKmh,
                    speedSource = if (speedKmh != null) MeasurementSource.DIRECT_HARDWARE else MeasurementSource.UNAVAILABLE,
                    headingDeg = if (gnss.speedMs > 1.5f && gnss.hasBearing) gnss.bearingDeg else if (compassInitialized) currentCompassHeadingDeg else null,
                    headingSource = if (gnss.speedMs > 1.5f && gnss.hasBearing) HeadingSource.GNSS_COURSE else if (compassInitialized) HeadingSource.MAGNETIC_NORTH else HeadingSource.UNAVAILABLE,
                    filteredElevationM = latestFilteredElevM,
                    verticalSpeedMs = latestVertSpeedMs,
                    roadGradientPct = latestGradPct,
                    gradientConfidence = latestGradConf,
                    gradientAvailability = latestGradAvail,
                    isInertialSpeedEstimate = false,
                    inertialUncertaintyKmh = 0f
                )
            }
        } else if (calibration.isFixedMount && calibration.isCalibrated && lastValidGnssMs > 0L && longitudinalKalman.isInitialized) {
            if (!longitudinalKalman.isOutageExceeded()) {
                val uncertaintyKmh = longitudinalKalman.speedUncertaintyMps() * 3.6f
                _dynamics.update {
                    it.copy(
                        speedKmh = (longitudinalKalman.velocityMs * 3.6f).coerceAtLeast(0f),
                        speedSource = MeasurementSource.EXPERIMENTAL_ESTIMATE,
                        isInertialSpeedEstimate = true,
                        inertialUncertaintyKmh = uncertaintyKmh
                    )
                }
            } else {
                _dynamics.update {
                    it.copy(
                        speedKmh = null,
                        speedSource = MeasurementSource.UNAVAILABLE,
                        isInertialSpeedEstimate = false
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
            Sensor.TYPE_PRESSURE -> {
                latestBaroPressureHpa = sample.x
                elevationEstimator.onBarometerSample(sample.x, sample.timestampNs)
            }
        }
    }

    private fun handleAccel(sample: SensorSample) {
        val dt = if (lastAccelTsNs > 0L) (sample.timestampNs - lastAccelTsNs) / 1_000_000_000f else 0.02f
        lastAccelTsNs = sample.timestampNs
        if (dt <= 0f || dt > 0.5f) return

        val rawDev = Vec3(sample.x, sample.y, sample.z)
        latestRawAccelDev = rawDev

        // Gravity compensation via adaptive Mahony quaternion attitude
        val gnssAccelMps2 = (latestGnssAccelG ?: 0f) * GRAVITY
        val aEarth = attitudeCompensator.update(
            rawAccelDev = rawDev,
            unbiasedGyroDev = latestUnbiasedGyroDev,
            dtSec = dt,
            gnssAccelMps2 = gnssAccelMps2,
            impactActive = sustainedTracker.isImpactActive
        )
        latestGravCompEarth = aEarth

        // Earth Up in device frame for mount-shift & dynamic alignment
        val earthUpDev = attitudeCompensator.earthUpInDevice()
        val linearDev = rawDev - earthUpDev * GRAVITY

        val gnss = gnssEngine.gnssState.value
        val isStationary = gnss.speedMs < 0.5f && abs(rawDev.norm() - GRAVITY) < 0.6f
        if (isStationary && calibration.isFixedMount && calibration.isCalibrated) {
            if (MountingCalibrationSolver.isMountShifted(calibration, rawDev)) {
                mountShiftCounter++
                if (mountShiftCounter >= 50) mountShifted = true // > ~1s sustained shift while stationary
            } else {
                mountShiftCounter = 0
                mountShifted = false
            }
        }

        // Dynamic forward-axis alignment during clean straight-line driving
        if (calibration.isFixedMount && calibration.isCalibrated && gnss.freshness == GnssFreshness.FRESH) {
            val aligned = dynamicAlignment.addSample(
                linearAccelDevice = linearDev,
                earthUpInDevice = earthUpDev,
                gnssAccelMps2 = gnssAccelMps2,
                gnssSpeedMs = gnss.speedMs,
                yawRateRadSec = currentYawRateRadSec,
                impactActive = sustainedTracker.isImpactActive
            )
            if (aligned) {
                dynamicAlignment.applyRefinement(calibration, earthUpDev)?.let { refined ->
                    qDevToVeh = Quaternion(refined.qx, refined.qy, refined.qz, refined.qw).normalized()
                }
            }
        }

        // Project gravity-compensated linear acceleration into Vehicle Frame (X=Right, Y=Forward, Z=Up)
        val linearVeh = qDevToVeh.rotate(linearDev)

        val rawLatG = accelLPX.update(linearVeh.x / GRAVITY, dt)
        val rawLongG = accelLPY.update(linearVeh.y / GRAVITY, dt)
        val rawVertG = accelLPZ.update(linearVeh.z / GRAVITY, dt)

        val isFixedValid = calibration.isFixedMount && calibration.isCalibrated && !mountShifted

        // Mount-specific IMU trust scale for adaptive Kalman fusion
        val imuTrustScale = computeImuTrustScale(gnss)
        if (isFixedValid) {
            longitudinalKalman.predict(linearVeh.y, dt, imuTrustScale)
        }

        sustainedTracker.updateAccel(
            tsNs = sample.timestampNs,
            rawLongG = rawLongG,
            rawLatG = rawLatG,
            rawVertG = rawVertG,
            isValidSample = isFixedValid
        )

        // Blend Kalman unbiased longitudinal accel with GNSS fallback when handlebar steering/vibration reduces trust
        val kalmanLongG = if (longitudinalKalman.isInitialized) {
            longitudinalKalman.lastFusedAccelMps2 / GRAVITY
        } else {
            sustainedTracker.filteredLongG
        }
        val gnssFallbackG = latestGnssAccelG
        val blendedLongG = if (imuTrustScale < 0.45f && gnssFallbackG != null) {
            kalmanLongG * imuTrustScale + gnssFallbackG * (1f - imuTrustScale)
        } else {
            sustainedTracker.filteredLongG
        }

        latG = if (abs(sustainedTracker.filteredLatG) < 0.025f) 0f else sustainedTracker.filteredLatG
        longG = if (abs(blendedLongG) < 0.025f) 0f else blendedLongG
        vertG = if (abs(rawVertG) < 0.025f) 0f else rawVertG
        combinedG = sqrt(latG * latG + longG * longG)

        if (isFixedValid) {
            synchronized(gForceTrail) {
                if (gForceTrail.size >= 24) gForceTrail.removeFirst()
                gForceTrail.addLast(latG to longG)
            }
        }

        // Optional synchronized diagnostic recording (only when explicitly enabled)
        if (diagnosticRecorder?.isEnabled == true) {
            val q = attitudeCompensator.qDevToEarth
            diagnosticRecorder.record(
                DiagnosticSnapshot(
                    elapsedRealtimeNs = sample.timestampNs,
                    wallTimeMs = System.currentTimeMillis(),
                    lat = if (gnss.hasPosition) gnss.latitude else null,
                    lon = if (gnss.hasPosition) gnss.longitude else null,
                    gnssSpeedMs = if (gnss.hasSpeed) gnss.speedMs else null,
                    gnssSpeedAccMps = gnss.speedAccuracyMps,
                    gnssAccelEstG = latestGnssAccelG,
                    rawAccelX = rawDev.x,
                    rawAccelY = rawDev.y,
                    rawAccelZ = rawDev.z,
                    rawGyroX = latestUnbiasedGyroDev.x,
                    rawGyroY = latestUnbiasedGyroDev.y,
                    rawGyroZ = latestUnbiasedGyroDev.z,
                    quatX = q.x,
                    quatY = q.y,
                    quatZ = q.z,
                    quatW = q.w,
                    gravCompAccelX = aEarth.x,
                    gravCompAccelY = aEarth.y,
                    gravCompAccelZ = aEarth.z,
                    projectedLongG = rawLongG,
                    fusedLongG = longG,
                    sustainedLongG = sustainedTracker.sustainedLongG,
                    impactFlag = sustainedTracker.isImpactActive,
                    mountStable = !mountShifted,
                    estimatedBiasMps2 = if (longitudinalKalman.isInitialized) longitudinalKalman.biasMps2 else null,
                    dynamicsConfidence = computeDynamicsConfidence(gnss, imuTrustScale).name,
                    dynamicsSource = if (isFixedValid) MeasurementSource.DERIVED_CALCULATION.name else MeasurementSource.UNAVAILABLE.name,
                    rawEllipsoidalAltM = gnss.ellipsoidalAltitudeM,
                    rawMslAltM = gnss.mslAltitudeM,
                    geoidSeparationM = gnss.geoidSeparationM,
                    appliedGeoidCorrectionM = gnss.appliedGeoidCorrectionM,
                    verticalAccuracyM = gnss.verticalAccuracyM,
                    mslAccuracyM = gnss.mslVerticalAccuracyM,
                    baroPressureHpa = latestBaroPressureHpa,
                    filteredElevationM = latestFilteredElevM,
                    roadGradientPct = latestGradPct,
                    altitudeSource = gnss.altitudeSource.name,
                    altitudeRefSystem = gnss.altitudeReferenceSystem.name,
                    gnssValid = gnss.freshness == GnssFreshness.FRESH
                )
            )
        }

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
        latestUnbiasedGyroDev = unbiasedDev

        val vehGyro = qDevToVeh.rotate(unbiasedDev)
        val rollRateDegSec = vehGyro.y.toDegrees()
        currentYawRateRadSec = vehGyro.z
        val rawYawDegSec = vehGyro.z.toDegrees()
        val filteredYaw = yawRateLP.update(rawYawDegSec, dt)
        currentYawRateDegSec = if (abs(filteredYaw) < 0.6f) 0f else filteredYaw

        if (compassInitialized) {
            currentCompassHeadingDeg = ((currentCompassHeadingDeg - currentYawRateDegSec * dt) + 360f) % 360f
        }

        val gnss = gnssEngine.gnssState.value
        val canComputeLean = calibration.vehicleType == VehicleType.TWO_WHEELER &&
            calibration.isCalibrated &&
            calibration.isFixedMount &&
            !mountShifted

        if (!canComputeLean) {
            fusedLeanDeg = 0f
            displayLeanDeg = 0f
        } else if (gnss.speedMs < 2.2f) {
            fusedLeanDeg *= 0.92f
            displayLeanDeg = leanLP.update(fusedLeanDeg, dt)
        } else {
            val centripetalRad = atan2(-gnss.speedMs * vehGyro.z, GRAVITY)
            val centripetalDeg = centripetalRad.toDegrees().coerceIn(-60f, 60f)
            val tau = if (calibration.mountType == MountType.HANDLEBAR && abs(currentYawRateDegSec) > 18f) 1.2f else 0.8f
            val alpha = (tau / (tau + dt)).coerceIn(0.5f, 0.99f)
            fusedLeanDeg = ((fusedLeanDeg + rollRateDegSec * dt) * alpha + centripetalDeg * (1f - alpha))
                .coerceIn(-60f, 60f)
            val filtered = leanLP.update(fusedLeanDeg, dt)
            displayLeanDeg = if (abs(filtered) < 0.8f) 0f else filtered
        }

        if (canComputeLean) {
            leanHistoryBuffer.push(displayLeanDeg)
            sustainedTracker.updateLean(
                tsNs = sample.timestampNs,
                leanDeg = displayLeanDeg,
                isValid = gnss.speedMs >= 2.2f && !sustainedTracker.isImpactActive
            )
        }

        publishState(force = false)
    }

    private fun handleRotationVector(sample: SensorSample) {
        val rotMatrix = FloatArray(9)
        val rotVec = floatArrayOf(sample.x, sample.y, sample.z, sample.w)
        SensorManager.getRotationMatrixFromVector(rotMatrix, rotVec)

        val remapped = FloatArray(9)
        if (abs(rotMatrix[8]) < 0.5f) {
            SensorManager.remapCoordinateSystem(rotMatrix, SensorManager.AXIS_X, SensorManager.AXIS_Z, remapped)
        } else {
            System.arraycopy(rotMatrix, 0, remapped, 0, 9)
        }

        val orientation = FloatArray(3)
        SensorManager.getOrientation(remapped, orientation)

        val rotDt = if (lastRotTsNs > 0L) ((sample.timestampNs - lastRotTsNs) / 1_000_000_000f).coerceIn(0.005f, 0.25f) else 0.05f
        lastRotTsNs = sample.timestampNs

        val isMagnetic = sample.sensorType == Sensor.TYPE_ROTATION_VECTOR
        hasMagneticHeading = isMagnetic
        val declinationRad = if (isMagnetic) (magneticDeclinationDeg * PI.toFloat() / 180f) else 0f
        val rawAzimuthRad = orientation[0] + declinationRad
        val s = sin(rawAzimuthRad)
        val c = cos(rawAzimuthRad)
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
            val err = ((magTrueDeg - currentCompassHeadingDeg + 540f) % 360f) - 180f
            currentCompassHeadingDeg = ((currentCompassHeadingDeg + err * 0.12f) + 360f) % 360f
        }

        if (calibration.isFixedMount) {
            val upInDevice = Vec3(rotMatrix[6], rotMatrix[7], rotMatrix[8])
            val upInVehicle = qDevToVeh.rotate(upInDevice).normalized()
            val rawRollDeg = atan2(upInVehicle.x, upInVehicle.z).toDegrees()
            val rawPitchDeg = atan2(
                -upInVehicle.y,
                sqrt(upInVehicle.x * upInVehicle.x + upInVehicle.z * upInVehicle.z)
            ).toDegrees()
            currentRollDeg = horizonRollLP.update(rawRollDeg, rotDt)
            currentPitchDeg = horizonPitchLP.update(rawPitchDeg, rotDt)
        }

        publishState(force = false)
    }

    private fun computeImuTrustScale(gnss: GnssState): Float {
        if (!calibration.isFixedMount || !calibration.isCalibrated || mountShifted) return 0.1f
        var trust = 1.0f
        if (calibration.mountType == MountType.HANDLEBAR) {
            // Handlebar steering & fork flex reduce IMU longitudinal/lateral trust
            trust *= 0.72f
            if (gnss.speedMs < 4.0f && abs(currentYawRateDegSec) > 15f) {
                trust *= 0.4f // low-speed steering maneuver
            }
        }
        if (sustainedTracker.isImpactActive) trust *= 0.25f
        if (!dynamicAlignment.isAligned) trust *= 0.75f
        return trust.coerceIn(0.1f, 1.0f)
    }

    private fun computeDynamicsConfidence(gnss: GnssState, imuTrustScale: Float): MeasurementConfidence = when {
        !calibration.isFixedMount || !calibration.isCalibrated || mountShifted -> MeasurementConfidence.UNAVAILABLE
        gnss.freshness == GnssFreshness.FRESH && imuTrustScale >= 0.7f && dynamicAlignment.isAligned -> MeasurementConfidence.HIGH
        gnss.freshness == GnssFreshness.FRESH && imuTrustScale >= 0.4f -> MeasurementConfidence.MEDIUM
        else -> MeasurementConfidence.LOW
    }

    private fun publishState(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastPublishMs) < UI_PUBLISH_INTERVAL_MS) return
        lastPublishMs = now

        val gnss = gnssEngine.gnssState.value
        val hasFixedMount = calibration.isFixedMount && calibration.isCalibrated && !mountShifted
        val canComputeLean = hasFixedMount && calibration.vehicleType == VehicleType.TWO_WHEELER
        val imuTrustScale = computeImuTrustScale(gnss)
        val dynConf = computeDynamicsConfidence(gnss, imuTrustScale)

        val mountAvail = when {
            !calibration.isFixedMount -> AvailabilityState.REQUIRES_FIXED_MOUNT
            !calibration.isCalibrated -> AvailabilityState.UNCALIBRATED
            mountShifted -> AvailabilityState.UNCALIBRATED
            else -> AvailabilityState.AVAILABLE
        }
        val leanAvail = when {
            !calibration.isFixedMount -> AvailabilityState.REQUIRES_FIXED_MOUNT
            !calibration.isCalibrated || mountShifted -> AvailabilityState.UNCALIBRATED
            calibration.vehicleType != VehicleType.TWO_WHEELER -> AvailabilityState.UNAVAILABLE
            gnss.speedMs < 2.2f -> AvailabilityState.LOW_CONFIDENCE
            else -> AvailabilityState.ESTIMATED
        }
        val leanConf = when {
            !canComputeLean -> MeasurementConfidence.UNAVAILABLE
            gnss.speedMs < 2.2f -> MeasurementConfidence.LOW
            calibration.mountType == MountType.HANDLEBAR && abs(currentYawRateDegSec) > 20f -> MeasurementConfidence.LOW
            gnss.accuracyM < 12f -> MeasurementConfidence.MEDIUM
            else -> MeasurementConfidence.LOW
        }
        val headingSource = when {
            gnss.speedMs > 1.5f && gnss.hasBearing -> HeadingSource.GNSS_COURSE
            compassInitialized && hasMagneticHeading -> HeadingSource.MAGNETIC_NORTH
            compassInitialized -> HeadingSource.RELATIVE_GYRO
            else -> HeadingSource.UNAVAILABLE
        }
        val heading = when (headingSource) {
            HeadingSource.GNSS_COURSE -> gnss.bearingDeg
            HeadingSource.MAGNETIC_NORTH, HeadingSource.RELATIVE_GYRO -> currentCompassHeadingDeg
            HeadingSource.UNAVAILABLE -> null
        }

        _dynamics.update { cur ->
            cur.copy(
                headingDeg = heading,
                headingSource = headingSource,
                leanAngleDeg = if (canComputeLean) displayLeanDeg else null,
                maxLeftLeanDeg = if (canComputeLean) sustainedTracker.maxLeftLeanDeg else null,
                maxRightLeanDeg = if (canComputeLean) sustainedTracker.maxRightLeanDeg else null,
                leanConfidence = leanConf,
                leanAvailability = leanAvail,
                leanSource = if (canComputeLean) MeasurementSource.EXPERIMENTAL_ESTIMATE else MeasurementSource.UNAVAILABLE,
                rollDeg = if (hasFixedMount) currentRollDeg else null,
                pitchDeg = if (hasFixedMount) currentPitchDeg else null,
                horizonAvailability = mountAvail,
                yawRateDegPerSec = if (hasFixedMount) currentYawRateDegSec else null,
                lateralG = if (hasFixedMount) latG else null,
                longitudinalG = if (hasFixedMount) longG else null,
                verticalG = if (hasFixedMount) vertG else null,
                combinedG = if (hasFixedMount) combinedG else null,
                gForceAvailability = mountAvail,
                gForceSource = if (hasFixedMount) MeasurementSource.DERIVED_CALCULATION else MeasurementSource.UNAVAILABLE,
                peakAccelG = if (hasFixedMount) sustainedTracker.sustainedPeakAccelG else null,
                peakBrakingG = if (hasFixedMount) sustainedTracker.sustainedPeakBrakingG else null,
                peakLateralG = if (hasFixedMount) sustainedTracker.sustainedPeakLateralG else null,
                instantaneousPeakAccelG = if (hasFixedMount) sustainedTracker.instantaneousPeakAccelG else null,
                instantaneousPeakBrakingG = if (hasFixedMount) sustainedTracker.instantaneousPeakBrakingG else null,
                sustainedLongG = if (hasFixedMount) sustainedTracker.sustainedLongG else null,
                impactActive = sustainedTracker.isImpactActive,
                estimatedInertialBiasMps2 = if (hasFixedMount && longitudinalKalman.isInitialized) longitudinalKalman.biasMps2 else null,
                gnssAccelEstG = latestGnssAccelG,
                dynamicsConfidence = dynConf,
                turnRadiusM = latestTurnRadiusM,
                filteredElevationM = latestFilteredElevM,
                verticalSpeedMs = latestVertSpeedMs,
                roadGradientPct = latestGradPct,
                gradientConfidence = latestGradConf,
                gradientAvailability = latestGradAvail,
                mountShiftedWarning = mountShifted
            )
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLon = (lon2 - lon1) * PI / 180.0
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1 * PI / 180.0) * cos(lat2 * PI / 180.0) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2.0 * r * atan2(sqrt(a), sqrt(1.0 - a))
    }
}
