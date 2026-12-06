package com.roadsense.app

import com.roadsense.app.map.LocationPuckTracker
import com.roadsense.app.map.PuckFix
import com.roadsense.app.map.PuckPose
import com.roadsense.app.map.PuckShape
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class LocationPuckTest {
    private val parked = PuckFix(0.0, 0.0, true, false, 90f, 0f, 5f, 0.5f, 1000L, false)

    @Test fun stationaryNoiseAndUncertainSpeedKeepTheDotInPlace() {
        val tracker = LocationPuckTracker()
        val first = tracker.update(parked)
        assertEquals(PuckShape.DOT, first?.shape)
        val noisy = parked.copy(lon = 0.00002, speedKmh = 5f, speedErrorKmh = 12f, timeMs = 2000)
        assertEquals(first, tracker.update(noisy))
    }

    @Test fun movementHasSeparateStartAndStopThresholds() {
        val tracker = LocationPuckTracker()
        tracker.update(parked)
        val moving = tracker.update(parked.copy(speedKmh = 12f))!!
        assertEquals(PuckShape.ARROW, moving.shape)
        assertEquals(90f, moving.bearing, 0f)
        assertEquals(PuckShape.ARROW, tracker.update(parked.copy(speedKmh = 2.8f))?.shape)
        assertEquals(PuckShape.DOT, tracker.update(parked.copy(speedKmh = 1f))?.shape)
        assertEquals(PuckShape.DOT, tracker.update(parked.copy(speedKmh = 2.8f))?.shape)
    }

    @Test fun displacedFixesSupplyDirectionWhenSpeedAndCourseAreMissing() {
        val tracker = LocationPuckTracker()
        val initial = parked.copy(speedKmh = null, course = null)
        tracker.update(initial)
        assertEquals(PuckShape.DOT, tracker.update(initial.copy(lon = 0.00002, timeMs = 2000))?.shape)
        val moved = tracker.update(initial.copy(lon = 0.00006, timeMs = 3000))!!
        assertEquals(PuckShape.ARROW, moved.shape)
        assertEquals(90f, moved.bearing, 0.1f)
        assertEquals(PuckShape.DOT, tracker.update(initial.copy(lon = moved.lon, timeMs = 5000))?.shape)
    }

    @Test fun staleLostAndReacquiredFixesDoNotInventMotion() {
        val tracker = LocationPuckTracker()
        val arrow = tracker.update(parked.copy(speedKmh = 25f))!!
        val stale = tracker.update(parked.copy(stale = true))!!
        assertEquals(PuckShape.LAST_KNOWN, stale.shape)
        assertEquals(stale, arrow.approach(stale, 0.016))
        assertNull(tracker.update(parked.copy(available = false)))
        val fresh = tracker.update(parked.copy(lon = 1.0, course = null, speedKmh = null))!!
        assertEquals(PuckShape.DOT, fresh.shape)
        assertEquals(fresh, stale.approach(fresh, 0.016))
    }

    @Test fun animationTakesShortestTurnAndLongitudeArcAndConverges() {
        val first = PuckPose(0.0, 179.9999, 359f, 5f, PuckShape.ARROW)
        val last = first.copy(lon = -179.9999, bearing = 1f)
        var shown = first.approach(last, 0.016)
        assertTrue(shown.bearing > 359f)
        assertTrue(abs(shown.lon) > 179.999)
        repeat(90) { shown = shown.approach(last, 0.016) }
        assertEquals(last, shown)
        val distant = last.copy(lat = 10.0)
        assertEquals(distant, shown.approach(distant, 0.016))
    }
}
