package com.roadsense.app.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Entity(tableName = "rides")
@Serializable
data class RideEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val vehicleType: String,
    val mountType: String = "HANDLEBAR",
    val recordingConfig: String = "FIXED_MOUNT",
    val dynamicsAvailability: String = "UNAVAILABLE",
    val roadIntelAvailability: String = "UNAVAILABLE",
    val recoveryState: String = "COMPLETED",
    val startTimeMs: Long,
    val endTimeMs: Long = 0L,
    val lastCheckpointMs: Long = 0L,
    val movingDurationMs: Long = 0L,
    val stoppedDurationMs: Long = 0L,
    val pausedDurationMs: Long = 0L,
    val distanceMeters: Double = 0.0,
    val avgSpeedKmh: Float = 0f,
    val maxSpeedKmh: Float = 0f,
    val maxLeftLeanDeg: Float? = null,
    val maxRightLeanDeg: Float? = null,
    val peakAccelG: Float? = null,
    val peakBrakingG: Float? = null,
    val peakLateralG: Float? = null,
    val instantaneousPeakAccelG: Float? = null,
    val instantaneousPeakBrakingG: Float? = null,
    val dynamicsSource: String = "LEGACY_UNKNOWN",
    val elevationGainM: Float? = null,
    val elevationLossM: Float? = null,
    val minAltM: Float? = null,
    val maxAltM: Float? = null,
    val altitudeReferenceSystem: String = "LEGACY_UNKNOWN",
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val comfortScore: Int? = null,
    val comfortSum: Double? = null,
    val comfortWindowCount: Int? = null,
    val recordingCalibration: String? = null,
    val validMountedPoints: Int? = null,
    val unavailableMountedPoints: Int? = null,
    val potholeCount: Int? = null,
    val bumpCount: Int? = null,
    val roughDistanceM: Double? = null,
    val smoothDistanceM: Double? = null,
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
@Serializable
data class TrackPointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val rideId: Long,
    val segmentIndex: Int = 0,
    val timestampMs: Long,
    val elapsedRealtimeNanos: Long = 0L,
    val lat: Double,
    val lon: Double,
    val altitudeM: Double? = null,
    val ellipsoidalAltitudeM: Double? = null,
    val mslAltitudeM: Double? = null,
    val verticalAccuracyM: Float? = null,
    val mslAccuracyM: Float? = null,
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val filteredElevationM: Double? = null,
    val altitudeSource: String = "LEGACY_UNKNOWN",
    val altitudeReferenceSystem: String = "LEGACY_UNKNOWN",
    val roadGradientPct: Float? = null,
    val speedMs: Float,
    val speedAccuracyMps: Float? = null,
    val speedMeasured: Boolean? = null,
    val bearingDeg: Float,
    val bearingAccuracyDeg: Float? = null,
    val bearingMeasured: Boolean? = null,
    val idealizedGnssLeanDeg: Float? = null,
    val mountedDynamicsAvailable: Boolean? = null,
    val accelerationSource: String? = null,
    val accuracyM: Float,
    val leanAngleDeg: Float? = null,
    val leanConfidence: String = "UNAVAILABLE",
    val accelLongG: Float? = null,
    val accelLatG: Float? = null,
    val accelVertG: Float? = null,
    val roadQuality: String = "UNKNOWN",
    val measurementSource: String = "GNSS_ESTIMATE",
    val isDeadReckoned: Boolean = false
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
@Serializable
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
@Serializable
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
