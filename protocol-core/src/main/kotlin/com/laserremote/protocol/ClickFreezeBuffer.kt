package com.laserremote.protocol

/**
 * Circular lookback buffer that rolls back cursor coordinates by 80ms when a click occurs,
 * completely neutralizing the 1-2 degree pitch dip caused by thumb press force.
 */
class ClickFreezeBuffer(
    private val capacity: Int = 32,
    private val lookbackMs: Long = 80L
) {
    data class TimedPoint(
        val x: Float,
        val y: Float,
        val timestampMs: Long
    )

    private val ringX = FloatArray(capacity)
    private val ringY = FloatArray(capacity)
    private val ringTime = LongArray(capacity)
    private var head = 0
    private var count = 0

    fun record(x: Float, y: Float, timestampMs: Long) {
        ringX[head] = x
        ringY[head] = y
        ringTime[head] = timestampMs
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    fun clear() {
        head = 0
        count = 0
    }

    fun getFrozenCoordinate(clickTimestampMs: Long): TimedPoint? {
        if (count == 0) return null
        val targetTime = clickTimestampMs - lookbackMs
        var bestIdx = (head - 1 + capacity) % capacity

        for (i in 1..count) {
            val idx = (head - i + capacity) % capacity
            bestIdx = idx
            if (ringTime[idx] <= targetTime) {
                break
            }
        }
        return TimedPoint(ringX[bestIdx], ringY[bestIdx], ringTime[bestIdx])
    }
}
