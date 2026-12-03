package com.roadsense.app.core.diagnostics

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.BufferedWriter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.io.OutputStream
import java.io.OutputStreamWriter

@Serializable
data class DiagnosticSnapshot(
    val elapsedRealtimeNs: Long,
    val wallTimeMs: Long,
    val lat: Double? = null,
    val lon: Double? = null,
    val gnssSpeedMs: Float? = null,
    val gnssSpeedAccMps: Float? = null,
    val gnssAccelEstG: Float? = null,
    val rawAccelX: Float? = null,
    val rawAccelY: Float? = null,
    val rawAccelZ: Float? = null,
    val rawGyroX: Float? = null,
    val rawGyroY: Float? = null,
    val rawGyroZ: Float? = null,
    val quatX: Float? = null,
    val quatY: Float? = null,
    val quatZ: Float? = null,
    val quatW: Float? = null,
    val gravCompAccelX: Float? = null,
    val gravCompAccelY: Float? = null,
    val gravCompAccelZ: Float? = null,
    val projectedLongG: Float? = null,
    val fusedLongG: Float? = null,
    val sustainedLongG: Float? = null,
    val impactFlag: Boolean = false,
    val mountStable: Boolean = true,
    val estimatedBiasMps2: Float? = null,
    val dynamicsConfidence: String = "UNAVAILABLE",
    val dynamicsSource: String = "UNAVAILABLE",
    val rawEllipsoidalAltM: Double? = null,
    val rawMslAltM: Double? = null,
    val geoidSeparationM: Double? = null,
    val appliedGeoidCorrectionM: Double? = null,
    val verticalAccuracyM: Float? = null,
    val mslAccuracyM: Float? = null,
    val baroPressureHpa: Float? = null,
    val filteredElevationM: Double? = null,
    val roadGradientPct: Float? = null,
    val altitudeSource: String = "UNAVAILABLE",
    val altitudeRefSystem: String = "WGS84_ELLIPSOID",
    val gnssValid: Boolean = false,
    val gyroTimestampNs: Long? = null,
    val rotationTimestampNs: Long? = null,
    val gnssTimestampNs: Long? = null,
    val barometerTimestampNs: Long? = null,
    val gyroAligned: Boolean = false,
    val gnssAligned: Boolean = false,
    val droppedSensorCallbacks: Long = 0,
    val droppedGnssFixes: Long = 0,
    val droppedSnapshots: Int = 0
)

/** Streams enabled sessions to a local JSON-lines file on a dedicated writer thread. */
class DiagnosticRecorder(private val directory: File) {
    private val lock = Any()
    private val json = Json { encodeDefaults = true }
    private val queue = ArrayBlockingQueue<DiagnosticSnapshot>(2048)
    private val count = AtomicInteger()
    private val dropped = AtomicInteger()
    private var file: File? = null
    private var worker: Thread? = null
    @Volatile private var writeFailure: Exception? = null

    @Volatile
    var isEnabled: Boolean = false
        private set

    fun start() = synchronized(lock) {
        if (isEnabled) return@synchronized
        worker?.join()
        file?.delete()
        val destination = File.createTempFile("roadsense-diagnostics-", ".jsonl", directory)
        file = destination
        count.set(0)
        dropped.set(0)
        writeFailure = null
        isEnabled = true
        worker = kotlin.concurrent.thread(name = "RoadSense diagnostics", isDaemon = true) {
            try {
                destination.bufferedWriter().use { writer ->
                    while (isEnabled || queue.isNotEmpty()) {
                        val snapshot = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                        writer.appendLine(json.encodeToString(snapshot))
                        count.incrementAndGet()
                    }
                }
            } catch (error: Exception) {
                writeFailure = error
                isEnabled = false
                queue.clear()
            }
        }
    }

    fun stop() = synchronized(lock) {
        isEnabled = false
    }

    fun record(snapshot: DiagnosticSnapshot) {
        if (!isEnabled) return
        synchronized(lock) {
            if (isEnabled && !queue.offer(snapshot.copy(droppedSnapshots = dropped.get()))) dropped.incrementAndGet()
        }
    }

    fun size(): Int = count.get()

