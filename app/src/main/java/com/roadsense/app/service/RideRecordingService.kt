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

        private val _stats = MutableStateFlow(ActiveRideStats())
        val stats: StateFlow<ActiveRideStats> = _stats.asStateFlow()

        private val _isScreenOn = MutableStateFlow(true)
        val isScreenOn: StateFlow<Boolean> = _isScreenOn.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val statsMutex = Mutex()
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
    private var lastAlt = Double.NaN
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

            // Demand-based sensor activation: Pocket Basic uses GNSS ONLY
            container.gnssEngine.addConsumer(CONSUMER_ID)
            if (isFixedCalibrated) {
                container.sensorFusionEngine.start(requireMotionSensors = true)
                container.roadIntelligenceEngine.start()
                container.sensorFusionEngine.resetSessionPeaks()
                container.roadIntelligenceEngine.resetSession()
            }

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
            updateNotification("Recording (${activeConfig.name.replace('_', ' ')})")
            startCollectionLoops()
        }
    }

    private fun recoverInterruptedRide(rideId: Long) {
        serviceScope.launch {
            val container = (application as RoadSenseApp).container
            val ride = if (rideId > 0L) {
                container.database.rideDao().getRide(rideId)
            } else {
                container.database.rideDao().getInterruptedOrActiveRide()
            }
            if (ride == null) {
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

            container.gnssEngine.addConsumer(CONSUMER_ID)
            if (activeConfig == RecordingConfig.FIXED_MOUNT && roadAvail == AvailabilityState.AVAILABLE) {
                container.sensorFusionEngine.start(requireMotionSensors = true)
                container.roadIntelligenceEngine.start()
            }

            container.database.rideDao().updateRide(ride.copy(isActive = true, recoveryState = "RECORDING"))
            statsMutex.withLock {
                _stats.value = ActiveRideStats(
                    rideId = ride.id,
                    state = RecordingState.RECORDING,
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
            startCollectionLoops()
        }
    }

    private fun pauseRecording() {
        serviceScope.launch {
            statsMutex.withLock {
                if (_stats.value.state != RecordingState.RECORDING) return@launch
                _stats.value = _stats.value.copy(state = RecordingState.PAUSED)
                lastTickElapsedMs = SystemClock.elapsedRealtime()
            }
            // Reset location baselines so movement while paused never adds distance or connects GPX segments
            resetLocationBaselines()
            segmentIndex++
            flushCheckpointLocked(isPaused = true)

            // Suspend motion sensors during pause while keeping GNSS consumer ready or paused cleanly
            val container = (application as RoadSenseApp).container
            if (activeConfig == RecordingConfig.FIXED_MOUNT) {
                container.sensorFusionEngine.stop()
                container.roadIntelligenceEngine.stop()
            }
            updateNotification("Ride paused")
        }
    }

    private fun resumeRecording() {
        serviceScope.launch {
            statsMutex.withLock {
                if (_stats.value.state != RecordingState.PAUSED) return@launch
                lastTickElapsedMs = SystemClock.elapsedRealtime()
                resetLocationBaselines()
                _stats.value = _stats.value.copy(state = RecordingState.RECORDING)
            }
            val container = (application as RoadSenseApp).container
            if (activeConfig == RecordingConfig.FIXED_MOUNT && _stats.value.roadIntelAvailability == AvailabilityState.AVAILABLE) {
                container.sensorFusionEngine.start(requireMotionSensors = true)
                container.roadIntelligenceEngine.start()
            }
            updateNotification("Recording ride…")
        }
    }

    private fun stopRecording() {
        serviceScope.launch {
            statsMutex.withLock {
                val st = _stats.value.state
                if (st == RecordingState.IDLE || st == RecordingState.STOPPING) return@launch
                _stats.value = _stats.value.copy(state = RecordingState.STOPPING)
            }

            recordingJob?.cancel()
            eventJob?.cancel()
            timerJob?.cancel()
            releaseAllRecordingConsumers()

            val container = (application as RoadSenseApp).container
            val s = statsMutex.withLock { _stats.value }
            val dyn = container.sensorFusionEngine.dynamics.value
            val road = container.roadIntelligenceEngine.summary.value
            val existing = container.database.rideDao().getRide(currentRideId)

            if (existing != null) {
                val hasMountedDynamics = activeConfig == RecordingConfig.FIXED_MOUNT &&
                    s.dynamicsAvailability == AvailabilityState.AVAILABLE
                val hasRoadIntel = activeConfig == RecordingConfig.FIXED_MOUNT &&
                    s.roadIntelAvailability == AvailabilityState.AVAILABLE

                val finalRide = existing.copy(
                    endTimeMs = System.currentTimeMillis(),
                    lastCheckpointMs = System.currentTimeMillis(),
                    movingDurationMs = s.movingDurationMs,
                    stoppedDurationMs = s.stoppedDurationMs,
                    pausedDurationMs = s.pausedDurationMs,
                    distanceMeters = s.distanceMeters,
                    avgSpeedKmh = s.avgSpeedKmh,
                    maxSpeedKmh = s.maxSpeedKmh,
                    maxLeftLeanDeg = if (hasMountedDynamics) dyn.maxLeftLeanDeg else null,
                    maxRightLeanDeg = if (hasMountedDynamics) dyn.maxRightLeanDeg else null,
                    peakAccelG = if (hasMountedDynamics) dyn.peakAccelG else if (activeConfig == RecordingConfig.POCKET_ENHANCED) gnssPeakAccelG else null,
                    peakBrakingG = if (hasMountedDynamics) dyn.peakBrakingG else if (activeConfig == RecordingConfig.POCKET_ENHANCED) gnssPeakBrakingG else null,
                    peakLateralG = if (hasMountedDynamics) dyn.peakLateralG else if (activeConfig == RecordingConfig.POCKET_ENHANCED) gnssPeakLateralG else null,
                    instantaneousPeakAccelG = if (hasMountedDynamics) dyn.instantaneousPeakAccelG else null,
                    instantaneousPeakBrakingG = if (hasMountedDynamics) dyn.instantaneousPeakBrakingG else null,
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
                    comfortScore = if (hasRoadIntel && road.comfortScore != null) road.comfortScore else null,
                    potholeCount = if (hasRoadIntel) road.potholeCount else null,
                    bumpCount = if (hasRoadIntel) road.bumpCount else null,
                    roughDistanceM = if (hasRoadIntel) roughDistM else null,
                    smoothDistanceM = if (hasRoadIntel) smoothDistM else null,
                    recoveryState = "COMPLETED",
                    isActive = false
                )
                val batch = synchronized(pendingPoints) {
                    pendingPoints.toList().also { pendingPoints.clear() }
                }
                container.database.trackPointDao().flushPointsAndUpdateRide(
                    points = batch,
                    ride = finalRide,
                    rideDao = container.database.rideDao()
                )
            }

            statsMutex.withLock {
                _stats.value = ActiveRideStats()
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun releaseAllRecordingConsumers() {
        val container = (application as RoadSenseApp).container
        container.gnssEngine.removeConsumer(CONSUMER_ID)
        if (activeConfig == RecordingConfig.FIXED_MOUNT) {
            container.sensorFusionEngine.stop()
            container.roadIntelligenceEngine.stop()
        }
    }

    private fun resetLocationBaselines() {
        lastLat = Double.NaN
        lastLon = Double.NaN
        lastAlt = Double.NaN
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
                    flushCheckpointLocked(isPaused = false)
                }
            }
        }

        recordingJob?.cancel()
        recordingJob = serviceScope.launch {
            container.gnssEngine.locationSamples.collect { sample ->
                val curState = statsMutex.withLock { _stats.value.state }
                if (curState != RecordingState.RECORDING) return@collect

                val hasMountedDynamics = activeConfig == RecordingConfig.FIXED_MOUNT &&
                    _stats.value.dynamicsAvailability == AvailabilityState.AVAILABLE
                val hasRoadIntel = activeConfig == RecordingConfig.FIXED_MOUNT &&
                    _stats.value.roadIntelAvailability == AvailabilityState.AVAILABLE

                val dyn = if (hasMountedDynamics) container.sensorFusionEngine.dynamics.value else null
                val gnssDyn = if (activeConfig == RecordingConfig.POCKET_ENHANCED) {
                    gnssDynamicsEstimator.update(sample, isTwoWheelerActive)?.also { gd ->
                        if (gd.longitudinalG > (gnssPeakAccelG ?: 0f)) gnssPeakAccelG = gd.longitudinalG
                        if (-gd.longitudinalG > (gnssPeakBrakingG ?: 0f)) gnssPeakBrakingG = -gd.longitudinalG
                        if (kotlin.math.abs(gd.lateralG) > (gnssPeakLateralG ?: 0f)) gnssPeakLateralG = kotlin.math.abs(gd.lateralG)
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
                        if (d in 1.0..250.0) {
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
                    }

                    if (sample.altitudeM != null && (sample.verticalAccuracyM == null || sample.verticalAccuracyM < 35f)) {
                        lastAltRefSystem = sample.altitudeReferenceSystem
                        if (sample.geoidSeparationM != null) lastGeoidSepM = sample.geoidSeparationM
                        if (sample.appliedGeoidCorrectionM != null) lastAppliedCorrM = sample.appliedGeoidCorrectionM
                    }

                    val est = elevationEstimator.onGnssSample(
                        altitudeM = sample.altitudeM,
                        verticalAccuracyM = sample.verticalAccuracyM,
                        horizontalAccuracyM = sample.horizontalAccuracyM,
                        speedMs = sample.speedMs,
                        segmentDistM = segDist,
                        tsNs = sample.elapsedRealtimeNanos
                    )
                    elevEstimate = est
                    if (est.filteredElevationM != null) {
                        minAltM = est.minElevationM
                        maxAltM = est.maxElevationM
                        gain = est.elevationGainM
                        loss = est.elevationLossM
                    }

                    _stats.value = cur.copy(
                        distanceMeters = newDist,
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
                            roadGradientPct = elevEstimate?.roadGradientPct ?: dyn?.roadGradientPct,
                            speedMs = sample.speedMs,
                            speedAccuracyMps = sample.speedAccuracyMps,
                            bearingDeg = sample.bearingDeg,
                            bearingAccuracyDeg = sample.bearingAccuracyDeg,
                            accuracyM = sample.horizontalAccuracyM,
                            leanAngleDeg = if (hasMountedDynamics) dyn?.leanAngleDeg else gnssDyn?.idealizedCornerLeanDeg,
                            leanConfidence = if (hasMountedDynamics) (dyn?.leanConfidence?.name ?: "UNAVAILABLE") else if (gnssDyn?.idealizedCornerLeanDeg != null) "IDEALIZED_GNSS" else "UNAVAILABLE",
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
                    flushCheckpointLocked(isPaused = false)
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
                container.database.roadEventDao().insertEvent(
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

    private suspend fun flushCheckpointLocked(isPaused: Boolean) {
        val container = (application as RoadSenseApp).container
        val batch = synchronized(pendingPoints) {
            pendingPoints.toList().also { pendingPoints.clear() }
        }
        val existing = container.database.rideDao().getRide(currentRideId) ?: return
        val s = statsMutex.withLock { _stats.value }
        val checkpointRide = existing.copy(
            lastCheckpointMs = System.currentTimeMillis(),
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
            recoveryState = if (isPaused) "PAUSED" else "RECORDING"
        )
        container.database.trackPointDao().flushPointsAndUpdateRide(
            points = batch,
            ride = checkpointRide,
            rideDao = container.database.rideDao()
        )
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
