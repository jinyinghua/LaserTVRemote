package com.laserremote.tv

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.laserremote.protocol.ReliableControlMessage
import com.laserremote.tv.service.LaserAccessibilityService
import com.laserremote.tv.service.StandaloneLaserReceiverService
import java.net.NetworkInterface

class TvSetupActivity : AppCompatActivity() {

    private lateinit var statusBanner: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Automatically start the Android 5.1.1 zero-permission TYPE_TOAST overlay service right away!
        startStandaloneOverlayService()

        val localIp = getLocalIpv4Address() ?: "请在网络设置查看IP"

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF0F172A.toInt())
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(64, 44, 64, 44)
        }

        val title = TextView(this).apply {
            text = "LaserTV 激光遥控电视接收端 (酷开 Android 5.1 专版)"
            textSize = 26f
            setTextColor(0xFFF8FAFC.toInt())
        }

        statusBanner = TextView(this).apply {
            text = "✅ 已自动启动【免权限全局激光悬浮窗服务 (TYPE_TOAST)】\n本机局域网 IP: $localIp  |  UDP端口: ${ReliableControlMessage.DEFAULT_UDP_PORT}  |  TCP端口: ${ReliableControlMessage.DEFAULT_TCP_PORT}"
            textSize = 16f
            setTextColor(0xFF5EEAD4.toInt())
            setPadding(0, 16, 0, 16)
        }

        val coocaaGuide = TextView(this).apply {
            text = "💡 酷开电视开启隐藏【无线 ADB 调试】秘籍（无需版本号）：\n" +
                "1. 用原装遥控器进入酷开【设置】->【本机信息】（或直接停在【设置】主页）\n" +
                "2. 用遥控器方向键依次按：【上、上、下、下、左、右、左、右】弹出隐藏《工厂菜单》\n" +
                "3. 进入【高级设置】（若提示密码输入 123456）或【其它设置】，将【ADB开关 / Adbd Enable】设为【开】\n" +
                "4. 开启 ADB 后，在电脑运行一次以下命令即可免 Root 赋予本应用永久全局点击与无障碍权限：\n" +
                "   adb connect $localIp:5555\n" +
                "   adb shell settings put secure enabled_accessibility_services com.laserremote.tv/com.laserremote.tv.service.LaserAccessibilityService\n" +
                "   adb shell settings put secure accessibility_enabled 1"
            textSize = 14.5f
            setTextColor(0xFFCBD5E1.toInt())
            setPadding(0, 8, 0, 24)
        }

        val btnStartStandalone = Button(this).apply {
            text = "1. 立即启动/重启免权限激光点悬浮窗 (已自动运行，按Home回桌面即可测试激光点)"
            setOnClickListener {
                startStandaloneOverlayService()
                Toast.makeText(this@TvSetupActivity, "全局激光悬浮层已激活！请打开手机端App连接 $localIp", Toast.LENGTH_LONG).show()
            }
        }

        val btnTryHiddenAospSettings = Button(this).apply {
            text = "2. 尝试强行唤起被酷开隐藏的【原生安卓无障碍 / 开发者设置】"
            setOnClickListener {
                launchHiddenNativeSettings()
            }
        }

        root.addView(title)
        root.addView(statusBanner)
        root.addView(coocaaGuide)
        root.addView(btnStartStandalone)
        root.addView(btnTryHiddenAospSettings)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun startStandaloneOverlayService() {
        try {
            startService(Intent(this, StandaloneLaserReceiverService::class.java))
        } catch (_: Exception) {}
    }

    /**
     * Tries multiple explicit AOSP / Coocaa / Skyworth hidden Settings SubSettings ComponentNames
     * to bypass the stripped-down TV OEM Settings launcher.
     */
    private fun launchHiddenNativeSettings() {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$AccessibilitySettingsActivity")),
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$DevelopmentSettingsActivity")),
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.SubSettings"))
                .putExtra(":settings:show_fragment", "com.android.settings.accessibility.AccessibilitySettings"),
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.SubSettings"))
                .putExtra(":settings:show_fragment", "com.android.settings.DevelopmentSettings"),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                Toast.makeText(this, "已唤起设置界面", Toast.LENGTH_SHORT).show()
                return
            } catch (_: Exception) {
                // Continue trying next explicit component
            }
        }
        Toast.makeText(this, "酷开固件已彻底移除原生设置界面，请按上方说明用【上上下下左右左右】进工厂模式开启 ADB", Toast.LENGTH_LONG).show()
    }

    private fun getLocalIpv4Address(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr.hostAddress?.contains(':') == false) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }
}
