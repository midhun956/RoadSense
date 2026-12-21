package com.roadsense.app.service

import com.roadsense.app.hardware.location.CoordinateSpeedFallback

/**
 * Pure-Kotlin ride statistics accumulator synchronized strictly on monotonic GPS timestamps.
 *
 * Guarantees mathematical consistency between distance, moving duration, stopped duration,
 * and average speed without post-hoc clamping:
 * - Every accepted distance segment advances movingDurationMs using the exact monotonic dt.
 * - Missing GNSS speed falls back to validated coordinate displacement rather than freezing moving time.
 * - GPS jumps (> 65 m/s implied) and stationary drift are rejected before accumulating.
 * - Long GPS interruptions (> 15 s) re-anchor cleanly without teleport distance or fake moving time.
 */
class RideStatsAccumulator {

    companion object {
        const val MAX_POSITION_ACCURACY_M = 35f
        const val MAX_SPEED_ACCURACY_FOR_TRUST_MPS = 4.0f
        const val MAX_ACCURACY_FOR_MAX_SPEED_M = 25f
        const val MAX_SEGMENT_GAP_NS = 15_000_000_000L
        const val MAX_PLAUSIBLE_SPEED_MS = 65.0 // 234 km/h
        const val MOVING_SPEED_THRESHOLD_MS = 0.8f // ~2.9 km/h
        const val MAX_CONSECUTIVE_JUMPS = 3
    }

    data class Snapshot(
        val distanceMeters: Double = 0.0,
        val movingDurationMs: Long = 0L,
        val stoppedDurationMs: Long = 0L,
        val maxSpeedKmh: Float = 0f
    ) {
        val avgSpeedKmh: Float
            get() = if (movingDurationMs > 0L) {
                ((distanceMeters / (movingDurationMs / 1000.0)) * 3.6).toFloat()
            } else 0f
    }

    data class UpdateResult(
        val segmentDistanceM: Double,
        val addedMovingMs: Long,
        val addedStoppedMs: Long,
        val isMoving: Boolean,
        val effectiveSpeedMs: Float?,
        val accepted: Boolean,
        val snapshot: Snapshot
    )

    var distanceMeters: Double = 0.0
        private set
    var movingDurationMs: Long = 0L
        private set
    var stoppedDurationMs: Long = 0L
        private set
    var maxSpeedKmh: Float = 0f
        private set

    // Anchor for Haversine displacement (avoids random-walk drift accumulation).
    private var anchorLat = Double.NaN
    private var anchorLon = Double.NaN
    private var anchorAccM = 0f
    private var anchorElapsedNs = 0L

    // Monotonic timestamp of the most recent valid fix (partitions time with zero overlap).
    private var lastTimeElapsedNs = 0L
    private var consecutiveJumps = 0
    private var prevEstimatedSpeedMs: Float? = null

    fun reset(
        distanceMeters: Double = 0.0,
        movingDurationMs: Long = 0L,
        stoppedDurationMs: Long = 0L,
        maxSpeedKmh: Float = 0f
    ) {
        this.distanceMeters = distanceMeters
        this.movingDurationMs = movingDurationMs
        this.stoppedDurationMs = stoppedDurationMs
        this.maxSpeedKmh = maxSpeedKmh
        resetBaseline()
    }

    fun resetBaseline() {
        anchorLat = Double.NaN
        anchorLon = Double.NaN
        anchorAccM = 0f
        anchorElapsedNs = 0L
        lastTimeElapsedNs = 0L
        consecutiveJumps = 0
        prevEstimatedSpeedMs = null
    }

    fun snapshot(): Snapshot = Snapshot(
        distanceMeters = distanceMeters,
        movingDurationMs = movingDurationMs,
        stoppedDurationMs = stoppedDurationMs,
        maxSpeedKmh = maxSpeedKmh
    )

