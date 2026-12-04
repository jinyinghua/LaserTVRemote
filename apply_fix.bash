#!/usr/bin/env bash
set -e

echo ">>> 正在修复 protocol-core (1 Euro Filter 导数计算、单元测试断言与 JUnit4 依赖)..."

cat << 'EOF' > protocol-core/build.gradle.kts
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(kotlin("test-junit"))
}
EOF

cat << 'EOF' > protocol-core/src/main/kotlin/com/laserremote/protocol/OneEuroFilter.kt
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
EOF

cat << 'EOF' > protocol-core/src/test/kotlin/com/laserremote/protocol/ProtocolCoreTest.kt
package com.laserremote.protocol

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProtocolCoreTest {

    @Test
    fun `test 12-byte UDP packet encode and decode roundtrip`() {
        val original = LaserPacketCodec.LaserUdpFrame(
            isAbsolute = false,
            sequenceNumber = 48123,
            x = -14.75f,
            y = 8.25f,
            flags = LaserPacketCodec.FLAG_CLUTCH_ACTIVE or LaserPacketCodec.FLAG_CLICK_FREEZE
        )
        val encoded = LaserPacketCodec.encode(original)
        assertEquals(12, encoded.size)

        val decoded = LaserPacketCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(original.isAbsolute, decoded.isAbsolute)
        assertEquals(original.sequenceNumber, decoded.sequenceNumber)
        assertEquals(original.x, decoded.x, 1e-4f)
        assertEquals(original.y, decoded.y, 1e-4f)
        assertTrue(decoded.isClutchActive)
        assertTrue(decoded.isClickFrozen)
    }

    @Test
    fun `test 1 Euro filter attenuates high frequency tremor while tracking fast flick`() {
        val filter = OneEuroFilter(minCutoff = 1.0, beta = 0.05)
        var tNs = 0L
        val dtNs = 10_000_000L // 100Hz (10ms per sample)

        var maxTremorOutput = 0.0
        for (i in 0 until 50) {
            tNs += dtNs
            val noisy = if (i % 2 == 0) 0.15 else -0.15
            val out = filter.filter(noisy, tNs)
            if (i > 10) maxTremorOutput = maxOf(maxTremorOutput, abs(out))
        }
        assertTrue(maxTremorOutput < 0.08, "1 Euro filter should suppress stationary hand tremor (was $maxTremorOutput)")

        // Fast wrist flick to 15.0 over two 10ms samples (20ms total)
        tNs += dtNs
        val flickFrame1 = filter.filter(15.0, tNs)
        tNs += dtNs
        val flickFrame2 = filter.filter(15.0, tNs)
        assertTrue(flickFrame1 > 2.5, "1 Euro filter should jump immediately on frame 1 (was $flickFrame1)")
        assertTrue(flickFrame2 > 6.0, "1 Euro filter should converge rapidly by frame 2 (was $flickFrame2)")
    }

    @Test
    fun `test 80ms click freeze buffer recovers pre-dip coordinate`() {
        val buffer = ClickFreezeBuffer(capacity = 32, lookbackMs = 80L)
        for (t in 0L..120L step 10L) {
            buffer.record(500f, 300f, t)
        }
        buffer.record(501f, 312f, 130L)
        buffer.record(502f, 328f, 140L)
        buffer.record(504f, 340f, 160L)
        buffer.record(505f, 348f, 180L)

        val frozen = buffer.getFrozenCoordinate(180L)
        assertNotNull(frozen)
        assertEquals(500f, frozen.x, 0.1f)
        assertEquals(300f, frozen.y, 0.1f)
    }
}
EOF

echo ">>> 正在更新 mobile-app (隔空自由指向 + 触屏瞬间锁点 + 单点点击 / 滑动定点滑动 + 三重无感校准)..."

cat << 'EOF' > mobile-app/src/main/java/com/laserremote/mobile/sensor/ImuAirMouseEngine.kt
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
EOF

cat << 'EOF' > mobile-app/src/main/java/com/laserremote/mobile/ui/LaserTouchpadView.kt
package com.laserremote.mobile.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * "Aim in Free Space -> Tap to Click / Slide to Swipe at Aimed Coordinate" Touch Surface.
 */
class LaserTouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onTouchAnchorLock(): Pair<Float, Float>
        fun onTouchAnchorRelease()
        fun onTapClickAtAnchor(anchorX: Float, anchorY: Float, isLongPress: Boolean)
        fun onSwipeFromAnchor(
            anchorX: Float,
            anchorY: Float,
            targetX: Float,
            targetY: Float,
            durationMs: Long,
            isFinished: Boolean
        )
        fun onCalibrateRecenter()
    }

    var listener: Listener? = null

    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    private var isTouching = false
    private var isSwipingFromAnchor = false

    private var downX = 0f
    private var downY = 0f
    private var currentTouchX = 0f
    private var currentTouchY = 0f
    private var downTimestamp = 0L

    private var lockedTvAnchorX = 960f
    private var lockedTvAnchorY = 540f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        color = Color.parseColor("#00F5D4")
    }

    private val vectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#38BDF8")
    }

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2600F5D4")
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 34f
        textAlign = Paint.Align.CENTER
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onLongPress(e: MotionEvent) {
            if (!isSwipingFromAnchor) {
                triggerHaptic(38, 180)
                listener?.onTapClickAtAnchor(lockedTvAnchorX, lockedTvAnchorY, isLongPress = true)
            }
        }
    })

    fun triggerHaptic(durationMs: Long = 12L, amplitude: Int = 90) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTouching = true
                isSwipingFromAnchor = false
                downX = event.x
                downY = event.y
                currentTouchX = event.x
                currentTouchY = event.y
                downTimestamp = SystemClock.uptimeMillis()

                val anchored = listener?.onTouchAnchorLock() ?: Pair(960f, 540f)
                lockedTvAnchorX = anchored.first
                lockedTvAnchorY = anchored.second
                triggerHaptic(8, 55)
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                currentTouchX = event.x
                currentTouchY = event.y
                val dist = hypot((currentTouchX - downX).toDouble(), (currentTouchY - downY).toDouble()).toFloat()

                if (dist > 36f) {
                    isSwipingFromAnchor = true
                    val tvDx = ((currentTouchX - downX) / width.coerceAtLeast(1)) * 1100f
                    val tvDy = ((currentTouchY - downY) / height.coerceAtLeast(1)) * 750f
                    val targetX = (lockedTvAnchorX + tvDx).coerceIn(20f, 1900f)
                    val targetY = (lockedTvAnchorY + tvDy).coerceIn(20f, 1060f)
                    val elapsed = (SystemClock.uptimeMillis() - downTimestamp).coerceIn(100L, 600L)

                    listener?.onSwipeFromAnchor(
                        anchorX = lockedTvAnchorX,
                        anchorY = lockedTvAnchorY,
                        targetX = targetX,
                        targetY = targetY,
                        durationMs = elapsed,
                        isFinished = false
                    )
                }
                invalidate()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val elapsed = SystemClock.uptimeMillis() - downTimestamp
                val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()).toFloat()

                if (!isSwipingFromAnchor && dist <= 36f && elapsed < 320L) {
                    triggerHaptic(15, 150)
                    listener?.onTapClickAtAnchor(lockedTvAnchorX, lockedTvAnchorY, isLongPress = false)
                } else if (isSwipingFromAnchor) {
                    val tvDx = ((event.x - downX) / width.coerceAtLeast(1)) * 1100f
                    val tvDy = ((event.y - downY) / height.coerceAtLeast(1)) * 750f
                    val targetX = (lockedTvAnchorX + tvDx).coerceIn(20f, 1900f)
                    val targetY = (lockedTvAnchorY + tvDy).coerceIn(20f, 1060f)
                    triggerHaptic(18, 120)
                    listener?.onSwipeFromAnchor(
                        anchorX = lockedTvAnchorX,
                        anchorY = lockedTvAnchorY,
                        targetX = targetX,
                        targetY = targetY,
                        durationMs = elapsed.coerceIn(140L, 550L),
                        isFinished = true
                    )
                }

                isTouching = false
                isSwipingFromAnchor = false
                listener?.onTouchAnchorRelease()
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = if (isTouching) downX else width / 2f
        val cy = if (isTouching) downY else height / 2f

        ringPaint.alpha = if (isTouching) 240 else 110
        canvas.drawCircle(cx, cy, 115f, corePaint)
        canvas.drawCircle(cx, cy, 115f, ringPaint)
        canvas.drawCircle(cx, cy, 24f, ringPaint)

        if (isTouching && isSwipingFromAnchor) {
            canvas.drawLine(downX, downY, currentTouchX, currentTouchY, vectorPaint)
            canvas.drawCircle(currentTouchX, currentTouchY, 28f, vectorPaint)
        }

        val hint = when {
            isSwipingFromAnchor -> "正在所指坐标 (${lockedTvAnchorX.toInt()}, ${lockedTvAnchorY.toInt()}) 处执行定点滑动"
            isTouching -> "已锁定瞄准坐标 (${lockedTvAnchorX.toInt()}, ${lockedTvAnchorY.toInt()}) · 抬手即点击 / 拖动即滑动"
            else -> "手腕对准电视移动光标 · 单点屏幕=点击 · 滑动屏幕=在所指坐标滑动"
        }
        canvas.drawText(hint, width / 2f, height - 64f, textPaint)
    }
}
EOF

