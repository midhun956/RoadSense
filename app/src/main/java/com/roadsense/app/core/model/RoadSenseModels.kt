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

enum class RecordingConfig {
    POCKET_BASIC,
    POCKET_ENHANCED,
    FIXED_MOUNT
}

enum class PowerProfile {
    BATTERY_SAVER,
    BALANCED,
    MAXIMUM_PRECISION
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

enum class AvailabilityState {
    AVAILABLE,
    ESTIMATED,
    LOW_CONFIDENCE,
    UNAVAILABLE,
    UNSUPPORTED_HARDWARE,
    UNCALIBRATED,
    STALE,
    DISABLED_BY_USER,
    DISABLED_BY_POWER_POLICY,
    REQUIRES_FIXED_MOUNT,
    INSUFFICIENT_DATA,
    LEGACY_UNKNOWN;

    val isUsable: Boolean
        get() = this == AVAILABLE || this == ESTIMATED || this == LOW_CONFIDENCE
}

enum class MeasurementSource {
    DIRECT_HARDWARE,
    DERIVED_CALCULATION,
    GNSS_ESTIMATE,
    EXPERIMENTAL_ESTIMATE,
    EXTERNAL_GEOGRAPHIC,
    UNAVAILABLE
}

enum class HeadingSource {
    GNSS_COURSE,
    MAGNETIC_NORTH,
    RELATIVE_GYRO,
    UNAVAILABLE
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
    ROUGH_PATCH,
    UNKNOWN_IMPACT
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
    STALE,
    LOST,
    INERTIAL_SPEED_ESTIMATE
}

enum class GnssFreshness {
    ACQUIRING,
    FRESH,
    STALE,
    LOST,
    UNAVAILABLE
}

enum class AltitudeReferenceSystem {
    MSL_ORTHOMETRIC,
    WGS84_ELLIPSOID,
    RELATIVE,
    LEGACY_UNKNOWN
}

enum class AltitudeConversionStatus {
    NATIVE_MSL,
    CONVERTED_OFFLINE_GEOID,
    ELLIPSOID_FALLBACK,
    FAILED_CONVERSION,
    UNAVAILABLE
}

data class AltitudeMeasurement(
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val ellipsoidalAltitudeM: Double? = null,
    val mslAltitudeM: Double? = null,
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val ellipsoidalVerticalAccuracyM: Float? = null,
    val mslVerticalAccuracyM: Float? = null,
    val altitudeSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val referenceSystem: AltitudeReferenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID,
    val conversionStatus: AltitudeConversionStatus = AltitudeConversionStatus.UNAVAILABLE,
    val geoidModelName: String? = null,
    val timestampMs: Long = 0L,
    val availability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val confidence: MeasurementConfidence = MeasurementConfidence.UNAVAILABLE
) {
    val primaryAltitudeM: Double?
        get() = mslAltitudeM ?: ellipsoidalAltitudeM

    val primaryVerticalAccuracyM: Float?
        get() = if (mslAltitudeM != null) mslVerticalAccuracyM else ellipsoidalVerticalAccuracyM
}

enum class RecordingState {
    IDLE,
    STARTING,
    RECORDING,
    PAUSED,
    STOPPING,
    INTERRUPTED,
    RECOVERING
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
    val freshness: GnssFreshness = GnssFreshness.ACQUIRING,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val hasPosition: Boolean = false,
    val altitudeM: Double? = null,
    val ellipsoidalAltitudeM: Double? = null,
    val mslAltitudeM: Double? = null,
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val ellipsoidalVerticalAccuracyM: Float? = null,
    val verticalAccuracyM: Float? = null,
    val mslVerticalAccuracyM: Float? = null,
    val altitudeSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val altitudeReferenceSystem: AltitudeReferenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID,
    val altitudeConversionStatus: AltitudeConversionStatus = AltitudeConversionStatus.UNAVAILABLE,
    val geoidModelName: String? = null,
    val speedMs: Float = 0f,
    val hasSpeed: Boolean = false,
    val estimatedSpeedMs: Float? = null,
    val isSpeedEstimated: Boolean = false,
    val speedAccuracyMps: Float? = null,
    val bearingDeg: Float = 0f,
    val hasBearing: Boolean = false,
    val bearingAccuracyDeg: Float? = null,
    val accuracyM: Float = 0f,
    val satellitesUsed: Int = 0,
    val satellitesInView: Int = 0,
    val timestampMs: Long = 0L,
    val elapsedRealtimeNanos: Long = 0L,
    val sampleAgeMs: Long = 0L
) {
    /** Measured GNSS Doppler speed if available, else validated coordinate-based estimate. */
    val resolvedSpeedMs: Float?
        get() = when {
            hasSpeed && speedMs.isFinite() && speedMs >= 0f -> speedMs
            estimatedSpeedMs != null && estimatedSpeedMs.isFinite() && estimatedSpeedMs >= 0f -> estimatedSpeedMs
            else -> null
        }
}

/**
 * Independent basic GNSS telemetry pipeline usable without SensorFusionEngine (e.g. Minimal mode & Pocket Basic).
 */
data class BasicGnssTelemetry(
    val speedKmh: Float? = null,
    val speedAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val isSpeedEstimated: Boolean = false,
    val courseDeg: Float? = null,
    val altitudeM: Double? = null,
    val altitudeReferenceSystem: AltitudeReferenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID,
    val accuracyM: Float? = null,
    val speedAccuracyKmh: Float? = null,
    val freshness: GnssFreshness = GnssFreshness.ACQUIRING,
    val sampleAgeMs: Long = 0L
)

data class VehicleDynamicsState(
    val speedKmh: Float? = null,
    val speedSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val headingDeg: Float? = null,
    val headingSource: HeadingSource = HeadingSource.UNAVAILABLE,
    val leanAngleDeg: Float? = null,
    val maxLeftLeanDeg: Float? = null,
    val maxRightLeanDeg: Float? = null,
    val leanConfidence: MeasurementConfidence = MeasurementConfidence.UNAVAILABLE,
    val leanAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val leanSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val leanUnavailableReason: String? = null,
    val rollDeg: Float? = null,
    val pitchDeg: Float? = null,
    val horizonAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val horizonUnavailableReason: String? = null,
    val yawRateDegPerSec: Float? = null,
    val longitudinalG: Float? = null,
    val lateralG: Float? = null,
    val verticalG: Float? = null,
    val combinedG: Float? = null,
    val gForceAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val gForceSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val gForceUnavailableReason: String? = null,
    val peakAccelG: Float? = null,
    val peakBrakingG: Float? = null,
    val peakLateralG: Float? = null,
    val instantaneousPeakAccelG: Float? = null,
    val instantaneousPeakBrakingG: Float? = null,
    val sustainedLongG: Float? = null,
    val impactActive: Boolean = false,
    val estimatedInertialBiasMps2: Float? = null,
    val gnssAccelEstG: Float? = null,
    val dynamicsConfidence: MeasurementConfidence = MeasurementConfidence.UNAVAILABLE,
    val turnRadiusM: Float? = null,
    val filteredElevationM: Double? = null,
    val verticalSpeedMs: Float? = null,
    val roadGradientPct: Float? = null,
    val gradientConfidence: MeasurementConfidence = MeasurementConfidence.UNAVAILABLE,
    val gradientAvailability: AvailabilityState = AvailabilityState.INSUFFICIENT_DATA,
    val roadSurface: RoadSurfaceQuality = RoadSurfaceQuality.UNKNOWN,
    val roadSurfaceAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val roadSurfaceUnavailableReason: String? = null,
    val mountShiftedWarning: Boolean = false,
    val isInertialSpeedEstimate: Boolean = false,
    val inertialUncertaintyKmh: Float = 0f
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
    val recordingConfig: RecordingConfig = RecordingConfig.FIXED_MOUNT,
    val distanceMeters: Double = 0.0,
    val totalDurationMs: Long = 0L,
    val movingDurationMs: Long = 0L,
    val pausedDurationMs: Long = 0L,
    val stoppedDurationMs: Long = 0L,
    val avgSpeedKmh: Float = 0f,
    val maxSpeedKmh: Float = 0f,
    val elevationGainM: Float? = null,
    val elevationLossM: Float? = null,
    val potholeCount: Int? = null,
    val bumpCount: Int? = null,
    val comfortScore: Int? = null,
    val roadIntelAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE,
    val dynamicsAvailability: AvailabilityState = AvailabilityState.UNAVAILABLE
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
