package com.example.mach_ui_1.core

/**
 * Information about a discovered peer in the mesh network.
 * Populated from BLE beacon data and updated as connections are established.
 */
data class PeerInfo(
    /** Unique device identifier — SHA256(Ed25519 public key) hex, truncated or full. */
    val deviceId: String,

    /** Short device ID (first 6 bytes) used in BLE beacons for space efficiency. */
    val shortId: String = deviceId.take(12),

    /** Display name (user-chosen or auto-generated from device ID). */
    val displayName: String = "NODE_${deviceId.take(6).uppercase()}",

    /** Ed25519 public key (Base64), received during handshake. Null if not yet exchanged. */
    val publicKey: String? = null,

    /** Transport capabilities advertised by this peer. */
    val capabilities: Set<TransportType> = setOf(TransportType.BLE),

    /** BLE RSSI (signal strength in dBm). Updated on each scan result. */
    val rssi: Int = 0,

    /** Estimated distance in meters (derived from RSSI). */
    val estimatedDistanceMeters: Float = -1f,

    /** Peer's reported battery level (0–100), from BLE beacon. -1 if unknown. */
    val batteryLevel: Int = -1,

    /** Number of peers this node reports seeing (from BLE beacon). */
    val peerCount: Int = 0,

    /** Whether this peer is currently reachable (seen recently). */
    val isOnline: Boolean = true,

    /** Timestamp of last beacon or message received from this peer. */
    val lastSeenMs: Long = System.currentTimeMillis(),

    /** Which transport is currently active with this peer (null if not connected). */
    val activeTransport: TransportType? = null,

    /** Whether we have completed a cryptographic handshake with this peer. */
    val hasSession: Boolean = false
) {
    companion object {
        /** Consider a peer offline if not seen for this duration. */
        const val OFFLINE_THRESHOLD_MS = 30_000L // 30 seconds

        /**
         * Rough distance estimation from BLE RSSI.
         * Uses log-distance path loss model: d = 10^((txPower - rssi) / (10 * n))
         * txPower assumed -59 dBm at 1m, n=2 (free space).
         */
        fun estimateDistance(rssi: Int, txPower: Int = -59): Float {
            if (rssi == 0) return -1f
            val ratio = (txPower - rssi) / (10.0 * 2.0)
            return Math.pow(10.0, ratio).toFloat()
        }
    }

    /** Check if peer should be considered offline based on lastSeenMs. */
    fun isStale(now: Long = System.currentTimeMillis()): Boolean {
        return (now - lastSeenMs) > OFFLINE_THRESHOLD_MS
    }
}
