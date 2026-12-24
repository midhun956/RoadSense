package com.roadsense.app.core.road

import com.roadsense.app.core.math.FloatRingBuffer
import com.roadsense.app.core.math.HighPassFilter
import com.roadsense.app.core.math.LowPassFilter
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.RoadEventType
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.hardware.sensor.SensorSample
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure-Kotlin road impact & surface quality signal processor.
 *
 * - 1.0–11.5 Hz band-pass vertical acceleration preserves bumps/breakers while rejecting aliased engine buzz.
 * - Avoids double-subtracting broadband 3D idle vibration RMS; adapts to actual in-band noise floor.
 * - Clamps isolated transient jerks in surface RMS and requires sustained roughness before marking ROUGH.
 * - Tracks real pulse width above half-trigger threshold to distinguish bumps from speed breakers.
 * - Uses speed- and vehicle-type-scaled thresholds and wheelbase-aware cooldowns.
 * - Strictly distinguishes missing speed from actual zero speed so 0 km/h handling never triggers events.
 */
internal class RoadImpactProcessor {

    companion object {
        const val GRAVITY = 9.80665f
        const val RMS_WINDOW_NS = 1_000_000_000L
        const val MIN_WINDOWS_FOR_COMFORT = 10
        const val IMPACT_CAPTURE_NS = 280_000_000L
        const val MIN_EVENT_COOLDOWN_NS = 750_000_000L
        const val MAX_EVENT_COOLDOWN_NS = 1_100_000_000L
        const val MIN_EVENT_SPEED_MS = 1.5f // 5.4 km/h
        const val MAX_STALE_GRACE_MS = 5_000L
        const val MAX_FALLBACK_SPEED_ACC_M = 25f
        private const val SURFACE_CLAMP_G = 0.75f
        private const val SEVERE_ROUGH_MULT = 1.35f
    }

    data class ProcessOutput(
        val event: DetectedRoadEvent? = null,
        val summaryUpdated: Boolean = false,
        val summary: RoadIntelligenceSummary
    )

    private var calibration = MountingCalibration()
    private var qDevToVeh = Quaternion.IDENTITY
    private var recordingCalibration: MountingCalibration? = null
    private var recordingSinceNs = 0L

    private val highPassVert = HighPassFilter(cutoffHz = 1.0f)
    private val lowPassVert = LowPassFilter(cutoffHz = 11.5f)
    private val highPassLong = HighPassFilter(cutoffHz = 0.8f)
    private val lowPassLong = LowPassFilter(cutoffHz = 3.0f)

    private val impactWaveform = FloatRingBuffer(36)

    private var lastTsNs = 0L
    private var windowStartNs = 0L
    private var windowSumSq = 0.0
    private var surfaceWindowSumSq = 0.0
    private var windowSampleCount = 0
    private var consecutiveRoughWindows = 0

    private var inBandNoiseRmsG = 0.04f
    private var lastValidMovingSpeedMs = 0f
    private var lastValidMovingSpeedNs = 0L
    private var runningPosPulseSec = 0f
    private var runningNegPulseSec = 0f

    private var capturingImpact = false
    private var impactStartNs = 0L
    private var impactPosPeak = 0f
    private var impactNegPeak = 0f
    private var impactPosPulseSec = 0f
    private var impactNegPulseSec = 0f
    private var impactTriggerThreshG = 0.43f
    private var impactSpeedScale = 1.0f
    private var impactSpeedMs = 0f
    private var impactIsSpeedEstimated = false
    private var lastEventNs = 0L
    private var lastCooldownNs = MIN_EVENT_COOLDOWN_NS

    private var totalWindows = 0
    private var comfortSum = 0.0
    var summary = RoadIntelligenceSummary()
        private set

    fun updateCalibration(cal: MountingCalibration) {
        calibration = cal
        qDevToVeh = Quaternion(cal.qx, cal.qy, cal.qz, cal.qw).normalized()
    }

