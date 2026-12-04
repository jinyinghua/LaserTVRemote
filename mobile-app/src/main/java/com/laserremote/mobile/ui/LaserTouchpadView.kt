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
