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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.roadsense.app.MainActivity
import com.roadsense.app.RoadSenseApp
import com.roadsense.app.core.model.ActiveRideStats
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.RecordingState
import com.roadsense.app.core.model.RoadSurfaceQuality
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
import java.text.SimpleDateFormat
import java.util.Date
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

        private const val CHANNEL_ID = "roadsense_recording"
        private const val NOTIFICATION_ID = 1001
        private const val CONSUMER_ID = "RideRecordingService"

        private val _stats = MutableStateFlow(ActiveRideStats())
        val stats: StateFlow<ActiveRideStats> = _stats.asStateFlow()

        private val _isScreenOn = MutableStateFlow(true)
        val isScreenOn: StateFlow<Boolean> = _isScreenOn.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var recordingJob: Job? = null
    private var eventJob: Job? = null
    private var timerJob: Job? = null

    private var currentRideId: Long = 0L
    private var rideStartMs: Long = 0L
    private var lastTickMs: Long = 0L
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN
    private var lastAlt = Double.NaN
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
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startRecording() {
        if (_stats.value.state == RecordingState.RECORDING) return
        val container = (application as RoadSenseApp).container

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Recording ride…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        )

        container.gnssEngine.addConsumer(CONSUMER_ID)
        container.sensorFusionEngine.start(requireMotionSensors = true)
        container.roadIntelligenceEngine.start()
        container.sensorFusionEngine.resetSessionPeaks()
        container.roadIntelligenceEngine.resetSession()

        serviceScope.launch {
            val settings = container.settingsRepository.settings.first()
            rideStartMs = System.currentTimeMillis()
            lastTickMs = rideStartMs
            lastLat = Double.NaN
            lastLon = Double.NaN
            lastAlt = Double.NaN
            roughDistM = 0.0
            smoothDistM = 0.0

            val label = SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(Date(rideStartMs))
            currentRideId = container.database.rideDao().insertRide(
                RideEntity(
                    name = "Ride $label",
                    vehicleType = settings.vehicleType.name,
                    startTimeMs = rideStartMs,
                    powerProfile = settings.powerProfile.name,
                    isActive = true
                )
            )
            _stats.value = ActiveRideStats(rideId = currentRideId, state = RecordingState.RECORDING)
            startCollectionLoops()
        }
    }

    private fun pauseRecording() {
        if (_stats.value.state != RecordingState.RECORDING) return
        _stats.value = _stats.value.copy(state = RecordingState.PAUSED)
        updateNotification("Ride paused")
    }

    private fun resumeRecording() {
        if (_stats.value.state != RecordingState.PAUSED) return
        lastTickMs = System.currentTimeMillis()
        _stats.value = _stats.value.copy(state = RecordingState.RECORDING)
        updateNotification("Recording ride…")
    }

    private fun stopRecording() {
        val container = (application as RoadSenseApp).container
        recordingJob?.cancel()
        eventJob?.cancel()
        timerJob?.cancel()
        container.gnssEngine.removeConsumer(CONSUMER_ID)
        container.sensorFusionEngine.stop()
        container.roadIntelligenceEngine.stop()

        serviceScope.launch {
            flushPoints()
            val s = _stats.value
            val dyn = container.sensorFusionEngine.dynamics.value
            val road = container.roadIntelligenceEngine.summary.value
            val existing = container.database.rideDao().getRide(currentRideId)
            if (existing != null) {
                container.database.rideDao().updateRide(
                    existing.copy(
                        endTimeMs = System.currentTimeMillis(),
                        movingDurationMs = s.movingDurationMs,
                        stoppedDurationMs = s.stoppedDurationMs,
                        distanceMeters = s.distanceMeters,
                        avgSpeedKmh = s.avgSpeedKmh,
                        maxSpeedKmh = s.maxSpeedKmh,
                        maxLeftLeanDeg = dyn.maxLeftLeanDeg,
                        maxRightLeanDeg = dyn.maxRightLeanDeg,
                        peakAccelG = dyn.peakAccelG,
                        peakBrakingG = dyn.peakBrakingG,
                        elevationGainM = s.elevationGainM,
                        elevationLossM = s.elevationLossM,
                        comfortScore = road.comfortScore,
                        potholeCount = road.potholeCount,
                        bumpCount = road.bumpCount,
                        roughDistanceM = roughDistM,
                        smoothDistanceM = smoothDistM,
                        isActive = false
                    )
                )
            }
            _stats.value = ActiveRideStats()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startCollectionLoops() {
        val container = (application as RoadSenseApp).container
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (true) {
                delay(1000L)
                val cur = _stats.value
                if (cur.state == RecordingState.RECORDING) {
                    val now = System.currentTimeMillis()
                    val dt = (now - lastTickMs).coerceIn(0L, 5000L)
                    lastTickMs = now
                    val speedKmh = container.sensorFusionEngine.dynamics.value.speedKmh
                    val isMoving = speedKmh >= 2.0f
                    val newMoving = cur.movingDurationMs + if (isMoving) dt else 0L
                    val newStopped = cur.stoppedDurationMs + if (!isMoving) dt else 0L
                    val newTotal = cur.totalDurationMs + dt
                    val avg = if (newMoving > 0) ((cur.distanceMeters / (newMoving / 1000.0)) * 3.6).toFloat() else 0f
                    val road = container.roadIntelligenceEngine.summary.value

                    _stats.value = cur.copy(
                        totalDurationMs = newTotal,
                        movingDurationMs = newMoving,
                        stoppedDurationMs = newStopped,
                        avgSpeedKmh = avg,
                        maxSpeedKmh = maxOf(cur.maxSpeedKmh, speedKmh),
                        potholeCount = road.potholeCount,
                        bumpCount = road.bumpCount,
                        comfortScore = road.comfortScore
                    )
                    if (_isScreenOn.value) {
                        val km = cur.distanceMeters / 1000.0
                        updateNotification(String.format(Locale.US, "%.2f km • %.0f km/h", km, speedKmh))
                    }
                }
            }
        }

        recordingJob?.cancel()
        recordingJob = serviceScope.launch {
            var batchCounter = 0
            container.gnssEngine.gnssState.collect { gnss ->
                if (_stats.value.state != RecordingState.RECORDING) return@collect
                if (gnss.fixStatus != GnssFixStatus.FIX_2D && gnss.fixStatus != GnssFixStatus.FIX_3D) return@collect

                val dyn = container.sensorFusionEngine.dynamics.value
                val road = container.roadIntelligenceEngine.summary.value

                var segDist = 0.0
                if (!lastLat.isNaN() && gnss.accuracyM < 35f) {
                    segDist = haversineMeters(lastLat, lastLon, gnss.latitude, gnss.longitude)
                    if (segDist in 1.0..250.0) {
                        val cur = _stats.value
                        if (road.currentSurface == RoadSurfaceQuality.ROUGH) roughDistM += segDist
                        if (road.currentSurface == RoadSurfaceQuality.SMOOTH) smoothDistM += segDist

                        var gain = cur.elevationGainM
                        var loss = cur.elevationLossM
                        if (!lastAlt.isNaN() && gnss.hasAltitude) {
                            val dAlt = (gnss.altitudeM - lastAlt).toFloat()
                            if (dAlt > 1.5f) { gain += dAlt; lastAlt = gnss.altitudeM }
                            else if (dAlt < -1.5f) { loss += -dAlt; lastAlt = gnss.altitudeM }
                        } else if (gnss.hasAltitude) {
                            lastAlt = gnss.altitudeM
                        }

                        _stats.value = cur.copy(
                            distanceMeters = cur.distanceMeters + segDist,
                            elevationGainM = gain,
                            elevationLossM = loss
                        )
                    }
                }
                lastLat = gnss.latitude
                lastLon = gnss.longitude

                synchronized(pendingPoints) {
                    pendingPoints.add(
                        TrackPointEntity(
                            rideId = currentRideId,
                            timestampMs = gnss.timestampMs.takeIf { it > 0 } ?: System.currentTimeMillis(),
                            lat = gnss.latitude,
                            lon = gnss.longitude,
                            altitudeM = gnss.altitudeM,
                            speedMs = gnss.speedMs,
                            bearingDeg = gnss.bearingDeg,
                            accuracyM = gnss.accuracyM,
                            leanAngleDeg = dyn.leanAngleDeg,
                            leanConfidence = dyn.leanConfidence.name,
                            accelLongG = dyn.longitudinalG,
                            accelLatG = dyn.lateralG,
                            accelVertG = dyn.verticalG,
                            roadQuality = road.currentSurface.name,
                            isDeadReckoned = dyn.isDeadReckoned
                        )
                    )
                }
                batchCounter++
                if (batchCounter >= 10) {
                    batchCounter = 0
                    flushPoints()
                }
            }
        }

        eventJob?.cancel()
        eventJob = serviceScope.launch {
            container.roadIntelligenceEngine.events.collect { ev ->
                if (_stats.value.state != RecordingState.RECORDING) return@collect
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

    private suspend fun flushPoints() {
        val batch = synchronized(pendingPoints) {
            if (pendingPoints.isEmpty()) return
            pendingPoints.toList().also { pendingPoints.clear() }
        }
        val container = (application as RoadSenseApp).container
        container.database.trackPointDao().insertBatch(batch)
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
