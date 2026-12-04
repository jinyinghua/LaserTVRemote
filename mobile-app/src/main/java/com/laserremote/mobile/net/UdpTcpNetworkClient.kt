package com.laserremote.mobile.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.laserremote.protocol.LaserPacketCodec
import com.laserremote.protocol.ReliableControlMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/**
 * Dual-Channel LAN Transport Client:
 * 1. mDNS / NSD Auto-Discovery (`_laserremote._udp.`)
 * 2. 100Hz Non-Blocking UDP Binary Stream for Laser Coordinates (12 bytes/packet)
 * 3. Persistent Full-Duplex TCP Channel for Clicks/Swipes/Keys + Reverse Haptic/IME Feedback from TV
 */
class UdpTcpNetworkClient(
    context: Context,
    private val scope: CoroutineScope,
    private val onReverseMessage: (ReliableControlMessage) -> Unit,
    private val onStatusChanged: (connected: Boolean, hostInfo: String) -> Unit
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var udpSocket: DatagramSocket? = null
    private var tvAddress: InetAddress? = null
    private var tvUdpPort: Int = ReliableControlMessage.DEFAULT_UDP_PORT
    private var tvTcpPort: Int = ReliableControlMessage.DEFAULT_TCP_PORT

    private var tcpSocket: Socket? = null
    private var tcpWriter: PrintWriter? = null
    private var tcpJob: Job? = null

    private val reusableUdpBuffer = ByteArray(LaserPacketCodec.PACKET_SIZE)

    fun startAutoDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("_laserremote")) {
                    nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                            val host = resolvedInfo.host?.hostAddress ?: return
                            connectToTv(host, ReliableControlMessage.DEFAULT_UDP_PORT, resolvedInfo.port)
                        }
                    })
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        try {
            nsdManager.discoverServices(ReliableControlMessage.MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {}
    }

    fun connectToTv(ipAddress: String, udpPort: Int = ReliableControlMessage.DEFAULT_UDP_PORT, tcpPort: Int = ReliableControlMessage.DEFAULT_TCP_PORT) {
        tcpJob?.cancel()
        tcpJob = scope.launch(Dispatchers.IO) {
            try {
                tvAddress = InetAddress.getByName(ipAddress)
                tvUdpPort = udpPort
                tvTcpPort = tcpPort

                if (udpSocket == null || udpSocket!!.isClosed) {
                    udpSocket = DatagramSocket().apply {
                        trafficClass = 0x10 // IPTOS_LOWDELAY
                    }
                }

                tcpSocket?.close()
                val sock = Socket(tvAddress, tvTcpPort).apply {
                    tcpNoDelay = true // Disable Nagle's algorithm for instant click delivery
                    keepAlive = true
                }
                tcpSocket = sock
                tcpWriter = PrintWriter(sock.getOutputStream(), true)
                onStatusChanged(true, "$ipAddress:$tcpPort")

                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                while (isActive && !sock.isClosed) {
                    val line = reader.readLine() ?: break
                    ReliableControlMessage.parseWireLine(line)?.let { msg ->
                        onReverseMessage(msg)
                    }
                }
            } catch (e: Exception) {
                onStatusChanged(false, "连接断开: ${e.message}")
            }
        }
    }

    fun sendUdpFrame(frame: LaserPacketCodec.LaserUdpFrame) {
        val addr = tvAddress ?: return
        val sock = udpSocket ?: return
        scope.launch(Dispatchers.IO) {
            try {
                val bytes = LaserPacketCodec.encode(frame, reusableUdpBuffer)
                val packet = DatagramPacket(bytes, bytes.size, addr, tvUdpPort)
                sock.send(packet)
            } catch (_: Exception) {}
        }
    }

    fun sendReliableCommand(message: ReliableControlMessage) {
        scope.launch(Dispatchers.IO) {
            try {
                tcpWriter?.println(message.toWireLine())
            } catch (_: Exception) {}
        }
    }

    fun disconnect() {
        tcpJob?.cancel()
        try { tcpSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
    }
}
