package com.roadsense.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.roadsense.app.MainActivity
import com.roadsense.app.RoadSenseApp
import com.roadsense.app.core.altitude.ElevationAndGradientEstimator
import com.roadsense.app.core.fusion.GnssDynamicsEstimator
import com.roadsense.app.core.model.ActiveRideStats
import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.MeasurementSource
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.RecordingConfig
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.RoadEventEntity
import com.roadsense.app.data.db.TrackPointEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.roadsense.app.core.fusion.SustainedDynamicsTracker
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import android.hardware.Sensor
import kotlinx.serialization.json.Json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class RideRecordingService : Service() {

    companion object {
        const val ACTION_START = "com.roadsense.app.action.START_RIDE"
        const val ACTION_PAUSE = "com.roadsense.app.action.PAUSE_RIDE"
        const val ACTION_RESUME = "com.roadsense.app.action.RESUME_RIDE"
        const val ACTION_STOP = "com.roadsense.app.action.STOP_RIDE"
        const val ACTION_RECOVER = "com.roadsense.app.action.RECOVER_RIDE"
        const val EXTRA_RIDE_ID = "extra_ride_id"

        private const val CHANNEL_ID = "roadsense_recording"
        private const val NOTIFICATION_ID = 1001
        private const val CONSUMER_ID = "RideRecordingService"
        private const val FLUSH_BATCH_SIZE = 10
        private const val CHECKPOINT_INTERVAL_MS = 10_000L
        const val MIN_VALID_RIDE_DURATION_MS = 5_000L
        const val MIN_VALID_RIDE_DISTANCE_M = 15.0

        fun isAccidentalShortRide(durationMs: Long, distanceMeters: Double): Boolean =
            durationMs < MIN_VALID_RIDE_DURATION_MS && distanceMeters < MIN_VALID_RIDE_DISTANCE_M

        private val _stats = MutableStateFlow(ActiveRideStats())
        val stats: StateFlow<ActiveRideStats> = _stats.asStateFlow()

        private val _isScreenOn = MutableStateFlow(true)
        val isScreenOn: StateFlow<Boolean> = _isScreenOn.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val statsMutex = Mutex()
    private val commandMutex = Mutex()
    private val checkpointMutex = Mutex()
    private val mountedPeaks = SustainedDynamicsTracker()
    private var validMountedPoints = 0
    private var unavailableMountedPoints = 0
    private var motionOwned = false
    private var recordingSinceNs = 0L
    private var activeCalibration: MountingCalibration? = null
    private var pressureJob: Job? = null

    private val gnssDynamicsEstimator = GnssDynamicsEstimator()
    private val elevationEstimator = ElevationAndGradientEstimator()

    private var recordingJob: Job? = null
    private var eventJob: Job? = null
    private var timerJob: Job? = null

    private var currentRideId: Long = 0L
    private var activeConfig: RecordingConfig = RecordingConfig.FIXED_MOUNT
    private var activeMountType: MountType = MountType.HANDLEBAR
    private var lastTickElapsedMs: Long = 0L
    private var lastCheckpointElapsedMs: Long = 0L
    private var segmentIndex: Int = 0
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN
    private var lastAccuracyM = 0f
    private var minAltM: Float? = null
    private var maxAltM: Float? = null
    private var lastAltRefSystem: AltitudeReferenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID
    private var lastGeoidSepM: Double? = null
    private var lastAppliedCorrM: Double? = null
    private var gnssPeakAccelG: Float? = null
    private var gnssPeakBrakingG: Float? = null
    private var gnssPeakLateralG: Float? = null
    private var isTwoWheelerActive: Boolean = true
    private var roughDistM = 0.0
    private var smoothDistM = 0.0

    private val pendingEvents = mutableListOf<RoadEventEntity>()
    private val pendingPoints = mutableListOf<TrackPointEntity>()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> _isScreenOn.value = false
                Intent.ACTION_SCREEN_ON -> _isScreenOn.value = true
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenReceiver, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // System restarted START_STICKY service after process kill -> attempt recovery
            recoverInterruptedRide(rideId = -1L)
            return START_STICKY
        }
        when (intent.action) {
            ACTION_START -> startRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
            ACTION_RECOVER -> recoverInterruptedRide(intent.getLongExtra(EXTRA_RIDE_ID, -1L))
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        releaseAllRecordingConsumers()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startRecording() {
        serviceScope.launch {
            commandMutex.withLock {
                statsMutex.withLock {
                    val curState = _stats.value.state
                    if (curState == RecordingState.STARTING ||
                        curState == RecordingState.RECORDING ||
                        curState == RecordingState.PAUSED ||
                        curState == RecordingState.STOPPING
                    ) {
                        return@launch
                    }
                    _stats.value = _stats.value.copy(state = RecordingState.STARTING)
                }

                ServiceCompat.startForeground(
                    this@RideRecordingService,
                    NOTIFICATION_ID,
                    buildNotification("Starting ride…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )

                val container = (application as RoadSenseApp).container
                val settings = container.settingsRepository.settings.first()
                activeMountType = settings.calibration.mountType
                activeConfig = when {
                    activeMountType == MountType.POCKET && settings.recordingConfig == RecordingConfig.FIXED_MOUNT ->
                        RecordingConfig.POCKET_BASIC
                    activeMountType != MountType.POCKET -> RecordingConfig.FIXED_MOUNT
                    else -> settings.recordingConfig
                }

                val isFixedCalibrated = activeConfig == RecordingConfig.FIXED_MOUNT && settings.calibration.isCalibrated
                val dynamicsAvail = when {
                    activeConfig == RecordingConfig.POCKET_BASIC -> AvailabilityState.REQUIRES_FIXED_MOUNT
                    activeConfig == RecordingConfig.POCKET_ENHANCED -> AvailabilityState.ESTIMATED
                    !settings.calibration.isCalibrated -> AvailabilityState.UNCALIBRATED
                    else -> AvailabilityState.AVAILABLE
                }
                val roadAvail = if (isFixedCalibrated) AvailabilityState.AVAILABLE else AvailabilityState.REQUIRES_FIXED_MOUNT

                activeCalibration = settings.calibration
                mountedPeaks.reset()
                validMountedPoints = 0
                unavailableMountedPoints = 0
                val nowWallMs = System.currentTimeMillis()
                val nowMonoMs = SystemClock.elapsedRealtime()
                lastTickElapsedMs = nowMonoMs
                lastCheckpointElapsedMs = nowMonoMs
                segmentIndex = 0
                resetLocationBaselines()
                minAltM = null
                maxAltM = null
                lastAltRefSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID
                lastGeoidSepM = null
                lastAppliedCorrM = null
                gnssPeakAccelG = null
                gnssPeakBrakingG = null
                gnssPeakLateralG = null
                isTwoWheelerActive = settings.vehicleType == VehicleType.TWO_WHEELER
                gnssDynamicsEstimator.reset()
                elevationEstimator.reset()
                roughDistM = 0.0
                smoothDistM = 0.0

                container.database.rideDao().markStaleActiveRidesInterrupted()
                val label = DateTimeFormatter.ofPattern("MMM dd, HH:mm", Locale.getDefault())
                    .withZone(ZoneId.systemDefault())
                    .format(Instant.ofEpochMilli(nowWallMs))

                currentRideId = container.database.rideDao().insertRide(
                    RideEntity(
                        name = "Ride $label",
                        vehicleType = settings.vehicleType.name,
                        mountType = activeMountType.name,
                        recordingCalibration = Json.encodeToString(settings.calibration),
                        recordingConfig = activeConfig.name,
                        dynamicsAvailability = dynamicsAvail.name,
                        roadIntelAvailability = roadAvail.name,
                        recoveryState = "RECORDING",
                        startTimeMs = nowWallMs,
                        lastCheckpointMs = nowWallMs,
                        powerProfile = settings.powerProfile.name,
                        isActive = true
                    )
                )

                statsMutex.withLock {
                    _stats.value = ActiveRideStats(
                        rideId = currentRideId,
                        state = RecordingState.RECORDING,
                        recordingConfig = activeConfig,
                        dynamicsAvailability = dynamicsAvail,
                        roadIntelAvailability = roadAvail
                    )
                }
                recordingSinceNs = SystemClock.elapsedRealtimeNanos()
                container.gnssEngine.addConsumer(CONSUMER_ID)
                if (isFixedCalibrated) {
                    container.roadIntelligenceEngine.resetSession()
                    startMotion()
                }
                updateNotification("Recording (${activeConfig.name.replace('_', ' ')})")
                startCollectionLoops()
            }
        }
    }

    private fun recoverInterruptedRide(rideId: Long) {
        serviceScope.launch {
            commandMutex.withLock {
                if (_stats.value.state != RecordingState.IDLE) return@launch
                val container = (application as RoadSenseApp).container
                val ride = if (rideId > 0L) {
                    container.database.rideDao().getRide(rideId)
                } else {
                    container.database.rideDao().getInterruptedOrActiveRide()
                }
                if (ride == null || ride.recoveryState == "COMPLETED" || ride.endTimeMs > 0L) {
                    stopSelf()
                    return@launch
                }

                ServiceCompat.startForeground(
                    this@RideRecordingService,
                    NOTIFICATION_ID,
                    buildNotification("Recovering ride…"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )

                statsMutex.withLock {
                    _stats.value = _stats.value.copy(state = RecordingState.RECOVERING)
                }

                if (_stats.value.state != RecordingState.RECOVERING) return@launch
                val settings = container.settingsRepository.settings.first()
                val savedCalibration = ride.recordingCalibration?.let { encoded ->
                    runCatching { Json.decodeFromString<MountingCalibration>(encoded) }.getOrNull()
                }
                activeCalibration = (savedCalibration ?: settings.calibration).takeIf {
                    it.isCalibrated && it.mountType.name == ride.mountType && it.vehicleType.name == ride.vehicleType
                }
                isTwoWheelerActive = ride.vehicleType == VehicleType.TWO_WHEELER.name
                val wasPaused = ride.recoveryState == "PAUSED"
                currentRideId = ride.id
                activeConfig = runCatching { RecordingConfig.valueOf(ride.recordingConfig) }.getOrDefault(RecordingConfig.POCKET_BASIC)
                activeMountType = runCatching { MountType.valueOf(ride.mountType) }.getOrDefault(MountType.POCKET)
                val existingPoints = container.database.trackPointDao().getPointsForRide(ride.id)
                segmentIndex = (existingPoints.maxOfOrNull { it.segmentIndex } ?: 0) + 1
                resetLocationBaselines()

                val nowMonoMs = SystemClock.elapsedRealtime()
                lastTickElapsedMs = nowMonoMs
                lastCheckpointElapsedMs = nowMonoMs
                roughDistM = ride.roughDistanceM ?: 0.0
                smoothDistM = ride.smoothDistanceM ?: 0.0

                val dynAvail = runCatching { AvailabilityState.valueOf(ride.dynamicsAvailability) }.getOrDefault(AvailabilityState.UNAVAILABLE)
                val roadAvail = runCatching { AvailabilityState.valueOf(ride.roadIntelAvailability) }.getOrDefault(AvailabilityState.UNAVAILABLE)

                elevationEstimator.restoreTotals(ride.elevationGainM ?: 0f, ride.elevationLossM ?: 0f)
                minAltM = ride.minAltM
                maxAltM = ride.maxAltM
                lastAltRefSystem = runCatching { AltitudeReferenceSystem.valueOf(ride.altitudeReferenceSystem) }
                    .getOrDefault(AltitudeReferenceSystem.LEGACY_UNKNOWN)
                lastGeoidSepM = ride.geoidSeparationM
                lastAppliedCorrM = ride.appliedGeoidCorrectionM
                mountedPeaks.restorePeaks(SustainedDynamicsTracker.Peaks(
                    ride.peakAccelG, ride.peakBrakingG, ride.peakLateralG,
                    ride.instantaneousPeakAccelG, ride.instantaneousPeakBrakingG,
                    ride.maxLeftLeanDeg, ride.maxRightLeanDeg
                ))
                validMountedPoints = ride.validMountedPoints ?: 0
                unavailableMountedPoints = ride.unavailableMountedPoints ?: 0
                gnssPeakAccelG = ride.peakAccelG
                gnssPeakBrakingG = ride.peakBrakingG
                gnssPeakLateralG = ride.peakLateralG
                container.roadIntelligenceEngine.restoreSession(ride.comfortSum, ride.comfortWindowCount, ride.potholeCount, ride.bumpCount)
                container.database.rideDao().updateRide(ride.copy(isActive = true, recoveryState = if (wasPaused) "PAUSED" else "RECORDING"))
                statsMutex.withLock {
                    _stats.value = ActiveRideStats(
                        rideId = ride.id,
                        state = if (wasPaused) RecordingState.PAUSED else RecordingState.RECORDING,
                        recordingConfig = activeConfig,
                        distanceMeters = ride.distanceMeters,
                        totalDurationMs = ride.movingDurationMs + ride.stoppedDurationMs,
                        movingDurationMs = ride.movingDurationMs,
                        stoppedDurationMs = ride.stoppedDurationMs,
                        pausedDurationMs = ride.pausedDurationMs,
                        avgSpeedKmh = ride.avgSpeedKmh,
                        maxSpeedKmh = ride.maxSpeedKmh,
                        elevationGainM = ride.elevationGainM,
                        elevationLossM = ride.elevationLossM,
                        potholeCount = ride.potholeCount,
                        bumpCount = ride.bumpCount,
                        comfortScore = ride.comfortScore,
                        dynamicsAvailability = dynAvail,
                        roadIntelAvailability = roadAvail
                    )
                }
                if (!wasPaused) {
                    recordingSinceNs = SystemClock.elapsedRealtimeNanos()
                    container.gnssEngine.addConsumer(CONSUMER_ID)
                    if (roadAvail == AvailabilityState.AVAILABLE && activeCalibration != null) startMotion()
                }
                startCollectionLoops()
            }
        }
    }

    private fun pauseRecording() {
        serviceScope.launch {
            commandMutex.withLock {
                statsMutex.withLock {
                    if (_stats.value.state != RecordingState.RECORDING) return@launch
                    _stats.value = _stats.value.copy(state = RecordingState.PAUSED)
                    lastTickElapsedMs = SystemClock.elapsedRealtime()
                }
                // Reset location baselines so movement while paused never adds distance or connects GPX segments
                resetLocationBaselines()
                segmentIndex++
                releaseAllRecordingConsumers()
                flushCheckpointLocked()
                updateNotification("Ride paused")
            }
        }
    }

    private fun resumeRecording() {
        serviceScope.launch {
            commandMutex.withLock {
                statsMutex.withLock {
                    if (_stats.value.state != RecordingState.PAUSED) return@launch
                    lastTickElapsedMs = SystemClock.elapsedRealtime()
                    resetLocationBaselines()
                    _stats.value = _stats.value.copy(state = RecordingState.RECORDING)
                }
                recordingSinceNs = SystemClock.elapsedRealtimeNanos()
                val container = (application as RoadSenseApp).container
                container.gnssEngine.addConsumer(CONSUMER_ID)
                if (_stats.value.roadIntelAvailability == AvailabilityState.AVAILABLE && activeCalibration != null) startMotion()
                updateNotification("Recording ride…")
            }
        }
    }

    private fun stopRecording() {
        serviceScope.launch {
            commandMutex.withLock {
                statsMutex.withLock {
                    val st = _stats.value.state
                    if (st == RecordingState.IDLE) return@launch
                    _stats.value = _stats.value.copy(state = RecordingState.STOPPING)
                }

                releaseAllRecordingConsumers()
                try {
                    checkpointMutex.withLock {
                        recordingJob?.cancel()
                        eventJob?.cancel()
                        timerJob?.cancel()

                        val container = (application as RoadSenseApp).container
                        val s = statsMutex.withLock { _stats.value }
                        val dyn = mountedPeaks.peaks()
                        val road = container.roadIntelligenceEngine.summary.value
                        val existing = container.database.rideDao().getRide(currentRideId)

                        if (existing != null) {
                            val wallActiveMs = (System.currentTimeMillis() - existing.startTimeMs - s.pausedDurationMs).coerceAtLeast(0L)
                            val effectiveDurationMs = maxOf(s.totalDurationMs, wallActiveMs)
                            if (isAccidentalShortRide(effectiveDurationMs, s.distanceMeters)) {
                                pendingPoints.clear()
                                pendingEvents.clear()
                                container.database.rideDao().deleteRide(currentRideId)
                                kotlinx.coroutines.withContext(Dispatchers.Main) {
                                    android.widget.Toast.makeText(
                                        applicationContext,
                                        "Short ride (< 5s) discarded",
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            } else {
                                val hasMountedDynamics = activeConfig == RecordingConfig.FIXED_MOUNT &&
                                    s.dynamicsAvailability == AvailabilityState.AVAILABLE
                                val hasRoadIntel = activeConfig == RecordingConfig.FIXED_MOUNT &&
                                    s.roadIntelAvailability == AvailabilityState.AVAILABLE

                                val finalRide = existing.copy(
                                    endTimeMs = System.currentTimeMillis(),
                                    lastCheckpointMs = maxOf(System.currentTimeMillis(), existing.lastCheckpointMs + 1),
                                    movingDurationMs = s.movingDurationMs,
                                    stoppedDurationMs = s.stoppedDurationMs,
                                    pausedDurationMs = s.pausedDurationMs,
                                    distanceMeters = s.distanceMeters,
                                    avgSpeedKmh = s.avgSpeedKmh,
                                    maxSpeedKmh = s.maxSpeedKmh,
                                    maxLeftLeanDeg = if (hasMountedDynamics) dyn.leftLean else null,
                                    maxRightLeanDeg = if (hasMountedDynamics) dyn.rightLean else null,
                                    peakAccelG = if (hasMountedDynamics) dyn.acceleration else if (activeConfig == RecordingConfig.POCKET_ENHANCED) gnssPeakAccelG else null,
                                    peakBrakingG = if (hasMountedDynamics) dyn.braking else if (activeConfig == RecordingConfig.POCKET_ENHANCED) gnssPeakBrakingG else null,
                                    peakLateralG = if (hasMountedDynamics) dyn.lateral else if (activeConfig == RecordingConfig.POCKET_ENHANCED) gnssPeakLateralG else null,
                                    instantaneousPeakAccelG = if (hasMountedDynamics) dyn.instantaneousAcceleration else null,
                                    instantaneousPeakBrakingG = if (hasMountedDynamics) dyn.instantaneousBraking else null,
                                    dynamicsSource = when {
                                        hasMountedDynamics -> MeasurementSource.DERIVED_CALCULATION.name
                                        activeConfig == RecordingConfig.POCKET_ENHANCED -> MeasurementSource.GNSS_ESTIMATE.name
                                        else -> MeasurementSource.UNAVAILABLE.name
                                    },
                                    elevationGainM = s.elevationGainM,
                                    elevationLossM = s.elevationLossM,
                                    minAltM = minAltM,
                                    maxAltM = maxAltM,
                                    altitudeReferenceSystem = lastAltRefSystem.name,
                                    geoidSeparationM = lastGeoidSepM,
                                    appliedGeoidCorrectionM = lastAppliedCorrM,
                                    comfortSum = road.comfortSum.takeIf { hasRoadIntel },
                                    comfortWindowCount = road.validWindowCount.takeIf { hasRoadIntel },
                                    validMountedPoints = validMountedPoints.takeIf { activeConfig == RecordingConfig.FIXED_MOUNT },
                                    unavailableMountedPoints = unavailableMountedPoints.takeIf { activeConfig == RecordingConfig.FIXED_MOUNT },
                                    comfortScore = if (hasRoadIntel && road.comfortScore != null) road.comfortScore else null,
                                    potholeCount = if (hasRoadIntel) road.potholeCount else null,
                                    bumpCount = if (hasRoadIntel) road.bumpCount else null,
                                    roughDistanceM = if (hasRoadIntel) roughDistM else null,
                                    smoothDistanceM = if (hasRoadIntel) smoothDistM else null,
                                    recoveryState = "COMPLETED",
                                    isActive = false
                                )
                                val batch = pendingPoints.toList()
                                val saved = container.database.trackPointDao().flushPointsAndUpdateRide(
                                    points = batch,
                                    ride = finalRide,
                                    rideDao = container.database.rideDao(),
                                    events = pendingEvents.toList(),
                                    eventDao = container.database.roadEventDao()
                                )
                                if (!saved) throw android.database.SQLException("Ride was changed before completion")
                                pendingPoints.clear()
                                pendingEvents.clear()
                            }
                        }

                    }
                } catch (error: android.database.SQLException) {
                    android.util.Log.e("RideRecordingService", "Could not finish ride", error)
                    _stats.value = _stats.value.copy(state = RecordingState.PAUSED)
                    updateNotification("Ride save failed. Stop again to retry.")
                    startCollectionLoops()
                    return@launch
                }
                statsMutex.withLock {
                    _stats.value = ActiveRideStats()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startMotion() {
        if (motionOwned) return
        val policy = activeCalibration ?: return
        val container = (application as RoadSenseApp).container
        motionOwned = true
        container.sensorFusionEngine.setRideTracker(mountedPeaks, activeCalibration, recordingSinceNs)
        container.sensorFusionEngine.start(CONSUMER_ID)
        container.roadIntelligenceEngine.start(policy, recordingSinceNs, container.sensorFusionEngine::isRideMountStable)
        if (container.sensorManager.isSensorAvailable(Sensor.TYPE_PRESSURE)) {
            container.sensorManager.subscribe(SensorSubscriptionRequest(
                consumerId = CONSUMER_ID, reason = "Ride elevation", sensorType = Sensor.TYPE_PRESSURE, requestedHz = 2
            ))
            pressureJob = serviceScope.launch {
                container.sensorManager.samples.collect { sample ->
                    if (sample.sensorType == Sensor.TYPE_PRESSURE && sample.timestampNs >= recordingSinceNs &&
                        _stats.value.state == RecordingState.RECORDING
                    ) elevationEstimator.onBarometerSample(sample.x, sample.timestampNs)
                }
            }
        }
    }

    private fun releaseAllRecordingConsumers() {
        val container = (application as RoadSenseApp).container
        container.gnssEngine.removeConsumer(CONSUMER_ID)
        pressureJob?.cancel()
        pressureJob = null
        container.sensorManager.unsubscribeAllForConsumer(CONSUMER_ID)
        if (!motionOwned) return
        motionOwned = false
        container.sensorFusionEngine.setRideTracker(null, null, 0L)
        container.sensorFusionEngine.stop(CONSUMER_ID)
        container.roadIntelligenceEngine.stop()
    }

    private fun resetLocationBaselines() {
        lastLat = Double.NaN
        lastLon = Double.NaN
        lastAccuracyM = 0f
        gnssDynamicsEstimator.reset()
        elevationEstimator.resetBaseline()
    }

    private fun startCollectionLoops() {
        val container = (application as RoadSenseApp).container

        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (true) {
                delay(1000L)
                val nowMono = SystemClock.elapsedRealtime()
                var notifText: String? = null
                var shouldCheckpoint = false

                statsMutex.withLock {
                    val cur = _stats.value
                    val dt = (nowMono - lastTickElapsedMs).coerceIn(0L, 5000L)
                    lastTickElapsedMs = nowMono

                    when (cur.state) {
                        RecordingState.RECORDING -> {
                            val basicGnss = container.gnssEngine.basicTelemetry.value
                            val speedKmh = basicGnss.speedKmh ?: 0f
                            val isMoving = basicGnss.speedAvailability.isUsable && speedKmh >= 2.0f
                            val newMoving = cur.movingDurationMs + if (isMoving) dt else 0L
                            val newStopped = cur.stoppedDurationMs + if (!isMoving) dt else 0L
                            val newTotal = cur.totalDurationMs + dt
                            val avg = if (newMoving > 0L) {
                                ((cur.distanceMeters / (newMoving / 1000.0)) * 3.6).toFloat()
                            } else 0f

                            val hasRoadIntel = cur.roadIntelAvailability == AvailabilityState.AVAILABLE
                            val road = if (hasRoadIntel) container.roadIntelligenceEngine.summary.value else null

                            _stats.value = cur.copy(
                                totalDurationMs = newTotal,
                                movingDurationMs = newMoving,
                                stoppedDurationMs = newStopped,
                                avgSpeedKmh = avg,
                                maxSpeedKmh = maxOf(cur.maxSpeedKmh, speedKmh),
                                potholeCount = road?.potholeCount,
                                bumpCount = road?.bumpCount,
                                comfortScore = road?.comfortScore
                            )
                            if (_isScreenOn.value) {
                                notifText = String.format(Locale.US, "%.2f km • %.0f km/h", cur.distanceMeters / 1000.0, speedKmh)
                            }
                            if ((nowMono - lastCheckpointElapsedMs) >= CHECKPOINT_INTERVAL_MS) {
                                lastCheckpointElapsedMs = nowMono
                                shouldCheckpoint = true
                            }
                        }
                        RecordingState.PAUSED -> {
                            _stats.value = cur.copy(pausedDurationMs = cur.pausedDurationMs + dt)
                        }
                        else -> Unit
                    }
                }

                notifText?.let { updateNotification(it) }
                if (shouldCheckpoint) {
                    flushCheckpointLocked()
                }
            }
        }

        recordingJob?.cancel()
        recordingJob = serviceScope.launch {
            container.gnssEngine.locationSamples.collect { sample ->
                val curState = statsMutex.withLock { _stats.value.state }
                if (curState != RecordingState.RECORDING || sample.elapsedRealtimeNanos < recordingSinceNs) return@collect

                val hasMountedDynamics = activeConfig == RecordingConfig.FIXED_MOUNT &&
                    _stats.value.dynamicsAvailability == AvailabilityState.AVAILABLE
                val hasRoadIntel = activeConfig == RecordingConfig.FIXED_MOUNT &&
                    _stats.value.roadIntelAvailability == AvailabilityState.AVAILABLE

                val dyn = if (hasMountedDynamics) container.sensorFusionEngine.rideDynamics(sample.elapsedRealtimeNanos) else null
                val mountedAvailable = (dyn?.verticalG != null && dyn.longitudinalG != null)
                    .takeIf { activeConfig == RecordingConfig.FIXED_MOUNT }
                if (mountedAvailable == true) validMountedPoints++
                if (mountedAvailable == false) unavailableMountedPoints++
                val gnssDyn = if (activeConfig == RecordingConfig.POCKET_ENHANCED) {
                    gnssDynamicsEstimator.update(sample, isTwoWheelerActive)?.also { gd ->
                        if (gd.longitudinalG > (gnssPeakAccelG ?: 0f)) gnssPeakAccelG = gd.longitudinalG
                        if (-gd.longitudinalG > (gnssPeakBrakingG ?: 0f)) gnssPeakBrakingG = -gd.longitudinalG
                        gd.lateralG?.let { gnssPeakLateralG = maxOf(gnssPeakLateralG ?: 0f, kotlin.math.abs(it)) }
                    }
                } else null
                val road = if (hasRoadIntel) container.roadIntelligenceEngine.summary.value else null

                var segDist = 0.0
                var elevEstimate: com.roadsense.app.core.altitude.ElevationEstimate? = null
                statsMutex.withLock {
                    val cur = _stats.value
                    var newDist = cur.distanceMeters
                    var gain = cur.elevationGainM
                    var loss = cur.elevationLossM

                    if (!lastLat.isNaN() && sample.horizontalAccuracyM < 35f) {
                        val d = haversineMeters(lastLat, lastLon, sample.latitude, sample.longitude)
                        val moving = sample.hasSpeed && sample.speedMs >= maxOf(0.8f, sample.speedAccuracyMps ?: 0f)
                        val noiseFloor = if (moving) 1.0 else maxOf(5.0, (lastAccuracyM + sample.horizontalAccuracyM).toDouble())
                        if (d in noiseFloor..250.0) {
                            segDist = d
                            newDist += d
                            if (hasRoadIntel && road != null) {
                                if (road.currentSurface == RoadSurfaceQuality.ROUGH) roughDistM += d
                                if (road.currentSurface == RoadSurfaceQuality.SMOOTH) smoothDistM += d
                            }
                        }
                    }

                    if (sample.horizontalAccuracyM < 35f) {
                        lastLat = sample.latitude
                        lastLon = sample.longitude
                        lastAccuracyM = sample.horizontalAccuracyM
                    }

                    if (sample.altitudeM != null && (sample.verticalAccuracyM == null || sample.verticalAccuracyM < 35f)) {
                        if (lastAltRefSystem != sample.altitudeReferenceSystem) {
                            minAltM = null
                            maxAltM = null
                        }
                        lastAltRefSystem = sample.altitudeReferenceSystem
                        lastGeoidSepM = sample.geoidSeparationM
                        lastAppliedCorrM = sample.appliedGeoidCorrectionM
                    }

                    val est = elevationEstimator.onGnssSample(
                        altitudeM = sample.altitudeM,
                        verticalAccuracyM = sample.verticalAccuracyM,
                        horizontalAccuracyM = sample.horizontalAccuracyM,
                        speedMs = sample.speedMs,
                        segmentDistM = segDist,
                        tsNs = sample.elapsedRealtimeNanos,
                        altitudeReference = sample.altitudeReferenceSystem
                    )
                    elevEstimate = est
                    if (est.filteredElevationM != null) {
                        val altitude = est.filteredElevationM.toFloat()
                        minAltM = minAltM?.let { minOf(it, altitude) } ?: altitude
                        maxAltM = maxAltM?.let { maxOf(it, altitude) } ?: altitude
                        gain = est.elevationGainM
                        loss = est.elevationLossM
                    }

                    _stats.value = cur.copy(
                        distanceMeters = newDist,
                        maxSpeedKmh = if (sample.hasSpeed) maxOf(cur.maxSpeedKmh, sample.speedMs * 3.6f) else cur.maxSpeedKmh,
                        elevationGainM = gain,
                        elevationLossM = loss
                    )
                }

                val pointSource = when (activeConfig) {
                    RecordingConfig.FIXED_MOUNT -> MeasurementSource.DERIVED_CALCULATION
                    RecordingConfig.POCKET_ENHANCED, RecordingConfig.POCKET_BASIC -> MeasurementSource.GNSS_ESTIMATE
                }

                val shouldFlush = synchronized(pendingPoints) {
                    pendingPoints.add(
                        TrackPointEntity(
                            rideId = currentRideId,
                            segmentIndex = segmentIndex,
                            timestampMs = sample.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            elapsedRealtimeNanos = sample.elapsedRealtimeNanos,
                            lat = sample.latitude,
                            lon = sample.longitude,
                            altitudeM = sample.altitudeM,
                            ellipsoidalAltitudeM = sample.ellipsoidalAltitudeM,
                            mslAltitudeM = sample.mslAltitudeM,
                            verticalAccuracyM = sample.verticalAccuracyM,
                            mslAccuracyM = sample.mslVerticalAccuracyM,
                            geoidSeparationM = sample.geoidSeparationM,
                            appliedGeoidCorrectionM = sample.appliedGeoidCorrectionM,
                            filteredElevationM = elevEstimate?.filteredElevationM ?: sample.altitudeM,
                            altitudeSource = sample.altitudeSource.name,
                            altitudeReferenceSystem = sample.altitudeReferenceSystem.name,
                            roadGradientPct = elevEstimate?.roadGradientPct,
                            speedMs = sample.speedMs,
                            speedAccuracyMps = sample.speedAccuracyMps,
                            speedMeasured = sample.hasSpeed,
                            bearingDeg = sample.bearingDeg,
                            bearingAccuracyDeg = sample.bearingAccuracyDeg,
                            bearingMeasured = sample.hasBearing,
                            mountedDynamicsAvailable = mountedAvailable,
                            accuracyM = sample.horizontalAccuracyM,
                            leanAngleDeg = dyn?.leanAngleDeg,
                            idealizedGnssLeanDeg = gnssDyn?.idealizedCornerLeanDeg,
                            leanConfidence = if (hasMountedDynamics) (dyn?.leanConfidence?.name ?: "UNAVAILABLE") else if (gnssDyn?.idealizedCornerLeanDeg != null) "IDEALIZED_GNSS" else "UNAVAILABLE",
                            accelerationSource = if (gnssDyn != null) MeasurementSource.GNSS_ESTIMATE.name else dyn?.gForceSource?.name,
                            accelLongG = if (hasMountedDynamics) dyn?.longitudinalG else gnssDyn?.longitudinalG,
                            accelLatG = if (hasMountedDynamics) dyn?.lateralG else gnssDyn?.lateralG,
                            accelVertG = if (hasMountedDynamics) dyn?.verticalG else null,
                            roadQuality = if (hasRoadIntel) (road?.currentSurface?.name ?: "UNKNOWN") else "UNKNOWN",
                            measurementSource = pointSource.name,
                            isDeadReckoned = false
                        )
                    )
                    pendingPoints.size >= FLUSH_BATCH_SIZE
                }
                if (shouldFlush) {
                    flushCheckpointLocked()
                }
            }
        }

        eventJob?.cancel()
        eventJob = serviceScope.launch {
            container.roadIntelligenceEngine.events.collect { ev ->
                val cur = statsMutex.withLock { _stats.value }
                if (cur.state != RecordingState.RECORDING || cur.roadIntelAvailability != AvailabilityState.AVAILABLE) {
                    return@collect
                }
                pendingEvents.add(
                    RoadEventEntity(
                        rideId = currentRideId,
                        timestampMs = ev.timestampMs,
                        lat = ev.lat,
                        lon = ev.lon,
                        speedMs = ev.speedMs,
                        eventType = ev.eventType.name,
                        severity = ev.severity,
                        confidence = ev.confidence,
                        peakVerticalG = ev.peakVerticalG,
                        waveformCsv = ev.waveform.joinToString(",") { String.format(Locale.US, "%.2f", it) }
                    )
                )
            }
        }
    }

    private suspend fun flushCheckpointLocked() = checkpointMutex.withLock {
        val container = (application as RoadSenseApp).container
        val existing = container.database.rideDao().getRide(currentRideId) ?: return@withLock
        val s = _stats.value
        if (s.state != RecordingState.RECORDING && s.state != RecordingState.PAUSED) return@withLock
        val batch = pendingPoints.toList()
        val events = pendingEvents.toList()
        if (!existing.isActive || existing.endTimeMs > 0L) return@withLock
        val peaks = container.sensorFusionEngine.ridePeaks() ?: mountedPeaks.peaks()
        val road = container.roadIntelligenceEngine.summary.value
        val hasMounted = s.dynamicsAvailability == AvailabilityState.AVAILABLE
        val checkpointRide = existing.copy(
            lastCheckpointMs = maxOf(System.currentTimeMillis(), existing.lastCheckpointMs + 1),
            movingDurationMs = s.movingDurationMs,
            stoppedDurationMs = s.stoppedDurationMs,
            pausedDurationMs = s.pausedDurationMs,
            distanceMeters = s.distanceMeters,
            avgSpeedKmh = s.avgSpeedKmh,
            maxSpeedKmh = s.maxSpeedKmh,
            elevationGainM = s.elevationGainM,
            elevationLossM = s.elevationLossM,
            minAltM = minAltM,
            maxAltM = maxAltM,
            altitudeReferenceSystem = lastAltRefSystem.name,
            geoidSeparationM = lastGeoidSepM,
            appliedGeoidCorrectionM = lastAppliedCorrM,
            peakAccelG = if (hasMounted) peaks.acceleration else gnssPeakAccelG,
            peakBrakingG = if (hasMounted) peaks.braking else gnssPeakBrakingG,
            peakLateralG = if (hasMounted) peaks.lateral else gnssPeakLateralG,
            dynamicsSource = when {
                hasMounted -> MeasurementSource.DERIVED_CALCULATION.name
                activeConfig == RecordingConfig.POCKET_ENHANCED -> MeasurementSource.GNSS_ESTIMATE.name
                else -> MeasurementSource.UNAVAILABLE.name
            },
            maxLeftLeanDeg = peaks.leftLean,
            maxRightLeanDeg = peaks.rightLean,
            instantaneousPeakAccelG = peaks.instantaneousAcceleration,
            instantaneousPeakBrakingG = peaks.instantaneousBraking,
            comfortScore = road.comfortScore.takeIf { hasMounted },
            comfortSum = road.comfortSum.takeIf { hasMounted },
            validMountedPoints = validMountedPoints.takeIf { activeConfig == RecordingConfig.FIXED_MOUNT },
            unavailableMountedPoints = unavailableMountedPoints.takeIf { activeConfig == RecordingConfig.FIXED_MOUNT },
            comfortWindowCount = road.validWindowCount.takeIf { hasMounted },
            potholeCount = road.potholeCount.takeIf { hasMounted },
            bumpCount = road.bumpCount.takeIf { hasMounted },
            roughDistanceM = roughDistM.takeIf { hasMounted },
            smoothDistanceM = smoothDistM.takeIf { hasMounted },
            recoveryState = if (s.state == RecordingState.PAUSED) "PAUSED" else "RECORDING"
        )
        withContext(NonCancellable) {
            try {
                val saved = container.database.trackPointDao().flushPointsAndUpdateRide(
                    batch, checkpointRide, container.database.rideDao(), events, container.database.roadEventDao()
                )
                if (saved) {
                    pendingPoints.subList(0, batch.size).clear()
                    pendingEvents.subList(0, events.size).clear()
                }
            } catch (error: android.database.SQLException) {
                android.util.Log.e("RideRecordingService", "Could not persist ride checkpoint", error)
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ride Recording",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent notification while RoadSense is recording telemetry"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RoadSense Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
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