cat << 'EOF' > mobile-app/src/main/java/com/laserremote/mobile/MainActivity.kt
package com.laserremote.mobile

import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.laserremote.mobile.ble.BleHidMouseController
import com.laserremote.mobile.net.UdpTcpNetworkClient
import com.laserremote.mobile.sensor.ImuAirMouseEngine
import com.laserremote.mobile.ui.LaserTouchpadView
import com.laserremote.protocol.LaserPacketCodec
import com.laserremote.protocol.ReliableControlMessage

class MainActivity : AppCompatActivity(), LaserTouchpadView.Listener {

    private lateinit var imuEngine: ImuAirMouseEngine
    private lateinit var networkClient: UdpTcpNetworkClient
    private lateinit var bleHidController: BleHidMouseController
    private lateinit var touchpadView: LaserTouchpadView
    private lateinit var statusLabel: TextView

    private var useBleHidMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0F172A.toInt())
            setPadding(32, 48, 32, 32)
        }

        statusLabel = TextView(this).apply {
            text = "正在通过 mDNS 搜索局域网电视 (_laserremote._udp)..."
            setTextColor(0xFF5EEAD4.toInt())
            textSize = 14f
        }
        root.addView(statusLabel)

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 20)
        }

        val btnConnectIp = Button(this).apply {
            text = "手动连接TV"
            setOnClickListener { promptManualIpDialog() }
        }
        val btnModeToggle = Button(this).apply {
            text = "模式: Wi-Fi UDP"
            setOnClickListener {
                useBleHidMode = !useBleHidMode
                text = if (useBleHidMode) "模式: 蓝牙HID免装" else "模式: Wi-Fi UDP"
                if (useBleHidMode) bleHidController.registerHidProfile(this@MainActivity)
            }
        }
        val btnRecenter = Button(this).apply {
            text = "🎯 一键居中校准"
            setOnClickListener { onCalibrateRecenter() }
        }
        topBar.addView(btnConnectIp)
        topBar.addView(btnModeToggle)
        topBar.addView(btnRecenter)
        root.addView(topBar)

        touchpadView = LaserTouchpadView(this).apply {
            listener = this@MainActivity
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(touchpadView)

        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf("BACK" to "返回", "HOME" to "主页", "PLAY_PAUSE" to "播放/暂停", "VOLUME_UP" to "音量+").forEach { (code, title) ->
            navBar.addView(Button(this).apply {
                text = title
                setOnClickListener {
                    touchpadView.triggerHaptic(14)
                    if (useBleHidMode && code == "BACK") {
                        bleHidController.sendClick(isRightClickBack = true)
                    } else {
                        networkClient.sendReliableCommand(ReliableControlMessage.KeyAction(code))
                    }
                }
            })
        }
        root.addView(navBar)
        setContentView(root)

        setupEngines()
    }

    private fun setupEngines() {
        bleHidController = BleHidMouseController(this) { connected, name ->
            runOnUiThread {
                statusLabel.text = if (connected) "蓝牙 HID 已直连: $name" else "蓝牙 HID 等待电视配对"
            }
        }

        networkClient = UdpTcpNetworkClient(
            context = this,
            scope = lifecycleScope,
            onReverseMessage = { msg -> handleTvReverseFeedback(msg) },
            onStatusChanged = { connected, info ->
                runOnUiThread {
                    statusLabel.text = if (connected) "UDP+TCP 极速已连接 ($info)" else info
                }
            }
        )
        networkClient.startAutoDiscovery()

        imuEngine = ImuAirMouseEngine(this) { dx, dy, _, _, isAwake, seq ->
            if (useBleHidMode) {
                if (isAwake && !imuEngine.isTouchAnchorLocked) {
                    bleHidController.sendMouseReport(dx, dy)
                }
            } else {
                var flags = if (isAwake) LaserPacketCodec.FLAG_CLUTCH_ACTIVE else 0
                if (imuEngine.isTouchAnchorLocked) {
                    flags = flags or LaserPacketCodec.FLAG_CLICK_FREEZE
                }
                networkClient.sendUdpFrame(
                    LaserPacketCodec.LaserUdpFrame(
                        isAbsolute = false,
                        sequenceNumber = seq,
                        x = dx,
                        y = dy,
                        flags = flags
                    )
                )
            }
        }
    }

    private fun handleTvReverseFeedback(msg: ReliableControlMessage) {
        when (msg) {
            is ReliableControlMessage.HapticHoverPulse -> {
                runOnUiThread {
                    touchpadView.triggerHaptic(8L, 75)
                    imuEngine.applyMagneticPull(msg.magnetX, msg.magnetY, pullStrength = 0.22f)
                }
            }
            is ReliableControlMessage.ImeFocusChanged -> {
                if (msg.focused) {
                    runOnUiThread { promptRemoteKeyboardDialog(msg.hintText, msg.existingText) }
                }
            }
            else -> Unit
        }
    }

    override fun onTouchAnchorLock(): Pair<Float, Float> {
        return imuEngine.lockAnchorOnTouchDown()
    }

    override fun onTouchAnchorRelease() {
        imuEngine.unlockAnchorOnTouchUp()
    }

    override fun onTapClickAtAnchor(anchorX: Float, anchorY: Float, isLongPress: Boolean) {
        if (useBleHidMode) {
            bleHidController.sendClick(isRightClickBack = false)
        } else {
            networkClient.sendReliableCommand(
                ReliableControlMessage.Click(x = anchorX, y = anchorY, isLongPress = isLongPress)
            )
        }
    }

    override fun onSwipeFromAnchor(
        anchorX: Float,
        anchorY: Float,
        targetX: Float,
        targetY: Float,
        durationMs: Long,
        isFinished: Boolean
    ) {
        if (!isFinished) return
        if (useBleHidMode) {
            val wheelSteps = ((targetY - anchorY) / 36f).toInt()
            bleHidController.sendMouseReport(0f, 0f, wheel = wheelSteps)
        } else {
            networkClient.sendReliableCommand(
                ReliableControlMessage.Swipe(
                    startX = anchorX,
                    startY = anchorY,
                    endX = targetX,
                    endY = targetY,
                    durationMs = durationMs
                )
            )
        }
    }

    override fun onCalibrateRecenter() {
        touchpadView.triggerHaptic(22, 160)
        imuEngine.recenterNow()
        if (!useBleHidMode) {
            networkClient.sendUdpFrame(
                LaserPacketCodec.LaserUdpFrame(
                    isAbsolute = false,
                    sequenceNumber = 0,
                    x = 0f,
                    y = 0f,
                    flags = LaserPacketCodec.FLAG_CLUTCH_ACTIVE or LaserPacketCodec.FLAG_RECENTER
                )
            )
        }
    }

    private fun promptManualIpDialog() {
        val input = EditText(this).apply { hint = "例如 192.168.1.105" }
        AlertDialog.Builder(this)
            .setTitle("输入电视端 IP 地址")
            .setView(input)
            .setPositiveButton("连接") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) networkClient.connectToTv(ip)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptRemoteKeyboardDialog(hint: String, existing: String) {
        val input = EditText(this).apply {
            this.hint = hint.ifEmpty { "向电视输入框发送文字" }
            setText(existing)
        }
        AlertDialog.Builder(this)
            .setTitle("电视输入框同步打字")
            .setView(input)
            .setPositiveButton("发送至电视") { _, _ ->
                networkClient.sendReliableCommand(
                    ReliableControlMessage.TextCommit(input.text.toString(), submitEnter = true)
                )
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        imuEngine.start()
    }

    override fun onPause() {
        super.onPause()
        imuEngine.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        networkClient.disconnect()
    }
}
EOF

echo "✅ 全部 6 个核心文件已更新完毕！"
echo "现在可以直接运行: git add . && git commit -m 'fix: update point-and-tap interaction and fix 1-euro filter test' && git push"