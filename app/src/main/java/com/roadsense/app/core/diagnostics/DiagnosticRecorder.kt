package com.roadsense.app.core.diagnostics

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedWriter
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
    val gnssValid: Boolean = false
)

/**
 * Bounded-buffer synchronized measurement diagnostic recorder (disabled by default).
 * Captures aligned GNSS, inertial, attitude, bias, impact, and altitude/geoid metadata
 * for offline algorithm validation without storing raw data during ordinary rides.
 */
class DiagnosticRecorder(private val maxCapacity: Int = 2000) {

    private val lock = Any()
    private val buffer = ArrayDeque<DiagnosticSnapshot>(maxCapacity.coerceAtMost(2000))

    @Volatile
    var isEnabled: Boolean = false
        private set

    fun start() {
        synchronized(lock) {
            buffer.clear()
            isEnabled = true
        }
    }

    fun stop() {
        isEnabled = false
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
        }
    }

    fun record(snapshot: DiagnosticSnapshot) {
        if (!isEnabled) return
        synchronized(lock) {
            if (!isEnabled) return
            if (buffer.size >= maxCapacity) {
                buffer.removeFirst()
            }
            buffer.addLast(snapshot)
        }
    }

    fun snapshotList(): List<DiagnosticSnapshot> = synchronized(lock) { buffer.toList() }

    fun size(): Int = synchronized(lock) { buffer.size }

    fun exportCsv(out: OutputStream) {
        val rows = snapshotList()
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.appendLine(
                "elapsed_realtime_ns,wall_time_ms,lat_deg,lon_deg,gnss_speed_mps,gnss_speed_acc_mps," +
                    "gnss_accel_est_g,raw_accel_x_mps2,raw_accel_y_mps2,raw_accel_z_mps2," +
                    "raw_gyro_x_rads,raw_gyro_y_rads,raw_gyro_z_rads,quat_x,quat_y,quat_z,quat_w," +
                    "grav_comp_x_mps2,grav_comp_y_mps2,grav_comp_z_mps2,projected_long_g,fused_long_g," +
                    "sustained_long_g,impact_flag,mount_stable,estimated_bias_mps2,dynamics_conf,dynamics_source," +
                    "raw_ellipsoidal_alt_m,raw_msl_alt_m,geoid_sep_m,applied_corr_m,vert_acc_m,msl_acc_m," +
                    "baro_pressure_hpa,filtered_elev_m,road_gradient_pct,alt_source,alt_ref_system,gnss_valid"
            )
            for (s in rows) {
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
                        "${s.altitudeSource},${s.altitudeRefSystem},${s.gnssValid}"
                )
            }
        }
    }

    fun exportJson(out: OutputStream) {
        val rows = snapshotList()
        val json = Json { prettyPrint = true; encodeDefaults = true }
        BufferedWriter(OutputStreamWriter(out)).use { w ->
            w.write(json.encodeToString(rows))
        }
    }
}
