package com.laserremote.protocol

import kotlin.math.PI
import kotlin.math.abs

/**
 * 1€ Filter (One Euro Filter) for high-precision, low-latency spatial pointer stabilization.
 * Reference: Casiez, G., Roussel, N., & Vogel, D. (CHI 2012).
 */
class OneEuroFilter(
    private var minCutoff: Double = 1.15,
    private var beta: Double = 0.045,
    private var dCutoff: Double = 1.0
) {
    private val xFilter = LowPassFilter()
    private val dxFilter = LowPassFilter()
    private var lastTimestampNs: Long = -1L

    fun configure(minCutoff: Double, beta: Double, dCutoff: Double = 1.0) {
        this.minCutoff = minCutoff
        this.beta = beta
        this.dCutoff = dCutoff
    }

    fun reset() {
        xFilter.reset()
        dxFilter.reset()
        lastTimestampNs = -1L
    }

    fun filter(value: Double, timestampNs: Long): Double {
        if (lastTimestampNs < 0L || timestampNs <= lastTimestampNs) {
            lastTimestampNs = timestampNs
            dxFilter.filter(0.0, 1.0)
            return xFilter.filter(value, 1.0)
        }

        val dtSeconds = (timestampNs - lastTimestampNs) * 1e-9
        lastTimestampNs = timestampNs
        val rateHz = (1.0 / dtSeconds).coerceIn(10.0, 500.0)

        val prevX = if (xFilter.isInitialized) xFilter.lastFilteredValue else value
        val dx = (value - prevX) * rateHz
        val edx = dxFilter.filter(dx, alpha(rateHz, dCutoff))

        val cutoff = minCutoff + beta * abs(edx)
        return xFilter.filter(value, alpha(rateHz, cutoff))
    }

    private fun alpha(rateHz: Double, cutoffHz: Double): Double {
        val te = 1.0 / rateHz
        val tau = 1.0 / (2.0 * PI * cutoffHz)
        return 1.0 / (1.0 + tau / te)
    }

    private class LowPassFilter {
        var lastRawValue: Double = 0.0
            private set
        var lastFilteredValue: Double = 0.0
            private set
        var isInitialized: Boolean = false
            private set

        fun reset() {
            isInitialized = false
            lastRawValue = 0.0
            lastFilteredValue = 0.0
        }

        fun filter(value: Double, alpha: Double): Double {
            lastRawValue = value
            if (!isInitialized) {
                lastFilteredValue = value
                isInitialized = true
                return value
            }
            val clampedAlpha = alpha.coerceIn(0.0, 1.0)
            lastFilteredValue = clampedAlpha * value + (1.0 - clampedAlpha) * lastFilteredValue
            return lastFilteredValue
        }
    }
}

class LaserMotionProcessor(
    minCutoff: Double = 1.15,
    beta: Double = 0.045,
    var baseSensitivityX: Float = 26.0f,
    var baseSensitivityY: Float = 26.0f,
    var dynamicAccelGain: Float = 1.85f,
    var deadzoneRadPerSec: Float = 0.008f
) {
    private val yawFilter = OneEuroFilter(minCutoff, beta)
    private val pitchFilter = OneEuroFilter(minCutoff, beta)

    fun reset() {
        yawFilter.reset()
        pitchFilter.reset()
    }

    fun processGyroDelta(
        omegaYawRadSec: Float,
        omegaPitchRadSec: Float,
        dtSeconds: Float,
        timestampNs: Long,
        dampingFactor: Float = 1.0f
    ): Pair<Float, Float> {
        val smoothedYaw = yawFilter.filter(omegaYawRadSec.toDouble(), timestampNs).toFloat()
        val smoothedPitch = pitchFilter.filter(omegaPitchRadSec.toDouble(), timestampNs).toFloat()

        val cleanYaw = if (abs(smoothedYaw) < deadzoneRadPerSec) 0f else smoothedYaw
        val cleanPitch = if (abs(smoothedPitch) < deadzoneRadPerSec) 0f else smoothedPitch

        val gainX = 1.0f + dynamicAccelGain * abs(cleanYaw)
        val gainY = 1.0f + dynamicAccelGain * abs(cleanPitch)

        val dx = -cleanYaw * dtSeconds * 60f * baseSensitivityX * gainX * dampingFactor
        val dy = -cleanPitch * dtSeconds * 60f * baseSensitivityY * gainY * dampingFactor

        return Pair(dx, dy)
    }
}
