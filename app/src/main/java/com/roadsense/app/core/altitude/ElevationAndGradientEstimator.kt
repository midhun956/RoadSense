package com.roadsense.app.core.altitude

import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.MeasurementConfidence
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

data class ElevationEstimate(
    val filteredElevationM: Double?,
    val verticalSpeedMs: Float?,
    val uncertaintyM: Float?,
    val roadGradientPct: Float?,
    val gradientConfidence: MeasurementConfidence,
    val gradientAvailability: AvailabilityState,
    val elevationGainM: Float,
    val elevationLossM: Float,
    val minElevationM: Float?,
    val maxElevationM: Float?
)

/**
 * Lightweight 2-state vertical Kalman filter ([elevationM, verticalSpeedMs]) with:
 * - GNSS innovation gating & vertical accuracy weighting
 * - Optional relative barometer assistance (Sensor.TYPE_PRESSURE) with wind/gust rejection
 * - Uncertainty-aware ascent/descent hysteresis (prevents stationary altitude noise accumulation)
 * - Adaptive 30-100 m horizontal distance weighted linear regression for road gradient
 */
class ElevationAndGradientEstimator {

    companion object {
        private const val MAX_VERT_ACCURACY_M = 35f
        private const val MIN_GRADIENT_WINDOW_M = 30.0
        private const val MAX_GRADIENT_WINDOW_M = 100.0
        private const val MIN_GRADIENT_SPAN_M = 25.0
    }

    private data class GradPoint(
        val cumulativeDistM: Double,
        val elevationM: Double,
        val weight: Double
    )

    private var elevM = Double.NaN
    private var vzMs = 0.0
    private var p00 = 25.0
    private var p01 = 0.0
    private var p11 = 1.0
    private var lastGnssTsNs = 0L

    private val pendingPressure = ArrayDeque<Pair<Long, Float>>()
    private var lastBaroPressureHpa: Float? = null
    private var lastBaroTsNs = 0L
    private var hasBaroFix = false

    private var lastHysteresisElevM = Double.NaN
    private var gainM = 0f
    private var lossM = 0f
    private var minM: Float? = null
    private var maxM: Float? = null

    private var cumulativeDistM = 0.0
    private val gradWindow = ArrayDeque<GradPoint>(40)

    private var reference: AltitudeReferenceSystem? = null

    fun reset() {
        resetBaseline()
        gainM = 0f
        lossM = 0f
    }

    fun restoreTotals(gain: Float, loss: Float) {
        reset()
        gainM = gain
        lossM = loss
    }

    fun resetBaseline() {
        reference = null
        elevM = Double.NaN
        vzMs = 0.0
        p00 = 25.0
        p01 = 0.0
        p11 = 1.0
        lastGnssTsNs = 0L
        pendingPressure.clear()
        lastBaroPressureHpa = null
        lastBaroTsNs = 0L
        hasBaroFix = false
        lastHysteresisElevM = Double.NaN
        minM = null
        maxM = null
        cumulativeDistM = 0.0
        gradWindow.clear()
    }

    /**
     * Optional barometer update (1-5 Hz). Applies relative pressure-derived elevation delta
     * while rejecting wind gusts / cabin pressure spikes (> 15 m/s vertical rate).
     */
    fun onBarometerSample(pressureHpa: Float, tsNs: Long) {
        if (pressureHpa !in 300f..1200f || tsNs <= (pendingPressure.lastOrNull()?.first ?: lastBaroTsNs)) return
        pendingPressure.addLast(tsNs to pressureHpa)
        if (pendingPressure.size > 32) pendingPressure.removeFirst()
    }

    private fun pressureDeltaAt(tsNs: Long): Double? {
        var delta: Double? = null
        while (pendingPressure.firstOrNull()?.first?.let { it <= tsNs } == true) {
            val (timestamp, pressure) = pendingPressure.removeFirst()
            val previous = lastBaroPressureHpa
            val elapsed = (timestamp - lastBaroTsNs) / 1_000_000_000.0
            lastBaroTsNs = timestamp
            lastBaroPressureHpa = pressure
            if (previous == null || elapsed !in 0.05..5.0) continue
            val dz = 44330.0 * ((previous / 1013.25).pow(0.19029495) - (pressure / 1013.25).pow(0.19029495))
            if (abs(dz / elapsed) <= 15.0) delta = (delta ?: 0.0) + dz
        }
        return delta.takeIf { tsNs - lastBaroTsNs in 0L..5_000_000_000L }
    }

