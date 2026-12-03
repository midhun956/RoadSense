package com.roadsense.app.data.export

import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.RoadEventEntity
import com.roadsense.app.data.db.TrackPointEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@Serializable
private data class ExportTrackPoint(
    val segmentIndex: Int,
    val timestampMs: Long,
    val lat: Double,
    val lon: Double,
    val altitudeM: Double? = null,
    val ellipsoidalAltitudeM: Double? = null,
    val mslAltitudeM: Double? = null,
    val mslAccuracyM: Float? = null,
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val filteredElevationM: Double? = null,
    val altitudeSource: String = "LEGACY_UNKNOWN",
    val altitudeReferenceSystem: String = "LEGACY_UNKNOWN",
    val roadGradientPct: Float? = null,
    val speedMs: Float?,
    val bearingDeg: Float?,
    val accuracyM: Float,
    val leanAngleDeg: Float? = null,
    val idealizedGnssLeanDeg: Float? = null,
    val accelerationSource: String? = null,
    val leanConfidence: String,
    val accelLongG: Float? = null,
    val accelLatG: Float? = null,
    val accelVertG: Float? = null,
    val roadQuality: String,
    val measurementSource: String,
    val isDeadReckoned: Boolean
)

@Serializable
private data class ExportRoadEvent(
    val timestampMs: Long,
    val lat: Double,
    val lon: Double,
    val speedMs: Float,
    val eventType: String,
    val severity: Float,
    val confidence: Float,
    val peakVerticalG: Float
)

@Serializable
private data class ExportRideSummary(
    val id: Long,
    val name: String,
    val vehicleType: String,
    val mountType: String,
    val recordingConfig: String,
    val dynamicsAvailability: String,
    val roadIntelAvailability: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val distanceMeters: Double,
    val movingDurationMs: Long,
    val stoppedDurationMs: Long,
    val pausedDurationMs: Long,
    val avgSpeedKmh: Float,
    val maxSpeedKmh: Float,
    val maxLeftLeanDeg: Float? = null,
    val maxRightLeanDeg: Float? = null,
    val peakAccelG: Float? = null,
    val peakBrakingG: Float? = null,
    val instantaneousPeakAccelG: Float? = null,
    val instantaneousPeakBrakingG: Float? = null,
    val dynamicsSource: String = "LEGACY_UNKNOWN",
    val altitudeReferenceSystem: String = "LEGACY_UNKNOWN",
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val comfortScore: Int? = null,
    val potholeCount: Int? = null,
    val bumpCount: Int? = null
)

@Serializable
private data class ExportRidePayload(
    val ride: ExportRideSummary,
    val trackPoints: List<ExportTrackPoint>,
    val events: List<ExportRoadEvent>
)

object RideExporter {

