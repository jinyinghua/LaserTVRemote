package com.laserremote.tv

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.laserremote.protocol.ReliableControlMessage
import java.net.NetworkInterface

class TvSetupActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val localIp = getLocalIpv4Address() ?: "请在网络设置查看IP"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF0F172A.toInt())
            setPadding(80, 64, 80, 64)
        }

        val title = TextView(this).apply {
            text = "LaserTV 激光遥控电视接收端"
            textSize = 32f
            setTextColor(0xFFF8FAFC.toInt())
        }
        val subtitle = TextView(this).apply {
            text = "\n本机局域网 IP: $localIp\nUDP 高速坐标端口: ${ReliableControlMessage.DEFAULT_UDP_PORT}  |  TCP 指令端口: ${ReliableControlMessage.DEFAULT_TCP_PORT}\n\n第一步：点击下方按钮开启【激光遥控全局点击与光标无障碍服务】\n第二步：打开手机端 App，同一 Wi-Fi 下将自动发现并连接本电视"
            textSize = 18f
            setTextColor(0xFF94A3B8.toInt())
        }

        val btnOpenAccessibility = Button(this).apply {
            text = "1. 开启电视无障碍服务 (绘制激光点 & 全局点击)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(btnOpenAccessibility)
        setContentView(root)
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
