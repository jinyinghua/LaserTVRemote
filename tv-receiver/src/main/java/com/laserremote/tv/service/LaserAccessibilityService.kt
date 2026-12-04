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
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import kotlin.math.hypot

/**
 * Core Android TV Receiver Service:
 * 1. Hosts the non-focusable `TYPE_ACCESSIBILITY_OVERLAY` Laser Pointer Canvas across all TV apps.
 * 2. Listens on UDP Port 41234 for 100Hz 12-byte binary coordinate packets.
 * 3. Listens on TCP Port 41235 for clicks, swipes, scroll wheels, and remote keyboard text commits.
 * 4. Injects cross-app taps and smooth swipe curves via `dispatchGesture()`.
 * 5. Performs real-time AccessibilityNodeInfo hit-testing within a 42px magnetic radius of the laser dot
 *    and sends reverse `HapticHoverPulse` packets back to the smartphone when crossing clickable TV cards.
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

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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

                    // Drop out-of-order UDP packets immediately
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

                    // Throttle Accessibility Tree magnetic hit-test to 25Hz (every 40ms)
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
                injectTapGesture(msg.x, msg.y, durationMs = if (msg.isLongPress) 600L else 45L)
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

    private fun injectTapGesture(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun injectSwipeGesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 1000L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    /**
     * Traverses the active Android TV window hierarchy to detect if the laser dot is within 40px
     * of a clickable/focusable TV UI card or button. When entering a new button, sends a HapticHoverPulse
     * back to the smartphone to trigger its linear resonant actuator (LRA) and highlights the target on TV.
     */
    private fun checkMagneticHoverTarget(x: Float, y: Float) {
        val root = rootInActiveWindow ?: return
        val matchedRect = findClickableNodeNear(root, x.toInt(), y.toInt(), magnetRadiusPx = 38)
        if (matchedRect != null) {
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

    private fun findClickableNodeNear(node: AccessibilityNodeInfo, x: Int, y: Int, magnetRadiusPx: Int): Rect? {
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
            val childMatch = findClickableNodeNear(child, x, y, magnetRadiusPx)
            if (childMatch != null) return childMatch
        }

        return if ((node.isClickable || node.isFocusable) && bounds.width() in 24..900 && bounds.height() in 24..650) {
            bounds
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
                val notify = ReliableControlMessage.ImeFocusChanged(
                    focused = true,
                    hintText = src.hintText?.toString() ?: "输入搜索内容",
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
