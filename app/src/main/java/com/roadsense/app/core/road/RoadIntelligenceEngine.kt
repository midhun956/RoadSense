package com.roadsense.app.core.road

import android.hardware.Sensor
import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.core.math.HighPassFilter
import com.roadsense.app.core.math.LowPassFilter
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.RoadEventType
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.location.GnssLocationSample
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
    val comfortScore: Int? = null,
    val comfortSum: Double = 0.0,
    val comfortAvailability: AvailabilityState = AvailabilityState.INSUFFICIENT_DATA,
    val potholeCount: Int = 0,
    val bumpCount: Int = 0,
    val validWindowCount: Int = 0,
    val recentEvents: List<DetectedRoadEvent> = emptyList()
)

/**
 * Experimental road quality & impact detector using:
 * - Time-based 1.0-second rolling-sum RMS windows (rate-independent, zero-allocation)
 * - 1.5–10.0 Hz band-pass vertical acceleration to reject engine vibration
 * - Multi-sample impact waveform classification (POTHOLE, SPEED_BREAKER, BUMP, UNKNOWN_IMPACT)
 * - Minimum valid coverage (>= 10 windows) before publishing a comfort score
 * - Timestamp-synchronized GNSS position interpolation
 */
class RoadIntelligenceEngine(
    private val sensorManager: CentralizedSensorManager,
    private val gnssEngine: GnssLocationEngine,
    private val scope: CoroutineScope
) {
    companion object {
        private const val GRAVITY = 9.80665f
        private const val CONSUMER_ID = "RoadIntelligenceEngine"
        private const val RMS_WINDOW_NS = 1_000_000_000L
        private const val MIN_WINDOWS_FOR_COMFORT = 10
        private const val IMPACT_CAPTURE_NS = 220_000_000L
        private const val MIN_EVENT_COOLDOWN_NS = 800_000_000L
    }

    private val _summary = MutableStateFlow(RoadIntelligenceSummary())
    val summary: StateFlow<RoadIntelligenceSummary> = _summary.asStateFlow()

    private val _events = MutableSharedFlow<DetectedRoadEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<DetectedRoadEvent> = _events.asSharedFlow()

    private var calibration = MountingCalibration()
    private var qDevToVeh = Quaternion.IDENTITY

    private val highPassVert = HighPassFilter(cutoffHz = 1.5f)
    private val lowPassVert = LowPassFilter(cutoffHz = 18.0f)
    private val lowPassLong = LowPassFilter(cutoffHz = 3.0f)

    private val impactWaveform = FloatRingBuffer(36)
    private val gnssHistory = ArrayDeque<GnssLocationSample>(16)

    private var sensorJob: Job? = null
    private var gnssJob: Job? = null
    private var lastTsNs = 0L

    // Rolling-sum 1.0s RMS state
    private var windowStartNs = 0L
    private var windowSumSq = 0.0
    private var windowSampleCount = 0

    // Impact waveform capture state
    private var capturingImpact = false
    private var impactStartNs = 0L
    private var impactPosPeak = 0f
    private var impactNegPeak = 0f
    private var impactSpeedMs = 0f
    private var lastEventNs = 0L

    private var totalWindows = 0
    private var comfortSum = 0.0
    private var currentRmsG = 0.05f

    private var recordingCalibration: MountingCalibration? = null
    private var recordingSinceNs = 0L
    private var mountStable: (() -> Boolean)? = null

    @Synchronized
    fun updateCalibration(cal: MountingCalibration) {
        calibration = cal
        qDevToVeh = Quaternion(cal.qx, cal.qy, cal.qz, cal.qw).normalized()
    }

    @Synchronized
    fun start(policy: MountingCalibration, startNs: Long, isMountStable: () -> Boolean) {
        mountStable = isMountStable
        recordingCalibration = policy
        calibration = policy
        qDevToVeh = Quaternion(policy.qx, policy.qy, policy.qz, policy.qw).normalized()
        recordingSinceNs = startNs
        if (sensorJob != null) return
        sensorManager.subscribe(
            SensorSubscriptionRequest(
                consumerId = CONSUMER_ID,
                reason = "Road surface & impact detection",
                sensorType = Sensor.TYPE_ACCELEROMETER,
                requestedHz = 50
            )
        )
        gnssJob = scope.launch(Dispatchers.Default) {
            gnssEngine.locationSamples.collect { sample ->
                synchronized(gnssHistory) {
                    if (gnssHistory.size >= 16) gnssHistory.removeFirst()
                    gnssHistory.addLast(sample)
                }
            }
        }
        sensorJob = scope.launch(Dispatchers.Default) {
            sensorManager.samples.collect { sample ->
                if (sample.sensorType == Sensor.TYPE_ACCELEROMETER) {
                    processAccel(sample)
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        recordingCalibration = null
        mountStable = null
        highPassVert.reset()
        lowPassVert.reset()
        lowPassLong.reset()
        lastTsNs = 0L
        windowStartNs = 0L
        windowSumSq = 0.0
        windowSampleCount = 0
        capturingImpact = false
        synchronized(gnssHistory) { gnssHistory.clear() }

        sensorManager.unsubscribeAllForConsumer(CONSUMER_ID)
        sensorJob?.cancel()
        sensorJob = null
        gnssJob?.cancel()
        gnssJob = null
    }

    @Synchronized
    fun resetSession() {
        windowStartNs = 0L
        windowSumSq = 0.0
        windowSampleCount = 0
        totalWindows = 0
        comfortSum = 0.0
        currentRmsG = 0.05f
        capturingImpact = false
        synchronized(gnssHistory) { gnssHistory.clear() }
        _summary.value = RoadIntelligenceSummary()
    }

    @Synchronized
    fun restoreSession(sum: Double?, windows: Int?, potholes: Int?, bumps: Int?) {
        resetSession()
        comfortSum = sum ?: 0.0
        totalWindows = windows ?: 0
        _summary.value = RoadIntelligenceSummary(
            comfortScore = if (totalWindows >= MIN_WINDOWS_FOR_COMFORT) (comfortSum / totalWindows).toInt() else null,
            comfortSum = comfortSum,
            validWindowCount = totalWindows,
            potholeCount = potholes ?: 0,
            bumpCount = bumps ?: 0
        )
    }

    @Synchronized
    private fun processAccel(sample: SensorSample) {
        val recCal = recordingCalibration ?: return
        val sameMountPolicy = calibration.isFixedMount && calibration.isCalibrated &&
            calibration.mountType == recCal.mountType && calibration.vehicleType == recCal.vehicleType
        if (!sameMountPolicy || sample.timestampNs < recordingSinceNs) {
            return
        }
        // Only pause (without wiping accumulated ride windows!) if mount shift is genuinely confirmed
        if (mountStable?.invoke() == false) {
            capturingImpact = false
            return
        }
        val dt = if (lastTsNs > 0L) (sample.timestampNs - lastTsNs) / 1_000_000_000f else 0.02f
        lastTsNs = sample.timestampNs
        if (dt <= 0f || dt > 0.5f) return

        val gnss = gnssEngine.gnssState.value
        val speedOk = (gnss.hasSpeed && gnss.speedMs >= 1.4f) || (!gnss.hasSpeed && gnss.hasPosition)
        if (!gnss.hasPosition || gnss.freshness == com.roadsense.app.core.model.GnssFreshness.UNAVAILABLE || !speedOk) {
            return
        }

        val dev = Vec3(sample.x, sample.y, sample.z)
        val veh = qDevToVeh.rotate(dev)
        val hpVert = highPassVert.update(veh.z, dt)
        val bpVertMs2 = lowPassVert.update(hpVert, dt)
        val vertG = bpVertMs2 / GRAVITY
        val longG = lowPassLong.update(veh.y / GRAVITY, dt)

        impactWaveform.push(vertG)

        val idleBaselineG = (calibration.idleVibrationRms / GRAVITY).coerceIn(0f, 0.15f)
        val accelVibrationMarginG = (abs(longG) * 0.18f).coerceIn(0f, 0.12f)
        val effectiveBaselineG = idleBaselineG + accelVibrationMarginG
        val excessVertG = (abs(vertG) - effectiveBaselineG).coerceAtLeast(0f)

        val isTwoWheeler = calibration.vehicleType == VehicleType.TWO_WHEELER
        val bumpThreshG = if (isTwoWheeler) 0.52f else 0.40f
        val isTransientImpulse = excessVertG > (currentRmsG * 2.0f).coerceAtLeast(bumpThreshG)

        // Start or continue multi-sample impact waveform capture
        if (!capturingImpact && excessVertG >= bumpThreshG && isTransientImpulse &&
            (lastEventNs == 0L || (sample.timestampNs - lastEventNs) > MIN_EVENT_COOLDOWN_NS)
        ) {
            capturingImpact = true
            impactStartNs = sample.timestampNs
            impactPosPeak = if (vertG > 0f) excessVertG else 0f
            impactNegPeak = if (vertG < 0f) excessVertG else 0f
            impactSpeedMs = gnss.speedMs
        } else if (capturingImpact) {
            if (vertG > 0f && excessVertG > impactPosPeak) impactPosPeak = excessVertG
            if (vertG < 0f && excessVertG > impactNegPeak) impactNegPeak = excessVertG

            if ((sample.timestampNs - impactStartNs) >= IMPACT_CAPTURE_NS) {
                capturingImpact = false
                lastEventNs = sample.timestampNs
                val durationMs = ((sample.timestampNs - impactStartNs) / 1_000_000L).toInt()
                val peakMax = maxOf(impactPosPeak, impactNegPeak)
                val eventType = classifyImpactWaveform(
                    posPeakG = impactPosPeak,
                    negPeakG = impactNegPeak,
                    durationMs = durationMs,
                    isTwoWheeler = isTwoWheeler
                )
                val (evLat, evLon, evConf) = interpolateEventPosition(impactStartNs, gnss.latitude, gnss.longitude, gnss.accuracyM)
                val severity = (peakMax / 1.8f).coerceIn(0.15f, 1.0f)

                val event = DetectedRoadEvent(
                    timestampMs = System.currentTimeMillis(),
                    lat = evLat,
                    lon = evLon,
                    speedMs = impactSpeedMs,
                    eventType = eventType,
                    severity = severity,
                    confidence = evConf,
                    peakVerticalG = peakMax,
                    waveform = impactWaveform.toArray()
                )
                _events.tryEmit(event)

                val cur = _summary.value
                _summary.value = cur.copy(
                    potholeCount = cur.potholeCount + if (eventType == RoadEventType.POTHOLE) 1 else 0,
                    bumpCount = cur.bumpCount + if (eventType == RoadEventType.BUMP || eventType == RoadEventType.SPEED_BREAKER) 1 else 0,
                    recentEvents = (cur.recentEvents + event).takeLast(50)
                )
            }
        }

        // Time-based 1.0s rolling-sum RMS window (independent of sensor sample rate)
        if (windowStartNs == 0L) windowStartNs = sample.timestampNs
        windowSumSq += (vertG * vertG).toDouble()
        windowSampleCount++

        if ((sample.timestampNs - windowStartNs) >= RMS_WINDOW_NS && windowSampleCount >= 10) {
            val rawRmsG = sqrt(windowSumSq / windowSampleCount).toFloat()
            val rmsG = (rawRmsG - effectiveBaselineG).coerceAtLeast(0f)
            currentRmsG = rmsG

            windowStartNs = sample.timestampNs
            windowSumSq = 0.0
            windowSampleCount = 0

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

            val hasEnoughCoverage = totalWindows >= MIN_WINDOWS_FOR_COMFORT
            val avgComfort = if (hasEnoughCoverage) {
                (comfortSum / totalWindows).toInt().coerceIn(0, 100)
            } else null

            _summary.value = _summary.value.copy(
                currentSurface = surface,
                comfortScore = avgComfort,
                comfortAvailability = if (hasEnoughCoverage) AvailabilityState.ESTIMATED else AvailabilityState.INSUFFICIENT_DATA,
                comfortSum = comfortSum,
                validWindowCount = totalWindows
            )
        }
    }

    internal fun classifyImpactWaveform(
        posPeakG: Float,
        negPeakG: Float,
        durationMs: Int,
        isTwoWheeler: Boolean
    ): RoadEventType {
        val potholeThreshG = if (isTwoWheeler) 0.85f else 0.65f
        val breakerThreshG = if (isTwoWheeler) 0.68f else 0.52f
        return when {
            negPeakG >= potholeThreshG && negPeakG > posPeakG * 1.15f -> RoadEventType.POTHOLE
            posPeakG >= breakerThreshG && durationMs >= 100 -> RoadEventType.SPEED_BREAKER
            posPeakG >= 0.45f || negPeakG >= 0.45f -> RoadEventType.BUMP
            else -> RoadEventType.UNKNOWN_IMPACT
        }
    }

    private fun interpolateEventPosition(
        eventNanos: Long,
        fallbackLat: Double,
        fallbackLon: Double,
        fallbackAccM: Float
    ): Triple<Double, Double, Float> {
        val snapshot = synchronized(gnssHistory) { gnssHistory.toList() }
        val before = snapshot.lastOrNull { it.elapsedRealtimeNanos <= eventNanos }
        val after = snapshot.firstOrNull { it.elapsedRealtimeNanos >= eventNanos }
        if (before != null && after != null && after.elapsedRealtimeNanos > before.elapsedRealtimeNanos) {
            val t = ((eventNanos - before.elapsedRealtimeNanos).toDouble() /
                (after.elapsedRealtimeNanos - before.elapsedRealtimeNanos).toDouble()).coerceIn(0.0, 1.0)
            val lat = before.latitude + (after.latitude - before.latitude) * t
            val lon = before.longitude + (after.longitude - before.longitude) * t
            val conf = if (before.horizontalAccuracyM < 12f && after.horizontalAccuracyM < 12f) 0.85f else 0.62f
            return Triple(lat, lon, conf)
        }
        val conf = if (fallbackAccM < 12f) 0.72f else 0.45f
        return Triple(fallbackLat, fallbackLon, conf)
    }
}
