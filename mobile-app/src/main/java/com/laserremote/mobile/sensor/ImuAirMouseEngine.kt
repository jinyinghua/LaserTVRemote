package com.laserremote.mobile.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.laserremote.protocol.ClickFreezeBuffer
import com.laserremote.protocol.LaserMotionProcessor
import kotlin.math.hypot

/**
 * 100Hz Free-Space Point-and-Touch Spatial Engine ("Aim with Wrist, Act with Thumb").
 */
class ImuAirMouseEngine(
    context: Context,
    private val onDeltaReady: (dx: Float, dy: Float, virtualX: Float, virtualY: Float, isAwake: Boolean, seq: Int) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gameRotSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

    val motionProcessor = LaserMotionProcessor(
        minCutoff = 1.15,
        beta = 0.045,
        baseSensitivityX = 26.0f,
        baseSensitivityY = 26.0f,
        dynamicAccelGain = 1.85f
    )
    private val freezeBuffer = ClickFreezeBuffer(capacity = 48, lookbackMs = 80L)

    private var isRunning = false

    var isTouchAnchorLocked: Boolean = false
        private set

    var lockedAnchorX: Float = 960f
        private set
    var lockedAnchorY: Float = 540f
        private set

    var virtualCursorX: Float = 960f
        private set
    var virtualCursorY: Float = 540f
        private set

    var isBeamAwake: Boolean = true
        private set

    private var lastGyroTimestampNs: Long = 0L
    private var lastActiveMotionMs: Long = SystemClock.uptimeMillis()
    private var currentRollRad: Float = 0f
    private var currentPitchRad: Float = 0f
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var sequenceCounter: Int = 0

    fun start() {
        if (isRunning) return
        isRunning = true
        lastGyroTimestampNs = 0L
        lastActiveMotionMs = SystemClock.uptimeMillis()
        motionProcessor.reset()
        gyroSensor?.let {
            sensorManager.registerListener(this, it, 10_000)
        }
        gameRotSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        sensorManager.unregisterListener(this)
    }

    fun lockAnchorOnTouchDown(): Pair<Float, Float> {
        val nowMs = SystemClock.uptimeMillis()
        val stable = freezeBuffer.getFrozenCoordinate(nowMs)
        if (stable != null) {
            virtualCursorX = stable.x
            virtualCursorY = stable.y
        }
        lockedAnchorX = virtualCursorX
        lockedAnchorY = virtualCursorY
        isTouchAnchorLocked = true
        isBeamAwake = true
        lastActiveMotionMs = nowMs
        return Pair(lockedAnchorX, lockedAnchorY)
    }

    fun unlockAnchorOnTouchUp() {
        isTouchAnchorLocked = false
        lastGyroTimestampNs = 0L
        motionProcessor.reset()
    }

    fun recenterNow() {
        virtualCursorX = 960f
        virtualCursorY = 540f
        lockedAnchorX = 960f
        lockedAnchorY = 540f
        isBeamAwake = true
        lastActiveMotionMs = SystemClock.uptimeMillis()
        freezeBuffer.clear()
        motionProcessor.reset()
    }

    fun applyMagneticPull(magnetX: Float, magnetY: Float, pullStrength: Float = 0.25f) {
        if (!isTouchAnchorLocked) {
            virtualCursorX += (magnetX - virtualCursorX) * pullStrength
            virtualCursorY += (magnetY - virtualCursorY) * pullStrength
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                currentPitchRad = orientationAngles[1]
                currentRollRad = orientationAngles[2]
            }

            Sensor.TYPE_GYROSCOPE -> {
                if (lastGyroTimestampNs == 0L) {
                    lastGyroTimestampNs = event.timestamp
                    return
                }
                val dtSec = ((event.timestamp - lastGyroTimestampNs) * 1e-9f).coerceIn(0.001f, 0.05f)
                lastGyroTimestampNs = event.timestamp

                val rawPitch = event.values[0]
                val rawYaw = event.values[2]
                val omegaMag = hypot(rawPitch.toDouble(), rawYaw.toDouble()).toFloat()
                val nowMs = SystemClock.uptimeMillis()

                if (omegaMag > 0.025f) {
                    if (!isBeamAwake && omegaMag > 0.12f) {
                        recenterNow()
                    }
                    isBeamAwake = true
                    lastActiveMotionMs = nowMs
                } else if (isBeamAwake && !isTouchAnchorLocked && (nowMs - lastActiveMotionMs > 2800L)) {
                    isBeamAwake = false
                }

                if (!isBeamAwake) return

                if (isTouchAnchorLocked) {
                    sequenceCounter = (sequenceCounter + 1) and 0xFFFF
                    onDeltaReady(0f, 0f, lockedAnchorX, lockedAnchorY, true, sequenceCounter)
                    return
                }

                val cosR = kotlin.math.cos(currentRollRad.toDouble()).toFloat()
                val sinR = kotlin.math.sin(currentRollRad.toDouble()).toFloat()
                val worldYaw = rawYaw * cosR - rawPitch * sinR
                val worldPitch = rawPitch * cosR + rawYaw * sinR

                val (dx, dy) = motionProcessor.processGyroDelta(
                    omegaYawRadSec = worldYaw,
                    omegaPitchRadSec = worldPitch,
                    dtSeconds = dtSec,
                    timestampNs = event.timestamp,
                    dampingFactor = 1.0f
                )

                virtualCursorX = (virtualCursorX + dx).coerceIn(0f, 1920f)
                virtualCursorY = (virtualCursorY + dy).coerceIn(0f, 1080f)

                freezeBuffer.record(virtualCursorX, virtualCursorY, nowMs)
                sequenceCounter = (sequenceCounter + 1) and 0xFFFF

                onDeltaReady(dx, dy, virtualCursorX, virtualCursorY, isBeamAwake, sequenceCounter)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
