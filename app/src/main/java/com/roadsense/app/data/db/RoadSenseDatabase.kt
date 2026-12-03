package com.roadsense.app.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface RideDao {
    @Insert
    suspend fun insertRide(ride: RideEntity): Long

    @Update
    suspend fun updateRide(ride: RideEntity)

    @Query("SELECT * FROM rides WHERE isActive = 0 ORDER BY startTimeMs DESC")
    fun observeCompletedRides(): Flow<List<RideEntity>>

    @Query("SELECT * FROM rides WHERE isActive = 1 OR recoveryState IN ('INTERRUPTED', 'PAUSED') ORDER BY startTimeMs DESC LIMIT 1")
    suspend fun getInterruptedOrActiveRide(): RideEntity?

    @Query("SELECT * FROM rides WHERE id = :rideId")
    fun observeRide(rideId: Long): Flow<RideEntity?>

    @Query("SELECT * FROM rides WHERE id = :rideId")
    suspend fun getRide(rideId: Long): RideEntity?

    @Query("DELETE FROM rides WHERE id = :rideId")
    suspend fun deleteRide(rideId: Long)

    @Query("UPDATE rides SET notes = :notes, name = :name WHERE id = :rideId")
    suspend fun updateRideMetadata(rideId: Long, name: String, notes: String)

    @Query("UPDATE rides SET isActive = 0, recoveryState = CASE WHEN recoveryState = 'PAUSED' THEN 'PAUSED' ELSE 'INTERRUPTED' END WHERE isActive = 1 AND id != :excludeRideId")
    suspend fun markStaleActiveRidesInterrupted(excludeRideId: Long = -1L)
}

@Dao
interface TrackPointDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(points: List<TrackPointEntity>)

    @Query("SELECT * FROM track_points WHERE rideId = :rideId ORDER BY segmentIndex ASC, timestampMs ASC")
    suspend fun getPointsForRide(rideId: Long): List<TrackPointEntity>

    @Query("SELECT * FROM track_points WHERE rideId = :rideId ORDER BY segmentIndex ASC, timestampMs ASC")
    fun observePointsForRide(rideId: Long): Flow<List<TrackPointEntity>>

    @Transaction
    suspend fun flushPointsAndUpdateRide(
        points: List<TrackPointEntity>,
        ride: RideEntity,
        rideDao: RideDao,
        events: List<RoadEventEntity> = emptyList(),
        eventDao: RoadEventDao? = null
    ): Boolean {
        val current = rideDao.getRide(ride.id) ?: return false
        if (!current.isActive || current.endTimeMs > 0L || current.lastCheckpointMs >= ride.lastCheckpointMs) return false
        if (points.isNotEmpty()) insertBatch(points)
        if (events.isNotEmpty()) requireNotNull(eventDao).insertEvents(events)
        rideDao.updateRide(ride.copy(name = current.name, notes = current.notes))
        return true
    }
}

@Dao
interface RoadEventDao {
    @Insert
    suspend fun insertEvents(events: List<RoadEventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: RoadEventEntity): Long

    @Query("SELECT * FROM road_events WHERE rideId = :rideId ORDER BY timestampMs ASC")
    fun observeEventsForRide(rideId: Long): Flow<List<RoadEventEntity>>

    @Query("SELECT * FROM road_events WHERE rideId = :rideId ORDER BY timestampMs ASC")
    suspend fun getEventsForRide(rideId: Long): List<RoadEventEntity>
}

@Dao
interface FuelLogDao {
    @Insert
    suspend fun insertFuelLog(log: FuelLogEntity): Long

    @Query("SELECT * FROM fuel_logs ORDER BY timestampMs DESC")
    fun observeAllFuelLogs(): Flow<List<FuelLogEntity>>

    @Query("DELETE FROM fuel_logs WHERE id = :id")
    suspend fun deleteFuelLog(id: Long)
}

