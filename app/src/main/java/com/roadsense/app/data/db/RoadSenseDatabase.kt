package com.roadsense.app.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface RideDao {
    @Insert
    suspend fun insertRide(ride: RideEntity): Long

    @Update
    suspend fun updateRide(ride: RideEntity)

    @Query("SELECT * FROM rides WHERE isActive = 0 ORDER BY startTimeMs DESC")
    fun observeCompletedRides(): Flow<List<RideEntity>>

    @Query("SELECT * FROM rides WHERE isActive = 1 LIMIT 1")
    suspend fun getActiveRide(): RideEntity?

    @Query("SELECT * FROM rides WHERE id = :rideId")
    fun observeRide(rideId: Long): Flow<RideEntity?>

    @Query("SELECT * FROM rides WHERE id = :rideId")
    suspend fun getRide(rideId: Long): RideEntity?

    @Query("DELETE FROM rides WHERE id = :rideId")
    suspend fun deleteRide(rideId: Long)

    @Query("UPDATE rides SET notes = :notes, name = :name WHERE id = :rideId")
    suspend fun updateRideMetadata(rideId: Long, name: String, notes: String)
}

@Dao
interface TrackPointDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBatch(points: List<TrackPointEntity>)

    @Query("SELECT * FROM track_points WHERE rideId = :rideId ORDER BY timestampMs ASC")
    suspend fun getPointsForRide(rideId: Long): List<TrackPointEntity>

    @Query("SELECT * FROM track_points WHERE rideId = :rideId ORDER BY timestampMs ASC")
    fun observePointsForRide(rideId: Long): Flow<List<TrackPointEntity>>
}

@Dao
interface RoadEventDao {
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

@Database(
    entities = [
        RideEntity::class,
        TrackPointEntity::class,
        RoadEventEntity::class,
        FuelLogEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class RoadSenseDatabase : RoomDatabase() {
    abstract fun rideDao(): RideDao
    abstract fun trackPointDao(): TrackPointDao
    abstract fun roadEventDao(): RoadEventDao
    abstract fun fuelLogDao(): FuelLogDao
}
