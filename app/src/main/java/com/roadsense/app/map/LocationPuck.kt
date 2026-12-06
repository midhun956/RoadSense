package com.roadsense.app.map

import com.roadsense.app.core.navigation.RouteGeometry
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

internal data class PuckFix(
    val lat: Double, val lon: Double, val available: Boolean, val stale: Boolean,
    val course: Float?, val speedKmh: Float?, val accuracy: Float, val speedErrorKmh: Float?,
    val timeMs: Long, val replay: Boolean
)

internal enum class PuckShape { DOT, ARROW, LAST_KNOWN }

internal data class PuckPose(
    val lat: Double, val lon: Double, val bearing: Float, val accuracy: Float, val shape: PuckShape
) {
    fun approach(target: PuckPose, seconds: Double): PuckPose {
        val turn = Math.IEEEremainder((target.bearing - bearing).toDouble(), 360.0)
        val distance = RouteGeometry.haversineMeters(lat, lon, target.lat, target.lon)
        if (distance >= 150 || (distance < 0.08 && abs(turn) < 0.3) ||
            shape == PuckShape.LAST_KNOWN || target.shape == PuckShape.LAST_KNOWN) return target
        val blend = 1.0 - exp(-13.0 * seconds)
        val longitude = lon + Math.IEEEremainder(target.lon - lon, 360.0) * blend
        return target.copy(
            lat = lat + (target.lat - lat) * blend,
            lon = ((longitude + 540.0) % 360.0) - 180.0,
            bearing = if (shape != PuckShape.ARROW && target.shape == PuckShape.ARROW) target.bearing
                else ((bearing + turn * blend + 360.0) % 360.0).toFloat()
        )
    }
}

/** Uses measured speed first. With no reliable speed, motion must exceed the uncertainty of the fixes. */
internal class LocationPuckTracker {
    private var previous: PuckPose? = null
    private var motionAnchor: PuckFix? = null
    private var moving = false
    private var lastMovementMs = 0L
    private var lastCourse: Float? = null

    fun update(fix: PuckFix): PuckPose? {
        val old = previous
        if (!fix.available || fix.lat !in -90.0..90.0 || fix.lon !in -180.0..180.0) {
            previous = null
            motionAnchor = null
            moving = false
            lastCourse = null
            return null
        }
        val accuracy = fix.accuracy.takeIf { it.isFinite() && it >= 0f } ?: 0f
        val distance = old?.let { RouteGeometry.haversineMeters(it.lat, it.lon, fix.lat, fix.lon) } ?: 0.0
        val displaced = old != null && distance > maxOf(4.0, accuracy.toDouble(), old.accuracy.toDouble())
        val anchor = motionAnchor
        val travel = anchor?.let { RouteGeometry.haversineMeters(it.lat, it.lon, fix.lat, fix.lon) } ?: 0.0
        val beyondNoise = anchor != null && travel > maxOf(4f, accuracy, anchor.accuracy)
        val elapsed = if (anchor == null) 0.0 else (fix.timeMs - anchor.timeMs) / 1000.0
        val travelled = beyondNoise && elapsed > 0 && travel / elapsed in 0.5..100.0
        val speed = fix.speedKmh?.takeIf { it.isFinite() && it >= 0f &&
            (fix.speedErrorKmh ?: 0f) <= maxOf(3.6f, it * 0.7f) }
        val freshPair = old != null && old.shape != PuckShape.LAST_KNOWN && !fix.stale
        if (!freshPair) lastCourse = null
        moving = when {
            fix.stale -> false
            speed != null -> speed >= (if (moving) 1.8f else 3.6f)
            freshPair && travelled -> true
            else -> moving && fix.timeMs - lastMovementMs in 0L..1500L
        }
        if (moving && (speed != null || travelled)) lastMovementMs = fix.timeMs
        if (!moving) lastCourse = null
        val course = fix.course?.takeIf { it.isFinite() } ?: if (freshPair && travelled) {
            val from = Math.toRadians(anchor.lat)
            val to = Math.toRadians(fix.lat)
            val delta = Math.toRadians(fix.lon - anchor.lon)
            Math.toDegrees(atan2(sin(delta) * cos(to), cos(from) * sin(to) - sin(from) * cos(to) * cos(delta))).toFloat()
        } else null
        if (!freshPair || beyondNoise || anchor == null || speed == 0f) motionAnchor = fix
        if (moving && course != null) lastCourse = ((course % 360f) + 360f) % 360f
        val shape = when {
            fix.stale -> PuckShape.LAST_KNOWN
            moving && lastCourse != null -> PuckShape.ARROW
            else -> PuckShape.DOT
        }
        val keepPosition = old != null && !fix.replay && (fix.stale ||
            (freshPair && !moving && !displaced && !(accuracy > 0 && accuracy < old.accuracy * 0.5)))
        return PuckPose(
            if (keepPosition) old.lat else fix.lat,
            if (keepPosition) old.lon else fix.lon,
            lastCourse ?: old?.bearing ?: 0f, accuracy, shape
        ).also { previous = it }
    }
}
