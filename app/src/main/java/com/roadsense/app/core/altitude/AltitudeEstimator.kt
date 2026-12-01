package com.roadsense.app.core.altitude

import android.content.Context
import android.location.Location
import android.location.altitude.AltitudeConverter
import android.os.Build
import androidx.core.location.LocationCompat
import com.roadsense.app.core.model.AltitudeConversionStatus
import com.roadsense.app.core.model.AltitudeMeasurement
import com.roadsense.app.core.model.AltitudeReferenceSystem
import com.roadsense.app.core.model.AvailabilityState
import com.roadsense.app.core.model.MeasurementConfidence
import com.roadsense.app.core.model.MeasurementSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Centralized worldwide offline altitude & geoid separation estimator.
 *
 * Hierarchy:
 * 1. Native provider MSL altitude (LocationCompat.hasMslAltitude).
 * 2. Offline geoid conversion via AndroidX AltitudeConverterCompat (delegates to
 *    platform AltitudeConverter on API 34+ and bundled offline geoid tiles on API 29-33).
 * 3. Clearly labelled WGS84 ellipsoidal fallback if conversion is unavailable.
 *
 * Equations (evaluated on the same original Location sample):
 * - Geoid separation N = h_ellipsoid - H_msl
 * - Applied correction = H_msl - h_ellipsoid = -N
 * - H_msl = h_ellipsoid - N
 */
class AltitudeEstimator(private val context: Context) {

