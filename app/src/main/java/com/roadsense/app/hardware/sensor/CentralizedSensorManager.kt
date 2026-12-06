package com.roadsense.app.hardware.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.roadsense.app.hardware.power.PowerProfileManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class SensorSubscriptionRequest(
    val consumerId: String,
    val reason: String,
    val sensorType: Int,
    val requestedHz: Int,
    val maxBatchLatencyUs: Int = 0,
    val isLabSession: Boolean = false
)

data class SensorSample(
    val sensorType: Int,
    val timestampNs: Long,
    val accuracy: Int,
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float = 0f
)

data class ActiveSensorStatus(
    val sensorType: Int,
    val sensorName: String,
    val requestedHz: Int,
    val actualHz: Float,
    val accuracy: Int,
    val consumers: List<String>
)

/**
 * Single lifecycle-aware owner of Android [SensorManager] listeners.
 * Uses demand-based reference counting so sensors run ONLY when required
 * and at the lowest sufficient sampling rate.
 */
class CentralizedSensorManager(
    context: Context,
    private val powerProfileManager: PowerProfileManager
) {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensorThread = HandlerThread("RoadSenseSensors").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)
    private val lock = Any()

    // consumerKey ("$consumerId:$sensorType") -> request
    private val requests = ConcurrentHashMap<String, SensorSubscriptionRequest>()
    private val activeListeners = mutableMapOf<Int, InternalListener>()
    private val activeStatuses = MutableStateFlow<Map<Int, ActiveSensorStatus>>(emptyMap())
    val activeSensorStatuses: StateFlow<Map<Int, ActiveSensorStatus>> = activeStatuses.asStateFlow()

    private val droppedSamples = java.util.concurrent.atomic.AtomicLong()
    val droppedSampleCount: Long get() = droppedSamples.get()

    private val _samples = MutableSharedFlow<SensorSample>(extraBufferCapacity = 256)
    val samples: SharedFlow<SensorSample> = _samples.asSharedFlow()

    fun isSensorAvailable(sensorType: Int): Boolean =
        sensorManager.getDefaultSensor(sensorType) != null

    fun getAllSensors(): List<Sensor> = sensorManager.getSensorList(Sensor.TYPE_ALL)

    fun subscribe(request: SensorSubscriptionRequest) {
        val key = "${request.consumerId}:${request.sensorType}"
        synchronized(lock) {
            requests[key] = request
            reconcileSensorLocked(request.sensorType)
        }
    }

    fun unsubscribe(consumerId: String, sensorType: Int) {
        val key = "$consumerId:$sensorType"
        synchronized(lock) {
            if (requests.remove(key) != null) {
                reconcileSensorLocked(sensorType)
            }
        }
    }

    fun unsubscribeAllForConsumer(consumerId: String) {
        synchronized(lock) {
            val matching = requests.values.filter { it.consumerId == consumerId }.map { it.sensorType }.distinct()
            requests.keys.removeAll { it.startsWith("$consumerId:") }
            matching.forEach { reconcileSensorLocked(it) }
        }
    }

    fun refreshPowerCaps() {
        synchronized(lock) {
            val types = requests.values.map { it.sensorType }.distinct()
            types.forEach { reconcileSensorLocked(it) }
        }
    }

    private fun reconcileSensorLocked(sensorType: Int) {
        val matching = requests.values.filter { it.sensorType == sensorType }
        val existing = activeListeners[sensorType]

        if (matching.isEmpty()) {
            existing?.let {
                sensorManager.unregisterListener(it)
                activeListeners.remove(sensorType)
            }
            publishStatusesLocked()
            return
        }

        val sensor = sensorManager.getDefaultSensor(sensorType) ?: return
        val maxRequestedHz = matching.maxOf { it.requestedHz }
        val anyLab = matching.any { it.isLabSession }
        val effectiveHz = powerProfileManager.effectiveMaxSensorHz(maxRequestedHz, isLabSession = anyLab)

        if (effectiveHz <= 0) {
            existing?.let {
                sensorManager.unregisterListener(it)
                activeListeners.remove(sensorType)
            }
            publishStatusesLocked()
            return
        }

        val minBatchUs = matching.minOf { it.maxBatchLatencyUs }
        val periodUs = (1_000_000 / effectiveHz).coerceAtLeast(sensor.minDelay)

        // Only re-register if rate or batching changed materially
        if (existing != null && existing.periodUs == periodUs && existing.batchUs == minBatchUs) {
            existing.reasons = matching.map { "${it.consumerId} (${it.reason})" }
            existing.requestedHz = effectiveHz
            publishStatusesLocked()
            return
        }

        existing?.let { sensorManager.unregisterListener(it) }
        val listener = InternalListener(
            sensorType = sensorType,
            sensorName = sensor.name,
            requestedHz = effectiveHz,
            periodUs = periodUs,
            batchUs = minBatchUs,
            reasons = matching.map { "${it.consumerId} (${it.reason})" }
        )
        val registered = sensorManager.registerListener(listener, sensor, periodUs, minBatchUs, sensorHandler)
        if (registered) {
            activeListeners[sensorType] = listener
        }
        publishStatusesLocked()
    }

    private fun publishStatusesLocked() {
        val map = activeListeners.mapValues { (type, l) ->
            ActiveSensorStatus(
                sensorType = type,
                sensorName = l.sensorName,
                requestedHz = l.requestedHz,
                actualHz = l.measuredHz,
                accuracy = l.lastAccuracy,
                consumers = l.reasons
            )
        }
        activeStatuses.value = map
    }

    private inner class InternalListener(
        val sensorType: Int,
        val sensorName: String,
        var requestedHz: Int,
        val periodUs: Int,
        val batchUs: Int,
        var reasons: List<String>
    ) : SensorEventListener {
        private var lastTimestampNs = 0L
        var measuredHz: Float = 0f
            private set
        var lastAccuracy: Int = SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
            private set
        private var eventCount = 0

        override fun onSensorChanged(event: SensorEvent) {
            val ts = event.timestamp
            if (lastTimestampNs > 0L && ts > lastTimestampNs) {
                val dt = (ts - lastTimestampNs) / 1_000_000_000f
                if (dt > 0f) {
                    val instantHz = 1f / dt
                    measuredHz = if (measuredHz == 0f) instantHz else measuredHz * 0.9f + instantHz * 0.1f
                }
            }
            lastTimestampNs = ts
            eventCount++
            if (eventCount % 25 == 0) {
                synchronized(lock) { publishStatusesLocked() }
            }

            val v = event.values
            if (!_samples.tryEmit(
                SensorSample(
                    sensorType = sensorType,
                    timestampNs = ts,
                    accuracy = event.accuracy,
                    x = v.getOrElse(0) { 0f },
                    y = v.getOrElse(1) { 0f },
                    z = v.getOrElse(2) { 0f },
                    w = v.getOrElse(3) {
                        // Some rotation sensors supply only the vector part of the unit quaternion.
                        when (sensorType) {
                            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR,
                            Sensor.TYPE_GAME_ROTATION_VECTOR ->
                                kotlin.math.sqrt((1f - v[0]*v[0] - v[1]*v[1] - v[2]*v[2]).coerceAtLeast(0f))
                            else -> 0f
                        }
                    }
                )
            )) droppedSamples.incrementAndGet()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            lastAccuracy = accuracy
            synchronized(lock) { publishStatusesLocked() }
        }
    }
}
