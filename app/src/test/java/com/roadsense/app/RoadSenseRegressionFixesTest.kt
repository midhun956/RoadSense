package com.roadsense.app

import android.hardware.Sensor
import com.roadsense.app.core.calibration.MountingCalibrationSolver
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.GnssFixStatus
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.RoadEventType
import com.roadsense.app.core.model.RoadSurfaceQuality
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.core.road.DetectedRoadEvent
import com.roadsense.app.core.road.RoadImpactProcessor
import com.roadsense.app.hardware.location.CoordinateSpeedFallback
import com.roadsense.app.hardware.sensor.SensorSample
import com.roadsense.app.service.RideStatsAccumulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class RoadSenseRegressionFixesTest {

    private val gravity = 9.80665f

    private fun calibratedScooter(idleRms: Float = 0.9f): MountingCalibration =
        MountingCalibration(
            isCalibrated = true,
            vehicleType = VehicleType.TWO_WHEELER,
            mountType = MountType.HANDLEBAR,
            qx = 0f, qy = 0f, qz = 0f, qw = 1f,
            baselineGravityX = 0f, baselineGravityY = 0f, baselineGravityZ = gravity,
            idleVibrationRms = idleRms,
            calibratedAtMs = 1_000L
        )

    private fun meterDeltaLat(meters: Double): Double = meters / 111_194.9266

    @Test
    fun rideStats_31kmRideWithMissingDopplerSpeed_producesAccurateMovingTimeAndAvgSpeed() {
        val acc = RideStatsAccumulator()
        val fallback = CoordinateSpeedFallback()
        var lat = 9.9312
        val lon = 76.2673
        var tsNs = 1_000_000_000L
        val stepMeters = 12.5 // 45 km/h at 1 Hz
        val totalSteps = 2502 // ~31.275 km

        repeat(totalSteps + 1) { i ->
            val est = fallback.update(
                latitude = lat,
                longitude = lon,
                horizontalAccuracyM = 3.8f,
                elapsedRealtimeNanos = tsNs,
                hasMeasuredSpeed = false,
                measuredSpeedMs = 0f,
                speedAccuracyMps = null
            )
            acc.onSample(
                latitude = lat,
                longitude = lon,
                horizontalAccuracyM = 3.8f,
                elapsedRealtimeNanos = tsNs,
                hasMeasuredSpeed = false,
                measuredSpeedMs = 0f,
                speedAccuracyMps = null,
                estimatedSpeedMs = est?.speedMs
            )
            if (i < totalSteps) {
                lat += meterDeltaLat(stepMeters)
                tsNs += 1_000_000_000L
            }
        }

        val snap = acc.snapshot()
        assertEquals(31_275.0, snap.distanceMeters, 150.0)
        assertEquals(totalSteps * 1000L, snap.movingDurationMs)
        assertEquals(0L, snap.stoppedDurationMs)
        assertEquals(45.0f, snap.avgSpeedKmh, 1.0f)
        assertEquals(45.0f, snap.maxSpeedKmh, 1.5f)
    }

    @Test
    fun rideStats_rejectsGpsJumpAndStationaryDriftAndHandlesTunnelGap() {
        val acc = RideStatsAccumulator()
        val baseLat = 9.9312
        val baseLon = 76.2673
        var tsNs = 1_000_000_000L

        // Baseline fix
        acc.onSample(baseLat, baseLon, 3.8f, tsNs, true, 0f, 0.3f)

        // 30 seconds of stationary ±2 m GPS drift -> 0 distance, 0 moving time, 30s stopped
        repeat(30) { i ->
            tsNs += 1_000_000_000L
            val driftM = if (i % 2 == 0) 2.0 else -2.0
            acc.onSample(baseLat + meterDeltaLat(driftM), baseLon, 3.8f, tsNs, true, 0f, 0.3f)
        }
        assertEquals(0.0, acc.distanceMeters, 0.01)
        assertEquals(0L, acc.movingDurationMs)
        assertEquals(30_000L, acc.stoppedDurationMs)

        // Single 300 m GPS jump in 1 second -> rejected completely
        tsNs += 1_000_000_000L
        val jumpRes = acc.onSample(baseLat + meterDeltaLat(300.0), baseLon, 3.8f, tsNs, false, 0f, null)
        assertFalse(jumpRes.accepted)
        assertEquals(0.0, acc.distanceMeters, 0.01)

        // Tunnel outage of 30 seconds -> re-anchors cleanly without teleport distance
        tsNs += 30_000_000_000L
        val afterGap = acc.onSample(baseLat + meterDeltaLat(400.0), baseLon, 3.8f, tsNs, true, 12.5f, 0.4f)
        assertFalse(afterGap.accepted)
        assertEquals(0.0, acc.distanceMeters, 0.01)

        // Resume riding after tunnel: 5s background batched fix moving 62.5 m (45 km/h)
        tsNs += 5_000_000_000L
        val resumed = acc.onSample(baseLat + meterDeltaLat(462.5), baseLon, 3.8f, tsNs, false, 0f, null, estimatedSpeedMs = 12.5f)
        assertTrue(resumed.accepted)
        assertEquals(62.5, acc.distanceMeters, 1.0)
        assertEquals(5_000L, acc.movingDurationMs)
        assertEquals(45.0f, acc.snapshot().avgSpeedKmh, 1.0f)
    }

    @Test
    fun coordinateSpeedFallback_distinguishesMissingFromZeroAndRejectsDrift() {
        val fb = CoordinateSpeedFallback()
        val lat = 9.9312
        val lon = 76.2673

        assertNull(fb.update(lat, lon, 3.8f, 1_000_000_000L, false, 0f, null))
        // Stationary drift of 1.5 m over 1s -> returns null (uncertain yet), not phantom speed
        assertNull(fb.update(lat + meterDeltaLat(1.5), lon, 3.8f, 2_000_000_000L, false, 0f, null))
        // After 4s still within noise floor -> confirmed estimated 0 m/s
        val stationary = fb.update(lat + meterDeltaLat(1.5), lon, 3.8f, 5_000_000_000L, false, 0f, null)
        assertNotNull(stationary)
        assertTrue(stationary!!.isEstimated)
        assertEquals(0f, stationary.speedMs, 0.01f)

        // Genuine 45 km/h (12.5 m/s) movement over 1s from stationary anchor (at lat) with missing Doppler speed
        val moving = fb.update(lat + meterDeltaLat(12.5), lon, 3.8f, 6_000_000_000L, false, 0f, null)
        assertNotNull(moving)
        assertTrue(moving!!.isEstimated)
        assertEquals(12.5f, moving.speedMs, 0.5f)

        // Doppler speed available -> isEstimated == false
        val measured = fb.update(lat + meterDeltaLat(25.5), lon, 3.8f, 7_000_000_000L, true, 13.0f, 0.3f)
        assertNotNull(measured)
        assertFalse(measured!!.isEstimated)
        assertEquals(13.0f, measured.speedMs, 0.01f)
    }

    @Test
    fun mountShiftCheck_ignoresSlopeAndSideStandButDetectsRealShift() {
        val cal = calibratedScooter()
        // 15 degree tilt (hill / side stand) must NOT falsely trigger mount shift
        val tilt15Rad = 15.0 * PI / 180.0
        val tilted15 = Vec3((sin(tilt15Rad) * gravity).toFloat(), 0f, (cos(tilt15Rad) * gravity).toFloat())
        assertFalse(MountingCalibrationSolver.isMountShifted(cal, tilted15))

        // 30 degree genuine rotation MUST trigger mount shift
        val tilt30Rad = 30.0 * PI / 180.0
        val tilted30 = Vec3((sin(tilt30Rad) * gravity).toFloat(), 0f, (cos(tilt30Rad) * gravity).toFloat())
        assertTrue(MountingCalibrationSolver.isMountShifted(cal, tilted30))
    }

    @Test
    fun roadImpactProcessor_rejectsStationaryHandlingMissingSpeedAndEngineBuzz() {
        val proc = RoadImpactProcessor()
        val cal = calibratedScooter(idleRms = 1.6f)
        proc.start(cal, startNs = 0L)

        // 1. Stationary at 0 km/h with big phone handling shock -> ZERO events
        val stationaryGnss = GnssState(
            fixStatus = GnssFixStatus.FIX_3D, freshness = GnssFreshness.FRESH,
            latitude = 9.93, longitude = 76.26, hasPosition = true,
            speedMs = 0f, hasSpeed = true, accuracyM = 3.8f
        )
        val events = mutableListOf<DetectedRoadEvent>()
        var ts = 1_000_000_000L
        repeat(60) { i ->
            val shock = if (i in 20..25) 12.0f else 0f
            proc.processSample(
                SensorSample(Sensor.TYPE_ACCELEROMETER, ts, 3, 0f, 0f, gravity + shock),
                stationaryGnss, isMountStable = true, nowWallMs = ts / 1_000_000L
            ) { _, lat, lon, _ -> Triple(lat, lon, 0.8f) }.event?.let { events.add(it) }
            ts += 20_000_000L
        }
        assertTrue("Stationary handling at 0 km/h must produce 0 events", events.isEmpty())

        // 2. Missing speed (no measured AND no estimated speed) with big shock -> ZERO events
        val missingSpeedGnss = stationaryGnss.copy(hasSpeed = false, estimatedSpeedMs = null, isSpeedEstimated = false)
        repeat(60) { i ->
            val shock = if (i in 20..25) 12.0f else 0f
            proc.processSample(
                SensorSample(Sensor.TYPE_ACCELEROMETER, ts, 3, 0f, 0f, gravity + shock),
                missingSpeedGnss, isMountStable = true, nowWallMs = ts / 1_000_000L
            ) { _, lat, lon, _ -> Triple(lat, lon, 0.8f) }.event?.let { events.add(it) }
            ts += 20_000_000L
        }
        assertTrue("Missing speed without movement estimate must produce 0 events", events.isEmpty())

        // 3. Scooter moving at 40 km/h with pure high-freq engine buzz (22 Hz, 0.20 G) -> ZERO events
        val movingGnss = stationaryGnss.copy(speedMs = 11.1f, hasSpeed = true)
        repeat(150) { i ->
            val buzz = (0.20f * gravity) * sin(2.0 * PI * 22.0 * (i * 0.02)).toFloat()
            proc.processSample(
                SensorSample(Sensor.TYPE_ACCELEROMETER, ts, 3, 0f, 0f, gravity + buzz),
                movingGnss, isMountStable = true, nowWallMs = ts / 1_000_000L
            ) { _, lat, lon, _ -> Triple(lat, lon, 0.8f) }.event?.let { events.add(it) }
            ts += 20_000_000L
        }
        assertTrue("Continuous scooter engine buzz must produce 0 false events", events.isEmpty())
    }

    @Test
    fun roadImpactProcessor_detectsSmallBumpPotholeSpeedBreakerAndEstimatedSpeed() {
        val cal = calibratedScooter(idleRms = 1.1f)

        // Small bump on scooter at 20 km/h (5.5 m/s) with ~0.42 G peak (~5 Hz half-sine)
        val bumpProc = RoadImpactProcessor().apply { start(cal, 0L) }
        val slowGnss = GnssState(
            fixStatus = GnssFixStatus.FIX_3D, freshness = GnssFreshness.FRESH,
            latitude = 9.93, longitude = 76.26, hasPosition = true,
            speedMs = 5.5f, hasSpeed = true, accuracyM = 3.8f
        )
        val bumpEvents = feedWave(bumpProc, slowGnss) { i ->
            if (i in 25..30) (0.45f * gravity) * sin(PI * (i - 25) / 5.0).toFloat() else 0f
        }
        assertEquals("Small bump on scooter must be detected", 1, bumpEvents.size)
        assertEquals(RoadEventType.BUMP, bumpEvents.first().eventType)

        // Pothole at 45 km/h (12.5 m/s) using coordinate-ESTIMATED speed (missing Doppler speed!)
        val potholeProc = RoadImpactProcessor().apply { start(cal, 0L) }
        val estGnss = slowGnss.copy(speedMs = 0f, hasSpeed = false, estimatedSpeedMs = 12.5f, isSpeedEstimated = true)
        val potholeEvents = feedWave(potholeProc, estGnss) { i ->
            if (i in 25..31) -(0.95f * gravity) * sin(PI * (i - 25) / 6.0).toFloat() else 0f
        }
        assertEquals("Pothole with estimated moving speed must be detected", 1, potholeEvents.size)
        assertEquals(RoadEventType.POTHOLE, potholeEvents.first().eventType)
        assertEquals(12.5f, potholeEvents.first().speedMs, 0.01f)

        // Speed breaker at 18 km/h (5.0 m/s): broad positive pulse (~160 ms) -> SPEED_BREAKER
        val breakerProc = RoadImpactProcessor().apply { start(cal, 0L) }
        val breakerGnss = slowGnss.copy(speedMs = 5.0f, hasSpeed = true)
        val breakerEvents = feedWave(breakerProc, breakerGnss) { i ->
            if (i in 25..33) (0.62f * gravity) * sin(PI * (i - 25) / 8.0).toFloat() else 0f
        }
        assertEquals("Broad speed breaker must be detected", 1, breakerEvents.size)
        assertEquals(RoadEventType.SPEED_BREAKER, breakerEvents.first().eventType)

        // Rough uneven road surface for 2 seconds -> classified as ROUGH
        val roughProc = RoadImpactProcessor().apply { start(cal, 0L) }
        var ts = 1_000_000_000L
        repeat(120) { i ->
            val rough = (0.45f * gravity) * sin(2.0 * PI * 6.0 * (i * 0.02)).toFloat()
            roughProc.processSample(
                SensorSample(Sensor.TYPE_ACCELEROMETER, ts, 3, 0f, 0f, gravity + rough),
                breakerGnss, isMountStable = true, nowWallMs = ts / 1_000_000L
            ) { _, lat, lon, _ -> Triple(lat, lon, 0.8f) }
            ts += 20_000_000L
        }
        assertEquals(RoadSurfaceQuality.ROUGH, roughProc.summary.currentSurface)
    }

    @Test
    fun roadImpactProcessor_mergesFrontAndRearWheelHitsIntoSingleEvent() {
        val proc = RoadImpactProcessor().apply { start(calibratedScooter(idleRms = 0.6f), 0L) }
        val gnss = GnssState(
            fixStatus = GnssFixStatus.FIX_3D, freshness = GnssFreshness.FRESH,
            latitude = 9.93, longitude = 76.26, hasPosition = true,
            speedMs = 5.0f, hasSpeed = true, accuracyM = 3.8f
        )
        // Front wheel at t=0.5s, rear wheel at t=0.76s (1.3m wheelbase at 5 m/s)
        val events = feedWave(proc, gnss, totalSamples = 120) { i ->
            val front = if (i in 25..31) (0.65f * gravity) * sin(PI * (i - 25) / 6.0).toFloat() else 0f
            val rear = if (i in 38..44) (0.60f * gravity) * sin(PI * (i - 38) / 6.0).toFloat() else 0f
            front + rear
        }
        assertEquals("Front and rear wheel hits on same breaker must merge into 1 event", 1, events.size)
    }

    private fun feedWave(
        proc: RoadImpactProcessor,
        gnss: GnssState,
        totalSamples: Int = 80,
        accelOffsetZ: (Int) -> Float
    ): List<DetectedRoadEvent> {
        val events = mutableListOf<DetectedRoadEvent>()
        var ts = 1_000_000_000L
        repeat(totalSamples) { i ->
            proc.processSample(
                SensorSample(Sensor.TYPE_ACCELEROMETER, ts, 3, 0f, 0f, gravity + accelOffsetZ(i)),
                gnss, isMountStable = true, nowWallMs = ts / 1_000_000L
            ) { _, lat, lon, _ -> Triple(lat, lon, 0.85f) }.event?.let { events.add(it) }
            ts += 20_000_000L
        }
        return events
    }
}
