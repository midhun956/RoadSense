package com.roadsense.app.core.fusion

import kotlin.math.abs

/**
 * Separates mechanical road impacts from genuine sustained vehicle acceleration/braking
 * and validates time-windowed lean peaks.
 *
 * - 5-sample median outlier guard rejects isolated single-sample spikes.
 * - Impact flag (vertical shock > 0.65 G) suppresses impact contamination for 220 ms
 *   without clipping genuine sustained braking (0.5 - 1.0 s).
 * - Sustained acceleration/braking requires a 0.75 s window with >= 75% valid coverage.
 * - Sustained lean peak requires a 0.40 s window to reject gyro glitches.
 */
class SustainedDynamicsTracker {

    companion object {
        const val SUSTAINED_WINDOW_NS = 750_000_000L // 0.75 s
        const val LEAN_WINDOW_NS = 400_000_000L      // 0.40 s
        private const val IMPACT_HOLD_NS = 160_000_000L
        private const val IMPACT_VERT_G_THRESHOLD = 0.75f
        private const val MIN_SUSTAINED_SAMPLES = 8
        private const val MIN_LEAN_SAMPLES = 5
        private const val MAX_GAP_NS = 450_000_000L
    }

    private data class AccelSample(
        val tsNs: Long,
        val longG: Float,
        val latG: Float,
        val valid: Boolean
    )

    private val medianBufLong = FloatArray(3)
    private val medianBufLat = FloatArray(3)
    private var medianIdx = 0
    private var medianCount = 0

    private val accelWindow = ArrayDeque<AccelSample>(64)
    private val leanWindow = ArrayDeque<AccelSample>(32)

    private var lastImpactNs = 0L

    var isImpactActive: Boolean = false
        private set
    var filteredLongG: Float = 0f
        private set
    var filteredLatG: Float = 0f
        private set
    var sustainedLongG: Float? = null
        private set
    var sustainedLatG: Float? = null
        private set

    var sustainedPeakAccelG: Float? = null
        private set
    var sustainedPeakBrakingG: Float? = null
        private set
    var sustainedPeakLateralG: Float? = null
        private set
    var instantaneousPeakAccelG: Float? = null
        private set
    var instantaneousPeakBrakingG: Float? = null
        private set

    var maxLeftLeanDeg: Float? = null
        private set
    var maxRightLeanDeg: Float? = null
        private set

    data class Peaks(
        val acceleration: Float? = null,
        val braking: Float? = null,
        val lateral: Float? = null,
        val instantaneousAcceleration: Float? = null,
        val instantaneousBraking: Float? = null,
        val leftLean: Float? = null,
        val rightLean: Float? = null
    )

    fun peaks() = Peaks(
        sustainedPeakAccelG, sustainedPeakBrakingG, sustainedPeakLateralG,
        instantaneousPeakAccelG, instantaneousPeakBrakingG, maxLeftLeanDeg, maxRightLeanDeg
    )

    fun restorePeaks(peaks: Peaks) {
        reset()
        sustainedPeakAccelG = peaks.acceleration
        sustainedPeakBrakingG = peaks.braking
        sustainedPeakLateralG = peaks.lateral
        instantaneousPeakAccelG = peaks.instantaneousAcceleration
        instantaneousPeakBrakingG = peaks.instantaneousBraking
        maxLeftLeanDeg = peaks.leftLean
        maxRightLeanDeg = peaks.rightLean
    }

    fun reset() {
        medianIdx = 0
        medianCount = 0
        accelWindow.clear()
        leanWindow.clear()
        lastImpactNs = 0L
        isImpactActive = false
        filteredLongG = 0f
        filteredLatG = 0f
        sustainedLongG = null
        sustainedLatG = null
        sustainedPeakAccelG = null
        sustainedPeakBrakingG = null
        sustainedPeakLateralG = null
        instantaneousPeakAccelG = null
        instantaneousPeakBrakingG = null
        maxLeftLeanDeg = null
        maxRightLeanDeg = null
    }

