package com.roadsense.app

import android.content.Context
import android.location.Location
import android.hardware.Sensor
import android.os.SystemClock
import com.roadsense.app.core.fusion.SensorFusionEngine
import com.roadsense.app.core.fusion.SustainedDynamicsTracker
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.GnssFreshness
import com.roadsense.app.core.model.MountingCalibration
import com.roadsense.app.hardware.sensor.SensorSample
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roadsense.app.core.altitude.AltitudeEstimator
import com.roadsense.app.core.model.AltitudeConversionStatus
import com.roadsense.app.data.db.RoadSenseDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun convertsSyntheticGpsFixOfflineAndUsesEachFixAccuracy() = runBlocking {
        val estimator = AltitudeEstimator(context)
        fun location(sigma: Float?) = Location("gps").apply {
            latitude = 40.7128
            longitude = -74.0060
            altitude = 100.0
            sigma?.let { verticalAccuracyMeters = it }
        }
        val first = estimator.estimateFromLocation(location(2f))
        val second = estimator.estimateFromLocation(location(15f))
        val missing = estimator.estimateFromLocation(location(null))
        assertEquals(AltitudeConversionStatus.CONVERTED_OFFLINE_GEOID, first.conversionStatus)
        assertTrue(first.geoidSeparationM!! in -40.0..-20.0)
        assertEquals(first.mslAltitudeM!!, second.mslAltitudeM!!, 0.001)
        assertTrue(second.mslVerticalAccuracyM!! > first.mslVerticalAccuracyM!!)
        assertNull(missing.mslVerticalAccuracyM)
    }

    @Test
    fun biasCorrectedAccelerationReachesRideTrackerAndDetachedTrackerIgnoresMovement() {
        val container = (context.applicationContext as RoadSenseApp).container
        val fusion = SensorFusionEngine(container.sensorManager, container.gnssEngine, container.appScope)
        val policy = MountingCalibration(isCalibrated = true)
        fusion.updateCalibration(policy)
        val ride = SustainedDynamicsTracker()
        var timestamp = SystemClock.elapsedRealtimeNanos() - 2_620_000_000L

        fun speed() {
            fusion.processGnssUpdate(GnssState(
                freshness = GnssFreshness.FRESH, hasSpeed = true, speedMs = 12f,
                accuracyM = 3f, speedAccuracyMps = 0.15f, elapsedRealtimeNanos = timestamp
            ))
        }
        fun motion(accel: Float) {
            timestamp += 20_000_000L
            fusion.processSensorSample(SensorSample(Sensor.TYPE_GYROSCOPE, timestamp, 3, 0f, 0f, 0f))
            fusion.processSensorSample(SensorSample(Sensor.TYPE_ACCELEROMETER, timestamp, 3, 0f, accel, 9.80665f))
        }

        fusion.setRideTracker(ride, policy, timestamp)
        motion(0f)
        speed()
        repeat(85) { index ->
            motion(1.8f)
            if (index % 10 == 9) speed()
        }
        repeat(44) { motion(3.8f) }
        val peaks = fusion.ridePeaks()!!
        speed()
        val live = fusion.dynamics.value
        assertTrue("Expected a learned bias", (live.estimatedInertialBiasMps2 ?: 0f) > 0.05f)
        assertTrue("Expected a positive sustained ride peak", (peaks.acceleration ?: 0f) > 0f)
        assertEquals(live.peakAccelG, peaks.acceleration)
        fusion.setRideTracker(null, null, 0)
        repeat(44) { motion(6.0f) }
        assertEquals(peaks, ride.peaks())
        fusion.setRideTracker(ride, policy, timestamp)
        repeat(8) { motion(6.0f) }
        assertEquals(peaks.acceleration, fusion.ridePeaks()!!.acceleration)
    }

    @Test
    fun gnssLossInvalidatesLiveSpeedCourseAndAccelerationWithoutImuCallbacks() {
        val container = (context.applicationContext as RoadSenseApp).container
        val fusion = SensorFusionEngine(container.sensorManager, container.gnssEngine, container.appScope)
        val now = SystemClock.elapsedRealtimeNanos()
        val fix = GnssState(
            freshness = GnssFreshness.FRESH, hasSpeed = true, speedMs = 12f,
            accuracyM = 3f, speedAccuracyMps = 0.15f, hasBearing = true, bearingDeg = 90f,
            elapsedRealtimeNanos = now
        )
        fusion.processGnssUpdate(fix)
        fun sample(speed: Float, timestamp: Long) = com.roadsense.app.hardware.location.GnssLocationSample(
            latitude = 0.0, longitude = 0.0, altitudeM = null, verticalAccuracyM = null,
            speedMs = speed, hasSpeed = true, speedAccuracyMps = 0.15f, bearingDeg = 90f,
            hasBearing = true, bearingAccuracyDeg = 5f, horizontalAccuracyM = 3f,
            timestampMs = timestamp / 1_000_000L, elapsedRealtimeNanos = timestamp
        )
        fusion.processGnssLocationSample(sample(10f, now - 1_000_000_000L))
        fusion.processGnssLocationSample(sample(12f, now))
        assertNotNull(fusion.dynamics.value.speedKmh)
        assertNotNull(fusion.dynamics.value.headingDeg)
        assertNotNull(fusion.dynamics.value.gnssAccelEstG)
        fusion.processGnssUpdate(fix.copy(freshness = GnssFreshness.LOST))
        assertNull(fusion.dynamics.value.speedKmh)
        assertNull(fusion.dynamics.value.headingDeg)
        assertNull(fusion.dynamics.value.gnssAccelEstG)
    }

    @Test
    fun originalV1DatabaseMigratesAndCompletedRideRejectsStaleCheckpoint() = runBlocking {
        val name = "migration-v1-test.db"
        context.deleteDatabase(name)
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { sqlite ->
                // Original v1.0.0 Room entities from 5bcfc49.
                sqlite.execSQL(
                    """
                    CREATE TABLE rides (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        vehicleType TEXT NOT NULL,
                        startTimeMs INTEGER NOT NULL,
                        endTimeMs INTEGER NOT NULL,
                        movingDurationMs INTEGER NOT NULL,
                        stoppedDurationMs INTEGER NOT NULL,
                        distanceMeters REAL NOT NULL,
                        avgSpeedKmh REAL NOT NULL,
                        maxSpeedKmh REAL NOT NULL,
                        maxLeftLeanDeg REAL NOT NULL,
                        maxRightLeanDeg REAL NOT NULL,
                        peakAccelG REAL NOT NULL,
                        peakBrakingG REAL NOT NULL,
                        elevationGainM REAL NOT NULL,
                        elevationLossM REAL NOT NULL,
                        minAltM REAL NOT NULL,
                        maxAltM REAL NOT NULL,
                        comfortScore INTEGER NOT NULL,
                        potholeCount INTEGER NOT NULL,
                        bumpCount INTEGER NOT NULL,
                        roughDistanceM REAL NOT NULL,
                        smoothDistanceM REAL NOT NULL,
                        notes TEXT NOT NULL,
                        powerProfile TEXT NOT NULL,
                        isActive INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                sqlite.execSQL(
                    """
                    CREATE TABLE track_points (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        rideId INTEGER NOT NULL,
                        timestampMs INTEGER NOT NULL,
                        lat REAL NOT NULL,
                        lon REAL NOT NULL,
                        altitudeM REAL NOT NULL,
                        speedMs REAL NOT NULL,
                        bearingDeg REAL NOT NULL,
                        accuracyM REAL NOT NULL,
                        leanAngleDeg REAL NOT NULL,
                        leanConfidence TEXT NOT NULL,
                        accelLongG REAL NOT NULL,
                        accelLatG REAL NOT NULL,
                        accelVertG REAL NOT NULL,
                        roadQuality TEXT NOT NULL,
                        isDeadReckoned INTEGER NOT NULL,
                        FOREIGN KEY(rideId) REFERENCES rides(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                sqlite.execSQL(
                    """
                    CREATE TABLE road_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        rideId INTEGER NOT NULL,
                        timestampMs INTEGER NOT NULL,
                        lat REAL NOT NULL,
                        lon REAL NOT NULL,
                        speedMs REAL NOT NULL,
                        eventType TEXT NOT NULL,
                        severity REAL NOT NULL,
                        confidence REAL NOT NULL,
                        peakVerticalG REAL NOT NULL,
                        waveformCsv TEXT NOT NULL,
                        FOREIGN KEY(rideId) REFERENCES rides(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                sqlite.execSQL(
                    """
                    CREATE TABLE fuel_logs (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        rideId INTEGER,
                        timestampMs INTEGER NOT NULL,
                        odometerKm REAL NOT NULL,
                        liters REAL NOT NULL,
                        pricePerLiter REAL NOT NULL,
                        totalCost REAL NOT NULL,
                        notes TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                sqlite.execSQL("CREATE INDEX index_track_points_rideId ON track_points (rideId)")
                sqlite.execSQL("CREATE INDEX index_track_points_timestampMs ON track_points (timestampMs)")
                sqlite.execSQL("CREATE INDEX index_road_events_rideId ON road_events (rideId)")
                sqlite.execSQL("INSERT INTO rides VALUES (1, 'legacy', 'legacy', 0, 20, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 'legacy', 'legacy', 0)")
                sqlite.execSQL("INSERT INTO track_points VALUES (1, 1, 0, 0, 0, 123, 0, 0, 0, 0, 'legacy', 0, 0, 0, 'legacy', 0)")
                sqlite.execSQL("INSERT INTO road_events VALUES (1, 1, 0, 0, 0, 0, 'legacy', 0, 0, 0, 'legacy')")
                sqlite.execSQL("INSERT INTO fuel_logs VALUES (1, 1, 0, 0, 0, 0, 0, 'legacy')")
                sqlite.version = 1
            }
            val database = Room.databaseBuilder(context, RoadSenseDatabase::class.java, name)
                .addMigrations(RoadSenseDatabase.MIGRATION_1_2, RoadSenseDatabase.MIGRATION_2_3, RoadSenseDatabase.MIGRATION_3_4)
                .build()
            try {
                val dao = database.rideDao()
                val tracks = database.trackPointDao()
                val ride = dao.getRide(1)!!
                val point = tracks.getPointsForRide(1).single()
                assertEquals("legacy", ride.name)
                assertEquals(123.0, point.altitudeM!!, 0.0)
                assertEquals("LEGACY_UNKNOWN", point.altitudeReferenceSystem)
                assertNull(point.speedMeasured)
                assertEquals(1, database.roadEventDao().getEventsForRide(1).size)
                database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM fuel_logs").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }

                val active = ride.copy(id = 0, endTimeMs = 0, lastCheckpointMs = 0, isActive = true, recoveryState = "RECORDING")
                val id = dao.insertRide(active)
                val checkpoint = active.copy(id = id, lastCheckpointMs = 20, peakAccelG = 0.4f)
                tracks.flushPointsAndUpdateRide(listOf(point.copy(id = 0, rideId = id)), checkpoint, dao)
                assertEquals(0.4f, dao.getRide(id)!!.peakAccelG!!, 0f)
                tracks.flushPointsAndUpdateRide(emptyList(), checkpoint.copy(
                    endTimeMs = 30, lastCheckpointMs = 30, isActive = false, recoveryState = "COMPLETED"
                ), dao)
                tracks.flushPointsAndUpdateRide(listOf(point.copy(id = 0, rideId = id)), checkpoint, dao)
                assertEquals("COMPLETED", dao.getRide(id)!!.recoveryState)
                assertEquals(1, tracks.getPointsForRide(id).size)
            } finally {
                database.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }
}
