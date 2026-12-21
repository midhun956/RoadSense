package com.roadsense.app.core.road

import android.hardware.Sensor
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.RoadEventType
import com.roadsense.app.core.model.RoadSurfaceQuality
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
 * Android lifecycle wrapper around [RoadImpactProcessor] that manages sensor subscriptions,
 * GNSS position interpolation history, and reactive event/summary flows.
 */
class RoadIntelligenceEngine(
    private val sensorManager: CentralizedSensorManager,
    private val gnssEngine: GnssLocationEngine,
    private val scope: CoroutineScope
) {
    companion object {
        private const val CONSUMER_ID = "RoadIntelligenceEngine"
    }

    private val processor = RoadImpactProcessor()
    private val _summary = MutableStateFlow(RoadIntelligenceSummary())
    val summary: StateFlow<RoadIntelligenceSummary> = _summary.asStateFlow()

    private val _events = MutableSharedFlow<DetectedRoadEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<DetectedRoadEvent> = _events.asSharedFlow()

    private val gnssHistory = ArrayDeque<GnssLocationSample>(16)
    private var sensorJob: Job? = null
    private var gnssJob: Job? = null
    private var mountStable: (() -> Boolean)? = null

    @Synchronized
    fun updateCalibration(cal: MountingCalibration) {
        processor.updateCalibration(cal)
    }

    @Synchronized
    fun start(policy: MountingCalibration, startNs: Long, isMountStable: () -> Boolean) {
        mountStable = isMountStable
        processor.start(policy, startNs)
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
                    processSample(sample, gnssEngine.gnssState.value)
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        mountStable = null
        processor.stop()
        synchronized(gnssHistory) { gnssHistory.clear() }
        sensorManager.unsubscribeAllForConsumer(CONSUMER_ID)
        sensorJob?.cancel()
        sensorJob = null
        gnssJob?.cancel()
        gnssJob = null
    }

    @Synchronized
    fun resetSession() {
        processor.resetSession()
        synchronized(gnssHistory) { gnssHistory.clear() }
        _summary.value = processor.summary
    }

    @Synchronized
    fun restoreSession(sum: Double?, windows: Int?, potholes: Int?, bumps: Int?) {
        processor.restoreSession(sum, windows, potholes, bumps)
        synchronized(gnssHistory) { gnssHistory.clear() }
        _summary.value = processor.summary
    }

    @Synchronized
    internal fun processSample(
        sample: SensorSample,
        gnss: GnssState,
        nowWallMs: Long = System.currentTimeMillis()
    ) {
        val output = processor.processSample(
            sample = sample,
            gnss = gnss,
            isMountStable = mountStable?.invoke() != false,
            nowWallMs = nowWallMs,
            positionInterpolator = ::interpolateEventPosition
        )
        output.event?.let { _events.tryEmit(it) }
        if (output.summaryUpdated) {
            _summary.value = output.summary
        }
    }

    internal fun classifyImpactWaveform(
        posPeakG: Float,
        negPeakG: Float,
        durationMs: Int,
        isTwoWheeler: Boolean,
        speedScaleFactor: Float = 1.0f
    ): RoadEventType = processor.classifyImpactWaveform(posPeakG, negPeakG, durationMs, isTwoWheeler, speedScaleFactor)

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