    private val conversionMutex = Mutex()
    private val platformAltitudeConverter: AltitudeConverter? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            AltitudeConverter()
        } else null
    }

    @Volatile
    private var cachedLat: Double = Double.NaN

    @Volatile
    private var cachedLon: Double = Double.NaN

    @Volatile
    private var cachedSeparationM: Double = Double.NaN

    @Volatile
    private var cachedMslAccuracyDeltaM: Float? = null

    suspend fun estimateFromLocation(location: Location): AltitudeMeasurement {
        if (!location.hasAltitude() || !location.altitude.isFinite()) {
            return AltitudeMeasurement(
                latitude = location.latitude,
                longitude = location.longitude,
                timestampMs = location.time,
                availability = AvailabilityState.UNAVAILABLE,
                confidence = MeasurementConfidence.UNAVAILABLE
            )
        }

        val h = location.altitude
        val ellipAcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasVerticalAccuracy()) {
            location.verticalAccuracyMeters.takeIf { it.isFinite() && it >= 0f }
        } else null

        val conf = confidenceFromAccuracy(ellipAcc)

        // 1. Native provider MSL altitude (already attached by GNSS/provider)
        if (LocationCompat.hasMslAltitude(location)) {
            val nativeMsl = LocationCompat.getMslAltitudeMeters(location)
            if (nativeMsl.isFinite()) {
                val mslAcc = if (LocationCompat.hasMslAltitudeAccuracy(location)) {
                    LocationCompat.getMslAltitudeAccuracyMeters(location).takeIf { it.isFinite() && it >= 0f }
                } else null
                val separation = computeGeoidSeparation(ellipsoidalM = h, mslM = nativeMsl)
                val correction = computeAppliedCorrection(ellipsoidalM = h, mslM = nativeMsl)
                return AltitudeMeasurement(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    ellipsoidalAltitudeM = h,
                    mslAltitudeM = nativeMsl,
                    geoidSeparationM = separation,
                    appliedGeoidCorrectionM = correction,
                    ellipsoidalVerticalAccuracyM = ellipAcc,
                    mslVerticalAccuracyM = mslAcc,
                    altitudeSource = MeasurementSource.DIRECT_HARDWARE,
                    referenceSystem = AltitudeReferenceSystem.MSL_ORTHOMETRIC,
                    conversionStatus = AltitudeConversionStatus.NATIVE_MSL,
                    geoidModelName = "Platform Provider (Inferred)",
                    timestampMs = location.time,
                    availability = AvailabilityState.AVAILABLE,
                    confidence = confidenceFromAccuracy(mslAcc ?: ellipAcc)
                )
            }
        }

        // 2. Spatial geoid separation cache (within ~0.001 deg ~110 m, geoid undulation varies < 1 cm)
        val lat = location.latitude
        val lon = location.longitude
        if (isCacheHit(lat, lon)) {
            val sep = cachedSeparationM
            val msl = applyGeoidSeparation(ellipsoidalM = h, geoidSeparationM = sep)
            val mslAcc = combineVerticalAccuracy(ellipAcc, cachedMslAccuracyDeltaM)
            return AltitudeMeasurement(
                latitude = lat,
                longitude = lon,
                ellipsoidalAltitudeM = h,
                mslAltitudeM = msl,
                geoidSeparationM = sep,
                appliedGeoidCorrectionM = -sep,
                ellipsoidalVerticalAccuracyM = ellipAcc,
                mslVerticalAccuracyM = mslAcc,
                altitudeSource = MeasurementSource.EXTERNAL_GEOGRAPHIC,
                referenceSystem = AltitudeReferenceSystem.MSL_ORTHOMETRIC,
                conversionStatus = AltitudeConversionStatus.CONVERTED_OFFLINE_GEOID,
                geoidModelName = "AndroidX Offline Geoid",
                timestampMs = location.time,
                availability = AvailabilityState.AVAILABLE,
                confidence = confidenceFromAccuracy(mslAcc ?: ellipAcc)
            )
        }

        // 3. Offline geoid conversion off the main UI thread on a cloned Location
        return withContext(Dispatchers.IO) {
            conversionMutex.withLock {
                // Re-check cache after acquiring mutex
                if (isCacheHit(lat, lon)) {
                    val sep = cachedSeparationM
                    val msl = applyGeoidSeparation(ellipsoidalM = h, geoidSeparationM = sep)
                    val mslAcc = combineVerticalAccuracy(ellipAcc, cachedMslAccuracyDeltaM)
                    return@withLock AltitudeMeasurement(
                        latitude = lat,
                        longitude = lon,
                        ellipsoidalAltitudeM = h,
                        mslAltitudeM = msl,
                        geoidSeparationM = sep,
                        appliedGeoidCorrectionM = -sep,
                        ellipsoidalVerticalAccuracyM = ellipAcc,
                        mslVerticalAccuracyM = mslAcc,
                        altitudeSource = MeasurementSource.EXTERNAL_GEOGRAPHIC,
                        referenceSystem = AltitudeReferenceSystem.MSL_ORTHOMETRIC,
                        conversionStatus = AltitudeConversionStatus.CONVERTED_OFFLINE_GEOID,
                        geoidModelName = "AndroidX Offline Geoid",
                        timestampMs = location.time,
                        availability = AvailabilityState.AVAILABLE,
                        confidence = confidenceFromAccuracy(mslAcc ?: ellipAcc)
                    )
                }

                val converted = runCatching {
                    val copy = Location(location)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        platformAltitudeConverter?.addMslAltitudeToLocation(context.applicationContext, copy)
                    } else {
                        // Optional AndroidX AltitudeConverterCompat when core-location-altitude is linked
                        val clazz = Class.forName("androidx.core.location.altitude.AltitudeConverterCompat")
                        val method = clazz.getMethod("addMslAltitudeToLocation", Context::class.java, Location::class.java)
                        method.invoke(null, context.applicationContext, copy)
                    }
                    copy
                }.getOrNull()

                if (converted != null && LocationCompat.hasMslAltitude(converted)) {
                    val msl = LocationCompat.getMslAltitudeMeters(converted)
                    if (msl.isFinite()) {
                        val mslAcc = if (LocationCompat.hasMslAltitudeAccuracy(converted)) {
                            LocationCompat.getMslAltitudeAccuracyMeters(converted).takeIf { it.isFinite() && it >= 0f }
                        } else null
                        val sep = computeGeoidSeparation(ellipsoidalM = h, mslM = msl)
                        cachedLat = lat
                        cachedLon = lon
                        cachedSeparationM = sep
                        cachedMslAccuracyDeltaM = mslAcc
                        return@withLock AltitudeMeasurement(
                            latitude = lat,
                            longitude = lon,
                            ellipsoidalAltitudeM = h,
                            mslAltitudeM = msl,
                            geoidSeparationM = sep,
                            appliedGeoidCorrectionM = -sep,
                            ellipsoidalVerticalAccuracyM = ellipAcc,
                            mslVerticalAccuracyM = mslAcc,
                            altitudeSource = MeasurementSource.EXTERNAL_GEOGRAPHIC,
                            referenceSystem = AltitudeReferenceSystem.MSL_ORTHOMETRIC,
                            conversionStatus = AltitudeConversionStatus.CONVERTED_OFFLINE_GEOID,
                            geoidModelName = "AndroidX Offline Geoid",
                            timestampMs = location.time,
                            availability = AvailabilityState.AVAILABLE,
                            confidence = confidenceFromAccuracy(mslAcc ?: ellipAcc)
                        )
                    }
                }

                // 4. Clearly labelled WGS84 ellipsoidal fallback
                AltitudeMeasurement(
                    latitude = lat,
                    longitude = lon,
                    ellipsoidalAltitudeM = h,
                    mslAltitudeM = null,
                    geoidSeparationM = null,
                    appliedGeoidCorrectionM = null,
                    ellipsoidalVerticalAccuracyM = ellipAcc,
                    mslVerticalAccuracyM = null,
                    altitudeSource = MeasurementSource.DIRECT_HARDWARE,
                    referenceSystem = AltitudeReferenceSystem.WGS84_ELLIPSOID,
                    conversionStatus = if (converted == null) {
                        AltitudeConversionStatus.FAILED_CONVERSION
                    } else {
                        AltitudeConversionStatus.ELLIPSOID_FALLBACK
                    },
                    geoidModelName = null,
                    timestampMs = location.time,
                    availability = AvailabilityState.ESTIMATED,
                    confidence = conf
                )
            }
        }
    }

    private fun isCacheHit(lat: Double, lon: Double): Boolean {
        if (cachedLat.isNaN() || cachedLon.isNaN() || cachedSeparationM.isNaN()) return false
        return abs(lat - cachedLat) <= CACHE_CELL_DEG && abs(lon - cachedLon) <= CACHE_CELL_DEG
    }

    companion object {
        private const val CACHE_CELL_DEG = 0.001

        /** Geoid separation N = h_ellipsoid - H_msl */
        fun computeGeoidSeparation(ellipsoidalM: Double, mslM: Double): Double =
            ellipsoidalM - mslM

        /** Applied correction = H_msl - h_ellipsoid = -N */
        fun computeAppliedCorrection(ellipsoidalM: Double, mslM: Double): Double =
            mslM - ellipsoidalM

        /** H_msl = h_ellipsoid - N */
        fun applyGeoidSeparation(ellipsoidalM: Double, geoidSeparationM: Double): Double =
            ellipsoidalM - geoidSeparationM

        /**
         * Safely converts an altitude sample only if its reference system is known to be WGS84_ELLIPSOID.
         * Prevents double correction of already-orthometric MSL or legacy unknown records.
         */
        fun ensureMslIfEllipsoidal(
            altitudeM: Double,
            referenceSystem: AltitudeReferenceSystem,
            geoidSeparationM: Double?
        ): Double? = when (referenceSystem) {
            AltitudeReferenceSystem.MSL_ORTHOMETRIC -> altitudeM
            AltitudeReferenceSystem.WGS84_ELLIPSOID -> geoidSeparationM?.let { altitudeM - it }
            AltitudeReferenceSystem.RELATIVE,
            AltitudeReferenceSystem.LEGACY_UNKNOWN -> null
        }

        private fun combineVerticalAccuracy(ellipAcc: Float?, mslAcc: Float?): Float? =
            mslAcc ?: ellipAcc

        fun confidenceFromAccuracy(verticalAccuracyM: Float?): MeasurementConfidence = when {
            verticalAccuracyM == null -> MeasurementConfidence.LOW
            verticalAccuracyM <= 8f -> MeasurementConfidence.HIGH
            verticalAccuracyM <= 20f -> MeasurementConfidence.MEDIUM
            else -> MeasurementConfidence.LOW
        }
    }
}
