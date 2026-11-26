package com.roadsense.app.core.perf

import com.roadsense.app.core.math.FloatRingBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val timingUncertaintySec: Float = 0.5f,
    val currentSpeedKmh: Float = 0f
)

/**
 * Pure performance timing state machine using GNSS velocity + distance.
 * Explicitly reports GNSS update-rate timing uncertainty.
 */
class PerformanceLabEngine {
    private val _state = MutableStateFlow(PerfLabState())
    val state: StateFlow<PerfLabState> = _state.asStateFlow()

    val speedHistory = FloatRingBuffer(120)
    val accelHistory = FloatRingBuffer(120)

    private var startTimeMs = 0L
    private var lastUpdateMs = 0L
    private var accumulatedDistM = 0.0

    fun selectTarget(target: PerfTestTarget) {
        _state.value = PerfLabState(selectedTarget = target)
        speedHistory.clear()
        accelHistory.clear()
    }

    fun arm() {
        speedHistory.clear()
        accelHistory.clear()
        accumulatedDistM = 0.0
        startTimeMs = 0L
        lastUpdateMs = 0L
        _state.value = _state.value.copy(
            isArmed = true,
            isRunning = false,
            elapsedSec = 0f,
            resultSec = null,
            distanceM = 0.0
        )
    }

    fun cancel() {
        _state.value = _state.value.copy(isArmed = false, isRunning = false)
    }

    fun onTelemetryTick(speedKmh: Float, longG: Float, timestampMs: Long) {
        val cur = _state.value
        speedHistory.push(speedKmh)
        accelHistory.push(longG)

        if (!cur.isArmed && !cur.isRunning) {
            _state.value = cur.copy(currentSpeedKmh = speedKmh)
            return
        }

        val target = cur.selectedTarget
        val isBrakingTest = target == PerfTestTarget.BRAKING_60_0

        if (cur.isArmed && !cur.isRunning) {
            val trigger = if (isBrakingTest) {
                speedKmh <= target.startKmh && longG < -0.25f
            } else if (target.startKmh == 0f) {
                speedKmh >= 2.5f
            } else {
                speedKmh >= target.startKmh
            }
            if (trigger) {
                startTimeMs = timestampMs
                lastUpdateMs = timestampMs
                accumulatedDistM = 0.0
                _state.value = cur.copy(
                    isArmed = false,
                    isRunning = true,
                    currentSpeedKmh = speedKmh
                )
            } else {
                _state.value = cur.copy(currentSpeedKmh = speedKmh)
            }
            return
        }

        if (cur.isRunning) {
            val dtSec = ((timestampMs - lastUpdateMs).coerceAtLeast(0L)) / 1000f
            lastUpdateMs = timestampMs
            accumulatedDistM += (speedKmh / 3.6) * dtSec
            val elapsed = (timestampMs - startTimeMs) / 1000f

            val completed = when {
                isBrakingTest -> speedKmh <= 1.5f
                target.distanceM > 0.0 -> accumulatedDistM >= target.distanceM
                else -> speedKmh >= target.targetKmh
            }

            // Typical 1 Hz GNSS yields ~±0.5s quantization uncertainty
            val uncertainty = if (abs(longG) > 0.05f) 0.45f else 0.65f

            if (completed) {
                _state.value = cur.copy(
                    isRunning = false,
                    elapsedSec = elapsed,
                    resultSec = elapsed,
                    distanceM = accumulatedDistM,
                    timingUncertaintySec = uncertainty,
                    currentSpeedKmh = speedKmh
                )
            } else {
                _state.value = cur.copy(
                    elapsedSec = elapsed,
                    distanceM = accumulatedDistM,
                    timingUncertaintySec = uncertainty,
                    currentSpeedKmh = speedKmh
                )
            }
        }
    }
}
