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

        // Continuous Free-Space Pointing: streams 100Hz coordinates whenever phone is awake in hand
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
            // Executes a swipe gesture on the TV starting strictly at the aimed coordinate (anchorX, anchorY)!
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
