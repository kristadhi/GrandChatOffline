package com.grandy.grandchatoffline.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import com.grandy.grandchatoffline.model.IsolationStatus
import com.grandy.grandchatoffline.model.MeshConst
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

class ApIsolationDetector(private val ctx: Context) {
    @Volatile var status: IsolationStatus = IsolationStatus.UNKNOWN
    @Volatile var localIp: String = ""
    @Volatile var broadcastIp: String = ""
    @Volatile var gatewayIp: String = ""
    @Volatile var lanIp: String = ""
    @Volatile var p2pIp: String = ""
    @Volatile var apIp: String = ""
    @Volatile var apBroadcast: String = ""
    @Volatile var localIps: Set<String> = emptySet()
    @Volatile var isP2pOnly: Boolean = false
    @Volatile private var lastBroadcastSeenMs: Long = 0L
    @Volatile private var lastLanKey: String = ""

    private data class IfaceInfo(val ip: String, val broadcast: String)
    private data class WifiInterfaces(
        val lan: IfaceInfo? = null,
        val p2p: IfaceInfo? = null,
        val ap: IfaceInfo? = null,
        val allIps: Set<String> = emptySet()
    )

    fun markLanPeerTrafficSeen() {
        if (isP2pOnly) return
        lastBroadcastSeenMs = System.currentTimeMillis()
        if (status == IsolationStatus.LIKELY_ISOLATED || status == IsolationStatus.UNKNOWN) {
            status = IsolationStatus.LAN_OPEN
        }
    }

    fun refreshNetworkInfo(): IsolationStatus {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val wifiNetwork = findWifiNetwork(cm)
        val ifaces = findWifiInterfaces()

        localIps = ifaces.allIps
        lanIp = ifaces.lan?.ip.orEmpty()
        p2pIp = ifaces.p2p?.ip.orEmpty()
        apIp = ifaces.ap?.ip.orEmpty()
        apBroadcast = ifaces.ap?.broadcast.orEmpty()

        val activeIface = ifaces.lan ?: ifaces.p2p ?: ifaces.ap
        val hasAnyWifi = (wifiNetwork != null) || (activeIface != null)

        if (!hasAnyWifi) {
            localIp = ""
            broadcastIp = ""
            gatewayIp = ""
            isP2pOnly = false
            lastLanKey = ""
            lastBroadcastSeenMs = 0L
            status = IsolationStatus.NO_WIFI
            return status
        }

        if (ifaces.lan == null && ifaces.ap == null && ifaces.p2p != null) {
            localIp = ifaces.p2p.ip
            broadcastIp = ifaces.p2p.broadcast
            gatewayIp = ""
            isP2pOnly = true
            lastLanKey = ""
            lastBroadcastSeenMs = 0L
            status = IsolationStatus.UNKNOWN
            return status
        }

        isP2pOnly = false
        val primary = ifaces.lan ?: ifaces.ap
        if (primary == null) {
            localIp = ""
            broadcastIp = ""
            gatewayIp = ""
            status = IsolationStatus.UNKNOWN
            return status
        }

        localIp = primary.ip
        broadcastIp = primary.broadcast
        gatewayIp = if (ifaces.lan != null) extractGatewayIp(cm, wifiNetwork) else ""

        val lanKey = "${localIp}|${gatewayIp}"
        if (lanKey != lastLanKey) {
            lastLanKey = lanKey
            lastBroadcastSeenMs = 0L
        }

        val targetBroadcast = broadcastIp.ifBlank { "255.255.255.255" }
        val probeNetwork = if (ifaces.lan != null) wifiNetwork else null
        val canSend = sendUdpProbe(probeNetwork, localIp, targetBroadcast)

        status = when {
            !canSend -> IsolationStatus.LIKELY_ISOLATED
            (System.currentTimeMillis() - lastBroadcastSeenMs) < 35_000L -> IsolationStatus.LAN_OPEN
            else -> IsolationStatus.UNKNOWN
        }
        return status
    }

    @Suppress("DEPRECATION")
    private fun findWifiNetwork(cm: ConnectivityManager?): Network? {
        if (cm == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val active = cm.activeNetwork
            if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                return active
            }
            return cm.allNetworks.firstOrNull { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }
        return null
    }

