package com.laserremote.tv.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.laserremote.protocol.LaserPacketCodec
import com.laserremote.protocol.ReliableControlMessage
import com.laserremote.tv.overlay.LaserOverlayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Unified Singleton Engine shared between [StandaloneLaserReceiverService] and [LaserAccessibilityService].
 *
 * Solves two critical bugs on Coocaa Android 5.1.1:
 * 1. Prevents port 41234/41235 conflicts (`BindException: Address already in use`) when both services start!
 * 2. Guarantees the laser overlay window is attached using the highest-privilege available window type
 *    (`TYPE_SYSTEM_OVERLAY`, `TYPE_TOAST`, `TYPE_PHONE`, or `TYPE_ACCESSIBILITY_OVERLAY`).
 * 3. Adapts swipe gestures for Coocaa's native TV Launcher (which ignores touch swipe & only responds
 *    to Accessibility scroll OR D-Pad directional key pulses `KEYCODE_DPAD_LEFT/RIGHT/UP/DOWN`).
 */
object LaserReceiverEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var windowManager: WindowManager? = null
    var overlayView: LaserOverlayView? = null
        private set
    private var currentOverlayWindowType: Int = -1

    @Volatile
    var accessibilityService: LaserAccessibilityService? = null

    private var udpSocket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null
    private var nsdManager: NsdManager? = null
    private var isNetworkRunning = false

    @Volatile
    var activeClientWriter: PrintWriter? = null

    private var lastHoveredNodeBounds: Rect? = null
    private var lastHoverCheckMs: Long = 0L

    private val hasSuBinary: Boolean by lazy {
        listOf("/system/bin/su", "/system/xbin/su", "/sbin/su").any { File(it).exists() }
    }

    fun ensureStarted(context: Context, a11yService: LaserAccessibilityService? = null) {
        if (a11yService != null) {
            accessibilityService = a11yService
        }
        if (appContext == null) {
            appContext = context.applicationContext
        }

        mainHandler.post {
            attachOrUpgradeOverlay(a11yService ?: context)
        }

        if (!isNetworkRunning) {
            isNetworkRunning = true
            startUdpLoop()
            startTcpLoop()
            registerMdns(context.applicationContext)
        }
    }

    @Suppress("DEPRECATION")
    private fun attachOrUpgradeOverlay(ctx: Context) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        // If AccessibilityService just connected, upgrade window to TYPE_ACCESSIBILITY_OVERLAY if needed
        val candidateTypes = mutableListOf<Int>()
        if (ctx is AccessibilityService && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            candidateTypes.add(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidateTypes.add(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        } else {
            // On Coocaa Android 5.1.1 (API 22), TYPE_SYSTEM_ALERT / TYPE_PHONE / TYPE_TOAST / TYPE_SYSTEM_OVERLAY
            // all work without an AppOps settings screen if SYSTEM_ALERT_WINDOW is in manifest.
            candidateTypes.add(WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY)
            candidateTypes.add(WindowManager.LayoutParams.TYPE_PHONE)
            candidateTypes.add(WindowManager.LayoutParams.TYPE_SYSTEM_ALERT)
            candidateTypes.add(WindowManager.LayoutParams.TYPE_TOAST)
        }

        if (overlayView != null && overlayView?.isAttachedToWindow == true) {
            return
        }

        val view = LaserOverlayView(ctx)
        for (winType in candidateTypes) {
            try {
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                wm.addView(view, params)
                overlayView = view
                currentOverlayWindowType = winType
                Toast.makeText(ctx, "激光准星图层已激活 (WindowType=$winType)", Toast.LENGTH_SHORT).show()
                break
            } catch (_: Exception) {
                // Try next window type
            }
        }
    }

    private fun startUdpLoop() {
        engineScope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(ReliableControlMessage.DEFAULT_UDP_PORT).apply {
                    reuseAddress = true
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
                        overlayView?.recenter()
                        lastSequence = frame.sequenceNumber
                        continue
                    }

                    if (!LaserPacketCodec.isSequenceNewer(frame.sequenceNumber, lastSequence)) {
                        continue
                    }
                    lastSequence = frame.sequenceNumber

                    val overlay = overlayView ?: continue
                    if (frame.isAbsolute) {
                        overlay.setAbsoluteNormalized(frame.x, frame.y)
                    } else {
                        overlay.applyRelativeDelta(frame.x, frame.y)
                    }

                    val now = SystemClock.uptimeMillis()
                    if (now - lastHoverCheckMs >= 45L) {
                        lastHoverCheckMs = now
                        checkMagneticHoverTarget(overlay.targetX, overlay.targetY)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun startTcpLoop() {
        engineScope.launch(Dispatchers.IO) {
            try {
                val server = ServerSocket(ReliableControlMessage.DEFAULT_TCP_PORT).apply {
                    reuseAddress = true
                }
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
                                handleCommand(msg)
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

    private fun handleCommand(msg: ReliableControlMessage) {
        when (msg) {
            is ReliableControlMessage.Click -> {
                overlayView?.triggerClickRipple(msg.x, msg.y)
                performClickAt(msg.x, msg.y, msg.isLongPress)
            }
            is ReliableControlMessage.Swipe -> {
                overlayView?.triggerSwipeVisual(msg.startX, msg.startY, msg.endX, msg.endY)
                performSwipeAt(msg.startX, msg.startY, msg.endX, msg.endY, msg.durationMs)
            }
            is ReliableControlMessage.ScrollWheel -> {
                val cx = overlayView?.renderedX ?: 960f
                val cy = overlayView?.renderedY ?: 540f
                val endX = (cx + msg.deltaX * 3.5f).coerceIn(50f, 1870f)
                val endY = (cy + msg.deltaY * 3.5f).coerceIn(50f, 1030f)
                overlayView?.triggerSwipeVisual(cx, cy, endX, endY)
                performSwipeAt(cx, cy, endX, endY, 160L)
            }
            is ReliableControlMessage.KeyAction -> {
                val a11y = accessibilityService
                if (a11y != null) {
                    when (msg.keyCodeName) {
                        "BACK" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); return }
                        "HOME" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); return }
                        "RECENTS" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); return }
                    }
                }
                val kc = when (msg.keyCodeName) {
                    "BACK" -> 4
                    "HOME" -> 3
                    "PLAY_PAUSE" -> 85
                    "VOLUME_UP" -> 24
                    "VOLUME_DOWN" -> 25
                    else -> 4
                }
                runShellInput("input keyevent $kc")
            }
            is ReliableControlMessage.TextCommit -> {
                commitText(msg.text)
            }
            else -> Unit
        }
    }

    private fun performClickAt(x: Float, y: Float, isLongPress: Boolean) {
        val a11y = accessibilityService
        if (a11y != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            a11y.dispatchModernTap(x, y, isLongPress)
            return
        }

        if (hasSuBinary) {
            runShellInput("su -c 'input tap ${x.toInt()} ${y.toInt()}'")
            return
        }

        // On Android 5.1.1 without root: traverse AccessibilityNodeInfo tree and focus + click the node!
        val root = a11y?.rootInActiveWindow
        if (root != null) {
            val targetNode = findTargetNodeAt(root, x.toInt(), y.toInt(), magnetRadiusPx = 44, requireScrollable = false)
            if (targetNode != null) {
                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                targetNode.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                val action = if (isLongPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
                val clicked = targetNode.performAction(action)
                if (!clicked) {
                    targetNode.parent?.performAction(action)
                }
                return
            }
        }

        runShellInput("input tap ${x.toInt()} ${y.toInt()}")
    }

    /**
     * Multi-Tier Swipe Engine specifically adapted for Coocaa 5.1.1 TV Launcher & Apps:
     *
     * Why Coocaa's built-in TV Launcher didn't scroll before:
     * Custom Android TV launchers (like Coocaa OS / MiTV) are built for D-Pad remote keys and often
     * do not mark their horizontal tab containers as `isScrollable` for touch, or they only scroll when
     * focus moves via `ACTION_SCROLL_FORWARD` / `FOCUS_LEFT/RIGHT/UP/DOWN`!
     */
    private fun performSwipeAt(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val a11y = accessibilityService
        if (a11y != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            a11y.dispatchModernSwipe(x1, y1, x2, y2, durationMs)
            return
        }

        if (hasSuBinary) {
            runShellInput("su -c 'input swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} $durationMs'")
            return
        }

        val dx = x2 - x1
        val dy = y2 - y1
        val isHorizontal = abs(dx) >= abs(dy)

        val root = a11y?.rootInActiveWindow
        if (root != null) {
            // 1) First try focusing the node at the aimed start coordinate (x1, y1)
            val aimedNode = findTargetNodeAt(root, x1.toInt(), y1.toInt(), magnetRadiusPx = 50, requireScrollable = false)
            aimedNode?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

            // 2) Try finding any scrollable container around (x1, y1) or climbing up the parent chain
            var scrollCandidate: AccessibilityNodeInfo? =
                findTargetNodeAt(root, x1.toInt(), y1.toInt(), magnetRadiusPx = 90, requireScrollable = true)
                    ?: aimedNode

            var scrolled = false
            // Natural content dragging: sliding thumb LEFT (dx < 0) or UP (dy < 0) moves content FORWARD
            val forward = if (isHorizontal) dx < 0 else dy < 0
            val scrollAction = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }

            var depth = 0
            while (scrollCandidate != null && depth < 6) {
                if (scrollCandidate.performAction(scrollAction)) {
                    scrolled = true
                    break
                }
                scrollCandidate = scrollCandidate.parent
                depth++
            }

            // 3) Coocaa TV Launcher D-Pad Focus Stepping Fallback:
            // If the TV desktop container refuses `ACTION_SCROLL_FORWARD`, step the TV focus in the swipe direction!
            if (!scrolled) {
                val focusDir = if (isHorizontal) {
                    if (dx < 0) ViewFocusDirection.RIGHT else ViewFocusDirection.LEFT
                } else {
                    if (dy < 0) ViewFocusDirection.DOWN else ViewFocusDirection.UP
                }
                val steps = (hypot(dx.toDouble(), dy.toDouble()) / 260.0).toInt().coerceIn(1, 4)
                stepTvFocusDirection(root, aimedNode, focusDir, steps)
            }
        }
    }

    private enum class ViewFocusDirection { LEFT, RIGHT, UP, DOWN }

    private fun stepTvFocusDirection(
        root: AccessibilityNodeInfo,
        startNode: AccessibilityNodeInfo?,
        dir: ViewFocusDirection,
        steps: Int
    ) {
        var current = startNode ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: root
        val androidDir = when (dir) {
            ViewFocusDirection.LEFT -> android.view.View.FOCUS_LEFT
            ViewFocusDirection.RIGHT -> android.view.View.FOCUS_RIGHT
            ViewFocusDirection.UP -> android.view.View.FOCUS_UP
            ViewFocusDirection.DOWN -> android.view.View.FOCUS_DOWN
        }
        for (i in 0 until steps) {
            val next = current.focusSearch(androidDir) ?: break
            next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            current = next
        }
    }

    private fun checkMagneticHoverTarget(x: Float, y: Float) {
        val root = accessibilityService?.rootInActiveWindow ?: return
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

    fun findTargetNodeAt(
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
        return if (matchesType && bounds.width() in 20..1920 && bounds.height() in 20..1080) {
            node
        } else {
            null
        }
    }

    private fun commitText(text: String) {
        val root = accessibilityService?.rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun runShellInput(cmd: String) {
        try {
            Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        } catch (_: Exception) {}
    }

    private fun registerMdns(context: Context) {
        try {
            nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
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
}
