package com.roadsense.app

import com.roadsense.app.core.calibration.MountingCalibrationSolver
import com.roadsense.app.core.fusion.GnssDynamicsEstimator
import com.roadsense.app.core.math.FftProcessor
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.core.perf.PerfTestTarget
import com.roadsense.app.core.perf.PerformanceLabEngine
import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.TrackPointEntity
import com.roadsense.app.data.export.RideExporter
import com.roadsense.app.hardware.location.GnssLocationSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.sin

class RoadSenseMathAndEngineTest {

    @Test
    fun quaternion_rotatesVectorCorrectly() {
        val q = Quaternion.fromAxisAngle(Vec3.UNIT_Z, (PI / 2.0).toFloat())
        val rotated = q.rotate(Vec3.UNIT_X)
        assertEquals(0f, rotated.x, 1e-4f)
        assertEquals(1f, rotated.y, 1e-4f)
        assertEquals(0f, rotated.z, 1e-4f)
    }

    @Test
    fun calibrationSolver_filtersEngineVibrationOutliers() {
        val accelSamples = mutableListOf<Vec3>()
        repeat(40) { accelSamples.add(Vec3(0.05f, 0.02f, 9.81f)) }
        repeat(6) { accelSamples.add(Vec3(3.5f, -2.8f, 14.5f)) }

        val cal = MountingCalibrationSolver.solveStationaryCalibration(
            vehicleType = VehicleType.TWO_WHEELER,
            mountType = MountType.HANDLEBAR,
            accelSamples = accelSamples,
            gyroSamples = listOf(Vec3(0.01f, -0.02f, 0.005f)),
            timestampMs = 1000L
        )
        assertTrue(cal.isCalibrated)
        assertTrue(cal.isFixedMount)
        assertEquals(9.81f, cal.baselineGravityZ, 0.25f)
        assertTrue(cal.idleVibrationRms > 0f)
    }

    @Test
    fun calibrationSolver_pocketModeDisablesFixedMount() {
        val cal = MountingCalibrationSolver.solveStationaryCalibration(
            vehicleType = VehicleType.TWO_WHEELER,
            mountType = MountType.POCKET,
            accelSamples = listOf(Vec3(0f, 0f, 9.81f)),
            gyroSamples = emptyList(),
            timestampMs = 1000L
        )
        assertFalse(cal.isCalibrated)
        assertFalse(cal.isFixedMount)
    }

    @Test
    fun fftProcessor_detectsDominantFrequency() {
        val sampleRate = 100f
        val targetHz = 15f
        val samples = FloatArray(128) { i ->
            9.81f + 2.0f * sin(2.0 * PI * targetHz * i / sampleRate).toFloat()
        }
        val result = FftProcessor.computeSpectrum(samples, sampleRate)
        assertEquals(50f, result.nyquistHz, 0.1f)
        assertEquals(targetHz, result.dominantFrequencyHz, 1.5f)
        assertTrue(result.rms > 1.0f)
    }

    @Test
    fun performanceLab_timesZeroToFortyRunWithInterpolation() {
        val engine = PerformanceLabEngine()
        engine.selectTarget(PerfTestTarget.ZERO_TO_40)
        engine.arm()
        engine.onTelemetryTick(0f, 1_000_000_000L)
        engine.onTelemetryTick(3f, 1_500_000_000L)
        engine.onTelemetryTick(25f, 2_500_000_000L)
        engine.onTelemetryTick(42f, 3_500_000_000L)

        val st = engine.state.value
        assertNotNull(st.resultSec)
        assertTrue(st.resultSec!! in 1.9f..2.3f)
    }

    @Test
    fun performanceLab_brakingRequiresInitialSpeedBeforeTriggering() {
        val engine = PerformanceLabEngine()
        engine.selectTarget(PerfTestTarget.BRAKING_60_0)
        engine.arm()
        // Never reached 60 km/h -> must not trigger
        engine.onTelemetryTick(45f, 1_000_000_000L)
        engine.onTelemetryTick(10f, 2_000_000_000L)
        assertFalse(engine.state.value.isRunning)
        assertNull(engine.state.value.resultSec)
    }

