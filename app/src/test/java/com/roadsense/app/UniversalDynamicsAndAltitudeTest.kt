package com.roadsense.app

import com.roadsense.app.core.altitude.AltitudeEstimator
import com.roadsense.app.core.altitude.ElevationAndGradientEstimator
import com.roadsense.app.core.calibration.DynamicAlignmentSolver
import com.roadsense.app.core.diagnostics.DiagnosticRecorder
import com.roadsense.app.core.diagnostics.DiagnosticSnapshot
import com.roadsense.app.core.fusion.AttitudeAndGravityCompensator
import com.roadsense.app.core.fusion.GnssDynamicsEstimator
import com.roadsense.app.core.fusion.LongitudinalFusionFilter
import com.roadsense.app.core.fusion.SustainedDynamicsTracker
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.hardware.location.GnssLocationSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class UniversalDynamicsAndAltitudeTest {

    @Test
    fun altitudeMath_handlesNegativePositiveZeroSeparationAndNegativeMsl() {
        // Negative geoid separation (e.g. -95.5 m)
        val sepNeg = AltitudeEstimator.computeGeoidSeparation(ellipsoidalM = -64.0, mslM = 31.5)
        val corrNeg = AltitudeEstimator.computeAppliedCorrection(ellipsoidalM = -64.0, mslM = 31.5)
        assertEquals(-95.5, sepNeg, 1e-6)
        assertEquals(95.5, corrNeg, 1e-6)
        assertEquals(31.5, AltitudeEstimator.applyGeoidSeparation(-64.0, sepNeg), 1e-6)

        // Positive geoid separation (e.g. +45.0 m)
        val sepPos = AltitudeEstimator.computeGeoidSeparation(ellipsoidalM = 120.0, mslM = 75.0)
        assertEquals(45.0, sepPos, 1e-6)
        assertEquals(75.0, AltitudeEstimator.applyGeoidSeparation(120.0, sepPos), 1e-6)

        // Near-zero separation
        assertEquals(0.2, AltitudeEstimator.computeGeoidSeparation(50.2, 50.0), 1e-6)

        // Negative valid MSL altitude (e.g. Dead Sea / coastal basin)
        assertEquals(-12.0, AltitudeEstimator.applyGeoidSeparation(8.0, 20.0), 1e-6)
    }

    @Test
    fun altitudeMath_preventsDuplicateCorrection() {
        // Already MSL_ORTHOMETRIC -> must not subtract geoid separation again
        assertEquals(
            31.5,
            AltitudeEstimator.ensureMslIfEllipsoidal(31.5, AltitudeReferenceSystem.MSL_ORTHOMETRIC, -95.5)!!,
            1e-6
        )
        // WGS84_ELLIPSOID -> converts cleanly
        assertEquals(
            31.5,
            AltitudeEstimator.ensureMslIfEllipsoidal(-64.0, AltitudeReferenceSystem.WGS84_ELLIPSOID, -95.5)!!,
            1e-6
        )
        // LEGACY_UNKNOWN -> must not blindly alter historical records
        assertNull(
            AltitudeEstimator.ensureMslIfEllipsoidal(50.0, AltitudeReferenceSystem.LEGACY_UNKNOWN, -95.5)
        )
    }

    @Test
    fun gravityCompensator_stationaryArbitraryOrientationsProduceZeroLinearAccel() {
        val orientations = listOf(
            Quaternion.IDENTITY,
            Quaternion.fromAxisAngle(Vec3.UNIT_X, (PI / 2.0).toFloat()),
            Quaternion.fromAxisAngle(Vec3.UNIT_Y, (PI / 3.0).toFloat()),
            Quaternion.fromAxisAngle(Vec3(1f, 1f, 0.5f), 2.1f)
        )

        for (q in orientations) {
            val comp = AttitudeAndGravityCompensator()
            val specificForceDev = q.conjugate().rotate(Vec3(0f, 0f, AttitudeAndGravityCompensator.GRAVITY_MPS2))
            comp.initializeFromGravity(specificForceDev)
            var aEarth = Vec3.ZERO
            repeat(50) {
                aEarth = comp.update(
                    rawAccelDev = specificForceDev,
                    unbiasedGyroDev = Vec3.ZERO,
                    dtSec = 0.02f
                )
            }
            assertTrue("Expected near-zero linear accel, got ${aEarth.norm()}", aEarth.norm() < 0.05f)
        }
    }

    @Test
    fun dynamicAlignment_resolvesForwardAxisFromStraightLineAccel() {
        val solver = DynamicAlignmentSolver()
        // Simulate phone rotated 90 deg around Z so vehicle forward (+Y_veh) is device -X
        val trueForwardInDev = Vec3(-1f, 0f, 0f)
        val upInDev = Vec3.UNIT_Z
        repeat(20) {
            solver.addSample(
                linearAccelDevice = trueForwardInDev * 1.5f,
                earthUpInDevice = upInDev,
                gnssAccelMps2 = 1.5f,
                gnssSpeedMs = 8.0f,
                yawRateRadSec = 0.01f,
                impactActive = false
            )
        }
        assertTrue(solver.isAligned)
        assertTrue(solver.currentCoherence() > 0.9f)

        val baseCal = MountingCalibration(isCalibrated = true, mountType = MountType.HANDLEBAR, vehicleType = VehicleType.TWO_WHEELER)
        val refined = solver.applyRefinement(baseCal, upInDev)
        assertNotNull(refined)
        val q = Quaternion(refined!!.qx, refined.qy, refined.qz, refined.qw)
        val mapped = q.rotate(trueForwardInDev)
        assertEquals(0f, mapped.x, 0.05f)
        assertEquals(1f, mapped.y, 0.05f)
    }

    @Test
    fun longitudinalKalman_rejectsGnssSpikeAndTracksBias() {
        val kf = LongitudinalFusionFilter()
        kf.updateGnss(10.0f, 0.5f)
        // Predict 1.0 s with true 1.0 m/s^2 accel
        repeat(50) {
            kf.predict(1.0f, 0.02f, imuTrustScale = 1.0f)
        }
        assertEquals(11.0f, kf.velocityMs, 0.2f)

        // Sudden 30 m/s GNSS glitch must be rejected by innovation gate
        val accepted = kf.updateGnss(30.0f, 0.5f)
        assertFalse(accepted)
        assertTrue(kf.velocityMs < 13.0f)
    }

    @Test
    fun sustainedTracker_ignoresBriefImpactAndRecoversSustainedBraking() {
        val tracker = SustainedDynamicsTracker()
        var ts = 1_000_000_000L

        // 1.0 s steady cruise with one 100 ms pothole impact spike
        repeat(50) { i ->
            ts += 20_000_000L
            val isImpact = i in 20..24
            tracker.updateAccel(
                tsNs = ts,
                rawLongG = if (isImpact) -0.95f else 0.02f,
                rawLatG = 0.0f,
                rawVertG = if (isImpact) 1.4f else 0.02f,
                isValidSample = true
            )
        }
        assertTrue("Isolated impact must not create false 0.95G peak", (tracker.sustainedPeakBrakingG ?: 0f) < 0.20f)

        // 1.0 s genuine sustained braking at -0.45 G
        repeat(50) {
            ts += 20_000_000L
            tracker.updateAccel(
                tsNs = ts,
                rawLongG = -0.45f,
                rawLatG = 0.0f,
                rawVertG = 0.05f,
                isValidSample = true
            )
        }
        assertEquals(0.45f, tracker.sustainedPeakBrakingG!!, 0.08f)
    }

    @Test
    fun sustainedTracker_rejectsIsolatedLeanSpike() {
        val tracker = SustainedDynamicsTracker()
        var ts = 1_000_000_000L
        // Steady upright with 1-sample 45-deg spike
        repeat(25) { i ->
            ts += 20_000_000L
            tracker.updateLean(ts, if (i == 10) 45f else 0.5f, isValid = true)
        }
        assertTrue(tracker.maxRightLeanDeg!! < 12f)
    }

    @Test
    fun gnssDynamics_accuracyWeightedRegressionRecoversConstantAcceleration() {
        val est = GnssDynamicsEstimator()
        var lastDyn: com.roadsense.app.core.fusion.GnssDerivedDynamics? = null
        // Constant 2.0 m/s^2 acceleration (~0.204 G) over 4 seconds
        for (i in 0..4) {
            val sample = GnssLocationSample(
                latitude = 9.70 + i * 0.0001,
                longitude = 76.68,
                altitudeM = 30.0,
                verticalAccuracyM = 5f,
                speedMs = 4.0f + i * 2.0f,
                hasSpeed = true,
                speedAccuracyMps = 0.3f,
                bearingDeg = 90f,
                hasBearing = true,
                bearingAccuracyDeg = 5f,
                horizontalAccuracyM = 4f,
                timestampMs = 1000L + i * 1000L,
                elapsedRealtimeNanos = 1_000_000_000L + i * 1_000_000_000L
            )
            lastDyn = est.update(sample, isTwoWheeler = true)
        }
        assertNotNull(lastDyn)
        assertEquals(2.0f / 9.80665f, lastDyn!!.longitudinalG, 0.02f)
    }

    @Test
    fun elevationEstimator_stationaryNoiseZeroGainAndUphillGradientAccurate() {
        val est = ElevationAndGradientEstimator()
        var ts = 1_000_000_000L

        // 1. Stationary noise (±2.5 m oscillation) -> 0.0 m gain/loss
        for (i in 0 until 20) {
            ts += 1_000_000_000L
            val noisyAlt = 31.5 + 2.2 * sin(i.toDouble())
            val out = est.onGnssSample(noisyAlt, 5f, 4f, speedMs = 0.0f, segmentDistM = 0.0, tsNs = ts)
            assertEquals(0f, out.elevationGainM, 0.01f)
            assertEquals(0f, out.elevationLossM, 0.01f)
        }

        // 2. Constant +8% uphill over 200 m (10 m/s, 10 m per 1 s step, +0.8 m per step)
        est.reset()
        var lastOut: com.roadsense.app.core.altitude.ElevationEstimate? = null
        for (i in 0..20) {
            ts += 1_000_000_000L
            lastOut = est.onGnssSample(
                altitudeM = 30.0 + i * 0.8,
                verticalAccuracyM = 4f,
                horizontalAccuracyM = 4f,
                speedMs = 10f,
                segmentDistM = if (i == 0) 0.0 else 10.0,
                tsNs = ts
            )
        }
        assertNotNull(lastOut?.roadGradientPct)
        assertEquals(8.0f, lastOut!!.roadGradientPct!!, 0.8f)
        assertTrue(lastOut.gradientAvailability.isUsable)
    }

    @Test
    fun diagnosticRecorder_exportsFiveMinutesAt50Hz() {
        val directory = java.nio.file.Files.createTempDirectory("roadsense-test").toFile()
        try {
            val recorder = DiagnosticRecorder(directory)
            recorder.start()
            repeat(15_000) { index ->
                // Pace the producer relative to the asynchronous writer without waiting five minutes.
                if (index % 1000 == 0) {
                    val deadline = System.nanoTime() + 5_000_000_000
                    while (recorder.size() < index && System.nanoTime() < deadline) Thread.sleep(1)
                    assertEquals(index, recorder.size())
                }
                recorder.record(DiagnosticSnapshot(
                    elapsedRealtimeNs = 1_000_000_000L + index * 20_000_000L,
                    wallTimeMs = 1000L + index * 20,
                    geoidSeparationM = -95.5
                ))
            }
            recorder.stop()
            val csv = ByteArrayOutputStream().also(recorder::exportCsv).toString()
            assertEquals(15_001, csv.lineSequence().count { it.isNotBlank() })
            val json = ByteArrayOutputStream().also(recorder::exportJson).toString()
            val rows = kotlinx.serialization.json.Json.decodeFromString<List<DiagnosticSnapshot>>(json)
            assertEquals(15_000, rows.size)
            assertEquals(0, rows.last().droppedSnapshots)
            assertEquals(300_980_000_000L, rows.last().elapsedRealtimeNs)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun eightSamplesCannotQualifyForSustainedPeak() {
        val tracker = SustainedDynamicsTracker()
        repeat(8) { index ->
            tracker.updateAccel(1_000_000_000L + index * 20_000_000L, 0.4f, 0f, 0f, true)
        }
        assertEquals(null, tracker.sustainedPeakAccelG)
        repeat(31) { index ->
            tracker.updateAccel(1_160_000_000L + index * 20_000_000L, 0.4f, 0f, 0f, true)
        }
        assertEquals(0.4f, tracker.sustainedPeakAccelG!!, 0.001f)
    }

    @Test
    fun changingAltitudeReferenceStartsNewGradientAndGainBaseline() {
        val estimator = ElevationAndGradientEstimator()
        repeat(12) { index ->
            val reference = if (index < 6) AltitudeReferenceSystem.MSL_ORTHOMETRIC else AltitudeReferenceSystem.WGS84_ELLIPSOID
            val estimate = estimator.onGnssSample(
                if (index < 6) 100.0 else 145.0, 2f, 3f, 10f, 10.0,
                1_000_000_000L * (index + 1), reference
            )
            assertEquals(0f, estimate.elevationGainM, 0f)
            assertEquals(0f, estimate.elevationLossM, 0f)
            assertEquals(0f, estimate.roadGradientPct ?: 0f, 0.01f)
        }
    }

    @Test
    fun sustainedTracker_survivesBriefSensorBatchGapAndQuicklyTracksShocks() {
        val tracker = SustainedDynamicsTracker()
        var ts = 1_000_000_000L
        repeat(30) {
            ts += 20_000_000L
            tracker.updateAccel(ts, -0.40f, 0f, 0.05f, isValidSample = true)
        }
        ts += 250_000_000L // normal Android sensor batching jitter (< 450 ms)
        repeat(20) {
            ts += 20_000_000L
            tracker.updateAccel(ts, -0.40f, 0f, 0.05f, isValidSample = true)
        }
        assertNotNull(tracker.sustainedPeakBrakingG)
        assertEquals(0.40f, tracker.sustainedPeakBrakingG!!, 0.08f)
    }

}