    fun start(policy: MountingCalibration, startNs: Long) {
        recordingCalibration = policy
        calibration = policy
        qDevToVeh = Quaternion(policy.qx, policy.qy, policy.qz, policy.qw).normalized()
        recordingSinceNs = startNs
    }

    fun stop() {
        recordingCalibration = null
        resetFilters()
        windowStartNs = 0L
        windowSumSq = 0.0
        surfaceWindowSumSq = 0.0
        windowSampleCount = 0
        consecutiveRoughWindows = 0
        lastValidMovingSpeedMs = 0f
        lastValidMovingSpeedNs = 0L
        runningPosPulseSec = 0f
        runningNegPulseSec = 0f
        capturingImpact = false
    }

    fun resetSession() {
        resetFilters()
        windowStartNs = 0L
        windowSumSq = 0.0
        surfaceWindowSumSq = 0.0
        windowSampleCount = 0
        consecutiveRoughWindows = 0
        totalWindows = 0
        comfortSum = 0.0
        inBandNoiseRmsG = 0.04f
        lastValidMovingSpeedMs = 0f
        lastValidMovingSpeedNs = 0L
        runningPosPulseSec = 0f
        runningNegPulseSec = 0f
        lastEventNs = 0L
        lastCooldownNs = MIN_EVENT_COOLDOWN_NS
        capturingImpact = false
        impactWaveform.clear()
        summary = RoadIntelligenceSummary()
    }

    fun restoreSession(sum: Double?, windows: Int?, potholes: Int?, bumps: Int?) {
        resetSession()
        comfortSum = sum ?: 0.0
        totalWindows = windows ?: 0
        summary = RoadIntelligenceSummary(
            comfortScore = if (totalWindows >= MIN_WINDOWS_FOR_COMFORT) (comfortSum / totalWindows).toInt() else null,
            comfortSum = comfortSum,
            validWindowCount = totalWindows,
            potholeCount = potholes ?: 0,
            bumpCount = bumps ?: 0
        )
    }

