#!/usr/bin/env bash
set -e

echo ">>> 正在为 Android 5.1.1 (API 22 / arm64-v8a) 降级并适配 tv-receiver..."

cat << 'EOF' > tv-receiver/build.gradle.kts
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.laserremote.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.laserremote.tv"
        minSdk = 22 // Compatible with Android 5.1.1 (Lollipop MR1) & arm64-v8a
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":protocol-core"))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
EOF

cat << 'EOF' > tv-receiver/src/main/java/com/laserremote/tv/service/LaserAccessibilityService.kt
package com.laserremote.tv.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.laserremote.protocol.LaserPacketCodec
import com.laserremote.protocol.ReliableControlMessage
import com.laserremote.tv.overlay.LaserOverlayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket

/**
 * Core Android TV Receiver Service (Compatible down to Android 5.1.1 / API 22):
 * - Android 7.0+ (API 24+): Uses `dispatchGesture()` for pixel-exact cross-app tap & swipe.
 * - Android 5.1.1 (API 22-23): Uses `su input tap/swipe` (if rooted) + AccessibilityNodeInfo
 *   `ACTION_CLICK` / `ACTION_SCROLL_FORWARD` / `ACTION_SCROLL_BACKWARD` node traversal!
 */
class LaserAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var windowManager: WindowManager? = null
    private var overlayView: LaserOverlayView? = null
    private var nsdManager: NsdManager? = null

    private var udpSocket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null
    @Volatile
    private var activeClientWriter: PrintWriter? = null

    private var lastHoveredNodeBounds: Rect? = null
    private var lastHoverCheckMs: Long = 0L

    private val hasSuBinary: Boolean by lazy {
        listOf("/system/bin/su", "/system/xbin/su", "/sbin/su").any { File(it).exists() }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        setupLaserOverlayWindow()
        startUdpReceiverLoop()
        startTcpControlServer()
        registerMdnsService()
    }

    private fun setupLaserOverlayWindow() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        overlayView = LaserOverlayView(this)

        // TYPE_ACCESSIBILITY_OVERLAY is available starting Android 5.1 (API 22)
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        windowManager?.addView(overlayView, params)
    }

    private fun startUdpReceiverLoop() {
        serviceScope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(ReliableControlMessage.DEFAULT_UDP_PORT).apply {
                    receiveBufferSize = 64 * 1024
                }
                udpSocket = sock
                val buf = ByteArray(64)
                val packet = DatagramPacket(buf, buf.size)
                var lastSequence = -1

                while (isActive && !sock.isClosed) {
                    sock.receive(packet)
                    val frame = LaserPacketCodec.decode(packet.data, packet.length) ?: continue

                    if (frame.isRecenter) {
                        overlayView?.post { overlayView?.recenter() }
                        lastSequence = frame.sequenceNumber
                        continue
                    }

                    if (!LaserPacketCodec.isSequenceNewer(frame.sequenceNumber, lastSequence)) {
                        continue
                    }
                    lastSequence = frame.sequenceNumber

                    val overlay = overlayView ?: continue
                    overlay.isLaserVisible = frame.isClutchActive
                    if (frame.isAbsolute) {
                        overlay.setAbsoluteNormalized(frame.x, frame.y)
                    } else {
                        overlay.applyRelativeDelta(frame.x, frame.y)
                    }

                    val now = SystemClock.uptimeMillis()
                    if (frame.isClutchActive && now - lastHoverCheckMs >= 40L) {
                        lastHoverCheckMs = now
                        checkMagneticHoverTarget(overlay.targetX, overlay.targetY)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun startTcpControlServer() {
        serviceScope.launch(Dispatchers.IO) {
            try {
                val server = ServerSocket(ReliableControlMessage.DEFAULT_TCP_PORT)
                tcpServerSocket = server
                while (isActive && !server.isClosed) {
                    val client = server.accept().apply { tcpNoDelay = true }
                    val writer = PrintWriter(client.getOutputStream(), true)
                    activeClientWriter = writer

                    launch(Dispatchers.IO) {
                        try {
                            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                            while (isActive && !client.isClosed) {
                                val line = reader.readLine() ?: break
                                val msg = ReliableControlMessage.parseWireLine(line) ?: continue
                                handleReliableCommand(msg)
                            }
                        } catch (_: Exception) {
                        } finally {
                            try { client.close() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun handleReliableCommand(msg: ReliableControlMessage) {
        when (msg) {
            is ReliableControlMessage.Click -> {
                overlayView?.post { overlayView?.triggerClickRipple(msg.x, msg.y) }
                injectTapGesture(msg.x, msg.y, isLongPress = msg.isLongPress)
            }
            is ReliableControlMessage.Swipe -> {
                injectSwipeGesture(msg.startX, msg.startY, msg.endX, msg.endY, msg.durationMs)
            }
            is ReliableControlMessage.ScrollWheel -> {
                val cx = overlayView?.renderedX ?: 960f
                val cy = overlayView?.renderedY ?: 540f
                val endX = (cx + msg.deltaX * 3.5f).coerceIn(50f, 1870f)
                val endY = (cy + msg.deltaY * 3.5f).coerceIn(50f, 1030f)
                injectSwipeGesture(cx, cy, endX, endY, durationMs = 140L)
            }
            is ReliableControlMessage.KeyAction -> {
                when (msg.keyCodeName) {
                    "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
                    "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
                    "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                }
            }
            is ReliableControlMessage.TextCommit -> {
                commitTextToFocusedNode(msg.text)
            }
            else -> Unit
        }
    }

    private fun injectTapGesture(x: Float, y: Float, isLongPress: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, if (isLongPress) 600L else 45L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
            return
        }

        // Android 5.1.1 (API 22) Fallback:
        // 1) If TV has root (`su`), inject kernel-level `input tap`
        if (hasSuBinary) {
            try {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "input tap ${x.toInt()} ${y.toInt()}"))
                return
            } catch (_: Exception) {}
        }

        // 2) Otherwise, find the AccessibilityNodeInfo under (x, y) and trigger ACTION_CLICK / ACTION_LONG_CLICK
        val root = rootInActiveWindow ?: return
        val targetNode = findTargetNodeAt(root, x.toInt(), y.toInt(), magnetRadiusPx = 38, requireScrollable = false)
        if (targetNode != null) {
            val action = if (isLongPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            targetNode.performAction(action)
        }
    }

    private fun injectSwipeGesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 1000L))
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
            return
        }

        // Android 5.1.1 (API 22) Fallback:
        if (hasSuBinary) {
            try {
                Runtime.getRuntime().exec(
                    arrayOf("su", "-c", "input swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} ${durationMs.coerceIn(80L, 800L)}")
                )
                return
            } catch (_: Exception) {}
        }

        // AccessibilityNodeInfo scroll action fallback
        val root = rootInActiveWindow ?: return
        val scrollableNode = findTargetNodeAt(root, x1.toInt(), y1.toInt(), magnetRadiusPx = 60, requireScrollable = true)
        if (scrollableNode != null) {
            val dx = x2 - x1
            val dy = y2 - y1
            // Swiping finger UP/LEFT scrolls content FORWARD; swiping DOWN/RIGHT scrolls BACKWARD
            val isForward = if (kotlin.math.abs(dy) >= kotlin.math.abs(dx)) dy < 0 else dx < 0
            val action = if (isForward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            scrollableNode.performAction(action)
        }
    }

    private fun checkMagneticHoverTarget(x: Float, y: Float) {
        val root = rootInActiveWindow ?: return
        val matchedNode = findTargetNodeAt(root, x.toInt(), y.toInt(), magnetRadiusPx = 38, requireScrollable = false)
        if (matchedNode != null) {
            val matchedRect = Rect()
            matchedNode.getBoundsInScreen(matchedRect)
            if (matchedRect != lastHoveredNodeBounds) {
                lastHoveredNodeBounds = matchedRect
                overlayView?.setMagneticFocusBounds(
                    matchedRect.left.toFloat(),
                    matchedRect.top.toFloat(),
                    matchedRect.right.toFloat(),
                    matchedRect.bottom.toFloat(),
                    active = true
                )
                val pulse = ReliableControlMessage.HapticHoverPulse(
                    nodeLabel = "Button",
                    magnetX = matchedRect.exactCenterX(),
                    magnetY = matchedRect.exactCenterY(),
                    intensity = 1
                )
                activeClientWriter?.println(pulse.toWireLine())
            }
        } else if (lastHoveredNodeBounds != null) {
            lastHoveredNodeBounds = null
            overlayView?.setMagneticFocusBounds(0f, 0f, 0f, 0f, active = false)
        }
    }

    private fun findTargetNodeAt(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        magnetRadiusPx: Int,
        requireScrollable: Boolean
    ): AccessibilityNodeInfo? {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val expanded = Rect(
            bounds.left - magnetRadiusPx,
            bounds.top - magnetRadiusPx,
            bounds.right + magnetRadiusPx,
            bounds.bottom + magnetRadiusPx
        )
        if (!expanded.contains(x, y)) return null

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childMatch = findTargetNodeAt(child, x, y, magnetRadiusPx, requireScrollable)
            if (childMatch != null) return childMatch
        }

        val matchesType = if (requireScrollable) node.isScrollable else (node.isClickable || node.isFocusable)
        return if (matchesType && bounds.width() in 24..1850 && bounds.height() in 24..1020) {
            node
        } else {
            null
        }
    }

    private fun commitTextToFocusedNode(text: String) {
        val root = rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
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
                serviceScope.launch(Dispatchers.IO) {
                    activeClientWriter?.println(notify.toWireLine())
                }
            }
        }
    }

    private fun registerMdnsService() {
        try {
            nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = "LaserTVReceiver"
                serviceType = ReliableControlMessage.MDNS_SERVICE_TYPE
                port = ReliableControlMessage.DEFAULT_TCP_PORT
            }
            nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(NsdServiceInfo: NsdServiceInfo) = Unit
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceUnregistered(arg0: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            })
        } catch (_: Exception) {}
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        try { udpSocket?.close() } catch (_: Exception) {}
        try { tcpServerSocket?.close() } catch (_: Exception) {}
        overlayView?.let { windowManager?.removeView(it) }
    }
}
EOF

echo "✅ 已适配 Android 5.1.1 (API 22 / arm64-v8a)！"
echo "现在可以运行: git add . && git commit -m 'fix: support Android 5.1.1 (API 22) for tv-receiver' && git push"