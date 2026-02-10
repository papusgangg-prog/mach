package com.example.mach_ui_1.transport

import android.util.Log
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified transport manager that coordinates all radio modules
 * and delegates to the ATSE for transport selection.
 *
 * Acts as the single API surface for the mesh router to send/receive packets
 * without caring about which radio is used.
 */
class TransportManager {

    companion object {
        private const val TAG = "TransportManager"
    }

    private val transports = mutableMapOf<TransportType, Transport>()
    private val scorer = TransportScorer()

    /** All discovered peers across all transports. */
    private val discoveredPeers = ConcurrentHashMap<String, PeerInfo>()

    /** Callbacks for received packets. */
    private var onPacketCallback: ((MeshPacket, PeerInfo) -> Unit)? = null

    /** Callbacks for peer discovery. */
    private var onPeerCallback: ((PeerInfo) -> Unit)? = null

    /** Callbacks for peer lost. */
    private var onPeerLostCallback: ((String) -> Unit)? = null

    /** Current device battery level (updated by the app). */
    var batteryLevel: Int = 100

    // ── Registration ─────────────────────────────────────────────────

    /**
     * Register a transport module.
     */
    fun registerTransport(transport: Transport) {
        transports[transport.type] = transport

        // Wire up callbacks
        transport.onPacketReceived { packet, peer ->
            updatePeer(peer)
            onPacketCallback?.invoke(packet, peer)
        }
        transport.onPeerDiscovered { peer ->
            updatePeer(peer)
            onPeerCallback?.invoke(peer)
        }
        transport.onPeerLost { peerId ->
            discoveredPeers.remove(peerId)
            onPeerLostCallback?.invoke(peerId)
        }

        Log.i(TAG, "Registered transport: ${transport.type}")
    }

    // ── Lifecycle ────────────────────────────────────────────────────

    /** Start all registered transports. */
    fun startAll() {
        transports.values.forEach { transport ->
            try {
                transport.start()
                Log.i(TAG, "Started ${transport.type}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start ${transport.type}: ${e.message}")
            }
        }
    }

    /** Stop all transports. */
    fun stopAll() {
        transports.values.forEach { transport ->
            try {
                transport.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop ${transport.type}: ${e.message}")
            }
        }
    }

    // ── Sending ──────────────────────────────────────────────────────

    /**
     * Send a packet to a specific peer using the best available transport.
     * ATSE selects the optimal transport automatically.
     */
    suspend fun send(peerId: String, packet: MeshPacket): Boolean {
        val peer = discoveredPeers[peerId] ?: run {
            Log.w(TAG, "Unknown peer $peerId — cannot send")
            return false
        }

        val payloadSize = packet.payload.length
        val available = transports.values.filter { it.isAvailable }.toList()

        val bestTransport = scorer.selectBest(available, peer, payloadSize, batteryLevel)
            ?: return false

        Log.d(TAG, "Sending to ${peer.shortId} via ${bestTransport.type}")
        return bestTransport.send(peer, packet)
    }

    /**
     * Broadcast a packet to all reachable peers (for flooding / discovery).
     * Uses all available transports simultaneously for maximum reach.
     */
    suspend fun broadcast(packet: MeshPacket, excludePeerIds: Set<String> = emptySet()): Int {
        var totalSent = 0
        transports.values.forEach { transport ->
            if (transport.isAvailable && transport.isActive) {
                try {
                    totalSent += transport.broadcast(packet, excludePeerIds)
                } catch (e: Exception) {
                    Log.e(TAG, "Broadcast over ${transport.type} failed: ${e.message}")
                }
            }
        }
        Log.d(TAG, "Broadcast packet ${packet.packetId.take(8)} to $totalSent peers")
        return totalSent
    }

    // ── Peer Management ──────────────────────────────────────────────

    private fun updatePeer(peer: PeerInfo) {
        val existing = discoveredPeers[peer.deviceId]
        if (existing != null) {
            // Merge: keep the most up-to-date info
            discoveredPeers[peer.deviceId] = existing.copy(
                rssi = peer.rssi,
                batteryLevel = if (peer.batteryLevel >= 0) peer.batteryLevel else existing.batteryLevel,
                capabilities = existing.capabilities + peer.capabilities,
                lastSeenMs = System.currentTimeMillis(),
                isOnline = true,
                estimatedDistanceMeters = if (peer.estimatedDistanceMeters > 0)
                    peer.estimatedDistanceMeters else existing.estimatedDistanceMeters
            )
        } else {
            discoveredPeers[peer.deviceId] = peer.copy(lastSeenMs = System.currentTimeMillis())
        }
    }

    /** Get all currently known peers. */
    fun getAllPeers(): List<PeerInfo> = discoveredPeers.values.toList()

    /** Get a specific peer by ID. */
    fun getPeer(peerId: String): PeerInfo? = discoveredPeers[peerId]

    /** Get count of online peers. */
    fun onlinePeerCount(): Int = discoveredPeers.values.count { !it.isStale() }

    // ── Callbacks ────────────────────────────────────────────────────

    fun onPacketReceived(callback: (MeshPacket, PeerInfo) -> Unit) {
        onPacketCallback = callback
    }

    fun onPeerDiscovered(callback: (PeerInfo) -> Unit) {
        onPeerCallback = callback
    }

    fun onPeerLost(callback: (String) -> Unit) {
        onPeerLostCallback = callback
    }

    // ── Diagnostics ──────────────────────────────────────────────────

    /** Get status of all transports. */
    fun transportStatus(): Map<TransportType, Boolean> {
        return transports.mapValues { it.value.isAvailable }
    }
}
