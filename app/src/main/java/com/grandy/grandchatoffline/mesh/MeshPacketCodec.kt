package com.grandy.grandchatoffline.mesh

import com.grandy.grandchatoffline.model.PacketFrame
import com.grandy.grandchatoffline.model.PacketMeta
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

object MeshPacketCodec {
    private val MAGIC = byteArrayOf('G'.code.toByte(), 'C'.code.toByte(), 'O'.code.toByte(), '1'.code.toByte())
    private const val MAX_META_BYTES = 32 * 1024
    private const val MAX_BODY_BYTES = 26 * 1024 * 1024

    fun writeFrame(out: DataOutputStream, frame: PacketFrame) {
        val metaBytes = metaToJson(frame.meta).toByteArray(StandardCharsets.UTF_8)
        require(metaBytes.size <= MAX_META_BYTES) { "Header terlalu besar" }
        require(frame.payload.size <= MAX_BODY_BYTES) { "Payload melebihi batas" }
        synchronized(out) {
            out.write(MAGIC); out.writeInt(metaBytes.size); out.write(metaBytes)
            out.writeInt(frame.payload.size)
            if (frame.payload.isNotEmpty()) out.write(frame.payload)
            out.flush()
        }
    }

    fun readFrame(input: DataInputStream): PacketFrame? {
        val magicBuf = ByteArray(4)
        input.readFully(magicBuf)
        if (!magicBuf.contentEquals(MAGIC)) return null
        val metaLen = input.readInt()
        if (metaLen <= 0 || metaLen > MAX_META_BYTES) return null
        val metaBytes = ByteArray(metaLen); input.readFully(metaBytes)
        val bodyLen = input.readInt()
        if (bodyLen < 0 || bodyLen > MAX_BODY_BYTES) return null
        val bodyBytes = ByteArray(bodyLen)
        if (bodyLen > 0) input.readFully(bodyBytes)
        return PacketFrame(jsonToMeta(String(metaBytes, StandardCharsets.UTF_8)), bodyBytes)
    }

    fun metaToJson(m: PacketMeta): String = JSONObject().apply {
        put("msgId", m.msgId); put("type", m.type); put("srcId", m.srcId); put("srcName", m.srcName)
        put("srcPubKey", m.srcPubKey); put("dstId", m.dstId); put("srcToken", m.srcToken); put("dstToken", m.dstToken)
        put("ttl", m.ttl); put("hopCount", m.hopCount); put("routePath", m.routePath)
        put("createdAtMs", m.createdAtMs); put("expiresAtMs", m.expiresAtMs)
        put("powNonce", m.powNonce); put("powBits", m.powBits); put("encIv", m.encIv)
        put("fileName", m.fileName); put("fileSha256", m.fileSha256); put("origMsgId", m.origMsgId); put("transport", m.transport)
    }.toString()

    fun jsonToMeta(json: String): PacketMeta {
        val o = JSONObject(json)
        return PacketMeta(
            o.optString("msgId"), o.optString("type", "TEXT"), o.optString("srcId"), o.optString("srcName"),
            o.optString("srcPubKey"), o.optString("dstId"), o.optString("srcToken"), o.optString("dstToken"),
            o.optInt("ttl", 0), o.optInt("hopCount", 0), o.optString("routePath"),
            o.optLong("createdAtMs", 0L), o.optLong("expiresAtMs", 0L),
            o.optLong("powNonce", 0L), o.optInt("powBits", 0), o.optString("encIv"),
            o.optString("fileName"), o.optString("fileSha256"), o.optString("origMsgId"), o.optString("transport", "MESH")
        )
    }
}
