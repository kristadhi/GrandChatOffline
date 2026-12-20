package com.grandy.grandchatoffline.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import com.grandy.grandchatoffline.model.IsolationStatus
import com.grandy.grandchatoffline.model.MeshConst
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

class ApIsolationDetector(private val ctx: Context) {
    @Volatile var status: IsolationStatus = IsolationStatus.UNKNOWN
    @Volatile var localIp: String = ""
    @Volatile var broadcastIp: String = ""
    @Volatile var gatewayIp: String = ""
    @Volatile private var lastBroadcastSeenMs: Long = 0L

    fun markLanPeerTrafficSeen() {
        lastBroadcastSeenMs = System.currentTimeMillis()
        if (status == IsolationStatus.LIKELY_ISOLATED || status == IsolationStatus.UNKNOWN) status = IsolationStatus.LAN_OPEN
    }

    fun refreshNetworkInfo(): IsolationStatus {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val isWifiConnected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && cm != null) {
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } else {
            @Suppress("DEPRECATION") val info = cm?.activeNetworkInfo
            @Suppress("DEPRECATION") info?.type == ConnectivityManager.TYPE_WIFI && info.isConnected
        }

        val ips = findWifiIpv4AndBroadcast()
        localIp = ips.first; broadcastIp = ips.second
        if (!isWifiConnected && localIp.isEmpty()) { status = IsolationStatus.NO_WIFI; return status }

        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION") val gw = wm?.dhcpInfo?.gateway ?: 0
        gatewayIp = if (gw != 0) "${gw and 0xFF}.${(gw shr 8) and 0xFF}.${(gw shr 16) and 0xFF}.${(gw shr 24) and 0xFF}" else ""

        val canSend = try {
            DatagramSocket().use { sock ->
                sock.broadcast = true; sock.soTimeout = 500
                val payload = "GCO_PROBE".toByteArray()
                sock.send(DatagramPacket(payload, payload.size, InetAddress.getByName(broadcastIp.ifBlank { "255.255.255.255" }), MeshConst.UDP_PORT))
            }
            true
        } catch (_: Exception) { false }

        status = when {
            !canSend -> IsolationStatus.LIKELY_ISOLATED
            (System.currentTimeMillis() - lastBroadcastSeenMs) < 35_000L -> IsolationStatus.LAN_OPEN
            else -> IsolationStatus.UNKNOWN
        }
        return status
    }

    private fun findWifiIpv4AndBroadcast(): Pair<String, String> {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "" to ""
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (!n.startsWith("wlan") && !n.startsWith("p2p") && !n.startsWith("ap")) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && !a.isLoopbackAddress) return (a.hostAddress ?: "") to (ia.broadcast?.hostAddress ?: "")
                }
            }
        } catch (_: Exception) {}
        return "" to ""
    }
}
