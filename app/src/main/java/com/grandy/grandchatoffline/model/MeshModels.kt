package com.grandy.grandchatoffline.model

enum class PacketType { TEXT, SOS, GPS, FILE, ACK, HELLO }

enum class DeliveryStatus { QUEUED, RELAYED, DELIVERED, EXPIRED }

enum class IsolationStatus { UNKNOWN, NO_WIFI, LAN_OPEN, LIKELY_ISOLATED }

object MeshConst {
    const val TCP_PORT = 45678
    const val UDP_PORT = 45679
    const val SOS_PEER_ID = "GLOBAL_SOS"
    const val UUID_SERVICE = "0000a7c1-0000-1000-8000-00805f9b34fb"
    const val MAX_RELAY_FILE_BYTES = 1 * 1024 * 1024 // 1 MB multi-hop limit
    const val MAX_DIRECT_FILE_BYTES = 25 * 1024 * 1024 // 25 MB direct limit
    const val MSG_MAX_AGE_MS = 24L * 3600L * 1000L
    const val SOS_MAX_AGE_MS = 6L * 3600L * 1000L
    const val DEFAULT_TTL = 5
    const val SOS_TTL = 10
    const val POW_BITS_NORMAL = 10
    const val POW_BITS_SOS = 8
    const val SOS_COOLDOWN_MS = 5L * 60L * 1000L
}

data class IdentityInfo(
    val nodeId: String,
    val displayName: String,
    val pubKeyB64: String,
    val privKeyB64: String
)

data class PeerInfo(
    val nodeId: String,
    val displayName: String,
    val pubKeyB64: String,
    val safetyNumber: String,
    val lastIp: String,
    val lastPort: Int,
    val lastTransport: String,
    val lastSeenMs: Long,
    val verified: Boolean
)

data class ChatMessage(
    val msgId: String,
    val peerId: String,
    val direction: Int, // 0=IN, 1=OUT
    val msgType: PacketType,
    val bodyText: String,
    val lat: Double?,
    val lng: Double?,
    val accuracyM: Float?,
    val fileName: String?,
    val filePath: String?,
    val fileSize: Long,
    val fileSha256: String?,
    val status: DeliveryStatus,
    val hopCount: Int,
    val routePath: String,
    val createdAtMs: Long
)

data class PacketMeta(
    val msgId: String,
    val type: String,
    val srcId: String,
    val srcName: String,
    val srcPubKey: String,
    val dstId: String,
    val srcToken: String,
    val dstToken: String,
    val ttl: Int,
    val hopCount: Int,
    val routePath: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val powNonce: Long,
    val powBits: Int,
    val encIv: String,
    val fileName: String,
    val fileSha256: String,
    val origMsgId: String,
    val transport: String
)

data class PacketFrame(
    val meta: PacketMeta,
    val payload: ByteArray
)

data class RelayRecord(
    val msgId: String,
    val msgType: String,
    val srcToken: String,
    val dstToken: String,
    val ttl: Int,
    val hopCount: Int,
    val routePath: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val sizeBytes: Long,
    val isFile: Boolean,
    val filePath: String?,
    val metaJson: String
)

data class WifiProfile(
    val id: Long,
    val ssid: String,
    val securityType: String,
    val username: String,
    val secret: String,
    val eapMethod: String,
    val updatedAtMs: Long
)

data class ContributorEntry(
    val name: String,
    val role: String,
    val github: String
)