    private fun extractGatewayIp(cm: ConnectivityManager?, wifiNetwork: Network?): String {
        if (wifiNetwork != null && cm != null) {
            val gwFromLink = runCatching {
                cm.getLinkProperties(wifiNetwork)?.routes?.firstOrNull { r ->
                    val gw = r.gateway
                    r.isDefaultRoute && gw is Inet4Address && !gw.isAnyLocalAddress
                }?.gateway?.hostAddress.orEmpty()
            }.getOrDefault("")
            if (gwFromLink.isNotBlank()) return gwFromLink
        }
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val gw = wm?.dhcpInfo?.gateway ?: 0
        return if (gw != 0) intToIpv4(gw) else ""
    }

    private fun sendUdpProbe(wifiNetwork: Network?, probeLocalIp: String, targetIp: String): Boolean {
        val payload = "GCO_PROBE".toByteArray()
        val okBound = try {
            val sock = if (wifiNetwork != null) {
                DatagramSocket().also { s -> runCatching { wifiNetwork.bindSocket(s) } }
            } else if (probeLocalIp.isNotBlank()) {
                DatagramSocket(InetSocketAddress(probeLocalIp, 0))
            } else {
                DatagramSocket()
            }
            sock.use { s ->
                s.broadcast = true
                s.soTimeout = 500
                s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(targetIp), MeshConst.UDP_PORT))
            }
            true
        } catch (_: Exception) {
            false
        }
        if (okBound) return true
        return try {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 500
                s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(targetIp), MeshConst.UDP_PORT))
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isExcludedIfaceName(n: String): Boolean {
        return n.startsWith("lo") ||
            n.startsWith("rmnet") ||
            n.startsWith("ccmni") ||
            n.startsWith("tun") ||
            n.startsWith("ppp") ||
            n.startsWith("dummy") ||
            n.startsWith("sit") ||
            n.startsWith("ip6tnl") ||
            n.startsWith("epdg") ||
            n.startsWith("v4-")
    }

    private fun findWifiInterfaces(): WifiInterfaces {
        var lan: IfaceInfo? = null
        var p2p: IfaceInfo? = null
        var ap: IfaceInfo? = null
        val allIps = LinkedHashSet<String>()

        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return WifiInterfaces()
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (isExcludedIfaceName(n)) continue
                val isP2pName = n.startsWith("p2p")
                val isApName = n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap")
                val isWlanName = n.startsWith("wlan")

                for (ia in ni.interfaceAddresses) {
                    val a = ia?.address ?: continue
                    if (a !is Inet4Address || a.isLoopbackAddress || a.isLinkLocalAddress) continue
                    val ip = a.hostAddress ?: continue
                    if (ip.isBlank()) continue

                    val isP2pIp = ip.startsWith("192.168.49.")
                    if (!isP2pName && !isApName && !isWlanName && !isP2pIp) continue

                    allIps.add(ip)
                    val isP2p = isP2pName || isP2pIp
                    val bcast = ia.broadcast?.hostAddress?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
                        ?: computeBroadcast(a, ia.networkPrefixLength).ifBlank {
                            if (isP2pIp) "192.168.49.255" else ""
                        }
                    val info = IfaceInfo(ip, bcast)
                    when {
                        isP2p && p2p == null -> p2p = info
                        isApName && ap == null -> ap = info
                        isWlanName && !isP2p && lan == null -> lan = info
                    }
                }
            }
        } catch (_: Exception) {
        }
        return WifiInterfaces(lan = lan, p2p = p2p, ap = ap, allIps = allIps)
    }

    private fun computeBroadcast(addr: Inet4Address, prefixLength: Short): String {
        val prefix = prefixLength.toInt()
        if (prefix !in 1..30) return ""
        val bytes = addr.address
        val ip = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val mask = (-1) shl (32 - prefix)
        val bcast = ip or mask.inv()
        return "${(bcast ushr 24) and 0xFF}.${(bcast ushr 16) and 0xFF}.${(bcast ushr 8) and 0xFF}.${bcast and 0xFF}"
    }

    private fun intToIpv4(ip: Int): String =
        "${ip and 0xFF}.${(ip shr 8) and 0xFF}.${(ip shr 16) and 0xFF}.${(ip shr 24) and 0xFF}"
}
