package com.laserremote.tv.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import com.laserremote.protocol.ReliableControlMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Accessibility Service that binds into [LaserReceiverEngine] to provide cross-app click,
 * focus-stepping swipe for Coocaa TV Launcher, magnetic button sniffing, and IME keyboard popups.
 */
class LaserAccessibilityService : AccessibilityService() {

    private val ioScope = CoroutineScope(Dispatchers.IO)

    override fun onServiceConnected() {
        super.onServiceConnected()
        LaserReceiverEngine.ensureStarted(this, a11yService = this)
    }

    fun dispatchModernTap(x: Float, y: Float, isLongPress: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, if (isLongPress) 600L else 45L)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    fun dispatchModernSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 1000L))
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            val src = event.source ?: return
            if (src.isEditable) {
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    src.hintText?.toString() ?: "输入搜索内容"
                } else {
                    "输入搜索内容"
                }
                val notify = ReliableControlMessage.ImeFocusChanged(
                    focused = true,
                    hintText = hint,
                    existingText = src.text?.toString() ?: ""
                )
                ioScope.launch {
                    LaserReceiverEngine.activeClientWriter?.println(notify.toWireLine())
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        super.onDestroy()
        if (LaserReceiverEngine.accessibilityService === this) {
            LaserReceiverEngine.accessibilityService = null
        }
    }
}