    @Test
    fun gnssDynamicsEstimator_handlesCourseWraparoundAndRejectsStale() {
        val estimator = GnssDynamicsEstimator()
        val s1 = GnssLocationSample(
            latitude = 9.9312, longitude = 76.2673, altitudeM = 10.0, verticalAccuracyM = 5f,
            speedMs = 15.0f, hasSpeed = true, speedAccuracyMps = 0.3f,
            bearingDeg = 350f, hasBearing = true, bearingAccuracyDeg = 5f,
            horizontalAccuracyM = 6f, timestampMs = 1000L, elapsedRealtimeNanos = 1_000_000_000L
        )
        val s2 = GnssLocationSample(
            latitude = 9.9314, longitude = 76.2674, altitudeM = 10.0, verticalAccuracyM = 5f,
            speedMs = 17.0f, hasSpeed = true, speedAccuracyMps = 0.3f,
            bearingDeg = 10f, hasBearing = true, bearingAccuracyDeg = 5f,
            horizontalAccuracyM = 6f, timestampMs = 2000L, elapsedRealtimeNanos = 2_000_000_000L
        )
        assertNull(estimator.update(s1, isTwoWheeler = true))
        val dyn = estimator.update(s2, isTwoWheeler = true)
        assertNotNull(dyn)
        // +2 m/s over 1s => ~0.204 G
        assertEquals(2.0f / 9.80665f, dyn!!.longitudinalG, 0.02f)
        // +20 deg wraparound (350 -> 10) => positive lateral accel & idealized lean
        assertTrue(dyn.lateralG!! > 0.3f)
        assertNotNull(dyn.turnRadiusM)
        assertNotNull(dyn.idealizedCornerLeanDeg)
    }

    @Test
    fun rideExporter_preservesUnavailableNullsAndSplitsGpxSegments() {
        val ride = RideEntity(
            id = 1L, name = "Pocket Ride", vehicleType = "TWO_WHEELER",
            mountType = "POCKET", recordingConfig = "POCKET_BASIC",
            dynamicsAvailability = "REQUIRES_FIXED_MOUNT", roadIntelAvailability = "REQUIRES_FIXED_MOUNT",
            startTimeMs = 1000L, endTimeMs = 5000L
        )
        val points = listOf(
            TrackPointEntity(rideId = 1L, segmentIndex = 0, timestampMs = 1000L, lat = 9.93, lon = 76.26, altitudeM = 120.0, altitudeReferenceSystem = "WGS84_ELLIPSOID", speedMs = 0f, bearingDeg = 0f, accuracyM = 5f, speedMeasured = false, bearingMeasured = false),
            TrackPointEntity(rideId = 1L, segmentIndex = 1, timestampMs = 4000L, lat = 9.94, lon = 76.27, altitudeM = 15.0, altitudeReferenceSystem = "MSL_ORTHOMETRIC", speedMs = 12f, bearingDeg = 95f, accuracyM = 5f)
        )

        val gpxOut = ByteArrayOutputStream()
        RideExporter.exportGpx(ride, points, gpxOut)
        val gpxStr = gpxOut.toString(Charsets.UTF_8.name())
        // Two separate <trkseg> blocks for segment 0 and segment 1
        assertEquals(2, gpxStr.split("<trkseg>").size - 1)
        // Only the explicitly MSL elevation can be represented by GPX <ele>.
        assertEquals(1, gpxStr.split("<ele>").size - 1)
        assertTrue(gpxStr.contains("<ele>15.0</ele>"))

        val csvOut = ByteArrayOutputStream()
        RideExporter.exportCsv(points, csvOut)
        val csvLines = csvOut.toString(Charsets.UTF_8.name()).trim().lines()
        assertEquals(3, csvLines.size)
        // Unavailable lean/G columns must be empty, not 0.0
        assertFalse(csvLines[1].contains(",0.0,UNAVAILABLE,0.0,0.0,0.0,"))

        val jsonOut = ByteArrayOutputStream()
        RideExporter.exportJson(ride, points, emptyList(), jsonOut)
        val jsonStr = jsonOut.toString(Charsets.UTF_8.name())
        assertTrue(jsonStr.contains("\"trackPoints\""))
        assertTrue(jsonStr.contains("\"recordingConfig\": \"POCKET_BASIC\""))
    }
}
