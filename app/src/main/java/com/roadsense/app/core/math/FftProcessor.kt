package com.roadsense.app.core.math

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin Radix-2 Cooley-Tukey FFT with Hann windowing for Vibration Lab.
 * Respects Nyquist limits (max detectable frequency = sampleRateHz / 2).
 */
object FftProcessor {

    data class SpectrumResult(
        val frequenciesHz: FloatArray,
        val magnitudes: FloatArray,
        val dominantFrequencyHz: Float,
        val dominantMagnitude: Float,
        val nyquistHz: Float,
        val rms: Float,
        val peak: Float,
        val peakToPeak: Float
    )

    fun computeSpectrum(samples: FloatArray, sampleRateHz: Float): SpectrumResult {
        val n = Integer.highestOneBit(samples.size).coerceAtLeast(16)
        if (samples.isEmpty() || sampleRateHz <= 0f) {
            return SpectrumResult(
                frequenciesHz = FloatArray(0),
                magnitudes = FloatArray(0),
                dominantFrequencyHz = 0f,
                dominantMagnitude = 0f,
                nyquistHz = 0f,
                rms = 0f,
                peak = 0f,
                peakToPeak = 0f
            )
        }

        // Remove DC offset (gravity / static tilt) & compute time-domain stats
        var sum = 0f
        for (i in 0 until n.coerceAtMost(samples.size)) {
            sum += samples[i]
        }
        val mean = sum / n.coerceAtMost(samples.size)

        var sumSq = 0f
        var minVal = Float.MAX_VALUE
        var maxVal = -Float.MAX_VALUE
        val real = FloatArray(n)
        val imag = FloatArray(n)

        for (i in 0 until n) {
            val centered = if (i < samples.size) samples[i] - mean else 0f
            sumSq += centered * centered
            if (centered < minVal) minVal = centered
            if (centered > maxVal) maxVal = centered
            // Hann window to suppress spectral leakage
            val hann = (0.5 * (1.0 - cos(2.0 * PI * i / (n - 1)))).toFloat()
            real[i] = centered * hann
        }

        fftInPlace(real, imag)

        val halfN = n / 2
        val freqs = FloatArray(halfN)
        val mags = FloatArray(halfN)
        val df = sampleRateHz / n
        var domFreq = 0f
        var domMag = 0f

        // Coherent gain correction for Hann window = 2.0
        val scale = 2.0f / (n * 0.5f)
        for (k in 1 until halfN) {
            val mag = sqrt(real[k] * real[k] + imag[k] * imag[k]) * scale
            val f = k * df
            freqs[k] = f
            mags[k] = mag
            if (mag > domMag) {
                domMag = mag
                domFreq = f
            }
        }

        val rms = sqrt(sumSq / n)
        val peak = kotlin.math.max(kotlin.math.abs(minVal), kotlin.math.abs(maxVal))
        val p2p = (maxVal - minVal).coerceAtLeast(0f)

        return SpectrumResult(
            frequenciesHz = freqs,
            magnitudes = mags,
            dominantFrequencyHz = domFreq,
            dominantMagnitude = domMag,
            nyquistHz = sampleRateHz * 0.5f,
            rms = rms,
            peak = peak,
            peakToPeak = p2p
        )
    }

    private fun fftInPlace(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }

        var len = 2
        while (len <= n) {
            val ang = (-2.0 * PI / len)
            val wlenCos = cos(ang).toFloat()
            val wlenSin = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wReal = 1f
                var wImag = 0f
                for (k in 0 until len / 2) {
                    val uReal = real[i + k]
                    val uImag = imag[i + k]
                    val idx = i + k + len / 2
                    val vReal = real[idx] * wReal - imag[idx] * wImag
                    val vImag = real[idx] * wImag + imag[idx] * wReal
                    real[i + k] = uReal + vReal
                    imag[i + k] = uImag + vImag
                    real[idx] = uReal - vReal
                    imag[idx] = uImag - vImag
                    val nextWReal = wReal * wlenCos - wImag * wlenSin
                    wImag = wReal * wlenSin + wImag * wlenCos
                    wReal = nextWReal
                }
                i += len
            }
            len = len shl 1
        }
    }
}
