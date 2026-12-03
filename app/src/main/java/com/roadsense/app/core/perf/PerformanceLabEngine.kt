package com.roadsense.app.core.perf

import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.hardware.location.GnssLocationEngine
import com.roadsense.app.hardware.location.GnssLocationSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class PerfTestTarget(val label: String, val startKmh: Float, val targetKmh: Float, val distanceM: Double = 0.0) {
    ZERO_TO_40("0–40 km/h", 0f, 40f),
    ZERO_TO_60("0–60 km/h", 0f, 60f),
    ZERO_TO_100("0–100 km/h", 0f, 100f),
    ROLLING_30_70("30–70 km/h", 30f, 70f),
    QUARTER_MILE("1/4 Mile (402 m)", 0f, 999f, distanceM = 402.336),
    BRAKING_60_0("60–0 Braking", 60f, 0f)
}

data class PerfLabState(
    val selectedTarget: PerfTestTarget = PerfTestTarget.ZERO_TO_60,
    val isArmed: Boolean = false,
    val isRunning: Boolean = false,
    val elapsedSec: Float = 0f,
    val resultSec: Float? = null,
    val distanceM: Double = 0.0,
    val timingUncertaintySec: Float = 0f,
    val currentSpeedKmh: Float = 0f,
    val statusMessage: String = "Ready (GNSS-only timing)"
)

/**
 * Monotonic, Compose-independent performance timing state machine.
 * Subscribes to [GnssLocationEngine.locationSamples] ONLY while armed or running,
 * uses linear threshold-crossing interpolation and trapezoidal distance integration,
 * and derives timing uncertainty from actual sample intervals and GNSS speed accuracy.
 */
