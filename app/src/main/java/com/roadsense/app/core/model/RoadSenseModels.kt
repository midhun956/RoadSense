package com.roadsense.app.core.model

import kotlinx.serialization.Serializable

enum class VehicleType {
    TWO_WHEELER,
    FOUR_WHEELER
}

enum class MountType {
    PORTRAIT,
    LANDSCAPE,
    ANGLED,
    HANDLEBAR,
    DASHBOARD,
    POCKET
}

enum class PowerProfile {
    BATTERY_SAVER,
    BALANCED,
    MAXIMUM_PRECISION
}

enum class AppThemeMode {
    DARK,
    DAYLIGHT,
    AMOLED,
    AUTO
}

enum class UnitSystem {
    METRIC,
    IMPERIAL
}

enum class CockpitMode {
    TELEMETRY,
    ROAD,
    HYBRID,
    MINIMAL
}

enum class MeasurementIntegrity {
    DIRECT_HARDWARE,
    DERIVED_CALCULATION,
    EXTERNAL_GEOGRAPHIC,
    EXPERIMENTAL_ESTIMATE
}

enum class MeasurementConfidence {
    UNAVAILABLE,
    LOW,
    MEDIUM,
    HIGH
}

enum class RoadSurfaceQuality {
    SMOOTH,
    MODERATE,
    ROUGH,
    UNKNOWN
}

enum class RoadEventType {
    POTHOLE,
    SPEED_BREAKER,
    BUMP,
    ROUGH_PATCH
}

enum class ThermalLevel {
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL
}

enum class GnssFixStatus {
    DISABLED,
    NO_PERMISSION,
    SEARCHING,
    FIX_2D,
    FIX_3D,
    DEAD_RECKONING
}

enum class RecordingState {
    IDLE,
    RECORDING,
    PAUSED
}

@Serializable
data class MountingCalibration(
    val isCalibrated: Boolean = false,
    val vehicleType: VehicleType = VehicleType.TWO_WHEELER,
    val mountType: MountType = MountType.HANDLEBAR,
    val qx: Float = 0f,
    val qy: Float = 0f,
    val qz: Float = 0f,
    val qw: Float = 1f,
    val gyroBiasX: Float = 0f,
    val gyroBiasY: Float = 0f,
    val gyroBiasZ: Float = 0f,
    val baselineGravityX: Float = 0f,
    val baselineGravityY: Float = 0f,
    val baselineGravityZ: Float = 9.81f,
    val idleVibrationRms: Float = 0f,
    val calibratedAtMs: Long = 0L
) {
    val isFixedMount: Boolean
        get() = mountType != MountType.POCKET
}

data class GnssState(
    val fixStatus: GnssFixStatus = GnssFixStatus.SEARCHING,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val altitudeM: Double = 0.0,
    val hasAltitude: Boolean = false,
    val speedMs: Float = 0f,
    val bearingDeg: Float = 0f,
    val hasBearing: Boolean = false,
    val accuracyM: Float = 0f,
    val satellitesUsed: Int = 0,
    val satellitesInView: Int = 0,
    val timestampMs: Long = 0L,
    val elapsedRealtimeNanos: Long = 0L
)

data class VehicleDynamicsState(
    val speedKmh: Float = 0f,
    val headingDeg: Float = 0f,
    val leanAngleDeg: Float = 0f,
    val maxLeftLeanDeg: Float = 0f,
    val maxRightLeanDeg: Float = 0f,
    val leanConfidence: MeasurementConfidence = MeasurementConfidence.UNAVAILABLE,
    val rollDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val yawRateDegPerSec: Float = 0f,
    val longitudinalG: Float = 0f,
    val lateralG: Float = 0f,
    val verticalG: Float = 0f,
    val combinedG: Float = 0f,
    val peakAccelG: Float = 0f,
    val peakBrakingG: Float = 0f,
    val peakLateralG: Float = 0f,
    val roadGradientPct: Float = 0f,
    val gradientConfidence: MeasurementConfidence = MeasurementConfidence.UNAVAILABLE,
    val roadSurface: RoadSurfaceQuality = RoadSurfaceQuality.UNKNOWN,
    val mountShiftedWarning: Boolean = false,
    val isDeadReckoned: Boolean = false,
    val deadReckoningDriftM: Float = 0f
)

data class PowerHealthState(
    val powerProfile: PowerProfile = PowerProfile.BALANCED,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val batteryTempC: Float = 25f,
    val thermalLevel: ThermalLevel = ThermalLevel.NONE,
    val systemBatterySaver: Boolean = false
)

data class ActiveRideStats(
    val rideId: Long = 0L,
    val state: RecordingState = RecordingState.IDLE,
    val distanceMeters: Double = 0.0,
    val totalDurationMs: Long = 0L,
    val movingDurationMs: Long = 0L,
    val stoppedDurationMs: Long = 0L,
    val avgSpeedKmh: Float = 0f,
    val maxSpeedKmh: Float = 0f,
    val elevationGainM: Float = 0f,
    val elevationLossM: Float = 0f,
    val potholeCount: Int = 0,
    val bumpCount: Int = 0,
    val comfortScore: Int = 100
)

enum class TelemetryCardType(val label: String, val twoWheelerOnly: Boolean = false) {
    LEAN_ANGLE("Lean angle", twoWheelerOnly = true),
    G_FORCE("G-force"),
    LONGITUDINAL_G("Accel / Braking"),
    LATERAL_G("Lateral G"),
    ALTITUDE("Altitude"),
    ROAD_GRADIENT("Gradient"),
    ROAD_SURFACE("Road surface"),
    AVG_SPEED("Avg. speed"),
    MAX_SPEED("Max speed"),
    TRIP_DISTANCE("Distance"),
    RIDE_DURATION("Ride time"),
    MOVING_DURATION("Moving time")
}