    private val isoFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    fun exportGpx(ride: RideEntity, points: List<TrackPointEntity>, out: OutputStream) {
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            w.appendLine("""<gpx version="1.1" creator="RoadSense Android" xmlns="http://www.topografix.com/GPX/1/1">""")
            w.appendLine("  <metadata><name>${escapeXml(ride.name)}</name></metadata>")
            w.appendLine("  <trk>")
            w.appendLine("    <name>${escapeXml(ride.name)}</name>")
            w.appendLine("    <desc>Elevation values use mean sea level</desc>")

            // Separate <trkseg> per recording segment so pauses/interruptions are never connected artificially
            val grouped = points.groupBy { it.segmentIndex }.toSortedMap()
            for ((_, segPoints) in grouped) {
                if (segPoints.isEmpty()) continue
                w.appendLine("    <trkseg>")
                for (pt in segPoints) {
                    w.appendLine("""      <trkpt lat="${pt.lat}" lon="${pt.lon}">""")
                    val ele = if (pt.altitudeReferenceSystem == "MSL_ORTHOMETRIC") {
                        pt.filteredElevationM ?: pt.mslAltitudeM ?: pt.altitudeM
                    } else pt.mslAltitudeM
                    ele?.let { alt ->
                        w.appendLine("        <ele>${String.format(Locale.US, "%.1f", alt)}</ele>")
                    }
                    w.appendLine("        <time>${isoFormatter.format(Instant.ofEpochMilli(pt.timestampMs))}</time>")
                    w.appendLine("      </trkpt>")
                }
                w.appendLine("    </trkseg>")
            }

            w.appendLine("  </trk>")
            w.appendLine("</gpx>")
        }
    }

    fun exportCsv(points: List<TrackPointEntity>, out: OutputStream) {
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine(
                "segment_index,timestamp_ms,elapsed_realtime_ns,lat,lon,alt_m,ellipsoidal_alt_m,msl_alt_m," +
                    "geoid_sep_m,applied_corr_m,filtered_elev_m,vert_acc_m,msl_acc_m,alt_source,alt_ref_system,road_grad_pct," +
                    "speed_ms,speed_acc_mps,bearing_deg,bearing_acc_deg,accuracy_m," +
                    "lean_deg,idealized_gnss_lean_deg,acceleration_source,lean_conf,long_g,lat_g,vert_g,road_quality,measurement_source,dead_reckoned"
            )
            for (p in points) {
                w.appendLine(
                    "${p.segmentIndex},${p.timestampMs},${p.elapsedRealtimeNanos},${p.lat},${p.lon}," +
                        "${p.altitudeM ?: ""},${p.ellipsoidalAltitudeM ?: ""},${p.mslAltitudeM ?: ""}," +
                        "${p.geoidSeparationM ?: ""},${p.appliedGeoidCorrectionM ?: ""},${p.filteredElevationM ?: ""}," +
                        "${p.verticalAccuracyM ?: ""},${p.mslAccuracyM ?: ""},${p.altitudeSource},${p.altitudeReferenceSystem},${p.roadGradientPct ?: ""}," +
                        "${p.speedMs.takeUnless { p.speedMeasured == false } ?: ""},${p.speedAccuracyMps ?: ""},${p.bearingDeg.takeUnless { p.bearingMeasured == false } ?: ""},${p.bearingAccuracyDeg ?: ""},${p.accuracyM}," +
                        "${p.leanAngleDeg ?: ""},${p.idealizedGnssLeanDeg ?: ""},${p.accelerationSource ?: ""},${p.leanConfidence},${p.accelLongG ?: ""},${p.accelLatG ?: ""}," +
                        "${p.accelVertG ?: ""},${p.roadQuality},${p.measurementSource},${p.isDeadReckoned}"
                )
            }
        }
    }

    fun exportJson(
        ride: RideEntity,
        points: List<TrackPointEntity>,
        events: List<RoadEventEntity>,
        out: OutputStream
    ) {
        val payload = ExportRidePayload(
            ride = ExportRideSummary(
                id = ride.id,
                name = ride.name,
                vehicleType = ride.vehicleType,
                mountType = ride.mountType,
                recordingConfig = ride.recordingConfig,
                dynamicsAvailability = ride.dynamicsAvailability,
                roadIntelAvailability = ride.roadIntelAvailability,
                startTimeMs = ride.startTimeMs,
                endTimeMs = ride.endTimeMs,
                distanceMeters = ride.distanceMeters,
                movingDurationMs = ride.movingDurationMs,
                stoppedDurationMs = ride.stoppedDurationMs,
                pausedDurationMs = ride.pausedDurationMs,
                avgSpeedKmh = ride.avgSpeedKmh,
                maxSpeedKmh = ride.maxSpeedKmh,
                maxLeftLeanDeg = ride.maxLeftLeanDeg,
                maxRightLeanDeg = ride.maxRightLeanDeg,
                peakAccelG = ride.peakAccelG,
                peakBrakingG = ride.peakBrakingG,
                instantaneousPeakAccelG = ride.instantaneousPeakAccelG,
                instantaneousPeakBrakingG = ride.instantaneousPeakBrakingG,
                dynamicsSource = ride.dynamicsSource,
                altitudeReferenceSystem = ride.altitudeReferenceSystem,
                geoidSeparationM = ride.geoidSeparationM,
                appliedGeoidCorrectionM = ride.appliedGeoidCorrectionM,
                comfortScore = ride.comfortScore,
                potholeCount = ride.potholeCount,
                bumpCount = ride.bumpCount
            ),
            trackPoints = points.map { p ->
                ExportTrackPoint(
                    segmentIndex = p.segmentIndex,
                    timestampMs = p.timestampMs,
                    lat = p.lat,
                    lon = p.lon,
                    altitudeM = p.altitudeM,
                    ellipsoidalAltitudeM = p.ellipsoidalAltitudeM,
                    mslAltitudeM = p.mslAltitudeM,
                    mslAccuracyM = p.mslAccuracyM,
                    geoidSeparationM = p.geoidSeparationM,
                    appliedGeoidCorrectionM = p.appliedGeoidCorrectionM,
                    filteredElevationM = p.filteredElevationM,
                    altitudeSource = p.altitudeSource,
                    altitudeReferenceSystem = p.altitudeReferenceSystem,
                    roadGradientPct = p.roadGradientPct,
                    speedMs = p.speedMs.takeUnless { p.speedMeasured == false },
                    bearingDeg = p.bearingDeg.takeUnless { p.bearingMeasured == false },
                    accuracyM = p.accuracyM,
                    leanAngleDeg = p.leanAngleDeg,
                    idealizedGnssLeanDeg = p.idealizedGnssLeanDeg,
                    accelerationSource = p.accelerationSource,
                    leanConfidence = p.leanConfidence,
                    accelLongG = p.accelLongG,
                    accelLatG = p.accelLatG,
                    accelVertG = p.accelVertG,
                    roadQuality = p.roadQuality,
                    measurementSource = p.measurementSource,
                    isDeadReckoned = p.isDeadReckoned
                )
            },
            events = events.map { ev ->
                ExportRoadEvent(
                    timestampMs = ev.timestampMs,
                    lat = ev.lat,
                    lon = ev.lon,
                    speedMs = ev.speedMs,
                    eventType = ev.eventType,
                    severity = ev.severity,
                    confidence = ev.confidence,
                    peakVerticalG = ev.peakVerticalG
                )
            }
        )
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.write(json.encodeToString(payload))
        }
    }

    private fun escapeXml(s: String) = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
