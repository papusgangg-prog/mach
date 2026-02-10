package com.example.mach_ui_1.transport

import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType

/**
 * Abstraction for a wireless transport layer.
 * Implemented by BLE, Wi-Fi Aware, and Wi-Fi Direct modules.
 */
interface Transport {

    /** Which transport type this implementation provides. */
    val type: TransportType

    /** Whether this transport is currently available on this device. */
    val isAvailable: Boolean

    /** Whether this transport is currently active (scanning/advertising/connected). */
    val isActive: Boolean

    /** Maximum payload size in bytes for a single transmission. */
    val maxPayloadBytes: Int

    /** Start the transport (begin advertising/scanning/listening). */
    fun start()

    /** Stop the transport. */
    fun stop()

    /**
     * Send a mesh packet to a specific peer via this transport.
     *
     * @param peer Target peer information.
     * @param packet The packet to send.
     * @return True if send was initiated successfully, false on immediate failure.
     */
    suspend fun send(peer: PeerInfo, packet: MeshPacket): Boolean

    /**
     * Broadcast a packet to all reachable peers via this transport.
     * Used for flooding (unknown routes) and discovery.
     *
     * @param packet The packet to broadcast.
     * @param excludePeerIds Peers to exclude (e.g., the sender).
     * @return Number of peers the packet was sent to.
     */
    suspend fun broadcast(packet: MeshPacket, excludePeerIds: Set<String> = emptySet()): Int

    /**
     * Register a callback for received packets.
     */
    fun onPacketReceived(callback: (MeshPacket, PeerInfo) -> Unit)

    /**
     * Register a callback for peer discovery events.
     */
    fun onPeerDiscovered(callback: (PeerInfo) -> Unit)

    /**
     * Register a callback for peer lost events.
     */
    fun onPeerLost(callback: (String) -> Unit)

    /**
     * Get current link metrics for this transport to a specific peer.
     */
    fun getMetrics(peerId: String): LinkMetrics?

    /**
     * Get all currently visible/connected peers via this transport.
     */
    fun getConnectedPeers(): List<PeerInfo>
}

/**
 * Measured link quality metrics for a transport connection.
 */
data class LinkMetrics(
    /** Transport type. */
    val transport: TransportType,
    /** Signal strength in dBm (BLE RSSI or Wi-Fi RSSI). */
    val rssi: Int = 0,
    /** Estimated throughput in bytes/sec. */
    val throughputBps: Long = 0,
    /** Round-trip latency in milliseconds. */
    val latencyMs: Long = 0,
    /** Packet loss ratio (0.0 = none, 1.0 = total loss). */
    val packetLoss: Float = 0f,
    /** How long this connection has been up, in milliseconds. */
    val connectionUptimeMs: Long = 0,
    /** Whether the link is currently usable. */
    val isUsable: Boolean = true
)
