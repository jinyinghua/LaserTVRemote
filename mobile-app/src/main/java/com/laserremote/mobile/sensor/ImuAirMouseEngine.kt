package com.laserremote.mobile.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.laserremote.protocol.ClickFreezeBuffer
import com.laserremote.protocol.LaserMotionProcessor
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 100Hz Free-Space Point-and-Touch Spatial Engine ("Aim with Wrist, Act with Thumb").
 *
 * Interaction Architecture:
 * 1. Continuous Free-Space Pointing: As soon as the phone is lifted/held in hand, the laser dot tracks
 *    wrist yaw/pitch continuously—no need to hold the screen just to move the cursor.
 * 2. Touch-Down Anchor Lock (`lockAnchorOnTouchDown`): The moment the thumb touches the glass (`ACTION_DOWN`),
 *    we snap and lock the anchor coordinate `(anchorX, anchorY)` using the 80ms lookback buffer
 *    (`ClickFreezeBuffer`) so that neither the thumb-press impact nor subsequent thumb sliding on the screen
 *    causes the target coordinate to drift.
 *    - Single Tap (`ACTION_UP` with minimal displacement): Clicks directly at `(anchorX, anchorY)`.
 *    - Thumb Slide (`ACTION_MOVE` -> `ACTION_UP`): Performs a directional touch swipe on the TV starting
 *      strictly at the aimed `(anchorX, anchorY)`!
 * 3. Triple Zero-Effort Calibration:
 *    - Mechanism A (Edge-Push Auto-Clamping): Pushing the laser against the TV's physical boundary (0..1920, 0..1080)
 *      naturally clamps and absorbs accumulated angular offset—just push past the edge and pull back.
 *    - Mechanism B (Rest-on-Table Auto-Sleep & Pick-up Centering): When angular rate < 0.015 rad/s and pitch is flat
 *      for 2.5s, the beam sleeps; picking the phone back up smoothly re-anchors the beam to (960, 540).
 *    - Mechanism C (One-Key / Shake Instant Recenter): Double-tap the bottom bar or flick-shake to snap to center.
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

    // True when thumb is touching the screen (freezes gyro cursor movement so swipe/tap acts on locked anchor)
    var isTouchAnchorLocked: Boolean = false
        private set

    // The locked TV coordinate where the user aimed right before touching the screen
    var lockedAnchorX: Float = 960f
        private set
    var lockedAnchorY: Float = 540f
        private set

    // Live virtual 1920x1080 cursor position on the TV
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
            sensorManager.registerListener(this, it, 10_000) // 100Hz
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

    /**
     * Called on `MotionEvent.ACTION_DOWN`:
     * Locks the cursor at the stable coordinate from 80ms ago (before thumb contact shook the phone)
     * so subsequent tap or thumb-slide executes accurately at the aimed point.
     */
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

    /**
     * Called on `MotionEvent.ACTION_UP` or `ACTION_CANCEL`:
     * Releases the anchor lock so free-space wrist pointing resumes smoothly.
     */
    fun unlockAnchorOnTouchUp() {
        isTouchAnchorLocked = false
        lastGyroTimestampNs = 0L
        motionProcessor.reset()
    }

    /**
     * Instant calibration: Snaps virtual cursor to TV center (960, 540) and clears drift history.
     */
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

                // Auto-Sleep & Pick-up Auto-Recenter Calibration:
                // If stationary (< 0.015 rad/s) for > 2800ms, sleep the laser beam.
                // When picked back up (omegaMag > 0.12 rad/s from sleep), automatically recenter to (960, 540)!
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

                // While thumb is touching glass (tapping or sliding at the aimed coordinate),
                // keep the laser anchored at (lockedAnchorX, lockedAnchorY) so phone tilt during thumb slide doesn't shift the origin!
                if (isTouchAnchorLocked) {
                    sequenceCounter = (sequenceCounter + 1) and 0xFFFF
                    onDeltaReady(0f, 0f, lockedAnchorX, lockedAnchorY, true, sequenceCounter)
                    return
                }

                // De-rotate by Roll angle so tilted sofa posture still maps wrist left/right to TV horizontal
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

                // Edge-Push Calibration: clamping to [0..1920] and [0..1080] naturally absorbs any gyro offset
                // when the user sweeps the pointer into the TV screen bezel.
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