    fun onSample(
        latitude: Double,
        longitude: Double,
        horizontalAccuracyM: Float,
        elapsedRealtimeNanos: Long,
        hasMeasuredSpeed: Boolean,
        measuredSpeedMs: Float,
        speedAccuracyMps: Float?,
        estimatedSpeedMs: Float? = null
    ): UpdateResult {
        if (!latitude.isFinite() || !longitude.isFinite() ||
            latitude !in -90.0..90.0 || longitude !in -180.0..180.0 ||
            !horizontalAccuracyM.isFinite() || horizontalAccuracyM !in 0f..MAX_POSITION_ACCURACY_M ||
            elapsedRealtimeNanos <= 0L
        ) {
            return UpdateResult(0.0, 0L, 0L, false, null, false, snapshot())
        }

        val validMeasuredSpeed = hasMeasuredSpeed &&
            measuredSpeedMs.isFinite() &&
            measuredSpeedMs in 0f..MAX_PLAUSIBLE_SPEED_MS.toFloat() &&
            (speedAccuracyMps == null || (speedAccuracyMps.isFinite() && speedAccuracyMps in 0f..MAX_SPEED_ACCURACY_FOR_TRUST_MPS))

        // First valid fix after start, pause/resume, or recovery: establish baseline only.
        if (lastTimeElapsedNs <= 0L || anchorLat.isNaN()) {
            setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            lastTimeElapsedNs = elapsedRealtimeNanos
            if (validMeasuredSpeed && horizontalAccuracyM < MAX_ACCURACY_FOR_MAX_SPEED_M) {
                maxSpeedKmh = maxOf(maxSpeedKmh, measuredSpeedMs * 3.6f)
            }
            return UpdateResult(
                segmentDistanceM = 0.0,
                addedMovingMs = 0L,
                addedStoppedMs = 0L,
                isMoving = validMeasuredSpeed && measuredSpeedMs >= MOVING_SPEED_THRESHOLD_MS,
                effectiveSpeedMs = if (validMeasuredSpeed) measuredSpeedMs else estimatedSpeedMs,
                accepted = true,
                snapshot = snapshot()
            )
        }

        // Ignore duplicate or out-of-order monotonic timestamps.
        if (elapsedRealtimeNanos <= lastTimeElapsedNs) {
            return UpdateResult(0.0, 0L, 0L, false, null, false, snapshot())
        }

        val dtTimeNs = elapsedRealtimeNanos - lastTimeElapsedNs
        if (dtTimeNs > MAX_SEGMENT_GAP_NS) {
            // GPS outage / background gap: re-anchor without inventing distance or moving time.
            setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            lastTimeElapsedNs = elapsedRealtimeNanos
            consecutiveJumps = 0
            prevEstimatedSpeedMs = null
            if (validMeasuredSpeed && horizontalAccuracyM < MAX_ACCURACY_FOR_MAX_SPEED_M) {
                maxSpeedKmh = maxOf(maxSpeedKmh, measuredSpeedMs * 3.6f)
            }
            return UpdateResult(0.0, 0L, 0L, false, if (validMeasuredSpeed) measuredSpeedMs else null, false, snapshot())
        }

        val dtTimeMs = dtTimeNs / 1_000_000L
        val dtTimeSec = (dtTimeNs / 1_000_000_000.0).coerceAtLeast(0.001)
        val dtAnchorSec = ((elapsedRealtimeNanos - anchorElapsedNs) / 1_000_000_000.0).coerceAtLeast(0.001)
        val distM = CoordinateSpeedFallback.haversineMeters(anchorLat, anchorLon, latitude, longitude)
        val impliedStepSpeedMs = distM / dtTimeSec
        val impliedAnchorSpeedMs = distM / dtAnchorSec

        // Reject implausible GPS jumps using the actual interval since the last valid fix,
        // so a sudden jump after being stationary is never disguised by a long stationary anchor age.
        if (impliedStepSpeedMs > MAX_PLAUSIBLE_SPEED_MS || (dtTimeSec < 4.0 && distM > 250.0)) {
            consecutiveJumps++
            if (consecutiveJumps >= MAX_CONSECUTIVE_JUMPS) {
                // Consistent new position after jump burst: re-anchor cleanly.
                setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
                lastTimeElapsedNs = elapsedRealtimeNanos
                consecutiveJumps = 0
                prevEstimatedSpeedMs = null
            }
            return UpdateResult(0.0, 0L, 0L, false, null, false, snapshot())
        }
        consecutiveJumps = 0

        val measuredMoving = validMeasuredSpeed && measuredSpeedMs >= maxOf(MOVING_SPEED_THRESHOLD_MS, speedAccuracyMps ?: 0f)
        val measuredStationary = validMeasuredSpeed && measuredSpeedMs < 0.5f

        val noiseFloorM = when {
            measuredMoving -> 1.0
            measuredStationary -> maxOf(8.0, (anchorAccM + horizontalAccuracyM) * 1.2)
            else -> maxOf(3.0, (anchorAccM + horizontalAccuracyM) * 0.55)
        }

        val segDistM: Double
        val isMoving: Boolean
        val effectiveSpeedMs: Float?

        if (measuredStationary && distM < noiseFloorM) {
            // Confirmed stationary with harmless GPS drift.
            segDistM = 0.0
            isMoving = false
            effectiveSpeedMs = measuredSpeedMs
            if (horizontalAccuracyM < anchorAccM * 0.7f) {
                setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            }
        } else if (distM >= noiseFloorM) {
            // Valid displacement above noise floor.
            segDistM = distM
            distanceMeters += distM
            isMoving = true
            effectiveSpeedMs = when {
                validMeasuredSpeed -> measuredSpeedMs
                estimatedSpeedMs != null && estimatedSpeedMs.isFinite() && estimatedSpeedMs >= 0f -> estimatedSpeedMs
                else -> impliedAnchorSpeedMs.toFloat()
            }
            setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
        } else {
            // Small displacement below noise floor.
            val fallbackMoving = !validMeasuredSpeed &&
                estimatedSpeedMs != null && estimatedSpeedMs.isFinite() && estimatedSpeedMs >= MOVING_SPEED_THRESHOLD_MS
            isMoving = measuredMoving || fallbackMoving
            segDistM = 0.0
            effectiveSpeedMs = when {
                validMeasuredSpeed -> measuredSpeedMs
                estimatedSpeedMs != null && estimatedSpeedMs.isFinite() && estimatedSpeedMs >= 0f -> estimatedSpeedMs
                else -> null
            }
            if (!isMoving && horizontalAccuracyM < anchorAccM * 0.7f) {
                setAnchor(latitude, longitude, horizontalAccuracyM, elapsedRealtimeNanos)
            }
        }

        // Partition monotonic dt exactly between moving and stopped duration.
        val addedMovingMs = if (isMoving) dtTimeMs else 0L
        val addedStoppedMs = if (!isMoving) dtTimeMs else 0L
        movingDurationMs += addedMovingMs
        stoppedDurationMs += addedStoppedMs
        lastTimeElapsedNs = elapsedRealtimeNanos

        // Update max speed from measured speed, or from corroborated coordinate speed when moving.
        if (validMeasuredSpeed && horizontalAccuracyM < MAX_ACCURACY_FOR_MAX_SPEED_M) {
            maxSpeedKmh = maxOf(maxSpeedKmh, measuredSpeedMs * 3.6f)
        } else if (isMoving && segDistM > 0.0 && horizontalAccuracyM < 18f && dtAnchorSec >= 0.8) {
            val coordSpeed = effectiveSpeedMs?.takeIf { it.isFinite() && it in 0.8f..MAX_PLAUSIBLE_SPEED_MS.toFloat() }
            if (coordSpeed != null) {
                val prev = prevEstimatedSpeedMs
                // Require rough consistency across consecutive steps to avoid single-fix max-speed spikes.
                if (prev != null && kotlin.math.abs(coordSpeed - prev) <= 6.0f) {
                    maxSpeedKmh = maxOf(maxSpeedKmh, coordSpeed * 3.6f)
                }
                prevEstimatedSpeedMs = coordSpeed
            }
        }

        return UpdateResult(
            segmentDistanceM = segDistM,
            addedMovingMs = addedMovingMs,
            addedStoppedMs = addedStoppedMs,
            isMoving = isMoving,
            effectiveSpeedMs = effectiveSpeedMs,
            accepted = true,
            snapshot = snapshot()
        )
    }

    private fun setAnchor(lat: Double, lon: Double, accM: Float, elapsedNs: Long) {
        anchorLat = lat
        anchorLon = lon
        anchorAccM = accM
        anchorElapsedNs = elapsedNs
    }
}