@Dao
interface BackupDao {
    @Query("SELECT * FROM rides WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun rides(afterId: Long, limit: Int): List<RideEntity>

    @Query("SELECT * FROM track_points WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun points(afterId: Long, limit: Int): List<TrackPointEntity>

    @Query("SELECT * FROM road_events WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun events(afterId: Long, limit: Int): List<RoadEventEntity>

    @Query("SELECT * FROM fuel_logs WHERE id > :afterId ORDER BY id LIMIT :limit")
    suspend fun fuelLogs(afterId: Long, limit: Int): List<FuelLogEntity>

    @Query("DELETE FROM rides")
    suspend fun clearRides()

    @Query("DELETE FROM fuel_logs")
    suspend fun clearFuelLogs()

    @Insert
    suspend fun insertRides(rows: List<RideEntity>)

    @Insert
    suspend fun insertPoints(rows: List<TrackPointEntity>)

    @Insert
    suspend fun insertFuelLogs(rows: List<FuelLogEntity>)
}

@Database(
    entities = [
        RideEntity::class,
        TrackPointEntity::class,
        RoadEventEntity::class,
        FuelLogEntity::class
    ],
    version = 4,
    exportSchema = true
)
abstract class RoadSenseDatabase : RoomDatabase() {
    abstract fun backupDao(): BackupDao
    abstract fun rideDao(): RideDao
    abstract fun trackPointDao(): TrackPointDao
    abstract fun roadEventDao(): RoadEventDao
    abstract fun fuelLogDao(): FuelLogDao

    companion object {
        /**
         * Non-destructive migration from v1 to v2.
         * Preserves all existing rides, track points, road events, and fuel logs,
         * marking legacy rides cleanly without fabricating corrected values.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS rides_new (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        vehicleType TEXT NOT NULL,
                        mountType TEXT NOT NULL DEFAULT 'UNKNOWN',
                        recordingConfig TEXT NOT NULL DEFAULT 'LEGACY',
                        dynamicsAvailability TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN',
                        roadIntelAvailability TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN',
                        recoveryState TEXT NOT NULL DEFAULT 'COMPLETED',
                        startTimeMs INTEGER NOT NULL,
                        endTimeMs INTEGER NOT NULL,
                        lastCheckpointMs INTEGER NOT NULL DEFAULT 0,
                        movingDurationMs INTEGER NOT NULL,
                        stoppedDurationMs INTEGER NOT NULL,
                        pausedDurationMs INTEGER NOT NULL DEFAULT 0,
                        distanceMeters REAL NOT NULL,
                        avgSpeedKmh REAL NOT NULL,
                        maxSpeedKmh REAL NOT NULL,
                        maxLeftLeanDeg REAL,
                        maxRightLeanDeg REAL,
                        peakAccelG REAL,
                        peakBrakingG REAL,
                        peakLateralG REAL,
                        elevationGainM REAL,
                        elevationLossM REAL,
                        minAltM REAL,
                        maxAltM REAL,
                        comfortScore INTEGER,
                        potholeCount INTEGER,
                        bumpCount INTEGER,
                        roughDistanceM REAL,
                        smoothDistanceM REAL,
                        notes TEXT NOT NULL,
                        powerProfile TEXT NOT NULL,
                        isActive INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO rides_new (
                        id, name, vehicleType, mountType, recordingConfig,
                        dynamicsAvailability, roadIntelAvailability, recoveryState,
                        startTimeMs, endTimeMs, lastCheckpointMs,
                        movingDurationMs, stoppedDurationMs, pausedDurationMs,
                        distanceMeters, avgSpeedKmh, maxSpeedKmh,
                        maxLeftLeanDeg, maxRightLeanDeg, peakAccelG, peakBrakingG, peakLateralG,
                        elevationGainM, elevationLossM, minAltM, maxAltM,
                        comfortScore, potholeCount, bumpCount, roughDistanceM, smoothDistanceM,
                        notes, powerProfile, isActive
                    )
                    SELECT
                        id, name, vehicleType, 'UNKNOWN', 'LEGACY',
                        'LEGACY_UNKNOWN', 'LEGACY_UNKNOWN',
                        CASE WHEN isActive = 1 THEN 'INTERRUPTED' ELSE 'COMPLETED' END,
                        startTimeMs, endTimeMs, endTimeMs,
                        movingDurationMs, stoppedDurationMs, 0,
                        distanceMeters, avgSpeedKmh, maxSpeedKmh,
                        maxLeftLeanDeg, maxRightLeanDeg, peakAccelG, peakBrakingG, NULL,
                        elevationGainM, elevationLossM, minAltM, maxAltM,
                        comfortScore, potholeCount, bumpCount, roughDistanceM, smoothDistanceM,
                        notes, powerProfile, 0
                    FROM rides
                    """.trimIndent()
                )
                // Copy the children before replacing their parent. DROP TABLE can cascade
                // when the database connection already has foreign-key enforcement enabled.
                db.execSQL("CREATE TEMP TABLE legacy_track_points AS SELECT * FROM track_points")
                db.execSQL("CREATE TEMP TABLE legacy_road_events AS SELECT * FROM road_events")
                db.execSQL("DROP TABLE track_points")
                db.execSQL("DROP TABLE road_events")
                db.execSQL("DROP TABLE rides")
                db.execSQL("ALTER TABLE rides_new RENAME TO rides")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS track_points_new (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        rideId INTEGER NOT NULL,
                        segmentIndex INTEGER NOT NULL DEFAULT 0,
                        timestampMs INTEGER NOT NULL,
                        elapsedRealtimeNanos INTEGER NOT NULL DEFAULT 0,
                        lat REAL NOT NULL,
                        lon REAL NOT NULL,
                        altitudeM REAL,
                        verticalAccuracyM REAL,
                        speedMs REAL NOT NULL,
                        speedAccuracyMps REAL,
                        bearingDeg REAL NOT NULL,
                        bearingAccuracyDeg REAL,
                        accuracyM REAL NOT NULL,
                        leanAngleDeg REAL,
                        leanConfidence TEXT NOT NULL,
                        accelLongG REAL,
                        accelLatG REAL,
                        accelVertG REAL,
                        roadQuality TEXT NOT NULL,
                        measurementSource TEXT NOT NULL DEFAULT 'LEGACY',
                        isDeadReckoned INTEGER NOT NULL,
                        FOREIGN KEY(rideId) REFERENCES rides(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO track_points_new (
                        id, rideId, segmentIndex, timestampMs, elapsedRealtimeNanos,
                        lat, lon, altitudeM, verticalAccuracyM, speedMs, speedAccuracyMps,
                        bearingDeg, bearingAccuracyDeg, accuracyM,
                        leanAngleDeg, leanConfidence, accelLongG, accelLatG, accelVertG,
                        roadQuality, measurementSource, isDeadReckoned
                    )
                    SELECT
                        id, rideId, 0, timestampMs, 0,
                        lat, lon, altitudeM, NULL, speedMs, NULL,
                        bearingDeg, NULL, accuracyM,
                        leanAngleDeg, leanConfidence, accelLongG, accelLatG, accelVertG,
                        roadQuality, 'LEGACY', isDeadReckoned
                    FROM legacy_track_points
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE legacy_track_points")
                db.execSQL("ALTER TABLE track_points_new RENAME TO track_points")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_track_points_rideId ON track_points(rideId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_track_points_timestampMs ON track_points(timestampMs)")
                db.execSQL(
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
                db.execSQL(
                    """
                    INSERT INTO road_events (
                        id, rideId, timestampMs, lat, lon, speedMs, eventType,
                        severity, confidence, peakVerticalG, waveformCsv
                    )
                    SELECT id, rideId, timestampMs, lat, lon, speedMs, eventType,
                        severity, confidence, peakVerticalG, waveformCsv
                    FROM legacy_road_events
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE legacy_road_events")
                db.execSQL("CREATE INDEX index_road_events_rideId ON road_events(rideId)")
            }
        }

        /**
         * Non-destructive migration from v2 to v3.
         * Adds nullable altitude/geoid/sustained-peak/provenance columns while marking
         * existing rides and track points as LEGACY_UNKNOWN without inventing values.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE rides ADD COLUMN instantaneousPeakAccelG REAL")
                db.execSQL("ALTER TABLE rides ADD COLUMN instantaneousPeakBrakingG REAL")
                db.execSQL("ALTER TABLE rides ADD COLUMN dynamicsSource TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'")
                db.execSQL("ALTER TABLE rides ADD COLUMN altitudeReferenceSystem TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'")
                db.execSQL("ALTER TABLE rides ADD COLUMN geoidSeparationM REAL")
                db.execSQL("ALTER TABLE rides ADD COLUMN appliedGeoidCorrectionM REAL")

                db.execSQL("ALTER TABLE track_points ADD COLUMN ellipsoidalAltitudeM REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN mslAltitudeM REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN mslAccuracyM REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN geoidSeparationM REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN appliedGeoidCorrectionM REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN filteredElevationM REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN altitudeSource TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'")
                db.execSQL("ALTER TABLE track_points ADD COLUMN altitudeReferenceSystem TEXT NOT NULL DEFAULT 'LEGACY_UNKNOWN'")
                db.execSQL("ALTER TABLE track_points ADD COLUMN roadGradientPct REAL")
            }
        }
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE rides ADD COLUMN comfortSum REAL")
                db.execSQL("ALTER TABLE rides ADD COLUMN comfortWindowCount INTEGER")
                db.execSQL("ALTER TABLE rides ADD COLUMN recordingCalibration TEXT")
                db.execSQL("ALTER TABLE rides ADD COLUMN validMountedPoints INTEGER")
                db.execSQL("ALTER TABLE rides ADD COLUMN unavailableMountedPoints INTEGER")
                db.execSQL("ALTER TABLE track_points ADD COLUMN speedMeasured INTEGER")
                db.execSQL("ALTER TABLE track_points ADD COLUMN bearingMeasured INTEGER")
                db.execSQL("ALTER TABLE track_points ADD COLUMN idealizedGnssLeanDeg REAL")
                db.execSQL("ALTER TABLE track_points ADD COLUMN mountedDynamicsAvailable INTEGER")
                db.execSQL("ALTER TABLE track_points ADD COLUMN accelerationSource TEXT")
                db.execSQL("UPDATE track_points SET idealizedGnssLeanDeg = leanAngleDeg, leanAngleDeg = NULL WHERE leanConfidence = 'IDEALIZED_GNSS'")
            }
        }
    }
}