    fun processSample(
        sample: SensorSample,
        gnss: GnssState,
        isMountStable: Boolean,
        nowWallMs: Long,
        positionInterpolator: (Long, Double, Double, Float) -> Triple<Double, Double, Float>
    ): ProcessOutput {
        val recCal = recordingCalibration ?: return ProcessOutput(summary = summary)
        val sameMountPolicy = calibration.isFixedMount && calibration.isCalibrated &&
            calibration.mountType == recCal.mountType && calibration.vehicleType == recCal.vehicleType
        if (!sameMountPolicy || sample.timestampNs < recordingSinceNs) {
            return ProcessOutput(summary = summary)
        }
        if (!isMountStable) {
            capturingImpact = false
            runningPosPulseSec = 0f
            runningNegPulseSec = 0f
            return ProcessOutput(summary = summary)
        }
        val rawDt = if (lastTsNs > 0L) (sample.timestampNs - lastTsNs) / 1_000_000_000f else 0.02f
        if (lastTsNs > 0L && sample.timestampNs <= lastTsNs) return ProcessOutput(summary = summary)
        if (rawDt > 0.5f) {
            resetFilters()
            capturingImpact = false
            runningPosPulseSec = 0f
            runningNegPulseSec = 0f
            windowStartNs = 0L
            windowSumSq = 0.0
            surfaceWindowSumSq = 0.0
            windowSampleCount = 0
            consecutiveRoughWindows = 0
            lastTsNs = sample.timestampNs
            return ProcessOutput(summary = summary)
        }
        lastTsNs = sample.timestampNs
        val dt = rawDt.coerceIn(0.002f, 0.2f)

        val movingInfo = resolveMovingSpeed(gnss, sample.timestampNs)
        if (movingInfo == null) {
            capturingImpact = false
            runningPosPulseSec = 0f
            runningNegPulseSec = 0f
            return ProcessOutput(summary = summary)
        }
        val (movingSpeedMs, isSpeedEstimated) = movingInfo

        val dev = Vec3(sample.x, sample.y, sample.z)
        val veh = qDevToVeh.rotate(dev)
        val hpVert = highPassVert.update(veh.z, dt)
        val bpVertMs2 = lowPassVert.update(hpVert, dt)
        val vertG = bpVertMs2 / GRAVITY
        val dynLongG = lowPassLong.update(highPassLong.update(veh.y / GRAVITY, dt), dt)

        impactWaveform.push(vertG)

        val idleLeakG = (calibration.idleVibrationRms / GRAVITY * 0.25f).coerceIn(0f, 0.05f)
        val dynLongMarginG = (abs(dynLongG) * 0.12f).coerceIn(0f, 0.07f)
        val effectiveBaselineG = idleLeakG + dynLongMarginG
        val excessVertG = (abs(vertG) - effectiveBaselineG).coerceAtLeast(0f)

        val isTwoWheeler = calibration.vehicleType == VehicleType.TWO_WHEELER
        val scale = speedScale(movingSpeedMs)
        val baseBumpThreshG = (if (isTwoWheeler) 0.43f else 0.34f) * scale
        val noiseCapG = if (isTwoWheeler) 0.68f else 0.52f
        val noiseAdaptiveG = (inBandNoiseRmsG * 2.1f).coerceAtMost(noiseCapG)
        val triggerThreshG = maxOf(baseBumpThreshG, noiseAdaptiveG)

        // Track continuous pulse duration including the pre-trigger leading edge.
        val halfTrigger = triggerThreshG * 0.5f
        if (vertG > 0f && excessVertG >= halfTrigger) {
            runningPosPulseSec += dt
            runningNegPulseSec = 0f
        } else if (vertG < 0f && excessVertG >= halfTrigger) {
            runningNegPulseSec += dt
            runningPosPulseSec = 0f
        } else {
            runningPosPulseSec = 0f
            runningNegPulseSec = 0f
        }

        val cooldownElapsed = lastEventNs == 0L || (sample.timestampNs - lastEventNs) > lastCooldownNs
        var emitted: DetectedRoadEvent? = null
        var updated = false

        if (!capturingImpact && excessVertG >= triggerThreshG && cooldownElapsed) {
            capturingImpact = true
            impactStartNs = sample.timestampNs
            impactPosPeak = if (vertG > 0f) excessVertG else 0f
            impactNegPeak = if (vertG < 0f) excessVertG else 0f
            impactPosPulseSec = if (vertG > 0f) runningPosPulseSec else 0f
            impactNegPulseSec = if (vertG < 0f) runningNegPulseSec else 0f
            impactTriggerThreshG = triggerThreshG
            impactSpeedScale = scale
            impactSpeedMs = movingSpeedMs
            impactIsSpeedEstimated = isSpeedEstimated
        } else if (capturingImpact) {
            val activeHalfThresh = impactTriggerThreshG * 0.5f
            if (vertG > 0f) {
                if (excessVertG > impactPosPeak) impactPosPeak = excessVertG
                if (excessVertG >= activeHalfThresh) impactPosPulseSec += dt
            } else if (vertG < 0f) {
                if (excessVertG > impactNegPeak) impactNegPeak = excessVertG
                if (excessVertG >= activeHalfThresh) impactNegPulseSec += dt
            }

            if ((sample.timestampNs - impactStartNs) >= IMPACT_CAPTURE_NS) {
                capturingImpact = false
                if (impactSpeedMs >= MIN_EVENT_SPEED_MS) {
                    lastEventNs = sample.timestampNs
                    lastCooldownNs = computeCooldownNs(impactSpeedMs, isTwoWheeler)
                    val posPulseMs = (impactPosPulseSec * 1000f).toInt()
                    val peakMax = maxOf(impactPosPeak, impactNegPeak)
                    val eventType = classifyImpactWaveform(
                        posPeakG = impactPosPeak,
                        negPeakG = impactNegPeak,
                        durationMs = posPulseMs,
                        isTwoWheeler = isTwoWheeler,
                        speedScaleFactor = impactSpeedScale
                    )
                    val (evLat, evLon, evConf) = positionInterpolator(
                        impactStartNs, gnss.latitude, gnss.longitude, gnss.accuracyM
                    )
                    val finalConf = if (impactIsSpeedEstimated) (evConf * 0.85f) else evConf
                    val severity = (peakMax / 1.4f).coerceIn(0.15f, 1.0f)

                    emitted = DetectedRoadEvent(
                        timestampMs = nowWallMs,
                        lat = evLat,
                        lon = evLon,
                        speedMs = impactSpeedMs,
                        eventType = eventType,
                        severity = severity,
                        confidence = finalConf,
                        peakVerticalG = peakMax,
                        waveform = impactWaveform.toArray()
                    )
                    summary = summary.copy(
                        potholeCount = summary.potholeCount + if (eventType == RoadEventType.POTHOLE) 1 else 0,
                        bumpCount = summary.bumpCount + if (eventType == RoadEventType.BUMP || eventType == RoadEventType.SPEED_BREAKER) 1 else 0,
                        recentEvents = (summary.recentEvents + emitted).takeLast(50)
                    )
                    updated = true
                }
            }
        }

        if (windowStartNs == 0L) windowStartNs = sample.timestampNs
        windowSumSq += (vertG * vertG).toDouble()
        val clampedVertG = vertG.coerceIn(-SURFACE_CLAMP_G, SURFACE_CLAMP_G)
        surfaceWindowSumSq += (clampedVertG * clampedVertG).toDouble()
        windowSampleCount++

        if ((sample.timestampNs - windowStartNs) >= RMS_WINDOW_NS && windowSampleCount >= 10) {
            val rawRmsG = sqrt(windowSumSq / windowSampleCount).toFloat()
            val rmsG = (rawRmsG - idleLeakG).coerceAtLeast(0f)
            val rawSurfaceRmsG = sqrt(surfaceWindowSumSq / windowSampleCount).toFloat()
            val surfaceRmsG = (rawSurfaceRmsG - idleLeakG).coerceAtLeast(0f)
            inBandNoiseRmsG = if (capturingImpact) inBandNoiseRmsG else (inBandNoiseRmsG * 0.75f + rmsG.coerceAtMost(0.35f) * 0.25f)

            windowStartNs = sample.timestampNs
            windowSumSq = 0.0
            surfaceWindowSumSq = 0.0
            windowSampleCount = 0

            // Gentle speed allowance so high-RPM chassis/engine vibration at 50-60 km/h
            // doesn't paint smooth tarmac yellow.
            val surfaceScale = 1.0f + ((movingSpeedMs - 6.9f) / 13.1f).coerceIn(0f, 1f) * 0.20f
            val smoothLimit = (if (isTwoWheeler) 0.12f else 0.09f) * surfaceScale
            val moderateLimit = (if (isTwoWheeler) 0.20f else 0.155f) * surfaceScale

            val surface = when {
                surfaceRmsG < smoothLimit -> {
                    consecutiveRoughWindows = 0
                    RoadSurfaceQuality.SMOOTH
                }
                surfaceRmsG < moderateLimit -> {
                    consecutiveRoughWindows = 0
                    RoadSurfaceQuality.MODERATE
                }
                else -> {
                    consecutiveRoughWindows++
                    // Require sustained roughness (2 consecutive windows) or a severe window
                    // so a single small jerk doesn't paint the segment red.
                    if (consecutiveRoughWindows >= 2 || surfaceRmsG >= moderateLimit * SEVERE_ROUGH_MULT) {
                        RoadSurfaceQuality.ROUGH
                    } else {
                        RoadSurfaceQuality.MODERATE
                    }
                }
            }
            val windowComfort = (100.0 - surfaceRmsG * 145.0).coerceIn(15.0, 100.0)
            totalWindows++
            comfortSum += windowComfort

            val hasEnoughCoverage = totalWindows >= MIN_WINDOWS_FOR_COMFORT
            val avgComfort = if (hasEnoughCoverage) {
                (comfortSum / totalWindows).toInt().coerceIn(0, 100)
            } else null

            summary = summary.copy(
                currentSurface = surface,
                comfortScore = avgComfort,
                comfortAvailability = if (hasEnoughCoverage) AvailabilityState.ESTIMATED else AvailabilityState.INSUFFICIENT_DATA,
                comfortSum = comfortSum,
                validWindowCount = totalWindows
            )
            updated = true
        }

        return ProcessOutput(event = emitted, summaryUpdated = updated, summary = summary)
    }

