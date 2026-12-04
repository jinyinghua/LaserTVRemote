package com.laserremote.tv.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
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

/**
 * Specifically designed for Coocaa / Skyworth Android 5.1.1 TVs where the manufacturer stripped out
 * the native Accessibility Settings screen.
 *
 * How it works without Accessibility Settings on Android 5.1.1 (API 22):
 * On Android 4.4 through 7.0 (including 5.1.1), `WindowManager.LayoutParams.TYPE_TOAST` (and `TYPE_PHONE`)
 * allows creating a full-screen, non-focusable, pass-through global overlay window across all apps
 * immediately upon clicking "启动独立激光悬浮接收服务" inside the app—zero system settings UI required!
 */
class StandaloneLaserReceiverService : Service() {

    companion object {
        @Volatile
        var isRunningInstance: Boolean = false
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var windowManager: WindowManager? = null
    private var overlayView: LaserOverlayView? = null
    private var nsdManager: NsdManager? = null

    private var udpSocket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunningInstance = true
        attachGlobalLaserOverlay()
        startUdpReceiverLoop()
        startTcpControlServer()
        registerMdnsService()
    }

    @Suppress("DEPRECATION")
    private fun attachGlobalLaserOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val view = LaserOverlayView(this)

        // Try window types in order of best compatibility for Android 5.1.1 (API 22) without needing Settings screens:
        // 1. TYPE_TOAST (2005): Zero permission gate on Android 5.1.1, renders on top of all TV apps!
        // 2. TYPE_PHONE (2002): Standard alert window on Android 5.1.1 (auto-granted at install time on API 22).
        // 3. TYPE_SYSTEM_OVERLAY (2006) / TYPE_APPLICATION_OVERLAY (2038).
        val candidateTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            listOf(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        } else {
            listOf(
                WindowManager.LayoutParams.TYPE_TOAST,
                WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            )
        }

        for (winType in candidateTypes) {
            try {
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                wm.addView(view, params)
                overlayView = view
                break
            } catch (_: Exception) {
                // Fallback to next window type
            }
        }
    }

    private fun startUdpReceiverLoop() {
        serviceScope.launch(Dispatchers.IO) {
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
                }
            } catch (_: Exception) {}
        }
    }

    private fun startTcpControlServer() {
        serviceScope.launch(Dispatchers.IO) {
            try {
                val server = ServerSocket(ReliableControlMessage.DEFAULT_TCP_PORT).apply {
                    reuseAddress = true
                }
                tcpServerSocket = server
                while (isActive && !server.isClosed) {
                    val client = server.accept().apply { tcpNoDelay = true }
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
                overlayView?.post { overlayView?.triggerClickRipple(msg.x, msg.y) }
                executeInputCommand("input tap ${msg.x.toInt()} ${msg.y.toInt()}")
            }
            is ReliableControlMessage.Swipe -> {
                val dur = msg.durationMs.coerceIn(80L, 800L)
                executeInputCommand("input swipe ${msg.startX.toInt()} ${msg.startY.toInt()} ${msg.endX.toInt()} ${msg.endY.toInt()} $dur")
            }
            is ReliableControlMessage.ScrollWheel -> {
                val cx = overlayView?.renderedX ?: 960f
                val cy = overlayView?.renderedY ?: 540f
                val endX = (cx + msg.deltaX * 3.5f).coerceIn(50f, 1870f)
                val endY = (cy + msg.deltaY * 3.5f).coerceIn(50f, 1030f)
                executeInputCommand("input swipe ${cx.toInt()} ${cy.toInt()} ${endX.toInt()} ${endY.toInt()} 140")
            }
            is ReliableControlMessage.KeyAction -> {
                val keycode = when (msg.keyCodeName) {
                    "BACK" -> 4
                    "HOME" -> 3
                    "PLAY_PAUSE" -> 85
                    "VOLUME_UP" -> 24
                    "VOLUME_DOWN" -> 25
                    else -> 4
                }
                executeInputCommand("input keyevent $keycode")
            }
            else -> Unit
        }
    }

    private fun executeInputCommand(cmd: String) {
        try {
            Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        } catch (_: Exception) {}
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

    override fun onDestroy() {
        super.onDestroy()
        isRunningInstance = false
        serviceScope.cancel()
        try { udpSocket?.close() } catch (_: Exception) {}
        try { tcpServerSocket?.close() } catch (_: Exception) {}
        overlayView?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) {}
        }
    }
}
