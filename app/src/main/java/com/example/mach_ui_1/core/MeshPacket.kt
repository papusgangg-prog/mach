package com.example.mach_ui_1.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Universal message envelope for the MACH mesh network.
 *
 * Every message — whether direct, relayed, handshake, or ACK — is wrapped
 * in a MeshPacket. Relay nodes inspect only routing fields (senderId,
 * receiverId, ttl, hopPath); the [payload] is opaque encrypted ciphertext
 * that only the final recipient can decrypt.
 */
data class MeshPacket(
    /** Globally unique packet ID for deduplication. */
    val packetId: String = UUID.randomUUID().toString(),

    /** Device ID of the original message sender. */
    val senderId: String,

    /** Device ID of the intended final recipient, or "FLOOD" for broadcast. */
    val receiverId: String,

    /** Time-to-live: max remaining hops. Decremented at each relay. */
    val ttl: Int = DEFAULT_TTL,

    /** Number of hops this packet has taken so far. */
    val hopCount: Int = 0,

    /** Ordered list of device IDs this packet has traversed. */
    val hopPath: List<String> = emptyList(),

    /** Which transport was used for the most recent hop. */
    val transport: TransportType? = null,

    /** Unix timestamp (millis) when the packet was originally created. */
    val timestamp: Long = System.currentTimeMillis(),

    /** Packet type. */
    val type: PacketType = PacketType.DATA,

    /** Opaque payload — Base64 AES-GCM ciphertext for DATA messages,
     *  or structured JSON for HANDSHAKE/DISCOVERY messages. */
    val payload: String = "",

    /** Ed25519 signature over the packet (excluding this field). */
    val signature: String = "",

    /** Application-level message ID (for ACK correlation). */
    val msgId: String = ""
) {
    enum class PacketType {
        /** Encrypted application message. */
        DATA,
        /** Key exchange: intro / intro-resp. */
        HANDSHAKE,
        /** Acknowledgment of received message. */
        ACK,
        /** Read receipt. */
        READ,
        /** Peer discovery beacon (usually over BLE). */
        DISCOVERY,
        /** Route advertisement. */
        ROUTE,
        /** Group creation / management. */
        GROUP,
        /** Delivery status notification. */
        STATUS
    }

    companion object {
        const val DEFAULT_TTL = 7
        const val FLOOD_ADDRESS = "FLOOD"
        const val MAX_PACKET_SIZE = 10 * 1024 * 1024  // 10 MB

        /**
         * Deserialize a MeshPacket from JSON bytes.
         */
        fun fromJson(json: String): MeshPacket {
            val obj = JSONObject(json)
            val hopPathArray = obj.optJSONArray("hop_path") ?: JSONArray()
            val hopPath = (0 until hopPathArray.length()).map { hopPathArray.getString(it) }

            return MeshPacket(
                packetId = obj.getString("packet_id"),
                senderId = obj.getString("sender_id"),
                receiverId = obj.getString("receiver_id"),
                ttl = obj.getInt("ttl"),
                hopCount = obj.getInt("hop_count"),
                hopPath = hopPath,
                transport = obj.optString("transport").takeIf { it.isNotEmpty() }
                    ?.let { TransportType.valueOf(it) },
                timestamp = obj.getLong("timestamp"),
                type = PacketType.valueOf(obj.getString("type")),
                payload = obj.optString("payload", ""),
                signature = obj.optString("signature", ""),
                msgId = obj.optString("msg_id", "")
            )
        }
    }

    /**
     * Serialize this packet to JSON string.
     */
    fun toJson(): String {
        val obj = JSONObject().apply {
            put("packet_id", packetId)
            put("sender_id", senderId)
            put("receiver_id", receiverId)
            put("ttl", ttl)
            put("hop_count", hopCount)
            put("hop_path", JSONArray(hopPath))
            put("transport", transport?.name ?: "")
            put("timestamp", timestamp)
            put("type", type.name)
            put("payload", payload)
            put("signature", signature)
            put("msg_id", msgId)
        }
        return obj.toString()
    }

    /**
     * Serialize to bytes for wire transmission (4-byte length prefix + JSON).
     */
    fun toWireBytes(): ByteArray {
        val jsonBytes = toJson().toByteArray(Charsets.UTF_8)
        val length = jsonBytes.size
        val wire = ByteArray(4 + length)
        wire[0] = (length shr 24 and 0xFF).toByte()
        wire[1] = (length shr 16 and 0xFF).toByte()
        wire[2] = (length shr 8 and 0xFF).toByte()
        wire[3] = (length and 0xFF).toByte()
        jsonBytes.copyInto(wire, 4)
        return wire
    }

    /**
     * Create a forwarded copy with decremented TTL and this node added to hop path.
     */
    fun forwarded(relayId: String, viaTransport: TransportType): MeshPacket {
        return copy(
            ttl = ttl - 1,
            hopCount = hopCount + 1,
            hopPath = hopPath + relayId,
            transport = viaTransport
        )
    }

    /** Check if this packet has expired (TTL exhausted). */
    fun isExpired(): Boolean = ttl <= 0

    /** Check if a given device ID appears in the hop path (loop detection). */
    fun hasVisited(deviceId: String): Boolean = deviceId in hopPath || deviceId == senderId
}
