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
 *
 * Interaction Logic:
 * 1. Free-Space Aiming (No touch required): Moving the wrist moves the laser dot on the TV continuously.
 * 2. Touch Down (`ACTION_DOWN`): Immediately locks the aimed TV coordinate `(anchorX, anchorY)` using
 *    80ms lookback anti-shake so thumb impact never shifts the target.
 * 3. Single Tap (`ACTION_UP` within 240ms & < 36px movement): Clicks at the locked `(anchorX, anchorY)`.
 * 4. Slide on Screen (`ACTION_MOVE` > 36px -> `ACTION_UP`): Performs a touch swipe on the TV starting
 *    directly from the aimed `(anchorX, anchorY)` along the thumb's slide vector `(dx, dy)`!
 *    - Useful for dragging video seekbars at a pointed position, scrolling a specific sub-list on TV,
 *      or swiping poster carousels right where the laser is pointing.
 * 5. Calibration Button / Double-Tap Calibration Zone: Instant recenter to (960, 540).
 */
class LaserTouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        /** Called on ACTION_DOWN to freeze & lock the aimed TV coordinate */
        fun onTouchAnchorLock(): Pair<Float, Float>
        /** Called on ACTION_UP to resume free-space wrist pointing */
        fun onTouchAnchorRelease()
        /** Single tap on screen -> Click at locked (anchorX, anchorY) */
        fun onTapClickAtAnchor(anchorX: Float, anchorY: Float, isLongPress: Boolean)
        /** Live thumb drag preview / completion starting from locked (anchorX, anchorY) */
        fun onSwipeFromAnchor(
            anchorX: Float,
            anchorY: Float,
            targetX: Float,
            targetY: Float,
            durationMs: Long,
            isFinished: Boolean
        )
        /** Instant calibration / recenter to TV center (960, 540) */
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

                // Lock the aimed TV coordinate immediately (with 80ms lookback stabilization)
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
                    // Map screen slide delta to TV coordinate delta starting from lockedTvAnchor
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
                    // Single tap -> Click at the locked aimed coordinate!
                    triggerHaptic(15, 150)
                    listener?.onTapClickAtAnchor(lockedTvAnchorX, lockedTvAnchorY, isLongPress = false)
                } else if (isSwipingFromAnchor) {
                    // Commit the directional swipe starting from the aimed coordinate!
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

        // If user is sliding their thumb, draw the directional swipe vector from the locked anchor point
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
