package com.roadsense.app.hardware.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.roadsense.app.core.model.PowerHealthState
import com.roadsense.app.core.model.PowerProfile
import com.roadsense.app.core.model.ThermalLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Monitors battery, system power-saver, and Android 10+ (API 29+) thermal status,
 * and translates the active [PowerProfile] + thermal state into concrete sensor/GNSS/map caps.
 */
class PowerProfileManager(private val context: Context) {

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val _state = MutableStateFlow(PowerHealthState())
    val state: StateFlow<PowerHealthState> = _state.asStateFlow()

    private var receiversRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            intent ?: return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = if (level >= 0) (level * 100) / scale else _state.value.batteryPercent
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 250)
            _state.update {
                it.copy(
                    batteryPercent = pct,
                    isCharging = charging,
                    batteryTempC = tempTenths / 10f
                )
            }
        }
    }

    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val sysSaver = powerManager?.isPowerSaveMode ?: false
            _state.update { it.copy(systemBatterySaver = sysSaver) }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        _state.update { it.copy(thermalLevel = mapThermalStatus(status)) }
    }

    fun startMonitoring() {
        if (receiversRegistered) return
        receiversRegistered = true
        val initialBattery = context.registerReceiver(
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        batteryReceiver.onReceive(context, initialBattery)

        context.registerReceiver(
            powerSaveReceiver,
            IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        )

        powerManager?.let { pm ->
            _state.update {
                it.copy(
                    systemBatterySaver = pm.isPowerSaveMode,
                    thermalLevel = mapThermalStatus(pm.currentThermalStatus)
                )
            }
            pm.addThermalStatusListener(thermalListener)
        }
    }

    fun stopMonitoring() {
        if (!receiversRegistered) return
        receiversRegistered = false
        runCatching { context.unregisterReceiver(batteryReceiver) }
        runCatching { context.unregisterReceiver(powerSaveReceiver) }
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
    }

    fun setPowerProfile(profile: PowerProfile) {
        _state.update { it.copy(powerProfile = profile) }
    }

    /** Effective max motion sensor rate (Hz) respecting profile, thermal, and system saver. */
    fun effectiveMaxSensorHz(requestedHz: Int, isLabSession: Boolean = false): Int {
        val s = _state.value
        val profileCap = when (s.powerProfile) {
            PowerProfile.BATTERY_SAVER -> if (isLabSession) 50 else 0
            PowerProfile.BALANCED -> if (isLabSession) 100 else 50
            PowerProfile.MAXIMUM_PRECISION -> 200
        }
        val thermalCap = when (s.thermalLevel) {
            ThermalLevel.NONE -> 200
            ThermalLevel.LIGHT -> 100
            ThermalLevel.MODERATE -> 50
            ThermalLevel.SEVERE -> 25
            ThermalLevel.CRITICAL -> 0
        }
        val saverCap = if (s.systemBatterySaver && !isLabSession) 25 else 200
        return requestedHz.coerceAtMost(minOf(profileCap, thermalCap, saverCap))
    }

    /** Effective GNSS update interval (ms) and minimum distance (m). */
    fun effectiveGnssParams(isStationary: Boolean): Pair<Long, Float> {
        val s = _state.value
        if (s.thermalLevel == ThermalLevel.CRITICAL) return 10_000L to 25f
        if (s.thermalLevel == ThermalLevel.SEVERE) return 5_000L to 15f
        return when (s.powerProfile) {
            PowerProfile.BATTERY_SAVER -> 1_500L to 5f
            PowerProfile.BALANCED -> if (isStationary) 3_000L to 0f else 1_000L to 0f
            PowerProfile.MAXIMUM_PRECISION -> 500L to 0f
        }
    }

    fun allow3dMap(): Boolean {
        val s = _state.value
        return s.powerProfile != PowerProfile.BATTERY_SAVER &&
            !s.systemBatterySaver &&
            s.thermalLevel.ordinal < ThermalLevel.MODERATE.ordinal
    }

    fun maxMapFps(): Int {
        val s = _state.value
        return when {
            s.thermalLevel.ordinal >= ThermalLevel.SEVERE.ordinal -> 10
            s.powerProfile == PowerProfile.BATTERY_SAVER || s.systemBatterySaver -> 20
            s.powerProfile == PowerProfile.BALANCED -> 30
            else -> 60
        }
    }

    private fun mapThermalStatus(status: Int): ThermalLevel = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> ThermalLevel.NONE
        PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
        PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
        PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
        PowerManager.THERMAL_STATUS_CRITICAL,
        PowerManager.THERMAL_STATUS_EMERGENCY,
        PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalLevel.CRITICAL
        else -> ThermalLevel.NONE
    }
}
