package com.roadsense.app.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "rides")
data class RideEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val vehicleType: String,
    val startTimeMs: Long,
    val endTimeMs: Long = 0L,
    val movingDurationMs: Long = 0L,
    val stoppedDurationMs: Long = 0L,
    val distanceMeters: Double = 0.0,
    val avgSpeedKmh: Float = 0f,
    val maxSpeedKmh: Float = 0f,
    val maxLeftLeanDeg: Float = 0f,
    val maxRightLeanDeg: Float = 0f,
    val peakAccelG: Float = 0f,
    val peakBrakingG: Float = 0f,
    val elevationGainM: Float = 0f,
    val elevationLossM: Float = 0f,
    val minAltM: Float = 0f,
    val maxAltM: Float = 0f,
    val comfortScore: Int = 100,
    val potholeCount: Int = 0,
    val bumpCount: Int = 0,
    val roughDistanceM: Double = 0.0,
    val smoothDistanceM: Double = 0.0,
    val notes: String = "",
    val powerProfile: String = "BALANCED",
    val isActive: Boolean = false
)

@Entity(
    tableName = "track_points",
    foreignKeys = [
        ForeignKey(
            entity = RideEntity::class,
            parentColumns = ["id"],
            childColumns = ["rideId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("rideId"), Index("timestampMs")]
)
data class TrackPointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val rideId: Long,
    val timestampMs: Long,
    val lat: Double,
    val lon: Double,
    val altitudeM: Double,
    val speedMs: Float,
    val bearingDeg: Float,
    val accuracyM: Float,
    val leanAngleDeg: Float,
    val leanConfidence: String,
    val accelLongG: Float,
    val accelLatG: Float,
    val accelVertG: Float,
    val roadQuality: String,
    val isDeadReckoned: Boolean
)

@Entity(
    tableName = "road_events",
    foreignKeys = [
        ForeignKey(
            entity = RideEntity::class,
            parentColumns = ["id"],
            childColumns = ["rideId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("rideId")]
)
data class RoadEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val rideId: Long,
    val timestampMs: Long,
    val lat: Double,
    val lon: Double,
    val speedMs: Float,
    val eventType: String,
    val severity: Float,
    val confidence: Float,
    val peakVerticalG: Float,
    val waveformCsv: String
)

@Entity(tableName = "fuel_logs")
data class FuelLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val rideId: Long? = null,
    val timestampMs: Long,
    val odometerKm: Double,
    val liters: Float,
    val pricePerLiter: Float,
    val totalCost: Float,
    val notes: String = ""
)
