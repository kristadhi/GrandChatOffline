package com.grandy.grandchatoffline.transport

import com.grandy.grandchatoffline.mesh.MeshPacketCodec
import com.grandy.grandchatoffline.model.IdentityInfo
import com.grandy.grandchatoffline.model.MeshConst
import com.grandy.grandchatoffline.model.PacketFrame
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.*
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LanSocketManager(
    private val getIdentity: () -> IdentityInfo,
    private val getBroadcastIp: () -> String,
    private val getLanInfo: () -> Pair<String, String> = { "" to "" },
    private val getP2pIp: () -> String = { "" },
    private val getApInfo: () -> Pair<String, String> = { "" to "" },
    private val getExtraBeaconTargets: () -> List<String> = { emptyList() },
    private val onBeaconSeen: (nodeId: String, name: String, pubKey: String, ip: String, port: Int) -> Unit,
    private val onFrameReceived: (frame: PacketFrame, remoteIp: String, remotePort: Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val ioPool = Executors.newCachedThreadPool()
    private var tcpServer: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    @Volatile var lastTxError: String = ""

    private fun normalizeIp(raw: String): String {
        var s = raw.trim().removePrefix("/")
        if (s.startsWith("::ffff:", ignoreCase = true)) s = s.substring(7)
        val zone = s.indexOf('%')
        if (zone > 0) s = s.substring(0, zone)
        return s
    }

    private fun sameSubnet24(a: String, b: String): Boolean {
        val pa = a.split('.')
        val pb = b.split('.')
        return pa.size == 4 && pb.size == 4 && pa[0] == pb[0] && pa[1] == pb[1] && pa[2] == pb[2]
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ioPool.execute { runTcpServer() }
        ioPool.execute { runUdpListener() }
    }

    fun stop() {
        running.set(false)
        runCatching { tcpServer?.close() }
        runCatching { udpSocket?.close() }
        ioPool.shutdownNow()
    }

    private fun runTcpServer() {
        while (running.get()) {
            try {
                ServerSocket().use { server ->
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(MeshConst.TCP_PORT))
                    tcpServer = server
                    while (running.get()) {
                        val client = server.accept()
                        runCatching { ioPool.execute { handleClient(client) } }
                            .onFailure { runCatching { client.close() } }
                    }
                }
            } catch (_: Exception) {
                if (running.get()) try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            } finally {
                tcpServer = null
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 15_000
                val frame = MeshPacketCodec.readFrame(DataInputStream(s.getInputStream())) ?: return
                val remoteIp = normalizeIp(s.inetAddress?.hostAddress.orEmpty())
                if (remoteIp.isBlank()) return
                onFrameReceived(frame, remoteIp, s.port)
            } catch (_: Exception) {
            }
        }
    }

    private fun openConnectedSocket(cleanIp: String, port: Int, bindIp: String): Socket {
        if (bindIp.isNotBlank() && bindIp != cleanIp) {
            val bound = Socket()
            try {
                bound.tcpNoDelay = true
                bound.bind(InetSocketAddress(bindIp, 0))
                bound.connect(InetSocketAddress(cleanIp, port), 2000)
                bound.soTimeout = 10_000
                return bound
            } catch (_: Exception) {
                runCatching { bound.close() }
            }
        }
        return Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(cleanIp, port), 1500)
            soTimeout = 10_000
        }
    }

    fun sendFrame(ip: String, port: Int, frame: PacketFrame): Boolean {
        val cleanIp = normalizeIp(ip)
        if (cleanIp.isBlank() || port !in 1..65535) return false
        val p2pIp = normalizeIp(getP2pIp())
        val apIp = normalizeIp(getApInfo().first)
        val lanIp = normalizeIp(getLanInfo().first)
        val bindIp = when {
            cleanIp.startsWith("192.168.49.") -> p2pIp
            apIp.isNotBlank() && sameSubnet24(cleanIp, apIp) -> apIp
            else -> lanIp
        }
        return try {
            openConnectedSocket(cleanIp, port, bindIp).use { sock ->
                val out = DataOutputStream(sock.getOutputStream())
                MeshPacketCodec.writeFrame(out, frame)
                out.flush()
            }
            lastTxError = ""
            true
        } catch (e: Exception) {
            lastTxError = "$cleanIp:$port -> ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            false
        }
    }

    private fun runUdpListener() {
        while (running.get()) {
            try {
                DatagramSocket(null).use { sock ->
                    sock.reuseAddress = true
                    sock.broadcast = true
                    sock.bind(InetSocketAddress(MeshConst.UDP_PORT))
                    udpSocket = sock
                    val buf = ByteArray(4096)
                    while (running.get()) {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        runCatching {
                            val txt = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                            if (!txt.startsWith("{")) return@runCatching
                            val o = JSONObject(txt)
                            val id = o.optString("id")
                            if (id.isBlank() || id == getIdentity().nodeId) return@runCatching
                            val remoteIp = normalizeIp(pkt.address?.hostAddress.orEmpty())
                            if (remoteIp.isBlank()) return@runCatching
                            onBeaconSeen(
                                id,
                                o.optString("name", id),
                                o.optString("pub"),
                                remoteIp,
                                o.optInt("port", MeshConst.TCP_PORT)
                            )
                        }
                    }
                }
            } catch (_: Exception) {
                if (running.get()) try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            } finally {
                udpSocket = null
            }
        }
    }

    private fun sendUdpToTargets(msg: ByteArray, bindIp: String, targets: List<String>): Int {
        val uniqueTargets = targets.map { normalizeIp(it) }.filter { it.isNotBlank() && it != bindIp }.distinct()
        if (uniqueTargets.isEmpty()) return 0
        var sentCount = 0
        val okBound = runCatching {
            val sock = if (bindIp.isNotBlank()) DatagramSocket(InetSocketAddress(bindIp, 0)) else DatagramSocket()
            sock.use { s ->
                s.broadcast = true
                for (target in uniqueTargets) {
                    runCatching {
                        s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(target), MeshConst.UDP_PORT))
                        sentCount++
                    }
                }
            }
        }.isSuccess
        if (!okBound && bindIp.isNotBlank()) {
            runCatching {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    for (target in uniqueTargets) {
                        runCatching {
                            s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(target), MeshConst.UDP_PORT))
                            sentCount++
                        }
                    }
                }
            }
        }
        return sentCount
    }

    fun broadcastPresence() {
        if (!running.get()) return
        runCatching {
            ioPool.execute {
                val id = getIdentity()
                val msg = JSONObject().apply {
                    put("id", id.nodeId)
                    put("name", id.displayName)
                    put("pub", id.pubKeyB64)
                    put("port", MeshConst.TCP_PORT)
                }.toString().toByteArray(StandardCharsets.UTF_8)

                val p2pIp = normalizeIp(getP2pIp())
                val (rawApIp, rawApBcast) = getApInfo()
                val apIp = normalizeIp(rawApIp)
                val apBcast = normalizeIp(rawApBcast)
                val (rawLanIp, rawLanBcast) = getLanInfo()
                val lanIp = normalizeIp(rawLanIp)
                val lanBcast = normalizeIp(rawLanBcast)
                val extraTargets = getExtraBeaconTargets().map { normalizeIp(it) }.filter { it.isNotBlank() }

                if (p2pIp.isNotBlank()) {
                    val targets = buildList {
                        add("192.168.49.255")
                        add("255.255.255.255")
                        if (p2pIp != "192.168.49.1") add("192.168.49.1")
                        addAll(extraTargets.filter { it.startsWith("192.168.49.") })
                    }
                    sendUdpToTargets(msg, p2pIp, targets)
                }
                if (apIp.isNotBlank()) {
                    val targets = buildList {
                        if (apBcast.isNotBlank()) add(apBcast)
                        add("255.255.255.255")
                        addAll(extraTargets.filter { sameSubnet24(it, apIp) })
                    }
                    sendUdpToTargets(msg, apIp, targets)
                }
                if (lanIp.isNotBlank()) {
                    val targets = buildList {
                        if (lanBcast.isNotBlank()) add(lanBcast)
                        add("255.255.255.255")
                        addAll(extraTargets)
                    }
                    sendUdpToTargets(msg, lanIp, targets)
                }
                if (p2pIp.isBlank() && apIp.isBlank() && lanIp.isBlank()) {
                    val bcast = normalizeIp(getBroadcastIp()).ifBlank { "255.255.255.255" }
                    val targets = buildList {
                        add(bcast)
                        if (bcast != "255.255.255.255") add("255.255.255.255")
                        addAll(extraTargets)
                    }
                    sendUdpToTargets(msg, "", targets)
                }
            }
        }
    }
}
