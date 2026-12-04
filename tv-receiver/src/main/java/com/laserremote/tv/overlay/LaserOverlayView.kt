package com.laserremote.tv.overlay

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Choreographer
import android.view.View
import java.util.ArrayDeque
import kotlin.math.hypot

/**
 * Full-Screen Transparent Non-Focusable Overlay (`FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE`)
 * that renders the glowing laser pointer dot, comet trail, magnetic target halo, and click ripple
 * aligned to the TV's 60Hz/120Hz hardware VSync via [Choreographer].
 */
class LaserOverlayView(context: Context) : View(context), Choreographer.FrameCallback {

    private data class TrailNode(val x: Float, val y: Float, val alpha: Int)

    var targetX: Float = 960f
        private set
    var targetY: Float = 540f
        private set

    var renderedX: Float = 960f
        private set
    var renderedY: Float = 540f
        private set

    var isLaserVisible: Boolean = true
    private var clickRippleProgress: Float = 1.0f // 0.0 -> 1.0
    private var clickRippleX: Float = 960f
    private var clickRippleY: Float = 540f

    private var magnetBoxLeft = 0f
    private var magnetBoxTop = 0f
    private var magnetBoxRight = 0f
    private var magnetBoxBottom = 0f
    private var hasMagnetTarget = false

    private val trailHistory = ArrayDeque<TrailNode>(18)

    private val outerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00F5D4")
        style = Paint.Style.FILL
        maskFilter = BlurMaskFilter(24f, BlurMaskFilter.Blur.NORMAL)
    }

    private val coreDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#14B8A6")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5EEAD4")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val magnetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4400F5D4")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun applyRelativeDelta(dx: Float, dy: Float) {
        val maxW = if (width > 0) width.toFloat() else 1920f
        val maxH = if (height > 0) height.toFloat() else 1080f
        targetX = (targetX + dx).coerceIn(0f, maxW)
        targetY = (targetY + dy).coerceIn(0f, maxH)
    }

    fun setAbsoluteNormalized(normX: Float, normY: Float) {
        val maxW = if (width > 0) width.toFloat() else 1920f
        val maxH = if (height > 0) height.toFloat() else 1080f
        targetX = (normX * maxW).coerceIn(0f, maxW)
        targetY = (normY * maxH).coerceIn(0f, maxH)
    }

    fun recenter() {
        val maxW = if (width > 0) width.toFloat() else 1920f
        val maxH = if (height > 0) height.toFloat() else 1080f
        targetX = maxW / 2f
        targetY = maxH / 2f
        renderedX = targetX
        renderedY = targetY
        trailHistory.clear()
    }

    fun triggerClickRipple(x: Float, y: Float) {
        targetX = x
        targetY = y
        renderedX = x
        renderedY = y
        clickRippleX = x
        clickRippleY = y
        clickRippleProgress = 0.0f
    }

    fun setMagneticFocusBounds(left: Float, top: Float, right: Float, bottom: Float, active: Boolean) {
        hasMagnetTarget = active
        magnetBoxLeft = left
        magnetBoxTop = top
        magnetBoxRight = right
        magnetBoxBottom = bottom
    }

    override fun doFrame(frameTimeNanos: Long) {
        // High-frequency exponential smoothing aligned to VSync
        renderedX += (targetX - renderedX) * 0.55f
        renderedY += (targetY - renderedY) * 0.55f

        if (trailHistory.isEmpty() || hypot(renderedX - trailHistory.peekLast()!!.x, renderedY - trailHistory.peekLast()!!.y) > 3f) {
            if (trailHistory.size >= 14) trailHistory.pollFirst()
            trailHistory.addLast(TrailNode(renderedX, renderedY, 220))
        } else if (trailHistory.isNotEmpty()) {
            trailHistory.pollFirst()
        }

        if (clickRippleProgress < 1.0f) {
            clickRippleProgress = (clickRippleProgress + 0.08f).coerceAtMost(1.0f)
        }

        invalidate()
        if (isAttachedToWindow) {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isLaserVisible) return

        // 1. Magnetic UI Target Highlight Halo
        if (hasMagnetTarget) {
            canvas.drawRoundRect(
                magnetBoxLeft - 6f, magnetBoxTop - 6f,
                magnetBoxRight + 6f, magnetBoxBottom + 6f,
                14f, 14f, magnetPaint
            )
        }

        // 2. Laser Comet Trail
        var prev: TrailNode? = null
        var idx = 0
        val total = trailHistory.size
        for (node in trailHistory) {
            if (prev != null) {
                val ratio = (idx.toFloat() / total.coerceAtLeast(1))
                trailPaint.alpha = (ratio * 180).toInt()
                trailPaint.strokeWidth = 3f + ratio * 12f
                canvas.drawLine(prev.x, prev.y, node.x, node.y, trailPaint)
            }
            prev = node
            idx++
        }

        // 3. Click Shockwave Ripple
        if (clickRippleProgress < 1.0f) {
            val radius = 14f + clickRippleProgress * 56f
            ripplePaint.alpha = ((1.0f - clickRippleProgress) * 240).toInt()
            canvas.drawCircle(clickRippleX, clickRippleY, radius, ripplePaint)
        }

        // 4. Outer Laser Neon Glow & Inner High-Luminance Core
        canvas.drawCircle(renderedX, renderedY, 22f, outerGlowPaint)
        canvas.drawCircle(renderedX, renderedY, 8.5f, coreDotPaint)
    }
}
