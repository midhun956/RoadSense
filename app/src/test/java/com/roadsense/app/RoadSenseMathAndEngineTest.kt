package com.roadsense.app

import com.roadsense.app.core.calibration.MountingCalibrationSolver
import com.roadsense.app.core.math.FftProcessor
import com.roadsense.app.core.math.Quaternion
import com.roadsense.app.core.math.Vec3
import com.roadsense.app.core.model.MountType
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.core.perf.PerfTestTarget
import com.roadsense.app.core.perf.PerformanceLabEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
        // Inject engine vibration spikes
        repeat(6) { accelSamples.add(Vec3(3.5f, -2.8f, 14.5f)) }

        val cal = MountingCalibrationSolver.solveStationaryCalibration(
            vehicleType = VehicleType.TWO_WHEELER,
            mountType = MountType.HANDLEBAR,
            accelSamples = accelSamples,
            gyroSamples = listOf(Vec3(0.01f, -0.02f, 0.005f)),
            timestampMs = 1000L
        )
        assertTrue(cal.isCalibrated)
        assertEquals(9.81f, cal.baselineGravityZ, 0.25f)
        assertTrue(cal.idleVibrationRms > 0f)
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
    fun performanceLab_timesZeroToFortyRun() {
        val engine = PerformanceLabEngine()
        engine.selectTarget(PerfTestTarget.ZERO_TO_40)
        engine.arm()
        engine.onTelemetryTick(0f, 0f, 1000L)
        engine.onTelemetryTick(5f, 0.4f, 1500L)
        engine.onTelemetryTick(25f, 0.5f, 2500L)
        engine.onTelemetryTick(42f, 0.4f, 3500L)

        val st = engine.state.value
        assertNotNull(st.resultSec)
        assertEquals(2.0f, st.resultSec!!, 0.01f)
    }
}
