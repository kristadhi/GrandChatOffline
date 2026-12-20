package com.grandy.grandchatoffline.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.grandy.grandchatoffline.crypto.CryptoManager
import com.grandy.grandchatoffline.model.*

class MeshDbHelper(private val appCtx: Context, private val crypto: CryptoManager) : SQLiteOpenHelper(appCtx, "grandchatoffline.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE identity(id INTEGER PRIMARY KEY, node_id TEXT NOT NULL, display_name TEXT NOT NULL, pub_key_b64 TEXT NOT NULL, priv_key_b64 TEXT NOT NULL)")
        db.execSQL("CREATE TABLE peers(node_id TEXT PRIMARY KEY, display_name TEXT NOT NULL, pub_key_b64 TEXT NOT NULL, safety_number TEXT NOT NULL, last_ip TEXT NOT NULL, last_port INTEGER NOT NULL, last_transport TEXT NOT NULL, last_seen_ms INTEGER NOT NULL, verified INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE messages(msg_id TEXT PRIMARY KEY, peer_id TEXT NOT NULL, direction INTEGER NOT NULL, msg_type TEXT NOT NULL, body_text TEXT NOT NULL, lat REAL, lng REAL, accuracy_m REAL, file_name TEXT, file_path TEXT, file_size INTEGER NOT NULL DEFAULT 0, file_sha256 TEXT, status TEXT NOT NULL, hop_count INTEGER NOT NULL DEFAULT 0, route_path TEXT NOT NULL, created_at_ms INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE relay_cache(msg_id TEXT PRIMARY KEY, msg_type TEXT NOT NULL, src_token TEXT NOT NULL, dst_token TEXT NOT NULL, ttl INTEGER NOT NULL, hop_count INTEGER NOT NULL, route_path TEXT NOT NULL, created_at_ms INTEGER NOT NULL, expires_at_ms INTEGER NOT NULL, size_bytes INTEGER NOT NULL, is_file INTEGER NOT NULL, file_path TEXT, meta_json TEXT NOT NULL)")
        db.execSQL("CREATE TABLE dedup(msg_id TEXT PRIMARY KEY, seen_at_ms INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE wifi_vault(id INTEGER PRIMARY KEY AUTOINCREMENT, ssid TEXT NOT NULL UNIQUE, security_type TEXT NOT NULL, username TEXT NOT NULL, secret_enc TEXT NOT NULL, eap_method TEXT NOT NULL, updated_at_ms INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE stats(stat_key TEXT PRIMARY KEY, stat_val INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    private fun normalizeIp(raw: String): String {
        var s = raw.trim().removePrefix("/")
        if (s.startsWith("::ffff:", ignoreCase = true)) s = s.substring(7)
        val zone = s.indexOf('%')
        if (zone > 0) s = s.substring(0, zone)
        return if (s == "127.0.0.1" || s == "::1" || s == "0.0.0.0") "" else s
    }

    @Synchronized fun getOrCreateIdentity(): IdentityInfo {
        readableDatabase.rawQuery("SELECT node_id, display_name, pub_key_b64, priv_key_b64 FROM identity WHERE id=1", null).use { c ->
            if (c.moveToFirst()) return IdentityInfo(c.getString(0), c.getString(1), c.getString(2), c.getString(3))
        }
        val created = crypto.generateIdentity(crypto.defaultDeviceName())
        writableDatabase.insert("identity", null, ContentValues().apply {
            put("id", 1); put("node_id", created.nodeId); put("display_name", created.displayName)
            put("pub_key_b64", created.pubKeyB64); put("priv_key_b64", created.privKeyB64)
        })
        return created
    }

    @Synchronized fun updateDisplayName(newName: String) {
        writableDatabase.update("identity", ContentValues().apply { put("display_name", newName.trim().take(28)) }, "id=1", null)
    }

    @Synchronized fun upsertPeer(peer: PeerInfo) {
        if (peer.nodeId.isBlank()) return
        val ex = getPeer(peer.nodeId)
        val cleanNewIp = normalizeIp(peer.lastIp)
        val cleanOldIp = normalizeIp(ex?.lastIp.orEmpty())
        val finalIp = cleanNewIp.ifBlank { cleanOldIp }
        val exPort = ex?.lastPort ?: 0
        val finalPort = when {
            peer.lastPort in 1..65535 -> peer.lastPort
            exPort in 1..65535 -> exPort
            else -> MeshConst.TCP_PORT
        }
        val exTransport = ex?.lastTransport.orEmpty()
        val finalTransport = when {
            cleanNewIp.isNotBlank() && peer.lastTransport.isNotBlank() -> peer.lastTransport
            cleanOldIp.isNotBlank() && exTransport.isNotBlank() -> exTransport
            else -> peer.lastTransport.ifBlank { exTransport.ifBlank { "MESH" } }
        }
        val finalLastSeen = maxOf(peer.lastSeenMs, ex?.lastSeenMs ?: 0L)

        writableDatabase.insertWithOnConflict("peers", null, ContentValues().apply {
            put("node_id", peer.nodeId)
            put("display_name", peer.displayName.ifBlank { ex?.displayName ?: peer.nodeId })
            put("pub_key_b64", peer.pubKeyB64.ifBlank { ex?.pubKeyB64 ?: "" })
            put("safety_number", peer.safetyNumber.ifBlank { ex?.safetyNumber ?: "-" })
            put("last_ip", finalIp)
            put("last_port", finalPort)
            put("last_transport", finalTransport)
            put("last_seen_ms", finalLastSeen)
            put("verified", if (peer.verified || ex?.verified == true) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun clearStalePeerIps(selfIps: Set<String>) {
        val targets = selfIps.map { normalizeIp(it) }.filter { it.isNotBlank() }.toSet()
        if (targets.isEmpty()) return
        for (ip in targets) {
            writableDatabase.update(
                "peers",
                ContentValues().apply {
                    put("last_ip", "")
                    put("last_port", MeshConst.TCP_PORT)
                },
                "last_ip=?",
                arrayOf(ip)
            )
        }
    }

    @Synchronized fun clearRelayAndDedupCache() {
        runCatching { writableDatabase.delete("relay_cache", null, null) }
        runCatching { writableDatabase.delete("dedup", null, null) }
    }

    @Synchronized fun setPeerVerified(nodeId: String, verified: Boolean) {
        writableDatabase.update("peers", ContentValues().apply { put("verified", if (verified) 1 else 0) }, "node_id=?", arrayOf(nodeId))
    }

    @Synchronized fun getPeer(nodeId: String): PeerInfo? {
        readableDatabase.rawQuery("SELECT node_id,display_name,pub_key_b64,safety_number,last_ip,last_port,last_transport,last_seen_ms,verified FROM peers WHERE node_id=?", arrayOf(nodeId)).use { c ->
            return if (c.moveToFirst()) PeerInfo(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5), c.getString(6), c.getLong(7), c.getInt(8) == 1) else null
        }
    }

    @Synchronized fun getAllPeers(): List<PeerInfo> {
        val out = mutableListOf<PeerInfo>()
        readableDatabase.rawQuery("SELECT node_id,display_name,pub_key_b64,safety_number,last_ip,last_port,last_transport,last_seen_ms,verified FROM peers ORDER BY last_seen_ms DESC", null).use { c ->
            while (c.moveToNext()) out.add(PeerInfo(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5), c.getString(6), c.getLong(7), c.getInt(8) == 1))
        }
        return out
    }

    @Synchronized fun insertMessage(m: ChatMessage) {
        writableDatabase.insertWithOnConflict("messages", null, ContentValues().apply {
            put("msg_id", m.msgId); put("peer_id", m.peerId); put("direction", m.direction)
            put("msg_type", m.msgType.name); put("body_text", m.bodyText)
            if (m.lat != null) put("lat", m.lat) else putNull("lat")
            if (m.lng != null) put("lng", m.lng) else putNull("lng")
            if (m.accuracyM != null) put("accuracy_m", m.accuracyM) else putNull("accuracy_m")
            if (m.fileName != null) put("file_name", m.fileName) else putNull("file_name")
            if (m.filePath != null) put("file_path", m.filePath) else putNull("file_path")
            put("file_size", m.fileSize)
            if (m.fileSha256 != null) put("file_sha256", m.fileSha256) else putNull("file_sha256")
            put("status", m.status.name); put("hop_count", m.hopCount); put("route_path", m.routePath); put("created_at_ms", m.createdAtMs)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun updateMessageDelivery(msgId: String, status: DeliveryStatus, hopCount: Int, routePath: String) {
        writableDatabase.update("messages", ContentValues().apply { put("status", status.name); put("hop_count", hopCount); put("route_path", routePath) }, "msg_id=?", arrayOf(msgId))
    }

    @Synchronized fun expireOldOutboxMessages(nowMs: Long) {
        val cutoff = nowMs - MeshConst.MSG_MAX_AGE_MS
        writableDatabase.update("messages", ContentValues().apply { put("status", DeliveryStatus.EXPIRED.name) }, "direction=1 AND status IN ('QUEUED','RELAYED') AND created_at_ms<?", arrayOf(cutoff.toString()))
    }

    @Synchronized fun getMessagesForPeer(peerId: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery("SELECT msg_id,peer_id,direction,msg_type,body_text,lat,lng,accuracy_m,file_name,file_path,file_size,file_sha256,status,hop_count,route_path,created_at_ms FROM messages WHERE peer_id=? ORDER BY created_at_ms ASC", arrayOf(peerId)).use { c ->
            while (c.moveToNext()) out.add(ChatMessage(
                c.getString(0), c.getString(1), c.getInt(2),
                runCatching { PacketType.valueOf(c.getString(3)) }.getOrDefault(PacketType.TEXT),
                c.getString(4), if (c.isNull(5)) null else c.getDouble(5), if (c.isNull(6)) null else c.getDouble(6),
                if (c.isNull(7)) null else c.getFloat(7), if (c.isNull(8)) null else c.getString(8),
                if (c.isNull(9)) null else c.getString(9), c.getLong(10), if (c.isNull(11)) null else c.getString(11),
                runCatching { DeliveryStatus.valueOf(c.getString(12)) }.getOrDefault(DeliveryStatus.QUEUED),
                c.getInt(13), c.getString(14), c.getLong(15)
            ))
        }
        return out
    }

    @Synchronized fun getLastMessagePreview(peerId: String): String {
        readableDatabase.rawQuery("SELECT msg_type,body_text,file_name FROM messages WHERE peer_id=? ORDER BY created_at_ms DESC LIMIT 1", arrayOf(peerId)).use { c ->
            if (!c.moveToFirst()) return "Belum ada pesan"
            return when (c.getString(0)) {
                "FILE" -> "[FILE] " + (c.getString(2) ?: "Lampiran")
                "GPS" -> "[GPS] Koordinat dikirim"
                "SOS" -> "[SOS] " + c.getString(1).take(32)
                else -> c.getString(1).take(40)
            }
        }
    }

    @Synchronized fun markDedup(msgId: String, nowMs: Long): Boolean =
        writableDatabase.insertWithOnConflict("dedup", null, ContentValues().apply { put("msg_id", msgId); put("seen_at_ms", nowMs) }, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    @Synchronized fun pruneDedup(maxAgeMs: Long) {
        writableDatabase.delete("dedup", "seen_at_ms<?", arrayOf((System.currentTimeMillis() - maxAgeMs).toString()))
    }

    @Synchronized fun insertRelay(r: RelayRecord) {
        writableDatabase.insertWithOnConflict("relay_cache", null, ContentValues().apply {
            put("msg_id", r.msgId); put("msg_type", r.msgType); put("src_token", r.srcToken); put("dst_token", r.dstToken)
            put("ttl", r.ttl); put("hop_count", r.hopCount); put("route_path", r.routePath)
            put("created_at_ms", r.createdAtMs); put("expires_at_ms", r.expiresAtMs); put("size_bytes", r.sizeBytes)
            put("is_file", if (r.isFile) 1 else 0); if (r.filePath != null) put("file_path", r.filePath) else putNull("file_path")
            put("meta_json", r.metaJson)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun getRelayTotalBytes(): Long {
        readableDatabase.rawQuery("SELECT COALESCE(SUM(size_bytes),0) FROM relay_cache", null).use { return if (it.moveToFirst()) it.getLong(0) else 0L }
    }

    @Synchronized fun getRelayCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM relay_cache", null).use { return if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    @Synchronized fun getRelayEvictionList(nowMs: Long): List<RelayRecord> {
        val out = mutableListOf<RelayRecord>()
        readableDatabase.rawQuery("SELECT msg_id,msg_type,src_token,dst_token,ttl,hop_count,route_path,created_at_ms,expires_at_ms,size_bytes,is_file,file_path,meta_json FROM relay_cache ORDER BY CASE WHEN expires_at_ms<? THEN 0 ELSE 1 END ASC, CASE WHEN msg_type='SOS' THEN 3 WHEN is_file=1 THEN 1 ELSE 2 END ASC, created_at_ms ASC", arrayOf(nowMs.toString())).use { c ->
            while (c.moveToNext()) out.add(readRelay(c))
        }
        return out
    }

    @Synchronized fun getRelayQueueForForward(limit: Int = 25): List<RelayRecord> {
        val out = mutableListOf<RelayRecord>()
        val now = System.currentTimeMillis().toString()
        readableDatabase.rawQuery(
            "SELECT msg_id,msg_type,src_token,dst_token,ttl,hop_count,route_path,created_at_ms,expires_at_ms,size_bytes,is_file,file_path,meta_json FROM relay_cache WHERE ttl>0 AND (expires_at_ms<=0 OR expires_at_ms>=?) ORDER BY CASE msg_type WHEN 'SOS' THEN 0 WHEN 'GPS' THEN 1 WHEN 'TEXT' THEN 2 ELSE 3 END ASC, created_at_ms ASC LIMIT ?",
            arrayOf(now, limit.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(readRelay(c))
        }
        return out
    }

    private fun readRelay(c: Cursor): RelayRecord = RelayRecord(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4), c.getInt(5), c.getString(6), c.getLong(7), c.getLong(8), c.getLong(9), c.getInt(10) == 1, if (c.isNull(11)) null else c.getString(11), c.getString(12))

    @Synchronized fun deleteRelay(msgId: String) { writableDatabase.delete("relay_cache", "msg_id=?", arrayOf(msgId)) }

    @Synchronized fun getActiveRelayFilePaths(): Set<String> {
        val out = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT file_path FROM relay_cache WHERE file_path IS NOT NULL", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    @Synchronized fun saveWifiProfile(ssid: String, username: String, plainSecret: String) {
        val ent = username.isNotBlank()
        writableDatabase.insertWithOnConflict("wifi_vault", null, ContentValues().apply {
            put("ssid", ssid.trim()); put("security_type", if (ent) "ENTERPRISE" else "WPA2")
            put("username", username.trim()); put("secret_enc", crypto.encryptLocalSecret(appCtx, plainSecret))
            put("eap_method", if (ent) "PEAP" else ""); put("updated_at_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun getWifiProfiles(): List<WifiProfile> {
        val out = mutableListOf<WifiProfile>()
        readableDatabase.rawQuery("SELECT id,ssid,security_type,username,secret_enc,eap_method,updated_at_ms FROM wifi_vault ORDER BY updated_at_ms DESC", null).use { c ->
            while (c.moveToNext()) out.add(WifiProfile(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), crypto.decryptLocalSecret(appCtx, c.getString(4)), c.getString(5), c.getLong(6)))
        }
        return out
    }

    @Synchronized fun incrementStat(key: String, delta: Long = 1L) {
        writableDatabase.insertWithOnConflict("stats", null, ContentValues().apply { put("stat_key", key); put("stat_val", getStat(key) + delta) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun maxStat(key: String, candidate: Long) {
        if (candidate > getStat(key)) writableDatabase.insertWithOnConflict("stats", null, ContentValues().apply { put("stat_key", key); put("stat_val", candidate) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun getStat(key: String): Long {
        readableDatabase.rawQuery("SELECT stat_val FROM stats WHERE stat_key=?", arrayOf(key)).use { return if (it.moveToFirst()) it.getLong(0) else 0L }
    }
}
