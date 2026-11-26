package com.roadsense.app.data.export

import com.roadsense.app.data.db.RideEntity
import com.roadsense.app.data.db.RoadEventEntity
import com.roadsense.app.data.db.TrackPointEntity
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object RideExporter {

    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun exportGpx(ride: RideEntity, points: List<TrackPointEntity>, out: OutputStream) {
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            w.appendLine("""<gpx version="1.1" creator="RoadSense Android" xmlns="http://www.topografix.com/GPX/1/1">""")
            w.appendLine("  <metadata><name>${escapeXml(ride.name)}</name></metadata>")
            w.appendLine("  <trk>")
            w.appendLine("    <name>${escapeXml(ride.name)}</name>")
            w.appendLine("    <trkseg>")
            for (pt in points) {
                w.appendLine("""      <trkpt lat="${pt.lat}" lon="${pt.lon}">""")
                w.appendLine("        <ele>${String.format(Locale.US, "%.1f", pt.altitudeM)}</ele>")
                w.appendLine("        <time>${isoFormat.format(Date(pt.timestampMs))}</time>")
                w.appendLine("      </trkpt>")
            }
            w.appendLine("    </trkseg>")
            w.appendLine("  </trk>")
            w.appendLine("</gpx>")
        }
    }

    fun exportCsv(points: List<TrackPointEntity>, out: OutputStream) {
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine("timestamp_ms,lat,lon,alt_m,speed_ms,bearing_deg,accuracy_m,lean_deg,lean_conf,long_g,lat_g,vert_g,road_quality,dead_reckoned")
            for (p in points) {
                w.appendLine(
                    "${p.timestampMs},${p.lat},${p.lon},${p.altitudeM},${p.speedMs},${p.bearingDeg}," +
                        "${p.accuracyM},${p.leanAngleDeg},${p.leanConfidence},${p.accelLongG},${p.accelLatG}," +
                        "${p.accelVertG},${p.roadQuality},${p.isDeadReckoned}"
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
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine("{")
            w.appendLine("""  "ride": {"id": ${ride.id}, "name": "${escapeJson(ride.name)}", "distanceMeters": ${ride.distanceMeters}, "comfortScore": ${ride.comfortScore}},""")
            w.appendLine("""  "trackPointCount": ${points.size},""")
            w.appendLine("""  "roadEventCount": ${events.size},""")
            w.appendLine("""  "events": [""")
            events.forEachIndexed { idx, ev ->
                val comma = if (idx < events.lastIndex) "," else ""
                w.appendLine("""    {"timestampMs": ${ev.timestampMs}, "lat": ${ev.lat}, "lon": ${ev.lon}, "type": "${ev.eventType}", "severity": ${ev.severity}, "peakVerticalG": ${ev.peakVerticalG}}$comma""")
            }
            w.appendLine("  ]")
            w.appendLine("}")
        }
    }

    private fun escapeXml(s: String) = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun escapeJson(s: String) = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
}