    fun onGnssSample(
        altitudeM: Double?,
        verticalAccuracyM: Float?,
        horizontalAccuracyM: Float,
        speedMs: Float,
        segmentDistM: Double,
        tsNs: Long,
        altitudeReference: AltitudeReferenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID
    ): ElevationEstimate {
        if ((reference != null && reference != altitudeReference) ||
            (lastGnssTsNs > 0L && tsNs - lastGnssTsNs > 5_000_000_000L)
        ) resetBaseline()
        reference = altitudeReference
        val pressureDelta = pressureDeltaAt(tsNs)
        hasBaroFix = pressureDelta != null
        if (segmentDistM in 0.0..250.0 && horizontalAccuracyM < 35f) {
            cumulativeDistM += segmentDistM
        }

        val sigmaV = verticalAccuracyM ?: 12f
        val validAlt = altitudeM != null && altitudeM.isFinite() && sigmaV <= MAX_VERT_ACCURACY_M
        if (validAlt) {
            val zMeas = altitudeM!!
            if (elevM.isNaN()) {
                elevM = zMeas
                vzMs = 0.0
                p00 = (sigmaV * sigmaV).toDouble().coerceAtLeast(4.0)
                p01 = 0.0
                p11 = 2.0
                lastHysteresisElevM = zMeas
            } else {
                val dt = if (lastGnssTsNs > 0L) ((tsNs - lastGnssTsNs) / 1_000_000_000.0).coerceIn(0.2, 10.0) else 1.0
                // Predict
                elevM += pressureDelta ?: (vzMs * dt)
                val np00 = p00 + 2.0 * dt * p01 + dt * dt * p11 + 0.35 * dt
                val np01 = p01 + dt * p11
                val np11 = p11 + 0.60 * dt

                val r = (sigmaV * sigmaV).toDouble().coerceAtLeast(4.0)
                val innov = zMeas - elevM
                val s = np00 + r

                // Innovation gate rejects wild GNSS altitude spikes
                val gate = max(15.0, 3.5 * sqrt(s))
                if (abs(innov) <= gate) {
                    val k0 = np00 / s
                    val k1 = np01 / s
                    elevM += k0 * innov
                    vzMs = (vzMs + k1 * innov).coerceIn(-15.0, 15.0)
                    p00 = (1.0 - k0) * np00
                    p01 = (1.0 - k0) * np01
                    p11 = (np11 - k1 * np01).coerceAtLeast(0.02)
                } else {
                    p00 = np00
                    p01 = np01
                    p11 = np11
                }
            }
            lastGnssTsNs = tsNs

            val elevF = elevM.toFloat()
            minM = minM?.let { minOf(it, elevF) } ?: elevF
            maxM = maxM?.let { maxOf(it, elevF) } ?: elevF

            // Uncertainty-aware ascent/descent hysteresis gated on movement
            val uncertainty = sqrt(p00.coerceAtLeast(0.0)).toFloat()
            val hysteresisThreshold = max(2.5, 1.2 * uncertainty)
            val isMoving = speedMs >= 1.0f || segmentDistM >= 5.0
            if (isMoving && !lastHysteresisElevM.isNaN()) {
                val delta = elevM - lastHysteresisElevM
                if (delta > hysteresisThreshold) {
                    gainM += delta.toFloat()
                    lastHysteresisElevM = elevM
                } else if (delta < -hysteresisThreshold) {
                    lossM += (-delta).toFloat()
                    lastHysteresisElevM = elevM
                }
            }

            if (horizontalAccuracyM < 25f) {
                val w = 1.0 / (sigmaV.toDouble().coerceIn(2.0, 30.0).let { it * it })
                gradWindow.addLast(GradPoint(cumulativeDistM, elevM, w))
            }
        }

        // Adaptive gradient window: 30 m when accurate/baro-assisted, up to 100 m when noisy/fast
        val targetWindowM = when {
            hasBaroFix && sigmaV <= 8f -> 35.0
            sigmaV <= 6f && speedMs < 12f -> 45.0
            sigmaV <= 12f -> 70.0
            else -> MAX_GRADIENT_WINDOW_M
        }.coerceIn(MIN_GRADIENT_WINDOW_M, MAX_GRADIENT_WINDOW_M)

        while (gradWindow.size > 2 && (cumulativeDistM - gradWindow.first().cumulativeDistM) > targetWindowM) {
            gradWindow.removeFirst()
        }

        var gradPct: Float? = null
        var gradConf = MeasurementConfidence.UNAVAILABLE
        var gradAvail = AvailabilityState.INSUFFICIENT_DATA

        if (validAlt && gradWindow.size >= 4) {
            val spanM = gradWindow.last().cumulativeDistM - gradWindow.first().cumulativeDistM
            if (spanM >= MIN_GRADIENT_SPAN_M && horizontalAccuracyM < 25f) {
                var sumW = 0.0
                var sumWd = 0.0
                var sumWz = 0.0
                for (pt in gradWindow) {
                    sumW += pt.weight
                    sumWd += pt.weight * pt.cumulativeDistM
                    sumWz += pt.weight * pt.elevationM
                }
                if (sumW > 1e-9) {
                    val meanD = sumWd / sumW
                    val meanZ = sumWz / sumW
                    var num = 0.0
                    var den = 0.0
                    for (pt in gradWindow) {
                        val dd = pt.cumulativeDistM - meanD
                        num += pt.weight * dd * (pt.elevationM - meanZ)
                        den += pt.weight * dd * dd
                    }
                    if (den > 10.0) {
                        gradPct = ((num / den) * 100.0).toFloat().coerceIn(-35f, 35f)
                        gradConf = when {
                            hasBaroFix && sigmaV <= 8f -> MeasurementConfidence.HIGH
                            sigmaV <= 12f && horizontalAccuracyM <= 12f -> MeasurementConfidence.MEDIUM
                            else -> MeasurementConfidence.LOW
                        }
                        gradAvail = if (gradConf == MeasurementConfidence.LOW) {
                            AvailabilityState.LOW_CONFIDENCE
                        } else {
                            AvailabilityState.ESTIMATED
                        }
                    }
                }
            }
        }

        return ElevationEstimate(
            filteredElevationM = if (!validAlt || elevM.isNaN()) null else elevM,
            verticalSpeedMs = if (!validAlt || elevM.isNaN()) null else vzMs.toFloat(),
            uncertaintyM = if (!validAlt || elevM.isNaN()) null else sqrt(p00.coerceAtLeast(0.0)).toFloat(),
            roadGradientPct = gradPct,
            gradientConfidence = gradConf,
            gradientAvailability = gradAvail,
            elevationGainM = gainM,
            elevationLossM = lossM,
            minElevationM = minM,
            maxElevationM = maxM
        )
    }
}
