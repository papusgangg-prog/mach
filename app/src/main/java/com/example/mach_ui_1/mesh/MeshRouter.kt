package com.example.mach_ui_1.mesh

import android.util.Log
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType
import com.example.mach_ui_1.transport.TransportManager
import kotlinx.coroutines.*

/**
 * Core mesh routing engine — the brain of the MACH network.
 *
 * Responsibilities:
 * - Process incoming packets (deliver locally or forward)
 * - Deduplication (reject already-seen packets)
 * - Route resolution (direct neighbor or multi-hop)
 * - Controlled flooding for unknown destinations
 * - Store-and-forward for offline peers
 * - Route learning from packet hop paths
 * - ACK propagation along reverse path
 */
class MeshRouter(
    /** Our device ID. */
    private val myDeviceId: String,
    /** Transport manager for sending packets. */
    private val transportManager: TransportManager
) {
    companion object {
        private const val TAG = "MeshRouter"
    }

    val dedupCache = DedupCache()
    val routeTable = RouteTable()
    val offlineQueue = OfflineQueue()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** Callback for locally-destined messages (delivered to UI). */
    private var onLocalDelivery: ((MeshPacket) -> Unit)? = null

    /** Callback for status updates (ACKs, delivery confirmations). */
    private var onStatusUpdate: ((String, String) -> Unit)? = null

    /** Total packets forwarded as relay (stats). */
    var relayedCount: Long = 0
        private set

    // ── Initialization ───────────────────────────────────────────────

    /**
     * Wire up the router to receive packets from the TransportManager.
     */
    fun start() {
        transportManager.onPacketReceived { packet, peer ->
            scope.launch { handleIncomingPacket(packet, peer) }
        }

        transportManager.onPeerDiscovered { peer ->
            // When a peer comes online, deliver any queued messages
            scope.launch { deliverQueuedMessages(peer.deviceId) }
        }

        Log.i(TAG, "Mesh router started for device $myDeviceId")
    }

    fun stop() {
        scope.cancel()
    }

    // ── Sending Messages ─────────────────────────────────────────────

    /**
     * Send a message to a destination device (may be multi-hop).
     * This is the main entry point for the application layer.
     */
    suspend fun sendMessage(packet: MeshPacket): Boolean {
        // Mark as seen so we don't process our own packet if it gets echoed back
        dedupCache.isDuplicate(packet.packetId)

        val receiverId = packet.receiverId

        // Is receiver a direct neighbor?
        val directPeer = transportManager.getPeer(receiverId)
        if (directPeer != null && !directPeer.isStale()) {
            Log.d(TAG, "Direct send to ${directPeer.shortId}")
            val success = transportManager.send(receiverId, packet)
            if (success) {
                routeTable.recordSuccess(receiverId, receiverId)
            }
            return success
        }

        // Do we have a known route?
        val route = routeTable.getBestRoute(receiverId)
        if (route != null) {
            Log.d(TAG, "Routing to $receiverId via next-hop ${route.nextHopId} (${route.hopCount} hops)")
            val success = transportManager.send(route.nextHopId, packet)
            if (success) {
                routeTable.recordSuccess(receiverId, route.nextHopId)
            } else {
                routeTable.recordFailure(receiverId, route.nextHopId)
                // Fall through to flooding
            }
            if (success) return true
        }

        // Flood to all peers (unknown route or route failed)
        if (packet.receiverId != MeshPacket.FLOOD_ADDRESS) {
            Log.d(TAG, "No route to $receiverId — flooding")
        }
        val sentTo = transportManager.broadcast(packet, setOf(myDeviceId))
        return sentTo > 0
    }

    // ── Incoming Packet Processing ───────────────────────────────────

    /**
     * Process an incoming packet from any transport.
     *
     * This is the core routing logic matching the architecture spec:
     * 1. Dedup check
     * 2. Is it for us? → deliver
     * 3. TTL expired? → drop
     * 4. Forward (relay)
     */
    private suspend fun handleIncomingPacket(packet: MeshPacket, fromPeer: PeerInfo) {
        // Step 1: Deduplication
        if (dedupCache.isDuplicate(packet.packetId)) {
            Log.v(TAG, "Dropping duplicate: ${packet.packetId.take(8)}")
            return
        }

        // Learn routes from this packet
        routeTable.learnFromPacket(
            senderId = packet.senderId,
            hopPath = packet.hopPath,
            receivedFrom = fromPeer.deviceId,
            transport = packet.transport
        )

        // Handle by type
        when (packet.type) {
            MeshPacket.PacketType.HANDSHAKE -> {
                // Handshake packets are always delivered locally (even if not final dest)
                // because we might be the handshake target
                onLocalDelivery?.invoke(packet)
            }

            MeshPacket.PacketType.ACK, MeshPacket.PacketType.READ -> {
                handleAck(packet, fromPeer)
            }

            else -> {
                // Step 2: Is this packet for us?
                if (packet.receiverId == myDeviceId) {
                    Log.i(TAG, "📩 Message for us from ${packet.senderId} (${packet.hopCount} hops)")
                    onLocalDelivery?.invoke(packet)
                    // Send ACK back
                    sendAck(packet)
                    return
                }

                // Step 3: TTL check
                if (packet.isExpired()) {
                    Log.d(TAG, "Dropping expired packet: ${packet.packetId.take(8)} (TTL=0)")
                    return
                }

                // Step 4: Loop detection
                if (packet.hasVisited(myDeviceId)) {
                    Log.v(TAG, "Dropping looped packet: ${packet.packetId.take(8)}")
                    return
                }

                // Step 5: Forward (relay)
                relay(packet, fromPeer)
            }
        }
    }

    /**
     * Relay/forward a packet that's not destined for us.
     */
    private suspend fun relay(packet: MeshPacket, fromPeer: PeerInfo) {
        val forwarded = packet.forwarded(myDeviceId, fromPeer.activeTransport ?: TransportType.BLE)
        relayedCount++

        val receiverId = forwarded.receiverId

        // Try known route first
        val route = routeTable.getBestRoute(receiverId)
        if (route != null) {
            Log.d(TAG, "🔄 Relaying ${packet.packetId.take(8)} → ${route.nextHopId} " +
                    "(route to $receiverId, ${route.hopCount} hops)")
            val success = transportManager.send(route.nextHopId, forwarded)
            if (success) {
                routeTable.recordSuccess(receiverId, route.nextHopId)
                return
            }
            routeTable.recordFailure(receiverId, route.nextHopId)
        }

        // No route or route failed — flood (but exclude sender)
        Log.d(TAG, "🔄 Flooding relay of ${packet.packetId.take(8)} (no route to $receiverId)")
        val excludeIds = setOf(myDeviceId, fromPeer.deviceId) + packet.hopPath.toSet()
        transportManager.broadcast(forwarded, excludeIds)

        // Also queue for offline delivery if the final destination is known but offline
        val destPeer = transportManager.getPeer(receiverId)
        if (destPeer == null || destPeer.isStale()) {
            offlineQueue.enqueue(receiverId, forwarded)
        }
    }

    // ── ACK Handling ─────────────────────────────────────────────────

    private suspend fun sendAck(originalPacket: MeshPacket) {
        if (originalPacket.msgId.isEmpty()) return

        val ack = MeshPacket(
            senderId = myDeviceId,
            receiverId = originalPacket.senderId,
            type = MeshPacket.PacketType.ACK,
            payload = originalPacket.msgId,
            msgId = originalPacket.msgId
        )

        sendMessage(ack)
    }

    private suspend fun handleAck(ack: MeshPacket, fromPeer: PeerInfo) {
        if (ack.receiverId == myDeviceId) {
            // ACK is for us — update message status
            val status = if (ack.type == MeshPacket.PacketType.ACK) "delivered" else "read"
            Log.i(TAG, "✓ ${status.uppercase()} confirmation for msg ${ack.msgId}")
            onStatusUpdate?.invoke(ack.msgId, status)
        } else {
            // Forward ACK toward originator
            relay(ack, fromPeer)
        }
    }

    // ── Offline Queue Delivery ───────────────────────────────────────

    private suspend fun deliverQueuedMessages(peerId: String) {
        val queued = offlineQueue.dequeueAll(peerId)
        if (queued.isEmpty()) return

        Log.i(TAG, "Delivering ${queued.size} queued messages to $peerId")
        queued.forEach { packet ->
            transportManager.send(peerId, packet)
        }
    }

    // ── Callbacks ────────────────────────────────────────────────────

    fun onLocalDelivery(callback: (MeshPacket) -> Unit) {
        onLocalDelivery = callback
    }

    fun onStatusUpdate(callback: (String, String) -> Unit) {
        onStatusUpdate = callback
    }

    // ── Statistics ───────────────────────────────────────────────────

    fun stats(): Map<String, Any> = mapOf(
        "device_id" to myDeviceId,
        "peers_online" to transportManager.onlinePeerCount(),
        "routes_known" to routeTable.size,
        "packets_relayed" to relayedCount,
        "dedup_cache_size" to dedupCache.size,
        "offline_queue_size" to offlineQueue.totalSize()
    )
}
