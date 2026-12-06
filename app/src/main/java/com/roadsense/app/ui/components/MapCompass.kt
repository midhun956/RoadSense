package com.roadsense.app.ui.components

import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.roadsense.app.RoadSenseApp
import com.roadsense.app.hardware.sensor.SensorSubscriptionRequest
import com.roadsense.app.map.PuckFix
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.mapNotNull
import java.util.UUID
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.abs

internal fun screenHeading(matrix: FloatArray, rotation: Int): Float {
    val column = if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) 0 else 1
    val sign = if (rotation == Surface.ROTATION_180 || rotation == Surface.ROTATION_270) -1 else 1
    var east = sign * matrix[column]
    var north = sign * matrix[3 + column]
    if (east * east + north * north < 0.12f) {
        // On an upright mount the screen top points at the sky. Use the back camera axis.
        east = -matrix[2]
        north = -matrix[5]
    }
    return ((Math.toDegrees(atan2(east, north).toDouble()) + 360) % 360).toFloat()
}

internal fun smoothCameraBearing(previous: Float?, target: Float, seconds: Double): Float {
    if (previous == null) return target
    val turn = Math.IEEEremainder((target - previous).toDouble(), 360.0)
    if (abs(turn) < 0.35) return target
    return ((previous + turn * (1.0 - exp(-12 * seconds)) + 360) % 360).toFloat()
}

@Composable
internal fun mapCompass(enabled: Boolean, fix: PuckFix): Float? {
    if (!enabled) return null
    val view = LocalView.current
    val sensors = (view.context.applicationContext as RoadSenseApp).container.sensorManager
    val owner = LocalLifecycleOwner.current
    val consumer = remember { "MapCompass-${UUID.randomUUID()}" }
    val correction = remember(fix.available, fix.lat.toInt(), fix.lon.toInt()) {
        if (fix.available) GeomagneticField(fix.lat.toFloat(), fix.lon.toFloat(), 0f, System.currentTimeMillis()).declination else 0f
    }
    var magnetic by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(sensors, owner, view) {
        val vector = listOf(Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
            .firstOrNull(sensors::isSensorAvailable)
        val types = vector?.let { listOf(it) } ?: listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_MAGNETIC_FIELD)
        if (!types.all(sensors::isSensorAvailable)) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val matrix = FloatArray(9)
            var gravity: FloatArray? = null
            var field: FloatArray? = null
            try {
                types.forEach { sensors.subscribe(SensorSubscriptionRequest(consumer, "Map compass", it, 20)) }
                sensors.samples.mapNotNull { s ->
                    if (s.sensorType !in types || s.accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) return@mapNotNull null
                    if (vector != null) {
                        SensorManager.getRotationMatrixFromVector(matrix, floatArrayOf(s.x, s.y, s.z, s.w))
                    } else {
                        val values = floatArrayOf(s.x, s.y, s.z)
                        if (s.sensorType == Sensor.TYPE_ACCELEROMETER) gravity = values else field = values
                        if (!SensorManager.getRotationMatrix(matrix, null, gravity ?: return@mapNotNull null,
                            field ?: return@mapNotNull null)) return@mapNotNull null
                    }
                    screenHeading(matrix, view.display?.rotation ?: Surface.ROTATION_0).takeIf { it.isFinite() }
                }.collectLatest {
                    magnetic = it
                    delay(2_000)
                    magnetic = null
                }
            } finally {
                sensors.unsubscribeAllForConsumer(consumer)
                magnetic = null
            }
        }
    }
    return magnetic?.let { (it + correction + 360f) % 360f }
}