    private fun readSession(consume: (DiagnosticSnapshot) -> Unit) {
        val (source, droppedCount) = synchronized(lock) {
            check(!isEnabled) { "Stop the diagnostic session before exporting" }
            worker?.join()
            writeFailure?.let { throw java.io.IOException("Diagnostic recording failed", it) }
            val reader = file?.bufferedReader() ?: return
            reader to dropped.get()
        }
        source.useLines { lines ->
            val rows = lines.iterator()
            var current = if (rows.hasNext()) json.decodeFromString<DiagnosticSnapshot>(rows.next()) else null
            while (current != null) {
                val next = if (rows.hasNext()) json.decodeFromString<DiagnosticSnapshot>(rows.next()) else null
                consume(if (next == null) current.copy(droppedSnapshots = droppedCount) else current)
                current = next
            }
        }
    }

    fun exportCsv(out: OutputStream) {
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine(
                "elapsed_realtime_ns,wall_time_ms,lat_deg,lon_deg,gnss_speed_mps,gnss_speed_acc_mps," +
                    "gnss_accel_est_g,raw_accel_x_mps2,raw_accel_y_mps2,raw_accel_z_mps2," +
                    "raw_gyro_x_rads,raw_gyro_y_rads,raw_gyro_z_rads,quat_x,quat_y,quat_z,quat_w," +
                    "grav_comp_x_mps2,grav_comp_y_mps2,grav_comp_z_mps2,projected_long_g,fused_long_g," +
                    "sustained_long_g,impact_flag,mount_stable,estimated_bias_mps2,dynamics_conf,dynamics_source," +
                    "raw_ellipsoidal_alt_m,raw_msl_alt_m,geoid_sep_m,applied_corr_m,vert_acc_m,msl_acc_m," +
                    "baro_pressure_hpa,filtered_elev_m,road_gradient_pct,alt_source,alt_ref_system,gnss_valid," +
                    "gyro_timestamp_ns,rotation_timestamp_ns,gnss_timestamp_ns,barometer_timestamp_ns,gyro_aligned,gnss_aligned,dropped_sensor_callbacks_total,dropped_gnss_fixes_total,dropped_snapshots"
            )
            readSession { s ->
                w.appendLine(
                    "${s.elapsedRealtimeNs},${s.wallTimeMs},${s.lat ?: ""},${s.lon ?: ""}," +
                        "${s.gnssSpeedMs ?: ""},${s.gnssSpeedAccMps ?: ""},${s.gnssAccelEstG ?: ""}," +
                        "${s.rawAccelX ?: ""},${s.rawAccelY ?: ""},${s.rawAccelZ ?: ""}," +
                        "${s.rawGyroX ?: ""},${s.rawGyroY ?: ""},${s.rawGyroZ ?: ""}," +
                        "${s.quatX ?: ""},${s.quatY ?: ""},${s.quatZ ?: ""},${s.quatW ?: ""}," +
                        "${s.gravCompAccelX ?: ""},${s.gravCompAccelY ?: ""},${s.gravCompAccelZ ?: ""}," +
                        "${s.projectedLongG ?: ""},${s.fusedLongG ?: ""},${s.sustainedLongG ?: ""}," +
                        "${s.impactFlag},${s.mountStable},${s.estimatedBiasMps2 ?: ""}," +
                        "${s.dynamicsConfidence},${s.dynamicsSource}," +
                        "${s.rawEllipsoidalAltM ?: ""},${s.rawMslAltM ?: ""},${s.geoidSeparationM ?: ""}," +
                        "${s.appliedGeoidCorrectionM ?: ""},${s.verticalAccuracyM ?: ""},${s.mslAccuracyM ?: ""}," +
                        "${s.baroPressureHpa ?: ""},${s.filteredElevationM ?: ""},${s.roadGradientPct ?: ""}," +
                        "${s.altitudeSource},${s.altitudeRefSystem},${s.gnssValid}," +
                        "${s.gyroTimestampNs ?: ""},${s.rotationTimestampNs ?: ""},${s.gnssTimestampNs ?: ""}," +
                        "${s.barometerTimestampNs ?: ""},${s.gyroAligned},${s.gnssAligned},${s.droppedSensorCallbacks},${s.droppedGnssFixes},${s.droppedSnapshots}"
                )
            }
        }
    }

    fun exportJson(out: OutputStream) {
        out.bufferedWriter().use { writer ->
            writer.appendLine("[")
            var first = true
            readSession { row ->
                if (!first) writer.appendLine(",")
                writer.write(json.encodeToString(row))
                first = false
            }
            writer.appendLine()
            writer.appendLine("]")
        }
    }
}
