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
    private val onBeaconSeen: (nodeId: String, name: String, pubKey: String, ip: String, port: Int) -> Unit,
    private val onFrameReceived: (frame: PacketFrame, remoteIp: String, remotePort: Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val ioPool = Executors.newCachedThreadPool()
    private var tcpServer: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null

    private fun normalizeIp(raw: String): String {
        var s = raw.trim().removePrefix("/")
        if (s.startsWith("::ffff:", ignoreCase = true)) s = s.substring(7)
        val zone = s.indexOf('%')
        if (zone > 0) s = s.substring(0, zone)
        return s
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
                bound.connect(InetSocketAddress(cleanIp, port), 2500)
                bound.soTimeout = 10_000
                return bound
            } catch (_: Exception) {
                runCatching { bound.close() }
            }
        }
        return Socket().apply {
            tcpNoDelay = true
            connect(InetSocketAddress(cleanIp, port), 2500)
            soTimeout = 10_000
        }
    }

    fun sendFrame(ip: String, port: Int, frame: PacketFrame): Boolean {
        val cleanIp = normalizeIp(ip)
        if (cleanIp.isBlank() || port !in 1..65535) return false
        val bindIp = normalizeIp(
            if (cleanIp.startsWith("192.168.49.")) getP2pIp() else getLanInfo().first
        )
        return try {
            openConnectedSocket(cleanIp, port, bindIp).use { sock ->
                val out = DataOutputStream(sock.getOutputStream())
                MeshPacketCodec.writeFrame(out, frame)
                out.flush()
            }
            true
        } catch (_: Exception) {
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

    private fun sendUdpBeacon(msg: ByteArray, bindIp: String, targets: List<String>) {
        if (targets.isEmpty()) return
        runCatching {
            val sock = if (bindIp.isNotBlank()) DatagramSocket(InetSocketAddress(bindIp, 0)) else DatagramSocket()
            sock.use { s ->
                s.broadcast = true
                for (target in targets.distinct()) {
                    if (target.isBlank()) continue
                    runCatching {
                        s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(target), MeshConst.UDP_PORT))
                    }
                }
            }
        }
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
                val (rawLanIp, rawLanBcast) = getLanInfo()
                val lanIp = normalizeIp(rawLanIp)
                val lanBcast = normalizeIp(rawLanBcast)

                if (p2pIp.isNotBlank()) {
                    sendUdpBeacon(msg, p2pIp, listOf("192.168.49.255"))
                }
                if (lanIp.isNotBlank()) {
                    val targets = buildList {
                        if (lanBcast.isNotBlank()) add(lanBcast)
                        add("255.255.255.255")
                    }
                    sendUdpBeacon(msg, lanIp, targets)
                }
                if (p2pIp.isBlank() && lanIp.isBlank()) {
                    val bcast = normalizeIp(getBroadcastIp()).ifBlank { "255.255.255.255" }
                    val targets = buildList {
                        add(bcast)
                        if (bcast != "255.255.255.255") add("255.255.255.255")
                    }
                    sendUdpBeacon(msg, "", targets)
                }
            }
        }
    }
}
