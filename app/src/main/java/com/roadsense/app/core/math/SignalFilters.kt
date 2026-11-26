package com.roadsense.app.core.math

/**
 * Simple, zero-allocation first-order IIR low-pass & high-pass filters
 * plus a fixed-capacity FloatRingBuffer for charts and DSP windows.
 */
class LowPassFilter(private val cutoffHz: Float) {
    private var state = 0f
    private var initialized = false

    fun update(input: Float, dtSec: Float): Float {
        if (!initialized || dtSec <= 0f) {
            state = input
            initialized = true
            return state
        }
        val rc = 1f / (2f * kotlin.math.PI.toFloat() * cutoffHz)
        val alpha = (dtSec / (rc + dtSec)).coerceIn(0f, 1f)
        state += alpha * (input - state)
        return state
    }

    fun reset() {
        initialized = false
        state = 0f
    }
}

class HighPassFilter(private val cutoffHz: Float) {
    private var prevInput = 0f
    private var prevOutput = 0f
    private var initialized = false

    fun update(input: Float, dtSec: Float): Float {
        if (!initialized || dtSec <= 0f) {
            prevInput = input
            prevOutput = 0f
            initialized = true
            return 0f
        }
        val rc = 1f / (2f * kotlin.math.PI.toFloat() * cutoffHz)
        val alpha = (rc / (rc + dtSec)).coerceIn(0f, 1f)
        val out = alpha * (prevOutput + input - prevInput)
        prevInput = input
        prevOutput = out
        return out
    }

    fun reset() {
        initialized = false
        prevInput = 0f
        prevOutput = 0f
    }
}

class FloatRingBuffer(val capacity: Int) {
    private val data = FloatArray(capacity)
    private var head = 0
    var size = 0
        private set

    fun push(value: Float) {
        data[head] = value
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    fun toArray(): FloatArray {
        val result = FloatArray(size)
        val start = if (size < capacity) 0 else head
        for (i in 0 until size) {
            result[i] = data[(start + i) % capacity]
        }
        return result
    }

    fun clear() {
        head = 0
        size = 0
    }
}
