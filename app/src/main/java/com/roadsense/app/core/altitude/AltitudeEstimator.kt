package com.roadsense.app.core.altitude

import android.content.Context
import android.location.Location
import android.location.altitude.AltitudeConverter
import android.os.Build
import androidx.core.location.LocationCompat
import androidx.core.location.altitude.AltitudeConverterCompat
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

    // Only the geographic correction and model uncertainty are cached.
    private data class Correction(val lat: Double, val lon: Double, val separation: Double, val sigma: Float?)
    private var cachedCorrection: Correction? = null
    private val modelLabel: String
        get() = if (Build.VERSION.SDK_INT >= 34) "Android platform geoid" else "AndroidX bundled geoid"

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
                    geoidModelName = null,
                    timestampMs = location.time,
                    availability = AvailabilityState.AVAILABLE,
                    confidence = confidenceFromAccuracy(mslAcc)
                )
            }
        }

        val lat = location.latitude
        val lon = location.longitude
        return withContext(Dispatchers.IO) {
            conversionMutex.withLock {
                val correction = cachedCorrection?.takeIf {
                    abs(lat - it.lat) <= CACHE_CELL_DEG && abs(lon - it.lon) <= CACHE_CELL_DEG
                } ?: runCatching {
                    val copy = Location(location)
                    // Zero input uncertainty exposes the independent geoid model uncertainty.
                    copy.verticalAccuracyMeters = 0f
                    if (Build.VERSION.SDK_INT >= 34) {
                        platformAltitudeConverter?.addMslAltitudeToLocation(context, copy)
                    } else {
                        AltitudeConverterCompat.addMslAltitudeToLocation(context, copy)
                    }
                    val msl = LocationCompat.getMslAltitudeMeters(copy)
                    require(msl.isFinite())
                    val sigma = if (LocationCompat.hasMslAltitudeAccuracy(copy)) {
                        LocationCompat.getMslAltitudeAccuracyMeters(copy).takeIf { it.isFinite() && it >= 0f }
                    } else null
                    Correction(lat, lon, h - msl, sigma).also { cachedCorrection = it }
                }.getOrNull()

                if (correction != null) {
                    val mslAcc = correction.sigma?.let { modelSigma ->
                        ellipAcc?.let { kotlin.math.hypot(it, modelSigma) }
                    }
                    return@withLock AltitudeMeasurement(
                        latitude = lat,
                        longitude = lon,
                        ellipsoidalAltitudeM = h,
                        mslAltitudeM = h - correction.separation,
                        geoidSeparationM = correction.separation,
                        appliedGeoidCorrectionM = -correction.separation,
                        ellipsoidalVerticalAccuracyM = ellipAcc,
                        mslVerticalAccuracyM = mslAcc,
                        altitudeSource = MeasurementSource.EXTERNAL_GEOGRAPHIC,
                        referenceSystem = AltitudeReferenceSystem.MSL_ORTHOMETRIC,
                        conversionStatus = AltitudeConversionStatus.CONVERTED_OFFLINE_GEOID,
                        geoidModelName = modelLabel,
                        timestampMs = location.time,
                        availability = AvailabilityState.AVAILABLE,
                        confidence = confidenceFromAccuracy(mslAcc)
                    )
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
                    conversionStatus = AltitudeConversionStatus.FAILED_CONVERSION,
                    geoidModelName = null,
                    timestampMs = location.time,
                    availability = AvailabilityState.ESTIMATED,
                    confidence = conf
                )
            }
        }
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

        fun confidenceFromAccuracy(verticalAccuracyM: Float?): MeasurementConfidence = when {
            verticalAccuracyM == null -> MeasurementConfidence.LOW
            verticalAccuracyM <= 8f -> MeasurementConfidence.HIGH
            verticalAccuracyM <= 20f -> MeasurementConfidence.MEDIUM
            else -> MeasurementConfidence.LOW
        }
    }
}
