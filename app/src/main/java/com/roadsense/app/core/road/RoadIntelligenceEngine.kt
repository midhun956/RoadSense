package com.roadsense.app.core.road

import android.hardware.Sensor
import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.core.math.HighPassFilter
import com.roadsense.app.core.math.LowPassFilter
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.RoadEventType
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.sensor.CentralizedSensorManager
import com.roadsense.app.hardware.sensor.SensorSample
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sqrt

data class DetectedRoadEvent(
    val timestampMs: Long,
    val lat: Double,
    val lon: Double,
    val speedMs: Float,
    val eventType: RoadEventType,
    val severity: Float,
    val confidence: Float,
    val peakVerticalG: Float,
    val waveform: FloatArray
)

data class RoadIntelligenceSummary(
    val currentSurface: RoadSurfaceQuality = RoadSurfaceQuality.UNKNOWN,
    val comfortScore: Int = 100,
    val potholeCount: Int = 0,
    val bumpCount: Int = 0,
    val recentEvents: List<DetectedRoadEvent> = emptyList()
)

/**
 * Experimental road quality & impact detector using band-pass filtered (1.5–10 Hz)
 * vehicle-vertical acceleration, adaptive engine-vibration rejection, and vehicle-type thresholds.
 */
class RoadIntelligenceEngine(
    private val sensorManager: CentralizedSensorManager,
    private val gnssEngine: GnssLocationEngine,
    private val scope: CoroutineScope
) {
    companion object {
        private const val GRAVITY = 9.80665f
        private const val CONSUMER_ID = "RoadIntelligenceEngine"
    }

    private val _summary = MutableStateFlow(RoadIntelligenceSummary())
    val summary: StateFlow<RoadIntelligenceSummary> = _summary.asStateFlow()

    private val _events = MutableSharedFlow<DetectedRoadEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<DetectedRoadEvent> = _events.asSharedFlow()

    private var calibration = MountingCalibration()
    private var qDevToVeh = Quaternion.IDENTITY

    // Band-pass (1.5 Hz – 10.0 Hz) isolates suspension road impacts and rejects >12 Hz engine vibration
    private val highPassVert = HighPassFilter(cutoffHz = 1.5f)
    private val lowPassVert = LowPassFilter(cutoffHz = 10.0f)
    private val lowPassLong = LowPassFilter(cutoffHz = 2.0f)

    private val rmsWindow = FloatRingBuffer(50) // ~1 second at 50 Hz
    private val impactWaveform = FloatRingBuffer(32)

    private var job: Job? = null
    private var lastTsNs = 0L
    private var lastEventMs = 0L
    private var totalWindows = 0
    private var comfortSum = 0.0
    private var currentRmsG = 0.05f

    fun updateCalibration(cal: MountingCalibration) {
        calibration = cal
        qDevToVeh = Quaternion(cal.qx, cal.qy, cal.qz, cal.qw).normalized()
    }

    fun start() {
        if (job != null) return
        sensorManager.subscribe(
            SensorSubscriptionRequest(
                consumerId = CONSUMER_ID,
                reason = "Road surface & impact detection",
                sensorType = Sensor.TYPE_ACCELEROMETER,
                requestedHz = 50
            )
        )
        job = scope.launch(Dispatchers.Default) {
            sensorManager.samples.collect { sample ->
                if (sample.sensorType == Sensor.TYPE_ACCELEROMETER) {
                    processAccel(sample)
                }
            }
        }
    }

    fun stop() {
        sensorManager.unsubscribeAllForConsumer(CONSUMER_ID)
        job?.cancel()
        job = null
    }

    fun resetSession() {
        rmsWindow.clear()
        totalWindows = 0
        comfortSum = 0.0
        currentRmsG = 0.05f
        _summary.value = RoadIntelligenceSummary()
    }

    private fun processAccel(sample: SensorSample) {
        val dt = if (lastTsNs > 0L) (sample.timestampNs - lastTsNs) / 1_000_000_000f else 0.02f
        lastTsNs = sample.timestampNs
        if (dt <= 0f || dt > 0.5f) return

        val gnss = gnssEngine.gnssState.value
        if (gnss.speedMs < 2.8f || !calibration.isFixedMount) {
            return
        }

        val dev = Vec3(sample.x, sample.y, sample.z)
        val veh = qDevToVeh.rotate(dev)
        val hpVert = highPassVert.update(veh.z, dt)
        val bpVertMs2 = lowPassVert.update(hpVert, dt)
        val vertG = bpVertMs2 / GRAVITY
        val longG = lowPassLong.update(veh.y / GRAVITY, dt)

        rmsWindow.push(vertG)
        impactWaveform.push(vertG)

        // Subtract calibrated idle vibration + extra margin during aggressive engine acceleration
        val idleBaselineG = (calibration.idleVibrationRms / GRAVITY).coerceIn(0f, 0.20f)
        val accelVibrationMarginG = (abs(longG) * 0.25f).coerceIn(0f, 0.15f)
        val effectiveBaselineG = idleBaselineG + accelVibrationMarginG
        val excessVertG = (abs(vertG) - effectiveBaselineG).coerceAtLeast(0f)

        val isTwoWheeler = calibration.vehicleType == VehicleType.TWO_WHEELER
        val potholeThreshG = if (isTwoWheeler) 1.35f else 1.00f
        val bumpThreshG = if (isTwoWheeler) 0.85f else 0.62f

        // Require a sharp transient impulse (crest factor > 2.3x RMS) so continuous engine buzz never triggers bumps
        val isTransientImpulse = excessVertG > (currentRmsG * 2.3f).coerceAtLeast(bumpThreshG)

        val nowMs = System.currentTimeMillis()
        if (excessVertG >= bumpThreshG && isTransientImpulse && (nowMs - lastEventMs) > 1500L) {
            lastEventMs = nowMs
            val isPothole = vertG < -potholeThreshG
            val eventType = when {
                isPothole -> RoadEventType.POTHOLE
                excessVertG > potholeThreshG -> RoadEventType.SPEED_BREAKER
                else -> RoadEventType.BUMP
            }
            val severity = (excessVertG / 1.8f).coerceIn(0.15f, 1.0f)
            val confidence = if (calibration.isCalibrated && gnss.accuracyM < 12f) 0.80f else 0.55f

            val event = DetectedRoadEvent(
                timestampMs = nowMs,
                lat = gnss.latitude,
                lon = gnss.longitude,
                speedMs = gnss.speedMs,
                eventType = eventType,
                severity = severity,
                confidence = confidence,
                peakVerticalG = excessVertG,
                waveform = impactWaveform.toArray()
            )
            _events.tryEmit(event)

            val cur = _summary.value
            _summary.value = cur.copy(
                potholeCount = cur.potholeCount + if (eventType == RoadEventType.POTHOLE) 1 else 0,
                bumpCount = cur.bumpCount + if (eventType != RoadEventType.POTHOLE) 1 else 0,
                recentEvents = (cur.recentEvents + event).takeLast(50)
            )
        }

        // Update surface classification once per full window (~1s)
        if (rmsWindow.size >= rmsWindow.capacity) {
            val arr = rmsWindow.toArray()
            var sumSq = 0f
            for (v in arr) sumSq += v * v
            val rmsG = (sqrt(sumSq / arr.size) - effectiveBaselineG).coerceAtLeast(0f)
            currentRmsG = rmsG

            val smoothLimit = if (isTwoWheeler) 0.14f else 0.10f
            val moderateLimit = if (isTwoWheeler) 0.34f else 0.25f

            val surface = when {
                rmsG < smoothLimit -> RoadSurfaceQuality.SMOOTH
                rmsG < moderateLimit -> RoadSurfaceQuality.MODERATE
                else -> RoadSurfaceQuality.ROUGH
            }
            val windowComfort = (100.0 - rmsG * 135.0).coerceIn(15.0, 100.0)
            totalWindows++
            comfortSum += windowComfort
            val avgComfort = (comfortSum / totalWindows).toInt().coerceIn(0, 100)

            _summary.value = _summary.value.copy(
                currentSurface = surface,
                comfortScore = avgComfort
            )
        }
    }
}
