package com.laserremote.tv.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.View
import java.util.ArrayDeque
import kotlin.math.hypot

/**
 * Hardware-Accelerated & TV-GPU-Safe Full-Screen Laser Pointer Overlay for Android 5.1.1+.
 *
 * Why previous version didn't render on Coocaa 5.1.1:
 * 1. `BlurMaskFilter` + `LAYER_TYPE_SOFTWARE` on a 1920x1080 fullscreen window exceeds the software
 *    canvas memory budget on many Android 5.1 TV GPUs (Mali-450 / Mali-T820) and silently skips drawing!
 *    Replaced with a zero-overhead `RadialGradient` shader that works 100% on hardware acceleration.
 * 2. Always keeps the laser dot visible (`isLaserVisible = true`) and schedules 60fps redraws on the
 *    main UI thread Handler so thread-safety never drops frames.
 */
class LaserOverlayView(context: Context) : View(context) {

    private data class TrailNode(val x: Float, val y: Float)

    private val uiHandler = Handler(Looper.getMainLooper())

    @Volatile
    var targetX: Float = 960f
        private set
    @Volatile
    var targetY: Float = 540f
        private set

    var renderedX: Float = 960f
        private set
    var renderedY: Float = 540f
        private set

    private var clickRippleProgress: Float = 1.0f
    private var clickRippleX: Float = 960f
    private var clickRippleY: Float = 540f

    private var swipeLineAlpha: Float = 0.0f
    private var swipeStartX: Float = 0f
    private var swipeStartY: Float = 0f
    private var swipeEndX: Float = 0f
    private var swipeEndY: Float = 0f

    private val magnetRect = RectF()
    @Volatile
    private var hasMagnetTarget = false

    private val trailHistory = ArrayDeque<TrailNode>(16)

    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val midRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC00F5D4")
        style = Paint.Style.FILL
    }

    private val coreDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9900F5D4")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00F5D4")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00F5D4")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    private val swipeArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }

    private val magnetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9900F5D4")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }

    private val frameLoop = object : Runnable {
        override fun run() {
            stepAnimation()
            invalidate()
            uiHandler.postDelayed(this, 16L) // Reliable 60fps loop across all Android 5.1+ TVs
        }
    }

    init {
        setWillNotDraw(false)
        uiHandler.post(frameLoop)
    }

    private fun screenW(): Float = if (width > 100) width.toFloat() else 1920f
    private fun screenH(): Float = if (height > 100) height.toFloat() else 1080f

    fun applyRelativeDelta(dx: Float, dy: Float) {
        targetX = (targetX + dx).coerceIn(12f, screenW() - 12f)
        targetY = (targetY + dy).coerceIn(12f, screenH() - 12f)
    }

    fun setAbsoluteNormalized(normX: Float, normY: Float) {
        targetX = (normX * screenW()).coerceIn(12f, screenW() - 12f)
        targetY = (normY * screenH()).coerceIn(12f, screenH() - 12f)
    }

    fun recenter() {
        targetX = screenW() / 2f
        targetY = screenH() / 2f
        uiHandler.post {
            renderedX = targetX
            renderedY = targetY
            trailHistory.clear()
            invalidate()
        }
    }

    fun triggerClickRipple(x: Float, y: Float) {
        val clampedX = x.coerceIn(12f, screenW() - 12f)
        val clampedY = y.coerceIn(12f, screenH() - 12f)
        targetX = clampedX
        targetY = clampedY
        uiHandler.post {
            renderedX = clampedX
            renderedY = clampedY
            clickRippleX = clampedX
            clickRippleY = clampedY
            clickRippleProgress = 0.0f
            invalidate()
        }
    }

    fun triggerSwipeVisual(x1: Float, y1: Float, x2: Float, y2: Float) {
        uiHandler.post {
            swipeStartX = x1
            swipeStartY = y1
            swipeEndX = x2
            swipeEndY = y2
            swipeLineAlpha = 1.0f
            invalidate()
        }
    }

    fun setMagneticFocusBounds(left: Float, top: Float, right: Float, bottom: Float, active: Boolean) {
        uiHandler.post {
            hasMagnetTarget = active
            if (active) {
                magnetRect.set(left - 6f, top - 6f, right + 6f, bottom + 6f)
            }
        }
    }

    private fun stepAnimation() {
        renderedX += (targetX - renderedX) * 0.6f
        renderedY += (targetY - renderedY) * 0.6f

        val last = trailHistory.peekLast()
        if (last == null || hypot(renderedX - last.x, renderedY - last.y) > 2.5f) {
            if (trailHistory.size >= 14) trailHistory.pollFirst()
            trailHistory.addLast(TrailNode(renderedX, renderedY))
        } else if (trailHistory.isNotEmpty()) {
            trailHistory.pollFirst()
        }

        if (clickRippleProgress < 1.0f) {
            clickRippleProgress = (clickRippleProgress + 0.07f).coerceAtMost(1.0f)
        }
        if (swipeLineAlpha > 0.0f) {
            swipeLineAlpha = (swipeLineAlpha - 0.05f).coerceAtLeast(0.0f)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 1. Magnetic UI Target Highlight Halo
        if (hasMagnetTarget) {
            canvas.drawRoundRect(magnetRect, 14f, 14f, magnetPaint)
        }

        // 2. Laser Comet Trail
        var prev: TrailNode? = null
        var idx = 0
        val total = trailHistory.size
        for (node in trailHistory) {
            if (prev != null) {
                val ratio = idx.toFloat() / total.coerceAtLeast(1)
                trailPaint.alpha = (ratio * 190).toInt()
                trailPaint.strokeWidth = 3f + ratio * 13f
                canvas.drawLine(prev.x, prev.y, node.x, node.y, trailPaint)
            }
            prev = node
            idx++
        }

        // 3. Swipe Trajectory Line Feedback
        if (swipeLineAlpha > 0.0f) {
            swipeArrowPaint.alpha = (swipeLineAlpha * 230).toInt()
            canvas.drawLine(swipeStartX, swipeStartY, swipeEndX, swipeEndY, swipeArrowPaint)
            canvas.drawCircle(swipeEndX, swipeEndY, 10f, swipeArrowPaint)
        }

        // 4. Click Shockwave Ripple
        if (clickRippleProgress < 1.0f) {
            val radius = 14f + clickRippleProgress * 60f
            ripplePaint.alpha = ((1.0f - clickRippleProgress) * 250).toInt()
            canvas.drawCircle(clickRippleX, clickRippleY, radius, ripplePaint)
        }

        // 5. High-Visibility GPU-Safe Laser Dot (Outer Radial Glow + Teal Ring + White Core)
        outerHaloPaint.shader = RadialGradient(
            renderedX, renderedY, 34f,
            intArrayOf(Color.parseColor("#AA00F5D4"), Color.parseColor("#3300F5D4"), Color.TRANSPARENT),
            floatArrayOf(0.0f, 0.55f, 1.0f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(renderedX, renderedY, 34f, outerHaloPaint)
        canvas.drawCircle(renderedX, renderedY, 13f, midRingPaint)
        canvas.drawCircle(renderedX, renderedY, 6.5f, coreDotPaint)
        canvas.drawCircle(renderedX, renderedY, 20f, crosshairPaint)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        uiHandler.removeCallbacks(frameLoop)
    }
}