    fun classifyImpactWaveform(
        posPeakG: Float,
        negPeakG: Float,
        durationMs: Int,
        isTwoWheeler: Boolean,
        speedScaleFactor: Float = 1.0f
    ): RoadEventType {
        val potholeThreshG = (if (isTwoWheeler) 0.62f else 0.49f) * speedScaleFactor
        val breakerThreshG = (if (isTwoWheeler) 0.45f else 0.36f) * speedScaleFactor
        val bumpThreshG = (if (isTwoWheeler) 0.32f else 0.25f) * speedScaleFactor
        return when {
            negPeakG >= potholeThreshG && negPeakG >= posPeakG * 1.05f -> RoadEventType.POTHOLE
            posPeakG >= breakerThreshG && durationMs >= 90 -> RoadEventType.SPEED_BREAKER
            posPeakG >= bumpThreshG || negPeakG >= bumpThreshG -> RoadEventType.BUMP
            else -> RoadEventType.UNKNOWN_IMPACT
        }
    }

    private fun resetFilters() {
        highPassVert.reset()
        lowPassVert.reset()
        highPassLong.reset()
        lowPassLong.reset()
        lastTsNs = 0L
    }

    private fun speedScale(speedMs: Float): Float = when {
        speedMs < 5.0f -> 0.88f
        speedMs <= 12.0f -> 0.88f + ((speedMs - 5.0f) / 7.0f) * 0.16f
        speedMs <= 22.0f -> 1.04f + ((speedMs - 12.0f) / 10.0f) * 0.21f
        else -> 1.25f
    }