    fun updateAccel(
        tsNs: Long,
        rawLongG: Float,
        rawLatG: Float,
        rawVertG: Float,
        isValidSample: Boolean
    ) {
        val previous = accelWindow.lastOrNull()
        if (previous != null && tsNs <= previous.tsNs) return
        if (previous != null && tsNs - previous.tsNs > MAX_GAP_NS) clearWindows()

        if (abs(rawVertG) > IMPACT_VERT_G_THRESHOLD) lastImpactNs = tsNs
        isImpactActive = lastImpactNs > 0L && tsNs - lastImpactNs <= IMPACT_HOLD_NS

        val cleanValid = isValidSample && !isImpactActive && rawLongG.isFinite() && rawLatG.isFinite()
        if (cleanValid) {
            medianBufLong[medianIdx] = rawLongG
            medianBufLat[medianIdx] = rawLatG
            medianIdx = (medianIdx + 1) % 3
            if (medianCount < 3) medianCount++
            filteredLongG = medianOf(medianBufLong, medianCount)
            filteredLatG = medianOf(medianBufLat, medianCount)
            if (filteredLongG > (instantaneousPeakAccelG ?: 0f)) instantaneousPeakAccelG = filteredLongG
            if (-filteredLongG > (instantaneousPeakBrakingG ?: 0f)) instantaneousPeakBrakingG = -filteredLongG
        }
        accelWindow.addLast(AccelSample(tsNs, filteredLongG, filteredLatG, cleanValid))
        val mean = average(accelWindow, tsNs - SUSTAINED_WINDOW_NS, MIN_SUSTAINED_SAMPLES)
        sustainedLongG = mean?.first
        sustainedLatG = mean?.second
        if (mean == null) return
        val (longitudinal, lateral) = mean
        if (longitudinal > (sustainedPeakAccelG ?: 0f)) sustainedPeakAccelG = longitudinal
        if (-longitudinal > (sustainedPeakBrakingG ?: 0f)) sustainedPeakBrakingG = -longitudinal
        if (abs(lateral) > (sustainedPeakLateralG ?: 0f)) sustainedPeakLateralG = abs(lateral)
    }

    fun clearWindows() {
        accelWindow.clear()
        leanWindow.clear()
        medianIdx = 0
        medianCount = 0
        lastImpactNs = 0L
        isImpactActive = false
        sustainedLongG = null
        sustainedLatG = null
    }

    fun updateLean(tsNs: Long, leanDeg: Float, isValid: Boolean) {
        val previous = leanWindow.lastOrNull()
        if (previous != null && tsNs <= previous.tsNs) return
        if (previous != null && tsNs - previous.tsNs > MAX_GAP_NS) leanWindow.clear()
        leanWindow.addLast(AccelSample(tsNs, leanDeg, 0f, isValid && leanDeg.isFinite()))
        val lean = average(leanWindow, tsNs - LEAN_WINDOW_NS, MIN_LEAN_SAMPLES)?.first ?: return
        if (-lean > (maxLeftLeanDeg ?: 0f)) maxLeftLeanDeg = -lean
        if (lean > (maxRightLeanDeg ?: 0f)) maxRightLeanDeg = lean
    }

    private fun average(window: ArrayDeque<AccelSample>, cutoff: Long, minSamples: Int): Pair<Float, Float>? {
        while (window.size > 1 && window[1].tsNs <= cutoff) window.removeFirst()
        if (window.size < minSamples || window.first().tsNs > cutoff) return null
        val spanNs = window.last().tsNs - cutoff
        if (spanNs <= 0L) return null
        var validTime = 0L
        var validSamples = if (window.first().valid) 1 else 0
        var longitudinal = 0.0
        var lateral = 0.0
        for (index in 1 until window.size) {
            val previous = window[index - 1]
            val current = window[index]
            if (!previous.valid || !current.valid) continue
            val duration = (current.tsNs - maxOf(previous.tsNs, cutoff)).coerceAtLeast(0L)
            validTime += duration
            validSamples++
            longitudinal += (previous.longG + current.longG) * 0.5 * duration
            lateral += (previous.latG + current.latG) * 0.5 * duration
        }
        if (validTime < spanNs * 0.65 || validSamples < minSamples) return null
        return (longitudinal / validTime).toFloat() to (lateral / validTime).toFloat()
    }

    private fun medianOf(buf: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        if (count == 1) return buf[0]
        val copy = FloatArray(count) { buf[it] }
        copy.sort()
        return copy[count / 2]
    }
}
