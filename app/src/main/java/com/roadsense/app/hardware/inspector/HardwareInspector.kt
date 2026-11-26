package com.roadsense.app.hardware.inspector

import android.hardware.Sensor
import com.roadsense.app.hardware.sensor.ActiveSensorStatus
import com.roadsense.app.hardware.sensor.CentralizedSensorManager

data class HardwareSensorInfo(
    val type: Int,
    val name: String,
    val vendor: String,
    val version: Int,
    val resolution: Float,
    val maximumRange: Float,
    val powerMa: Float,
    val minDelayUs: Int,
    val maxDelayUs: Int,
    val fifoReservedEvents: Int,
    val fifoMaxEvents: Int,
    val reportingMode: String,
    val isWakeUp: Boolean,
    val isActive: Boolean,
    val actualHz: Float,
    val consumers: List<String>
)

class HardwareInspector(private val sensorManager: CentralizedSensorManager) {

    fun enumerateSensors(activeStatuses: Map<Int, ActiveSensorStatus>): List<HardwareSensorInfo> {
        return sensorManager.getAllSensors().map { s ->
            val active = activeStatuses[s.type]
            HardwareSensorInfo(
                type = s.type,
                name = s.name,
                vendor = s.vendor,
                version = s.version,
                resolution = s.resolution,
                maximumRange = s.maximumRange,
                powerMa = s.power,
                minDelayUs = s.minDelay,
                maxDelayUs = s.maxDelay,
                fifoReservedEvents = s.fifoReservedEventCount,
                fifoMaxEvents = s.fifoMaxEventCount,
                reportingMode = when (s.reportingMode) {
                    Sensor.REPORTING_MODE_CONTINUOUS -> "Continuous"
                    Sensor.REPORTING_MODE_ON_CHANGE -> "On-change"
                    Sensor.REPORTING_MODE_ONE_SHOT -> "One-shot"
                    Sensor.REPORTING_MODE_SPECIAL_TRIGGER -> "Special"
                    else -> "Unknown"
                },
                isWakeUp = s.isWakeUpSensor,
                isActive = active != null,
                actualHz = active?.actualHz ?: 0f,
                consumers = active?.consumers ?: emptyList()
            )
        }.sortedWith(compareByDescending<HardwareSensorInfo> { it.isActive }.thenBy { it.name })
    }
}
