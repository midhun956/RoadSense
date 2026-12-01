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
        private const val IMPACT_HOLD_NS = 220_000_000L
        private const val IMPACT_VERT_G_THRESHOLD = 0.65f
        private const val MIN_SUSTAINED_SAMPLES = 8
        private const val MIN_LEAN_SAMPLES = 5
    }

    private data class AccelSample(
        val tsNs: Long,
        val longG: Float,
        val latG: Float,
        val valid: Boolean
    )

    private data class LeanSample(
        val tsNs: Long,
        val leanDeg: Float
    )

    private val medianBufLong = FloatArray(5)
    private val medianBufLat = FloatArray(5)
    private var medianIdx = 0
    private var medianCount = 0

    private val accelWindow = ArrayDeque<AccelSample>(64)
    private val leanWindow = ArrayDeque<LeanSample>(32)

    private var lastImpactNs = 0L

    var isImpactActive: Boolean = false
        private set
    var filteredLongG: Float = 0f
        private set
    var filteredLatG: Float = 0f
        private set
    var sustainedLongG: Float = 0f
        private set
    var sustainedLatG: Float = 0f
        private set

    var sustainedPeakAccelG: Float = 0f
        private set
    var sustainedPeakBrakingG: Float = 0f
        private set
    var sustainedPeakLateralG: Float = 0f
        private set
    var instantaneousPeakAccelG: Float = 0f
        private set
    var instantaneousPeakBrakingG: Float = 0f
        private set

    var maxLeftLeanDeg: Float = 0f
        private set
    var maxRightLeanDeg: Float = 0f
        private set

    fun reset() {
        medianIdx = 0
        medianCount = 0
        accelWindow.clear()
        leanWindow.clear()
        lastImpactNs = 0L
        isImpactActive = false
        filteredLongG = 0f
        filteredLatG = 0f
        sustainedLongG = 0f
        sustainedLatG = 0f
        sustainedPeakAccelG = 0f
        sustainedPeakBrakingG = 0f
        sustainedPeakLateralG = 0f
        instantaneousPeakAccelG = 0f
        instantaneousPeakBrakingG = 0f
        maxLeftLeanDeg = 0f
        maxRightLeanDeg = 0f
    }

    fun updateAccel(
        tsNs: Long,
        rawLongG: Float,
        rawLatG: Float,
        rawVertG: Float,
        isValidSample: Boolean
    ) {
        if (abs(rawVertG) > IMPACT_VERT_G_THRESHOLD) {
            lastImpactNs = tsNs
        }
        isImpactActive = lastImpactNs > 0L && (tsNs - lastImpactNs) <= IMPACT_HOLD_NS

        // 5-sample median outlier guard
        medianBufLong[medianIdx] = rawLongG
        medianBufLat[medianIdx] = rawLatG
        medianIdx = (medianIdx + 1) % 5
        if (medianCount < 5) medianCount++

        filteredLongG = medianOf(medianBufLong, medianCount)
        filteredLatG = medianOf(medianBufLat, medianCount)

        val cleanValid = isValidSample && !isImpactActive
        if (cleanValid) {
            if (filteredLongG > instantaneousPeakAccelG) instantaneousPeakAccelG = filteredLongG
            if (-filteredLongG > instantaneousPeakBrakingG) instantaneousPeakBrakingG = -filteredLongG
        }

        accelWindow.addLast(AccelSample(tsNs, filteredLongG, filteredLatG, cleanValid))
        while (accelWindow.size > 1 && (tsNs - accelWindow.first().tsNs) > SUSTAINED_WINDOW_NS) {
            accelWindow.removeFirst()
        }

        if (accelWindow.size >= MIN_SUSTAINED_SAMPLES) {
            var validCount = 0
            var sumLong = 0f
            var sumLat = 0f
            for (s in accelWindow) {
                if (s.valid) {
                    validCount++
                    sumLong += s.longG
                    sumLat += s.latG
                }
            }
            val coverage = validCount.toFloat() / accelWindow.size.toFloat()
            if (coverage >= 0.75f && validCount >= MIN_SUSTAINED_SAMPLES) {
                sustainedLongG = sumLong / validCount
                sustainedLatG = sumLat / validCount
                if (sustainedLongG > sustainedPeakAccelG) sustainedPeakAccelG = sustainedLongG
                if (-sustainedLongG > sustainedPeakBrakingG) sustainedPeakBrakingG = -sustainedLongG
                if (abs(sustainedLatG) > sustainedPeakLateralG) sustainedPeakLateralG = abs(sustainedLatG)
            }
        }
    }

    fun updateLean(tsNs: Long, leanDeg: Float, isValid: Boolean) {
        if (!isValid) return
        leanWindow.addLast(LeanSample(tsNs, leanDeg))
        while (leanWindow.size > 1 && (tsNs - leanWindow.first().tsNs) > LEAN_WINDOW_NS) {
            leanWindow.removeFirst()
        }
        if (leanWindow.size >= MIN_LEAN_SAMPLES) {
            var sum = 0f
            for (s in leanWindow) sum += s.leanDeg
            val sustainedLean = sum / leanWindow.size
            if (sustainedLean < 0f && -sustainedLean > maxLeftLeanDeg) {
                maxLeftLeanDeg = -sustainedLean
            }
            if (sustainedLean > 0f && sustainedLean > maxRightLeanDeg) {
                maxRightLeanDeg = sustainedLean
            }
        }
    }

    private fun medianOf(buf: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        if (count == 1) return buf[0]
        val copy = FloatArray(count) { buf[it] }
        copy.sort()
        return copy[count / 2]
    }
}