class PerformanceLabEngine(
    private val gnssEngine: GnssLocationEngine? = null,
    private val scope: CoroutineScope? = null
) {
    companion object {
        // Standing-start timers exclude the rollout below 1.5 km/h to reject GNSS stationary jitter.
        private const val START_ROLLOUT_KMH = 1.5f
        private const val CONSUMER_ID = "PerformanceLabEngine"
    }

    private val _state = MutableStateFlow(PerfLabState())
    val state: StateFlow<PerfLabState> = _state.asStateFlow()

    val speedHistory = FloatRingBuffer(120)
    val accelHistory = FloatRingBuffer(120)

    private var subscriptionJob: Job? = null
    private var startTimeNanos = 0L
    private var lastSampleNanos = 0L
    private var lastSpeedKmh = 0f
    private var accumulatedDistM = 0.0

    fun selectTarget(target: PerfTestTarget) {
        stopSubscription()
        _state.value = PerfLabState(selectedTarget = target)
        speedHistory.clear()
        accelHistory.clear()
    }

    fun arm() {
        speedHistory.clear()
        accelHistory.clear()
        accumulatedDistM = 0.0
        startTimeNanos = 0L
        lastSampleNanos = 0L
        lastSpeedKmh = 0f
        _state.value = _state.value.copy(
            isArmed = true,
            isRunning = false,
            elapsedSec = 0f,
            resultSec = null,
            distanceM = 0.0,
            statusMessage = if (_state.value.selectedTarget == PerfTestTarget.BRAKING_60_0) {
                "Reach >= 60 km/h, then brake"
            } else {
                "Armed — accelerate from rest / start speed"
            }
        )
        startSubscription()
    }

    fun cancel() {
        stopSubscription()
        _state.value = _state.value.copy(
            isArmed = false,
            isRunning = false,
            statusMessage = "Cancelled"
        )
    }

    private fun startSubscription() {
        val engine = gnssEngine ?: return
        val corScope = scope ?: return
        if (subscriptionJob != null) return
        engine.addConsumer(CONSUMER_ID)
        subscriptionJob = corScope.launch(Dispatchers.Default) {
            engine.locationSamples.collect { sample ->
                onGnssSample(sample)
            }
        }
    }

    private fun stopSubscription() {
        subscriptionJob?.cancel()
        subscriptionJob = null
        gnssEngine?.removeConsumer(CONSUMER_ID)
    }

    fun onGnssSample(sample: GnssLocationSample) {
        if (!sample.hasSpeed) return
        onTelemetryTick(
            speedKmh = sample.speedMs * 3.6f,
            timestampNanos = sample.elapsedRealtimeNanos,
            speedAccuracyMps = sample.speedAccuracyMps
        )
    }

    fun onTelemetryTick(
        speedKmh: Float,
        timestampNanos: Long,
        speedAccuracyMps: Float? = null
    ) {
        val cur = _state.value
        speedHistory.push(speedKmh)

        if (!cur.isArmed && !cur.isRunning) {
            _state.value = cur.copy(currentSpeedKmh = speedKmh)
            return
        }

        val dtSec = if (lastSampleNanos > 0L && timestampNanos > lastSampleNanos) {
            (timestampNanos - lastSampleNanos) / 1_000_000_000f
        } else 0f
        val longG = if (dtSec > 0.05f) ((speedKmh - lastSpeedKmh) / 3.6f) / (9.80665f * dtSec) else 0f
        accelHistory.push(longG)

        val target = cur.selectedTarget
        val isBrakingTest = target == PerfTestTarget.BRAKING_60_0

        if (cur.isArmed && !cur.isRunning) {
            val trigger = when {
                isBrakingTest -> lastSpeedKmh >= target.startKmh && speedKmh < target.startKmh
                target.startKmh == 0f -> lastSpeedKmh < START_ROLLOUT_KMH && speedKmh >= START_ROLLOUT_KMH
                else -> lastSpeedKmh < target.startKmh && speedKmh >= target.startKmh
            }
            if (trigger && lastSampleNanos > 0L) {
                val threshold = if (target.startKmh == 0f) START_ROLLOUT_KMH else target.startKmh
                val denom = (speedKmh - lastSpeedKmh).takeIf { abs(it) > 1e-3f } ?: 1f
                val frac = ((threshold - lastSpeedKmh) / denom).coerceIn(0f, 1f)
                startTimeNanos = lastSampleNanos + ((timestampNanos - lastSampleNanos) * frac).toLong()
                accumulatedDistM = 0.0
                _state.value = cur.copy(
                    isArmed = false,
                    isRunning = true,
                    currentSpeedKmh = speedKmh,
                    statusMessage = "Running…"
                )
            } else {
                _state.value = cur.copy(currentSpeedKmh = speedKmh)
            }
            lastSampleNanos = timestampNanos
            lastSpeedKmh = speedKmh
            return
        }

        if (cur.isRunning && dtSec > 0f) {
            // Trapezoidal distance integration
            val avgSpeedMs = ((lastSpeedKmh + speedKmh) * 0.5) / 3.6
            accumulatedDistM += avgSpeedMs * dtSec

            val completed = when {
                isBrakingTest -> speedKmh <= 1.5f
                target.distanceM > 0.0 -> accumulatedDistM >= target.distanceM
                else -> speedKmh >= target.targetKmh
            }

            val endNanos = if (completed && !isBrakingTest && target.distanceM == 0.0) {
                val denom = (speedKmh - lastSpeedKmh).takeIf { abs(it) > 1e-3f } ?: 1f
                val frac = ((target.targetKmh - lastSpeedKmh) / denom).coerceIn(0f, 1f)
                lastSampleNanos + ((timestampNanos - lastSampleNanos) * frac).toLong()
            } else {
                timestampNanos
            }

            val elapsedSec = ((endNanos - startTimeNanos).coerceAtLeast(0L)) / 1_000_000_000f
            // Uncertainty derived from actual GNSS sampling period + speed accuracy
            val speedAccKmh = (speedAccuracyMps ?: 0.5f) * 3.6f
            val dv = abs(speedKmh - lastSpeedKmh).coerceAtLeast(1f)
            val uncertainty = (dtSec * 0.5f) + (dtSec * (speedAccKmh / dv)).coerceIn(0f, 1.5f)

            if (completed) {
                stopSubscription()
                _state.value = cur.copy(
                    isRunning = false,
                    elapsedSec = elapsedSec,
                    resultSec = elapsedSec,
                    distanceM = accumulatedDistM,
                    timingUncertaintySec = uncertainty,
                    currentSpeedKmh = speedKmh,
                    statusMessage = "Complete (GNSS-interpolated)"
                )
            } else {
                _state.value = cur.copy(
                    elapsedSec = elapsedSec,
                    distanceM = accumulatedDistM,
                    timingUncertaintySec = uncertainty,
                    currentSpeedKmh = speedKmh
                )
            }
        }

        lastSampleNanos = timestampNanos
        lastSpeedKmh = speedKmh
    }
}
