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
    private val onBeaconSeen: (nodeId: String, name: String, pubKey: String, ip: String, port: Int) -> Unit,
    private val onFrameReceived: (frame: PacketFrame, remoteIp: String, remotePort: Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val ioPool = Executors.newCachedThreadPool()
    private var tcpServer: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        ioPool.execute { runTcpServer() }
        ioPool.execute { runUdpListener() }
    }

    fun stop() {
        running.set(false)
        runCatching { tcpServer?.close() }; runCatching { udpSocket?.close() }
        ioPool.shutdownNow()
    }

    private fun runTcpServer() {
        while (running.get()) {
            try {
                val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(MeshConst.TCP_PORT)) }
                tcpServer = server
                while (running.get()) {
                    val client = server.accept()
                    ioPool.execute { handleClient(client) }
                }
            } catch (_: Exception) { try { Thread.sleep(2000) } catch (_: InterruptedException) { break } }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val frame = MeshPacketCodec.readFrame(DataInputStream(socket.getInputStream())) ?: return
            onFrameReceived(frame, socket.inetAddress.hostAddress ?: "", socket.port)
        } catch (_: Exception) {} finally { runCatching { socket.close() } }
    }

    fun sendFrame(ip: String, port: Int, frame: PacketFrame): Boolean {
        if (ip.isBlank()) return false
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(ip, port), 3000); sock.soTimeout = 10_000
                MeshPacketCodec.writeFrame(DataOutputStream(sock.getOutputStream()), frame)
            }
            true
        } catch (_: Exception) { false }
    }

    private fun runUdpListener() {
        while (running.get()) {
            try {
                val sock = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(MeshConst.UDP_PORT)) }
                udpSocket = sock
                val buf = ByteArray(4096)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size); sock.receive(pkt)
                    val txt = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                    if (!txt.startsWith("{")) continue
                    val o = JSONObject(txt)
                    val id = o.optString("id")
                    if (id.isBlank() || id == getIdentity().nodeId) continue
                    onBeaconSeen(id, o.optString("name", id), o.optString("pub"), pkt.address.hostAddress ?: continue, o.optInt("port", MeshConst.TCP_PORT))
                }
            } catch (_: Exception) { try { Thread.sleep(2000) } catch (_: InterruptedException) { break } }
        }
    }

    fun broadcastPresence() {
        if (!running.get()) return
        ioPool.execute {
            try {
                val id = getIdentity()
                val msg = JSONObject().apply { put("id", id.nodeId); put("name", id.displayName); put("pub", id.pubKeyB64); put("port", MeshConst.TCP_PORT) }.toString().toByteArray(StandardCharsets.UTF_8)
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    val bcast = getBroadcastIp().ifBlank { "255.255.255.255" }
                    sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(bcast), MeshConst.UDP_PORT))
                    if (bcast != "255.255.255.255") runCatching { sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), MeshConst.UDP_PORT)) }
                }
            } catch (_: Exception) {}
        }
    }
}