    private fun resolveMovingSpeed(gnss: GnssState, sampleTsNs: Long): Pair<Float, Boolean>? {
        if (!gnss.hasPosition || gnss.freshness == GnssFreshness.UNAVAILABLE || gnss.freshness == GnssFreshness.LOST) {
            return null
        }
        if (gnss.freshness == GnssFreshness.STALE) {
            val staleAgeMs = (sampleTsNs - lastValidMovingSpeedNs) / 1_000_000L
            return if (lastValidMovingSpeedNs > 0L && staleAgeMs in 0L..MAX_STALE_GRACE_MS &&
                gnss.sampleAgeMs <= MAX_STALE_GRACE_MS && lastValidMovingSpeedMs >= MIN_EVENT_SPEED_MS
            ) {
                lastValidMovingSpeedMs to true
            } else null
        }
        if (gnss.hasSpeed) {
            val v = gnss.speedMs.takeIf { it.isFinite() && it >= MIN_EVENT_SPEED_MS } ?: return null
            lastValidMovingSpeedMs = v
            lastValidMovingSpeedNs = sampleTsNs
            return v to false
        }
        val est = gnss.estimatedSpeedMs?.takeIf {
            it.isFinite() && it >= MIN_EVENT_SPEED_MS && gnss.accuracyM < MAX_FALLBACK_SPEED_ACC_M
        } ?: return null
        lastValidMovingSpeedMs = est
        lastValidMovingSpeedNs = sampleTsNs
        return est to true
    }

    private fun computeCooldownNs(speedMs: Float, isTwoWheeler: Boolean): Long {
        val wheelbaseM = if (isTwoWheeler) 1.3f else 2.6f
        val wheelPassNs = ((wheelbaseM / speedMs.coerceAtLeast(MIN_EVENT_SPEED_MS)) * 1_000_000_000f)
            .toLong()
            .coerceIn(220_000_000L, 650_000_000L)
        return maxOf(MIN_EVENT_COOLDOWN_NS, wheelPassNs + 250_000_000L).coerceAtMost(MAX_EVENT_COOLDOWN_NS)
    }
}
