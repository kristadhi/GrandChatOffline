package com.grandy.grandchatoffline.mesh

import android.content.Context
import com.grandy.grandchatoffline.crypto.CryptoManager
import com.grandy.grandchatoffline.db.MeshDbHelper
import com.grandy.grandchatoffline.model.*
import com.grandy.grandchatoffline.util.Prefs
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MeshRouter(
    private val db: MeshDbHelper,
    private val crypto: CryptoManager,
    private val policy: BatteryCachePolicyManager,
    private val sendFrameToAddress: (ip: String, port: Int, frame: PacketFrame) -> Boolean,
    private val getActiveNeighbors: () -> List<PeerInfo>,
    private val onUiChanged: () -> Unit,
    private val onNotify: (title: String, body: String, peerId: String) -> Unit
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val rateMap = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val sosRateMap = ConcurrentHashMap<String, Long>()
    private val lastFlushFailMs = ConcurrentHashMap<String, Long>()
    private val lastHelloFailMs = ConcurrentHashMap<String, Long>()

    private fun runWorker(block: () -> Unit) {
        if (worker.isShutdown) return
        runCatching { worker.execute { runCatching(block) } }
    }

    private fun me(): IdentityInfo = db.getOrCreateIdentity()
    private fun myTokens(): Set<String> {
        val h = crypto.currentEpochHour(); val id = me().nodeId
        return setOf(crypto.computeRoutingToken(id, h), crypto.computeRoutingToken(id, h - 1))
    }

    private fun normalizeIp(raw: String): String {
        var s = raw.trim().removePrefix("/")
        if (s.startsWith("::ffff:", ignoreCase = true)) s = s.substring(7)
        val zone = s.indexOf('%')
        if (zone > 0) s = s.substring(0, zone)
        return s
    }

    private fun safePort(port: Int): Int = if (port in 1..65535) port else MeshConst.TCP_PORT

    private fun isRateAllowed(token: String, type: String): Boolean {
        val now = System.currentTimeMillis()
        if (type == "SOS") {
            if (now - (sosRateMap[token] ?: 0L) < MeshConst.SOS_COOLDOWN_MS) return false
            sosRateMap[token] = now
        }
        val q = rateMap.getOrPut(token) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && now - q.first > 60_000L) q.removeFirst()
            if (q.size >= 30) return false
            q.addLast(now)
        }
        return true
    }

    fun sendHello(targetIp: String, targetPort: Int, transport: String) {
        val cleanIp = normalizeIp(targetIp)
        if (cleanIp.isBlank()) return
        val port = safePort(targetPort)
        runWorker {
            val now = System.currentTimeMillis()
            val lastFail = lastHelloFailMs[cleanIp] ?: 0L
            if (now - lastFail < 10_000L) return@runWorker
            val id = me()
            val meta = PacketMeta(
                UUID.randomUUID().toString(), PacketType.HELLO.name,
                id.nodeId, id.displayName, id.pubKeyB64, "",
                crypto.computeRoutingToken(id.nodeId, crypto.currentEpochHour()), "",
                1, 0, id.nodeId, now, now + 60_000L, 0L, 0,
                "", "", "", "", transport
            )
            if (sendFrameToAddress(cleanIp, port, PacketFrame(meta, ByteArray(0)))) {
                lastHelloFailMs.remove(cleanIp)
                lastFlushFailMs.remove(cleanIp)
            } else {
                lastHelloFailMs[cleanIp] = System.currentTimeMillis()
            }
        }
    }

    fun sendText(peer: PeerInfo, text: String, onDone: (String) -> Unit) {
        runWorker {
            val clean = text.trim(); if (clean.isEmpty()) return@runWorker
            val targetPeer = db.getPeer(peer.nodeId) ?: peer
            val id = me(); val now = System.currentTimeMillis()
            val (iv, ct) = crypto.encryptAesGcm(crypto.deriveAesKey(id.privKeyB64, targetPeer.pubKeyB64), clean.toByteArray(StandardCharsets.UTF_8))
            val msgId = UUID.randomUUID().toString()
            val frame = PacketFrame(buildOutboundMeta(msgId, PacketType.TEXT, targetPeer.nodeId, MeshConst.DEFAULT_TTL, now, MeshConst.MSG_MAX_AGE_MS, iv, "", "", MeshConst.POW_BITS_NORMAL), ct)
            db.markDedup(msgId, now)
            val status = dispatchOutbound(targetPeer, frame, true)
            db.insertMessage(ChatMessage(msgId, targetPeer.nodeId, 1, PacketType.TEXT, clean, null, null, null, null, null, ct.size.toLong(), null, status, 0, id.nodeId, now))
            onUiChanged(); onDone(status.name)
        }
    }

    fun sendGps(peer: PeerInfo, lat: Double, lng: Double, accuracy: Float, note: String, onDone: (String) -> Unit) {
        runWorker {
            val targetPeer = db.getPeer(peer.nodeId) ?: peer
            val id = me(); val now = System.currentTimeMillis()
            val json = JSONObject().apply { put("lat", lat); put("lng", lng); put("acc", accuracy.toDouble()); put("note", note) }.toString()
            val (iv, ct) = crypto.encryptAesGcm(crypto.deriveAesKey(id.privKeyB64, targetPeer.pubKeyB64), json.toByteArray(StandardCharsets.UTF_8))
            val msgId = UUID.randomUUID().toString()
            val frame = PacketFrame(buildOutboundMeta(msgId, PacketType.GPS, targetPeer.nodeId, MeshConst.DEFAULT_TTL, now, MeshConst.MSG_MAX_AGE_MS, iv, "", "", MeshConst.POW_BITS_NORMAL), ct)
            db.markDedup(msgId, now)
            val status = dispatchOutbound(targetPeer, frame, true)
            db.insertMessage(ChatMessage(msgId, targetPeer.nodeId, 1, PacketType.GPS, note.ifBlank { "Lokasi GPS" }, lat, lng, accuracy, null, null, ct.size.toLong(), null, status, 0, id.nodeId, now))
            onUiChanged(); onDone(status.name)
        }
    }

    fun sendFile(peer: PeerInfo, fileName: String, rawBytes: ByteArray, onResult: (String) -> Unit) {
        runWorker {
            if (rawBytes.size > MeshConst.MAX_DIRECT_FILE_BYTES) { onResult("File melebihi batas langsung 25 MB"); return@runWorker }
            val targetPeer = db.getPeer(peer.nodeId) ?: peer
            val id = me(); val now = System.currentTimeMillis()
            val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.bin" }
            val sha = crypto.sha256Hex(rawBytes)
            val (iv, ct) = crypto.encryptAesGcm(crypto.deriveAesKey(id.privKeyB64, targetPeer.pubKeyB64), rawBytes)
            val msgId = UUID.randomUUID().toString()
            val canRelay = ct.size <= MeshConst.MAX_RELAY_FILE_BYTES
            val frame = PacketFrame(buildOutboundMeta(msgId, PacketType.FILE, targetPeer.nodeId, if (canRelay) MeshConst.DEFAULT_TTL else 1, now, MeshConst.MSG_MAX_AGE_MS, iv, safeName, sha, MeshConst.POW_BITS_NORMAL), ct)
            db.markDedup(msgId, now)
            val status = if (canRelay) {
                dispatchOutbound(targetPeer, frame, true)
            } else {
                val targetIp = normalizeIp(targetPeer.lastIp)
                if (targetIp.isNotBlank() && sendFrameToAddress(targetIp, safePort(targetPeer.lastPort), frame)) DeliveryStatus.RELAYED
                else { onResult("File >1 MB hanya dapat dikirim langsung (0 node). Target belum terhubung langsung."); return@runWorker }
            }
            val localFile = File(policy.getReceivedFilesDir(), "out_${msgId.take(8)}_$safeName").apply { writeBytes(rawBytes) }
            db.insertMessage(ChatMessage(msgId, targetPeer.nodeId, 1, PacketType.FILE, "File: $safeName", null, null, null, safeName, localFile.absolutePath, rawBytes.size.toLong(), sha, status, 0, id.nodeId, now))
            onUiChanged(); onResult(if (canRelay) "Terkirim (${status.name})" else "Terkirim langsung (>1 MB)")
        }
    }

    fun sendSos(ctx: Context, text: String, lat: Double?, lng: Double?, accuracy: Float?, onResult: (String) -> Unit) {
        val now = System.currentTimeMillis()
        val last = Prefs.getLastSosSentMs(ctx)
        if (now - last < MeshConst.SOS_COOLDOWN_MS) { onResult("Jeda SOS aktif. Coba lagi dalam ${(MeshConst.SOS_COOLDOWN_MS - (now - last)) / 1000} detik."); return }
        Prefs.setLastSosSentMs(ctx, now)
        runWorker {
            val id = me()
            val msgTxt = text.ifBlank { "BUTUH BANTUAN DARURAT" }
            val raw = JSONObject().apply {
                put("text", msgTxt)
                if (lat != null && lng != null) { put("lat", lat); put("lng", lng); put("acc", (accuracy ?: 0f).toDouble()) }
            }.toString().toByteArray(StandardCharsets.UTF_8)
            val msgId = UUID.randomUUID().toString()
            val frame = PacketFrame(buildOutboundMeta(msgId, PacketType.SOS, MeshConst.SOS_PEER_ID, MeshConst.SOS_TTL, now, MeshConst.SOS_MAX_AGE_MS, "", "", "", MeshConst.POW_BITS_SOS), raw)
            db.markDedup(msgId, now)
            var sent = 0
            for (n in getActiveNeighbors()) {
                val nIp = normalizeIp(n.lastIp)
                if (nIp.isNotBlank() && sendFrameToAddress(nIp, safePort(n.lastPort), frame)) sent++
            }
            saveFrameToRelay(frame)
            db.insertMessage(ChatMessage(msgId, MeshConst.SOS_PEER_ID, 1, PacketType.SOS, msgTxt, lat, lng, accuracy, null, null, raw.size.toLong(), null, if (sent > 0) DeliveryStatus.RELAYED else DeliveryStatus.QUEUED, 0, id.nodeId, now))
            onUiChanged()
            onResult(if (sent > 0) "SOS disiarkan ke $sent node sekitar & disimpan untuk relay" else "SOS masuk antrean (akan diteruskan begitu bertemu node)")
        }
    }

    private fun buildOutboundMeta(msgId: String, type: PacketType, dstId: String, ttl: Int, now: Long, maxAgeMs: Long, encIv: String, fileName: String, fileSha: String, powBits: Int): PacketMeta {
        val id = me(); val epoch = crypto.currentEpochHour()
        val srcTok = crypto.computeRoutingToken(id.nodeId, epoch)
        val dstTok = if (dstId == MeshConst.SOS_PEER_ID) "BROADCAST_SOS" else crypto.computeRoutingToken(dstId, epoch)
        val nonce = crypto.minePow("$msgId:$srcTok:$type", powBits)
        return PacketMeta(msgId, type.name, id.nodeId, id.displayName, id.pubKeyB64, dstId, srcTok, dstTok, ttl, 0, id.nodeId, now, now + maxAgeMs, nonce, powBits, encIv, fileName, fileSha, "", "LAN")
    }

    private fun dispatchOutbound(peer: PeerInfo, frame: PacketFrame, storeForRelay: Boolean): DeliveryStatus {
        var sentCount = 0
        val targetIp = normalizeIp(peer.lastIp)
        if (targetIp.isNotBlank() && sendFrameToAddress(targetIp, safePort(peer.lastPort), frame)) {
            sentCount++
            lastFlushFailMs.remove(targetIp)
            lastHelloFailMs.remove(targetIp)
        } else {
            for (n in getActiveNeighbors()) {
                val nIp = normalizeIp(n.lastIp)
                if (nIp.isBlank() || nIp == targetIp) continue
                if (sendFrameToAddress(nIp, safePort(n.lastPort), frame)) {
                    sentCount++
                    lastFlushFailMs.remove(nIp)
                    lastHelloFailMs.remove(nIp)
                }
            }
        }
        if (storeForRelay) saveFrameToRelay(frame)
        return if (sentCount > 0) DeliveryStatus.RELAYED else DeliveryStatus.QUEUED
    }

    fun onIncomingFrame(frame: PacketFrame, remoteIp: String, @Suppress("UNUSED_PARAMETER") remotePort: Int, transport: String) {
        val cleanIp = normalizeIp(remoteIp)
        runWorker {
            val m = frame.meta; val now = System.currentTimeMillis(); val id = me()
            if (m.srcId == id.nodeId) return@runWorker
            if (cleanIp.isNotBlank()) {
                lastFlushFailMs.remove(cleanIp)
                lastHelloFailMs.remove(cleanIp)
            }
            if (m.srcId.isNotBlank() && m.srcPubKey.isNotBlank()) {
                val sn = crypto.computeSafetyNumber(id.pubKeyB64, m.srcPubKey)
                val existing = db.getPeer(m.srcId)
                val direct = (m.hopCount == 0) || m.type == PacketType.HELLO.name
                val hasDirectIp = direct && cleanIp.isNotBlank() && cleanIp != "127.0.0.1" && cleanIp != "::1"
                val updatedIp = if (hasDirectIp) cleanIp else existing?.lastIp.orEmpty()
                val updatedPort = when {
                    hasDirectIp -> MeshConst.TCP_PORT
                    updatedIp.isNotBlank() -> safePort(existing?.lastPort ?: 0)
                    else -> 0
                }
                val updatedTransport = if (hasDirectIp) transport else existing?.lastTransport.orEmpty()
                val updatedVerified = existing?.verified ?: false
                db.upsertPeer(
                    PeerInfo(
                        m.srcId,
                        m.srcName.ifBlank { existing?.displayName ?: m.srcId },
                        m.srcPubKey,
                        sn,
                        updatedIp,
                        updatedPort,
                        updatedTransport,
                        now,
                        updatedVerified
                    )
                )
                onUiChanged()
            }
            if (m.type == PacketType.HELLO.name) {
                if (cleanIp.isNotBlank()) flushRelayToAddress(cleanIp, MeshConst.TCP_PORT)
                return@runWorker
            }
            if (!db.markDedup(m.msgId, now)) return@runWorker
            if (m.expiresAtMs > 0 && m.expiresAtMs < now) return@runWorker
            if (m.type != PacketType.ACK.name && m.powBits > 0 && !crypto.verifyPow("${m.msgId}:${m.srcToken}:${m.type}", m.powNonce, m.powBits)) return@runWorker
            if (!isRateAllowed(m.srcToken.ifBlank { m.srcId }, m.type)) return@runWorker

            val isForMe = (m.dstId == id.nodeId) || (m.dstToken in myTokens())
            if (m.type == PacketType.ACK.name && isForMe) {
                db.updateMessageDelivery(m.origMsgId, DeliveryStatus.DELIVERED, m.hopCount, m.routePath)
                db.deleteRelay(m.origMsgId)
                db.maxStat("max_hop", m.hopCount.toLong())
                onUiChanged(); return@runWorker
            }
            if (isForMe || m.type == PacketType.SOS.name) handleDeliverToSelf(frame, now, cleanIp, transport)
            if (!isForMe && m.ttl > 0) relayForward(frame, cleanIp)
        }
    }

    private fun handleDeliverToSelf(frame: PacketFrame, now: Long, remoteIp: String, transport: String) {
        val m = frame.meta; val id = me()
        try {
            when (m.type) {
                PacketType.SOS.name -> {
                    val obj = JSONObject(String(frame.payload, StandardCharsets.UTF_8))
                    val txt = obj.optString("text", "SOS Darurat")
                    val route = if (m.routePath.contains(id.nodeId)) m.routePath else "${m.routePath} → ${id.nodeId}"
                    db.insertMessage(ChatMessage(m.msgId, MeshConst.SOS_PEER_ID, 0, PacketType.SOS, "[${m.srcName}] $txt", if (obj.has("lat")) obj.getDouble("lat") else null, if (obj.has("lng")) obj.getDouble("lng") else null, if (obj.has("acc")) obj.getDouble("acc").toFloat() else null, null, null, frame.payload.size.toLong(), null, DeliveryStatus.DELIVERED, m.hopCount, route, now))
                    db.maxStat("max_hop", m.hopCount.toLong())
                    onNotify("SOS dari ${m.srcName}", txt, MeshConst.SOS_PEER_ID)
                }
                PacketType.TEXT.name -> {
                    val plain = String(crypto.decryptAesGcm(crypto.deriveAesKey(id.privKeyB64, m.srcPubKey), m.encIv, frame.payload), StandardCharsets.UTF_8)
                    val route = "${m.routePath} → ${id.nodeId}"
                    db.insertMessage(ChatMessage(m.msgId, m.srcId, 0, PacketType.TEXT, plain, null, null, null, null, null, frame.payload.size.toLong(), null, DeliveryStatus.DELIVERED, m.hopCount, route, now))
                    sendAckBack(m, route, remoteIp, transport); onNotify(m.srcName.ifBlank { m.srcId }, plain, m.srcId)
                }
                PacketType.GPS.name -> {
                    val obj = JSONObject(String(crypto.decryptAesGcm(crypto.deriveAesKey(id.privKeyB64, m.srcPubKey), m.encIv, frame.payload), StandardCharsets.UTF_8))
                    val route = "${m.routePath} → ${id.nodeId}"
                    db.insertMessage(ChatMessage(m.msgId, m.srcId, 0, PacketType.GPS, obj.optString("note", "Lokasi GPS"), obj.getDouble("lat"), obj.getDouble("lng"), obj.optDouble("acc", 0.0).toFloat(), null, null, frame.payload.size.toLong(), null, DeliveryStatus.DELIVERED, m.hopCount, route, now))
                    sendAckBack(m, route, remoteIp, transport); onNotify(m.srcName.ifBlank { m.srcId }, "Mengirim koordinat GPS", m.srcId)
                }
                PacketType.FILE.name -> {
                    val raw = crypto.decryptAesGcm(crypto.deriveAesKey(id.privKeyB64, m.srcPubKey), m.encIv, frame.payload)
                    val sha = crypto.sha256Hex(raw)
                    val safeName = m.fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "file.bin" }
                    val file = File(policy.getReceivedFilesDir(), "in_${m.msgId.take(8)}_$safeName").apply { writeBytes(raw) }
                    val route = "${m.routePath} → ${id.nodeId}"
                    val note = if (m.fileSha256.isNotBlank() && m.fileSha256 == sha) "File: $safeName (SHA OK)" else "File: $safeName"
                    db.insertMessage(ChatMessage(m.msgId, m.srcId, 0, PacketType.FILE, note, null, null, null, safeName, file.absolutePath, raw.size.toLong(), sha, DeliveryStatus.DELIVERED, m.hopCount, route, now))
                    sendAckBack(m, route, remoteIp, transport); onNotify(m.srcName.ifBlank { m.srcId }, "Mengirim file: $safeName", m.srcId)
                }
            }
            onUiChanged()
        } catch (_: Exception) {}
    }

    private fun sendAckBack(orig: PacketMeta, fullRoute: String, directIp: String, transport: String) {
        val cleanIp = normalizeIp(directIp)
        val id = me(); val now = System.currentTimeMillis()
        val ack = PacketFrame(PacketMeta(UUID.randomUUID().toString(), PacketType.ACK.name, id.nodeId, id.displayName, id.pubKeyB64, orig.srcId, crypto.computeRoutingToken(id.nodeId, crypto.currentEpochHour()), orig.srcToken, MeshConst.DEFAULT_TTL, orig.hopCount, fullRoute, now, now + MeshConst.MSG_MAX_AGE_MS, 0L, 0, "", "", "", orig.msgId, transport), ByteArray(0))
        if (cleanIp.isNotBlank()) sendFrameToAddress(cleanIp, MeshConst.TCP_PORT, ack)
        if (orig.hopCount > 0) saveFrameToRelay(ack)
    }

    private fun relayForward(frame: PacketFrame, cameFromIp: String) {
        if (policy.getCurrentLimitBytes() <= 0L) return
        val m = frame.meta
        if (m.type == PacketType.FILE.name && frame.payload.size > MeshConst.MAX_RELAY_FILE_BYTES) return
        val id = me()
        val isAck = (m.type == PacketType.ACK.name)
        val nextMeta = if (isAck) m.copy(ttl = m.ttl - 1)
        else m.copy(ttl = m.ttl - 1, hopCount = m.hopCount + 1, routePath = "${m.routePath} → ${id.nodeId.takeLast(6)}")
        val nextFrame = PacketFrame(nextMeta, frame.payload)
        saveFrameToRelay(nextFrame)
        if (!isAck) { db.incrementStat("relayed_count", 1L); db.maxStat("max_hop", nextMeta.hopCount.toLong()) }
        for (n in getActiveNeighbors()) {
            val nIp = normalizeIp(n.lastIp)
            if (nIp.isNotBlank() && nIp != cameFromIp) sendFrameToAddress(nIp, safePort(n.lastPort), nextFrame)
        }
        onUiChanged()
    }

    private fun saveFrameToRelay(frame: PacketFrame) {
        if (policy.getCurrentLimitBytes() <= 0L) return
        val m = frame.meta
        val isFile = m.type == PacketType.FILE.name
        if (isFile && frame.payload.size > MeshConst.MAX_RELAY_FILE_BYTES) return
        val filePath = if (frame.payload.isNotEmpty()) File(policy.getRelayFilesDir(), "${m.msgId}.bin").apply { writeBytes(frame.payload) }.absolutePath else null
        val metaJson = MeshPacketCodec.metaToJson(m)
        db.insertRelay(RelayRecord(m.msgId, m.type, m.srcToken, m.dstToken, m.ttl, m.hopCount, m.routePath, m.createdAtMs, m.expiresAtMs, frame.payload.size.toLong() + metaJson.toByteArray(StandardCharsets.UTF_8).size, isFile, filePath, metaJson))
        policy.enforceFifo(db)
    }

    fun flushRelayToAddress(ip: String, port: Int) {
        val cleanIp = normalizeIp(ip)
        if (cleanIp.isBlank() || cleanIp == "127.0.0.1" || cleanIp == "::1") return
        val targetPort = safePort(port)
        runWorker {
            val now = System.currentTimeMillis()
            val lastFail = lastFlushFailMs[cleanIp] ?: 0L
            if (now - lastFail < 5_000L) return@runWorker

            val queue = db.getRelayQueueForForward(25)
            if (queue.isEmpty()) return@runWorker

            var failed = false
            for (rec in queue) {
                if (rec.expiresAtMs > 0L && rec.expiresAtMs < now) continue
                val meta = MeshPacketCodec.jsonToMeta(rec.metaJson)
                val body = rec.filePath?.let { p -> File(p).let { if (it.exists()) it.readBytes() else ByteArray(0) } } ?: ByteArray(0)
                if (!sendFrameToAddress(cleanIp, targetPort, PacketFrame(meta, body))) {
                    lastFlushFailMs[cleanIp] = System.currentTimeMillis()
                    failed = true
                    break
                }
            }
            if (!failed) lastFlushFailMs.remove(cleanIp)
        }
    }

    fun periodicTick() {
        runWorker {
            val now = System.currentTimeMillis()
            policy.enforceFifo(db)
            db.pruneDedup(48L * 3600L * 1000L)
            db.expireOldOutboxMessages(now)
            val cut = now - 60_000L
            val itFlush = lastFlushFailMs.entries.iterator()
            while (itFlush.hasNext()) {
                if (itFlush.next().value < cut) itFlush.remove()
            }
            val itHello = lastHelloFailMs.entries.iterator()
            while (itHello.hasNext()) {
                if (itHello.next().value < cut) itHello.remove()
            }
        }
    }

    fun shutdown() { worker.shutdownNow() }
}
