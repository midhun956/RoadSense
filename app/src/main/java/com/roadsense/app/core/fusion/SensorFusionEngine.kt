package com.roadsense.app.core.fusion

import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import kotlinx.coroutines.delay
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

private data class RideObservation(val timestampNs: Long, val dynamics: VehicleDynamicsState)
private data class GyroObservation(val timestampNs: Long, val raw: Vec3, val unbiased: Vec3)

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
        private const val UI_PUBLISH_INTERVAL_MS = 80L
    }

    private val _dynamics = MutableStateFlow(VehicleDynamicsState())
    val dynamics: StateFlow<VehicleDynamicsState> = _dynamics.asStateFlow()

    private val leanHistoryBuffer = FloatRingBuffer(180)

    @Synchronized
    fun leanHistory() = leanHistoryBuffer.toArray()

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
    private val activeConsumers = mutableSetOf<String>()
    private var expirationJob: Job? = null
    private var rideTracker: SustainedDynamicsTracker? = null
    private var rideCalibration: MountingCalibration? = null
    private var calibrationInProgress = false
    private var rideStartNs = 0L
    private val rideObservations = ArrayDeque<RideObservation>(96)

    @Synchronized
    fun setRideTracker(tracker: SustainedDynamicsTracker?, policy: MountingCalibration?, startNs: Long) {
        rideTracker = tracker
        rideCalibration = policy
        rideStartNs = startNs
        rideObservations.clear()
        tracker?.clearWindows()
        if (policy != null && policy.isCalibrated && calibration != policy) {
            calibration = policy
            qDevToVeh = Quaternion(policy.qx, policy.qy, policy.qz, policy.qw).normalized()
        }
        if (tracker != null) {
            mountShifted = false
            mountShiftSinceNs = 0L
            mountClearSinceNs = 0L
            fusedLeanDeg = 0f
            displayLeanDeg = 0f
            leanLP.reset()
            accelLPX.reset()
            accelLPY.reset()
            accelLPZ.reset()
            displayLongLP.reset()
            longitudinalKalman.reset()
            lastObservedSpeedNs = 0L
            lastAcceptedSpeedNs = 0L
        }
    }

    @Synchronized
    fun ridePeaks() = rideTracker?.peaks()

    @Synchronized
    fun rideDynamics(timestampNs: Long): VehicleDynamicsState? {
        if (rideTracker == null || !matchesRidePolicy() || timestampNs < rideStartNs) return null
        return rideObservations
            .minByOrNull { abs(timestampNs - it.timestampNs) }
            ?.takeIf { abs(timestampNs - it.timestampNs) <= 500_000_000L }
            ?.dynamics
    }

    @Synchronized
    fun setCalibrationInProgress(inProgress: Boolean) {
        calibrationInProgress = inProgress
        rideTracker?.clearWindows()
        rideObservations.clear()
    }

    @Synchronized
    fun isRideMountStable(): Boolean =
        rideTracker != null && matchesRidePolicy() && !calibrationInProgress && !mountShifted

    private fun matchesRidePolicy(): Boolean {
        val rc = rideCalibration ?: return false
        return calibration.isCalibrated &&
            calibration.mountType == rc.mountType &&
            calibration.vehicleType == rc.vehicleType &&
            calibration.calibratedAtMs == rc.calibratedAtMs
    }


    // Smoothed filters for live G-force & display (rejects scooter chatter while tracking real braking/cornering)
    private val accelLPX = LowPassFilter(1.6f)
    private val accelLPY = LowPassFilter(1.6f)
    private val accelLPZ = LowPassFilter(2.5f)
    private val displayLongLP = LowPassFilter(1.6f)
    private val leanLP = LowPassFilter(3.0f)
    private val yawRateLP = LowPassFilter(3.0f)
    private val horizonRollLP = LowPassFilter(4.0f)
    private val horizonPitchLP = LowPassFilter(4.0f)

    private var lastAccelTsNs = 0L
    private var lastGyroTsNs = 0L
    private var lastRotTsNs = 0L
    private var lastPublishMs = 0L
    private var hasMagneticHeading = false

    private val gyroHistory = ArrayDeque<GyroObservation>(12)
    private var latestBaroPressureHpa: Float? = null

    private var fusedLeanDeg = 0f
    private var displayLeanDeg = 0f
    private var currentRollDeg = 0f
    private var currentPitchDeg = 0f
    private var currentCompassHeadingDeg = 0f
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
    private var mountShiftSinceNs = 0L
    private var mountClearSinceNs = 0L

    // Elevation & gradient state
    private var lastGradLat = Double.NaN
    private var lastGradLon = Double.NaN
    private var latestElevationTsNs = 0L
    private var latestFilteredElevM: Double? = null
    private var latestVertSpeedMs: Float? = null
    private var latestGradPct: Float? = null
    private var latestGradConf = MeasurementConfidence.UNAVAILABLE
    private var latestGradAvail = AvailabilityState.INSUFFICIENT_DATA

    // GNSS aiding state
    private var gnssState = GnssState()
    private var lastAcceptedSpeedNs = 0L
    private var lastObservedSpeedNs = 0L
    private var gnssDynamicsNs = 0L
    private var longitudinalAvailable = false
    private var lastBaroNs = 0L

    private fun freshSpeed(gnss: GnssState, tsNs: Long): Float? =
        gnss.speedMs.takeIf {
            gnss.hasSpeed && gnss.freshness == GnssFreshness.FRESH &&
                tsNs - gnss.elapsedRealtimeNanos in -500_000_000L..3_500_000_000L &&
                gnss.accuracyM < 35f && (gnss.speedAccuracyMps ?: 0.8f) in 0f..3.0f
        }

    /** Measured fresh Doppler speed, or validated coordinate-based estimate when fresh Doppler speed is missing. */
    private fun effectiveSpeed(gnss: GnssState, tsNs: Long): Float? {
        freshSpeed(gnss, tsNs)?.let { return it }
        if (gnss.freshness != GnssFreshness.FRESH) return null
        if (tsNs - gnss.elapsedRealtimeNanos !in -500_000_000L..3_500_000_000L) return null
        if (gnss.accuracyM >= 35f) return null
        return gnss.estimatedSpeedMs?.takeIf { it.isFinite() && it >= 0f }
    }

    private fun gnssAcceleration(tsNs: Long): Float? =
        latestGnssAccelG.takeIf {
            tsNs - gnssDynamicsNs in -500_000_000L..2_500_000_000L &&
                gnssState.freshness == GnssFreshness.FRESH
        }

    private var latestGnssAccelG: Float? = null
    private var latestTurnRadiusM: Float? = null

    @Synchronized
    fun updateCalibration(newCalibration: MountingCalibration) {
        val mountChanged = calibration != newCalibration
        if (!mountChanged) return
        rideObservations.clear()
        calibration = newCalibration
        qDevToVeh = Quaternion(
            newCalibration.qx,
            newCalibration.qy,
            newCalibration.qz,
            newCalibration.qw
        ).normalized()
        run {
            attitudeCompensator.reset()
            sustainedTracker.clearWindows()
            rideTracker?.clearWindows()
            longitudinalKalman.reset()
            dynamicAlignment.reset()
            mountShifted = false
            mountShiftSinceNs = 0L
            mountClearSinceNs = 0L
        }
    }

    @Synchronized
    fun start(consumerId: String) {
        if (!activeConsumers.add(consumerId) || activeConsumers.size > 1) return
        run {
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
        expirationJob = scope.launch(Dispatchers.Default) {
            while (true) {
                delay(250)
                synchronized(this@SensorFusionEngine) {
                    if (activeConsumers.isNotEmpty()) {
                        val nowNs = SystemClock.elapsedRealtimeNanos()
                        val accelStale = lastAccelTsNs == 0L || (nowNs - lastAccelTsNs) > 3_000_000_000L
                        val gyroStale = sensorManager.isSensorAvailable(Sensor.TYPE_GYROSCOPE) &&
                            (lastGyroTsNs == 0L || (nowNs - lastGyroTsNs) > 3_000_000_000L)
                        if (accelStale || gyroStale) {
                            sensorManager.recoverStaleListeners(3_000_000_000L)
                        }
                        publishState(force = true)
                    }
                }
            }
        }
    }

    @Synchronized
    fun stop(consumerId: String) {
        if (!activeConsumers.remove(consumerId) || activeConsumers.isNotEmpty()) return
        sensorManager.unsubscribeAllForConsumer(CONSUMER_ID)
        collectionJob?.cancel()
        collectionJob = null
        gnssJob?.cancel()
        gnssJob = null
        gnssSampleJob?.cancel()
        gnssSampleJob = null
        expirationJob?.cancel()
        expirationJob = null
        lastAccelTsNs = 0L
        lastGyroTsNs = 0L
        gyroHistory.clear()
        lastRotTsNs = 0L
        lastAcceptedSpeedNs = 0L
        lastObservedSpeedNs = 0L
        compassInitialized = false
        longitudinalAvailable = false
        gnssState = GnssState()
        latestGnssAccelG = null
        latestTurnRadiusM = null
        gnssDynamicsEstimator.reset()
        longitudinalKalman.reset()
        sustainedTracker.clearWindows()
        _dynamics.value = VehicleDynamicsState()
    }

    @Synchronized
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

    @Synchronized
    internal fun processGnssLocationSample(sample: GnssLocationSample) {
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
            tsNs = sample.elapsedRealtimeNanos,
            altitudeReference = sample.altitudeReferenceSystem
        )
        latestElevationTsNs = sample.elapsedRealtimeNanos
        latestFilteredElevM = elevEst.filteredElevationM
        latestVertSpeedMs = elevEst.verticalSpeedMs
        latestGradPct = elevEst.roadGradientPct
        latestGradConf = elevEst.gradientConfidence
        latestGradAvail = elevEst.gradientAvailability

        val gnssDyn = gnssDynamicsEstimator.update(
            sample = sample,
            isTwoWheeler = calibration.vehicleType == VehicleType.TWO_WHEELER
        )
        latestGnssAccelG = gnssDyn?.longitudinalG
        latestTurnRadiusM = gnssDyn?.turnRadiusM
        gnssDynamicsNs = sample.elapsedRealtimeNanos
        publishState(force = true)
    }

    @Synchronized
    internal fun processGnssUpdate(gnss: GnssState) {
        gnssState = gnss
        val timestamp = gnss.elapsedRealtimeNanos
        if (gnss.freshness == GnssFreshness.FRESH && timestamp > lastObservedSpeedNs) {
            lastObservedSpeedNs = timestamp
            val speed = effectiveSpeed(gnss, SystemClock.elapsedRealtimeNanos())
            // Allow realistic Android GNSS processing/dispatch latency (up to 1.0 s).
            if (speed != null && (lastAccelTsNs == 0L || abs(lastAccelTsNs - timestamp) <= 1_000_000_000L)) {
                if (timestamp - lastAcceptedSpeedNs > 12_000_000_000L) longitudinalKalman.reset()
                val speedAcc = if (gnss.hasSpeed) gnss.speedAccuracyMps else 1.5f
                if (longitudinalKalman.updateGnss(speed, speedAcc)) lastAcceptedSpeedNs = timestamp
            }
        } else if (gnss.freshness != GnssFreshness.FRESH) {
            latestGnssAccelG = null
            latestTurnRadiusM = null
            gnssDynamicsEstimator.reset()
        }
        publishState(force = true)
    }

    @Synchronized
    internal fun processSensorSample(sample: SensorSample) {
        if (!sample.x.isFinite() || !sample.y.isFinite() || !sample.z.isFinite() || !sample.w.isFinite()) return
        when (sample.sensorType) {
            Sensor.TYPE_ACCELEROMETER -> handleAccel(sample)
            Sensor.TYPE_GYROSCOPE -> handleGyro(sample)
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR -> handleRotationVector(sample)
            Sensor.TYPE_PRESSURE -> {
                lastBaroNs = sample.timestampNs
                latestBaroPressureHpa = sample.x
                elevationEstimator.onBarometerSample(sample.x, sample.timestampNs)
            }
        }
    }

    private fun handleAccel(sample: SensorSample) {
        if (sample.timestampNs <= lastAccelTsNs) return
        val rawDt = if (lastAccelTsNs > 0L) (sample.timestampNs - lastAccelTsNs) / 1_000_000_000f else 0.02f
        lastAccelTsNs = sample.timestampNs
        if (rawDt > 0.5f) {
            sustainedTracker.clearWindows()
            rideTracker?.clearWindows()
            longitudinalKalman.reset()
            attitudeCompensator.reset()
            accelLPX.reset()
            accelLPY.reset()
            accelLPZ.reset()
            displayLongLP.reset()
            longitudinalAvailable = false
            mountShiftSinceNs = 0L
            mountClearSinceNs = 0L
            return
        }
        val dt = rawDt.coerceIn(0.002f, 0.2f)

        val rawDev = Vec3(sample.x, sample.y, sample.z)

        // Gravity compensation via adaptive Mahony quaternion attitude
        val fallbackG = gnssAcceleration(sample.timestampNs)
        val gnssAccelMps2 = (fallbackG ?: 0f) * GRAVITY
        val hasGyroSensor = sensorManager.isSensorAvailable(Sensor.TYPE_GYROSCOPE)
        val gyro = gyroHistory
            .filter { abs(sample.timestampNs - it.timestampNs) <= 300_000_000L }
            .minByOrNull { abs(sample.timestampNs - it.timestampNs) }
        val gyroFresh = gyro != null || !hasGyroSensor
        val aEarth = attitudeCompensator.update(
            rawAccelDev = rawDev,
            unbiasedGyroDev = gyro?.unbiased ?: Vec3.ZERO,
            dtSec = dt,
            gnssAccelMps2 = gnssAccelMps2,
            impactActive = sustainedTracker.isImpactActive
        )

        // Earth Up in device frame for mount-shift & dynamic alignment
        val earthUpDev = attitudeCompensator.earthUpInDevice()
        val linearDev = rawDev - earthUpDev * GRAVITY

        val gnss = gnssState
        val effSpeed = effectiveSpeed(gnss, sample.timestampNs)
        // CRITICAL: Never interpret missing GPS speed (null) as stationary (0 m/s).
        // Only run mount-shift detection when explicitly confirmed stationary, gyro is quiet, and accel is near 1 G.
        val confirmedStationary = effSpeed != null && effSpeed < 0.5f
        val gyroQuiet = if (hasGyroSensor) (gyro != null && gyro.unbiased.norm() < 0.25f) else true
        val isQuietMountCheck = abs(rawDev.norm() - GRAVITY) < 0.65f &&
            gyroQuiet &&
            confirmedStationary
        if (isQuietMountCheck && calibration.isFixedMount && calibration.isCalibrated) {
            if (MountingCalibrationSolver.isMountShifted(calibration, rawDev)) {
                mountClearSinceNs = 0L
                if (mountShiftSinceNs == 0L) mountShiftSinceNs = sample.timestampNs
                if (sample.timestampNs - mountShiftSinceNs >= 1_000_000_000L) {
                    mountShifted = true // >= 1.0 s sustained shift while confirmed stationary
                }
            } else {
                mountShiftSinceNs = 0L
                if (mountShifted) {
                    if (mountClearSinceNs == 0L) mountClearSinceNs = sample.timestampNs
                    if (sample.timestampNs - mountClearSinceNs >= 300_000_000L) {
                        mountShifted = false
                    }
                }
            }
        } else {
            mountShiftSinceNs = 0L
            mountClearSinceNs = 0L
        }

        // Dynamic forward-axis alignment during clean straight-line driving
        if (calibration.isFixedMount && calibration.isCalibrated && effSpeed != null && gnss.freshness == GnssFreshness.FRESH) {
            val aligned = dynamicAlignment.addSample(
                linearAccelDevice = linearDev,
                earthUpInDevice = earthUpDev,
                gnssAccelMps2 = gnssAccelMps2,
                gnssSpeedMs = effSpeed,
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

        val isFixedValid = !calibrationInProgress && calibration.isFixedMount && calibration.isCalibrated && !mountShifted && gyroFresh
        val imuTrustScale = computeImuTrustScale(effSpeed)
        val useInertial = isFixedValid && imuTrustScale >= 0.45f
        if (useInertial && !sustainedTracker.isImpactActive) longitudinalKalman.predict(linearVeh.y, dt, imuTrustScale)

        // GNSS acceleration derives from the speeds already used by the Kalman filter.
        // Select one estimate so those correlated observations are not counted twice.
        val selectedLongG = when {
            useInertial && longitudinalKalman.isInitialized ->
                displayLongLP.update(longitudinalKalman.lastFusedAccelMps2 / GRAVITY, dt)
            useInertial -> {
                displayLongLP.reset()
                rawLongG
            }
            calibration.isFixedMount -> {
                displayLongLP.reset()
                fallbackG
            }
            else -> {
                displayLongLP.reset()
                null
            }
        }?.takeIf { it.isFinite() }
        longitudinalAvailable = selectedLongG != null
        val impactG = linearVeh.z / GRAVITY
        val validForPeaks = useInertial && selectedLongG != null
        sustainedTracker.updateAccel(sample.timestampNs, selectedLongG ?: 0f, rawLatG, impactG, validForPeaks)
        if (matchesRidePolicy() && sample.timestampNs >= rideStartNs) {
            rideTracker?.updateAccel(sample.timestampNs, selectedLongG ?: 0f, rawLatG, impactG, validForPeaks)
        }
        latG = if (isFixedValid && abs(rawLatG) >= 0.025f) rawLatG else 0f
        longG = selectedLongG?.takeIf { abs(it) >= 0.025f } ?: 0f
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
                    gnssSpeedMs = if (gnss.hasSpeed) gnss.speedMs else gnss.estimatedSpeedMs,
                    gnssSpeedAccMps = gnss.speedAccuracyMps,
                    gnssAccelEstG = fallbackG,
                    rawAccelX = rawDev.x,
                    rawAccelY = rawDev.y,
                    rawAccelZ = rawDev.z,
                    rawGyroX = gyro?.raw?.x,
                    rawGyroY = gyro?.raw?.y,
                    rawGyroZ = gyro?.raw?.z,
                    quatX = q.x,
                    quatY = q.y,
                    quatZ = q.z,
                    quatW = q.w,
                    gravCompAccelX = aEarth.x,
                    gravCompAccelY = aEarth.y,
                    gravCompAccelZ = aEarth.z,
                    projectedLongG = rawLongG,
                    fusedLongG = selectedLongG,
                    sustainedLongG = sustainedTracker.sustainedLongG,
                    impactFlag = sustainedTracker.isImpactActive,
                    mountStable = !mountShifted,
                    estimatedBiasMps2 = if (longitudinalKalman.isInitialized) longitudinalKalman.biasMps2 else null,
                    dynamicsConfidence = computeDynamicsConfidence(gnss, imuTrustScale).name,
                    dynamicsSource = when {
                        selectedLongG == null -> MeasurementSource.UNAVAILABLE.name
                        useInertial -> MeasurementSource.DERIVED_CALCULATION.name
                        else -> MeasurementSource.GNSS_ESTIMATE.name
                    },
                    rawEllipsoidalAltM = gnss.ellipsoidalAltitudeM,
                    rawMslAltM = gnss.mslAltitudeM,
                    geoidSeparationM = gnss.geoidSeparationM,
                    appliedGeoidCorrectionM = gnss.appliedGeoidCorrectionM,
                    verticalAccuracyM = gnss.ellipsoidalVerticalAccuracyM,
                    mslAccuracyM = gnss.mslVerticalAccuracyM,
                    baroPressureHpa = latestBaroPressureHpa.takeIf { sample.timestampNs - lastBaroNs in 0L..5_000_000_000L },
                    filteredElevationM = latestFilteredElevM,
                    roadGradientPct = latestGradPct,
                    altitudeSource = gnss.altitudeSource.name,
                    altitudeRefSystem = gnss.altitudeReferenceSystem.name,
                    gnssValid = gnss.freshness == GnssFreshness.FRESH,
                    gyroTimestampNs = gyro?.timestampNs,
                    rotationTimestampNs = lastRotTsNs.takeIf { it > 0L },
                    gnssTimestampNs = gnss.elapsedRealtimeNanos.takeIf { it > 0L },
                    barometerTimestampNs = lastBaroNs.takeIf { it > 0L },
                    gyroAligned = gyroFresh,
                    gnssAligned = effSpeed != null,
                    droppedSensorCallbacks = sensorManager.droppedSampleCount,
                    droppedGnssFixes = gnssEngine.droppedSampleCount
                )
            )
        }

        publishState(force = false)
    }

    private fun handleGyro(sample: SensorSample) {
        if (sample.timestampNs <= lastGyroTsNs) return
        val rawDt = if (lastGyroTsNs > 0L) (sample.timestampNs - lastGyroTsNs) / 1_000_000_000f else 0.02f
        lastGyroTsNs = sample.timestampNs
        if (rawDt > 0.5f) {
            fusedLeanDeg = 0f
            displayLeanDeg = 0f
            gyroHistory.clear()
            return
        }
        val dt = rawDt.coerceIn(0.002f, 0.2f)

        val rawGyro = Vec3(sample.x, sample.y, sample.z)
        val unbiasedDev = Vec3(
            sample.x - calibration.gyroBiasX,
            sample.y - calibration.gyroBiasY,
            sample.z - calibration.gyroBiasZ
        )
        if (gyroHistory.size == 12) gyroHistory.removeFirst()
        gyroHistory.addLast(GyroObservation(sample.timestampNs, rawGyro, unbiasedDev))

        val vehGyro = qDevToVeh.rotate(unbiasedDev)
        val rollRateDegSec = vehGyro.y.toDegrees()
        currentYawRateRadSec = attitudeCompensator.qDevToEarth.rotate(unbiasedDev).z
        val rawYawDegSec = currentYawRateRadSec.toDegrees()
        val filteredYaw = yawRateLP.update(rawYawDegSec, dt)
        currentYawRateDegSec = if (abs(filteredYaw) < 0.6f) 0f else filteredYaw

        if (compassInitialized) {
            currentCompassHeadingDeg = ((currentCompassHeadingDeg - currentYawRateDegSec * dt) + 360f) % 360f
        }

        val gnss = gnssState
        val speed = effectiveSpeed(gnss, sample.timestampNs)
        val canComputeLean = !calibrationInProgress && calibration.vehicleType == VehicleType.TWO_WHEELER &&
            calibration.isCalibrated &&
            calibration.isFixedMount &&
            !mountShifted

        if (!canComputeLean) {
            fusedLeanDeg = 0f
            displayLeanDeg = 0f
        } else if (speed == null || speed < 2.2f) {
            fusedLeanDeg *= 0.92f
            displayLeanDeg = leanLP.update(fusedLeanDeg, dt)
        } else {
            val centripetalRad = atan2(-speed * currentYawRateRadSec, GRAVITY)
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
            val validLean = speed != null && speed >= 2.2f && !sustainedTracker.isImpactActive &&
                lastAccelTsNs > 0L && abs(sample.timestampNs - lastAccelTsNs) <= 350_000_000L
            sustainedTracker.updateLean(sample.timestampNs, displayLeanDeg, validLean)
            if (matchesRidePolicy() && sample.timestampNs >= rideStartNs && !mountShifted) {
                rideTracker?.updateLean(sample.timestampNs, displayLeanDeg, validLean)
            }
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
        val rawAzimuthRad = orientation[0]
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

    private fun computeImuTrustScale(effectiveSpeedMs: Float?): Float {
        if (!calibration.isFixedMount || !calibration.isCalibrated || mountShifted) return 0.1f
        var trust = 1.0f
        if (calibration.mountType == MountType.HANDLEBAR) {
            // Handlebar steering & fork flex reduce IMU longitudinal/lateral trust
            trust *= 0.72f
            if (effectiveSpeedMs != null && effectiveSpeedMs < 4.0f && abs(currentYawRateDegSec) > 15f) {
                trust *= 0.4f // confirmed low-speed steering maneuver
            }
        }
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
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastPublishMs) < UI_PUBLISH_INTERVAL_MS) return
        lastPublishMs = now

        val gnss = gnssState
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val measuredSpeed = freshSpeed(gnss, nowNs)
        val effSpeed = effectiveSpeed(gnss, nowNs)
        val hasAccelSensor = sensorManager.isSensorAvailable(Sensor.TYPE_ACCELEROMETER)
        val hasGyroSensor = sensorManager.isSensorAvailable(Sensor.TYPE_GYROSCOPE)
        val blockedByPower = sensorManager.isSensorBlockedByPowerPolicy(Sensor.TYPE_ACCELEROMETER, 50)
        val accelFresh = lastAccelTsNs > 0L && nowNs - lastAccelTsNs in -500_000_000L..800_000_000L
        val gyroFresh = (lastGyroTsNs > 0L && nowNs - lastGyroTsNs in -500_000_000L..800_000_000L) || !hasGyroSensor
        val hasFixedMount = !calibrationInProgress && calibration.isFixedMount && calibration.isCalibrated && !mountShifted
        val canComputeLean = hasFixedMount && gyroFresh && accelFresh &&
            effSpeed != null && effSpeed >= 2.2f && calibration.vehicleType == VehicleType.TWO_WHEELER
        val imuTrustScale = computeImuTrustScale(effSpeed)
        val dynConf = computeDynamicsConfidence(gnss, imuTrustScale)
        val inertialSpeed = effSpeed == null && hasFixedMount && accelFresh && gyroFresh &&
            imuTrustScale >= 0.45f && longitudinalKalman.isInitialized &&
            lastAcceptedSpeedNs > 0L && nowNs - lastAcceptedSpeedNs in -500_000_000L..12_000_000_000L
        val fallbackLong = gnssAcceleration(nowNs)
        // Keep live G-force readings visible during brief road impacts (sustained peaks are gated separately).
        val validImu = hasFixedMount && accelFresh && gyroFresh
        val altitudeFresh = latestElevationTsNs == gnss.elapsedRealtimeNanos && gnss.altitudeM != null && gnss.freshness == GnssFreshness.FRESH &&
            nowNs - gnss.elapsedRealtimeNanos in -500_000_000L..3_500_000_000L

        val baseMountReason: String? = when {
            !calibration.isFixedMount -> "Pocket mode — mount phone"
            !calibration.isCalibrated -> "Not calibrated — calibrate in Settings"
            calibrationInProgress -> "Calibrating mount…"
            mountShifted -> "Mount shift detected — recalibrate"
            !hasAccelSensor -> "No accelerometer sensor"
            blockedByPower -> "Disabled by power saver"
            !accelFresh -> "Waiting for IMU — recovering"
            !gyroFresh -> "Gyroscope stale — recovering"
            else -> null
        }

        val mountAvail = when {
            !calibration.isFixedMount -> AvailabilityState.REQUIRES_FIXED_MOUNT
            !calibration.isCalibrated || mountShifted -> AvailabilityState.UNCALIBRATED
            !hasAccelSensor -> AvailabilityState.UNSUPPORTED_HARDWARE
            blockedByPower -> AvailabilityState.DISABLED_BY_POWER_POLICY
            !accelFresh || !gyroFresh -> AvailabilityState.STALE
            else -> AvailabilityState.AVAILABLE
        }
        val leanAvail = when {
            !calibration.isFixedMount -> AvailabilityState.REQUIRES_FIXED_MOUNT
            !calibration.isCalibrated || mountShifted -> AvailabilityState.UNCALIBRATED
            calibration.vehicleType != VehicleType.TWO_WHEELER -> AvailabilityState.UNAVAILABLE
            !hasAccelSensor || !hasGyroSensor -> AvailabilityState.UNSUPPORTED_HARDWARE
            blockedByPower -> AvailabilityState.DISABLED_BY_POWER_POLICY
            !accelFresh || !gyroFresh -> AvailabilityState.STALE
            effSpeed == null -> AvailabilityState.INSUFFICIENT_DATA
            effSpeed < 2.2f -> AvailabilityState.LOW_CONFIDENCE
            else -> AvailabilityState.ESTIMATED
        }
        val leanReason: String? = when {
            canComputeLean -> null
            !calibration.isFixedMount -> "Pocket mode — mount phone"
            !calibration.isCalibrated -> "Not calibrated — calibrate in Settings"
            calibrationInProgress -> "Calibrating mount…"
            mountShifted -> "Mount shift detected — recalibrate"
            calibration.vehicleType != VehicleType.TWO_WHEELER -> "Two-wheeler only"
            !hasAccelSensor || !hasGyroSensor -> "Requires accelerometer & gyroscope"
            blockedByPower -> "Disabled by power saver"
            !accelFresh || !gyroFresh -> "IMU stale — recovering"
            gnss.freshness == GnssFreshness.LOST -> "GPS signal lost"
            !gnss.hasPosition -> "Waiting for GPS fix"
            effSpeed == null -> "Waiting for speed data"
            effSpeed < 2.2f -> "Ride above 8 km/h"
            else -> "Waiting for telemetry"
        }
        val leanConf = when {
            !canComputeLean -> MeasurementConfidence.UNAVAILABLE
            calibration.mountType == MountType.HANDLEBAR && abs(currentYawRateDegSec) > 20f -> MeasurementConfidence.LOW
            gnss.accuracyM < 12f && measuredSpeed != null -> MeasurementConfidence.MEDIUM
            else -> MeasurementConfidence.LOW
        }
        val headingSource = when {
            effSpeed != null && effSpeed > 1.5f && gnss.hasBearing -> HeadingSource.GNSS_COURSE
            compassInitialized && nowNs - lastRotTsNs in -500_000_000L..1_500_000_000L && hasMagneticHeading -> HeadingSource.MAGNETIC_NORTH
            compassInitialized && nowNs - lastRotTsNs in -500_000_000L..1_500_000_000L -> HeadingSource.RELATIVE_GYRO
            else -> HeadingSource.UNAVAILABLE
        }
        val heading = when (headingSource) {
            HeadingSource.GNSS_COURSE -> gnss.bearingDeg
            HeadingSource.MAGNETIC_NORTH, HeadingSource.RELATIVE_GYRO -> currentCompassHeadingDeg
            HeadingSource.UNAVAILABLE -> null
        }

        _dynamics.update { cur ->
            cur.copy(
                speedKmh = effSpeed?.times(3.6f) ?: if (inertialSpeed) longitudinalKalman.velocityMs * 3.6f else null,
                speedSource = when {
                    measuredSpeed != null -> MeasurementSource.DIRECT_HARDWARE
                    effSpeed != null -> MeasurementSource.GNSS_ESTIMATE
                    inertialSpeed -> MeasurementSource.EXPERIMENTAL_ESTIMATE
                    else -> MeasurementSource.UNAVAILABLE
                },
                isInertialSpeedEstimate = inertialSpeed,
                inertialUncertaintyKmh = if (inertialSpeed) longitudinalKalman.speedUncertaintyMps() * 3.6f else 0f,
                headingDeg = heading,
                headingSource = headingSource,
                leanAngleDeg = if (canComputeLean) displayLeanDeg else null,
                maxLeftLeanDeg = if (canComputeLean) sustainedTracker.maxLeftLeanDeg else null,
                maxRightLeanDeg = if (canComputeLean) sustainedTracker.maxRightLeanDeg else null,
                leanConfidence = leanConf,
                leanAvailability = leanAvail,
                leanSource = if (canComputeLean) MeasurementSource.EXPERIMENTAL_ESTIMATE else MeasurementSource.UNAVAILABLE,
                leanUnavailableReason = leanReason,
                rollDeg = if (hasFixedMount) currentRollDeg else null,
                pitchDeg = if (hasFixedMount) currentPitchDeg else null,
                horizonAvailability = mountAvail,
                horizonUnavailableReason = baseMountReason,
                yawRateDegPerSec = if (hasFixedMount && gyroFresh) currentYawRateDegSec else null,
                lateralG = if (validImu) latG else null,
                longitudinalG = if (validImu && longitudinalAvailable && imuTrustScale >= 0.45f) longG else fallbackLong.takeIf { calibration.isFixedMount },
                verticalG = if (validImu) vertG else null,
                combinedG = if (validImu && longitudinalAvailable) combinedG else null,
                gForceAvailability = mountAvail,
                gForceSource = when {
                    validImu && longitudinalAvailable && imuTrustScale >= 0.45f -> MeasurementSource.DERIVED_CALCULATION
                    calibration.isFixedMount && fallbackLong != null -> MeasurementSource.GNSS_ESTIMATE
                    else -> MeasurementSource.UNAVAILABLE
                },
                gForceUnavailableReason = baseMountReason,
                peakAccelG = if (hasFixedMount) sustainedTracker.sustainedPeakAccelG else null,
                peakBrakingG = if (hasFixedMount) sustainedTracker.sustainedPeakBrakingG else null,
                peakLateralG = if (hasFixedMount) sustainedTracker.sustainedPeakLateralG else null,
                instantaneousPeakAccelG = if (hasFixedMount) sustainedTracker.instantaneousPeakAccelG else null,
                instantaneousPeakBrakingG = if (hasFixedMount) sustainedTracker.instantaneousPeakBrakingG else null,
                sustainedLongG = sustainedTracker.sustainedLongG.takeIf { validImu && !sustainedTracker.isImpactActive },
                impactActive = accelFresh && sustainedTracker.isImpactActive,
                estimatedInertialBiasMps2 = if (hasFixedMount && longitudinalKalman.isInitialized) longitudinalKalman.biasMps2 else null,
                gnssAccelEstG = fallbackLong,
                dynamicsConfidence = dynConf,
                turnRadiusM = latestTurnRadiusM.takeIf { fallbackLong != null },
                filteredElevationM = latestFilteredElevM.takeIf { altitudeFresh },
                verticalSpeedMs = latestVertSpeedMs.takeIf { altitudeFresh },
                roadGradientPct = latestGradPct.takeIf { altitudeFresh },
                gradientConfidence = latestGradConf,
                gradientAvailability = latestGradAvail,
                roadSurfaceUnavailableReason = baseMountReason,
                mountShiftedWarning = mountShifted
            )
        }
        if (rideTracker != null && matchesRidePolicy() && lastAccelTsNs >= rideStartNs &&
            lastAccelTsNs > (rideObservations.lastOrNull()?.timestampNs ?: 0L)
        ) {
            if (rideObservations.size == 96) rideObservations.removeFirst()
            rideObservations.addLast(RideObservation(lastAccelTsNs, _dynamics.value))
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
