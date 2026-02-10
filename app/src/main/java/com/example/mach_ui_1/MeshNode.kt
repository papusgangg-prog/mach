package com.example.mach_ui_1

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.mach_ui_1.ai.TransportDecisionLogger
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.crypto.CryptoEngine
import com.example.mach_ui_1.crypto.HandshakeProtocol
import com.example.mach_ui_1.crypto.SessionStore
import com.example.mach_ui_1.data.MachDatabase
import com.example.mach_ui_1.data.entity.MessageEntity
import com.example.mach_ui_1.data.entity.PeerEntity
import com.example.mach_ui_1.mesh.MeshRouter
import com.example.mach_ui_1.transport.TransportManager
import com.example.mach_ui_1.transport.ble.BleTransport
import com.example.mach_ui_1.transport.aware.AwareTransport
import com.example.mach_ui_1.transport.direct.DirectTransport
import kotlinx.coroutines.*
import java.io.File
import java.security.KeyPair
import java.util.UUID

/**
 * MeshNode — the top-level orchestrator for the MACH mesh network.
 *
 * Ties together all modules: crypto, transports, routing, persistence, and AI logging.
 * Each Android device runs one MeshNode instance.
 *
 * Usage:
 *     val node = MeshNode(context)
 *     node.initialize()
 *     node.start()
 *     node.sendMessage("peerDeviceId", "Hello from the mesh!")
 */
class MeshNode(private val context: Context) {

    companion object {
        private const val TAG = "MeshNode"
    }

    // ── Identity ─────────────────────────────────────────────────────
    lateinit var deviceId: String
        private set
    lateinit var identityKeyPair: KeyPair
        private set

    // ── Modules ──────────────────────────────────────────────────────
    val sessionStore = SessionStore()
    val handshakeProtocol = HandshakeProtocol(sessionStore)
    val transportManager = TransportManager()
    lateinit var meshRouter: MeshRouter
        private set
    lateinit var database: MachDatabase
        private set
    val decisionLogger by lazy {
        TransportDecisionLogger(File(context.filesDir, "atse_logs"))
    }

    // ── Transports ───────────────────────────────────────────────────
    private lateinit var bleTransport: BleTransport
    private var awareTransport: AwareTransport? = null
    private var directTransport: DirectTransport? = null

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** Callback for new messages arriving (for UI). */
    var onMessageReceived: ((String, String, String) -> Unit)? = null  // senderId, content, msgId

    /** Callback for peer discovery (for UI). */
    var onPeerDiscovered: ((PeerInfo) -> Unit)? = null

    /** Callback for delivery status updates (for UI). */
    var onStatusUpdate: ((String, String) -> Unit)? = null  // msgId, status

    // ── Initialization ───────────────────────────────────────────────

    /**
     * Initialize the mesh node: generate identity, set up transports, database.
     * Call this once before start().
     */
    fun initialize() {
        // 1. Identity
        identityKeyPair = CryptoEngine.getOrCreateIdentityKeyPair()
        deviceId = CryptoEngine.deriveDeviceId(identityKeyPair.public)
        Log.i(TAG, "🆔 Device ID: ${deviceId.take(12)}...")

        // 2. Database
        database = MachDatabase.getInstance(context)

        // 3. Transports
        bleTransport = BleTransport(context).apply {
            myDeviceId = this@MeshNode.deviceId
            myCapabilities = buildCapabilityFlags()
        }
        transportManager.registerTransport(bleTransport)

        // Wi-Fi Aware (if supported)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.packageManager.hasSystemFeature("android.hardware.wifi.aware")
        ) {
            awareTransport = AwareTransport(context)
            transportManager.registerTransport(awareTransport!!)
            Log.i(TAG, "✓ Wi-Fi Aware available")
        } else {
            Log.i(TAG, "✗ Wi-Fi Aware not available")
        }

        // Wi-Fi Direct (if supported)
        if (context.packageManager.hasSystemFeature("android.hardware.wifi.direct")) {
            directTransport = DirectTransport(context)
            transportManager.registerTransport(directTransport!!)
            Log.i(TAG, "✓ Wi-Fi Direct available")
        } else {
            Log.i(TAG, "✗ Wi-Fi Direct not available")
        }

        // 4. Mesh Router
        meshRouter = MeshRouter(deviceId, transportManager)

        // 5. Wire up incoming message handling
        meshRouter.onLocalDelivery { packet ->
            scope.launch { handleLocalDelivery(packet) }
        }
        meshRouter.onStatusUpdate { msgId, status ->
            scope.launch {
                database.messageDao().updateStatus(msgId, status)
                onStatusUpdate?.invoke(msgId, status)
            }
        }

        // 6. Wire up peer discovery for UI
        transportManager.onPeerDiscovered { peer ->
            scope.launch {
                persistPeer(peer)
                onPeerDiscovered?.invoke(peer)
            }
        }

        Log.i(TAG, "✅ MeshNode initialized")
    }

    // ── Lifecycle ────────────────────────────────────────────────────

    /** Start all transports and begin discovery. */
    fun start() {
        transportManager.startAll()
        meshRouter.start()
        Log.i(TAG, "🚀 MeshNode started — listening on all transports")
    }

    /** Stop all transports. */
    fun stop() {
        meshRouter.stop()
        transportManager.stopAll()
        decisionLogger.flushToDisk()
        Log.i(TAG, "⏹ MeshNode stopped")
    }

    // ── Sending Messages ─────────────────────────────────────────────

    /**
     * Send an encrypted message to a peer.
     *
     * @param receiverId Peer's device ID.
     * @param plaintext The message text.
     * @return The message ID for tracking delivery status.
     */
    suspend fun sendMessage(receiverId: String, plaintext: String): String {
        val msgId = UUID.randomUUID().toString()

        // Check if we have an encrypted session
        val sessionKey = sessionStore.getSessionKey(receiverId)
        val payload: String
        val needsHandshake: Boolean

        if (sessionKey != null) {
            // Encrypt the message
            payload = CryptoEngine.encryptToBase64(plaintext, sessionKey, deviceId, receiverId)
            needsHandshake = false
        } else {
            // No session — initiate handshake first, then send
            Log.d(TAG, "No session with $receiverId — initiating handshake")
            val introPacket = handshakeProtocol.createIntro(deviceId, receiverId, identityKeyPair)
            meshRouter.sendMessage(introPacket)
            // For now, send plaintext (session will be established asynchronously)
            // In production, queue the message and send after handshake completes
            payload = plaintext
            needsHandshake = true
        }

        // Create mesh packet
        val packet = MeshPacket(
            senderId = deviceId,
            receiverId = receiverId,
            type = MeshPacket.PacketType.DATA,
            payload = payload,
            msgId = msgId,
            signature = CryptoEngine.signBase64(payload.toByteArray(), identityKeyPair.private)
        )

        // Persist to database
        database.messageDao().insert(
            MessageEntity(
                msgId = msgId,
                senderId = deviceId,
                receiverId = receiverId,
                content = plaintext,
                status = "PENDING",
                isOutgoing = true
            )
        )

        // Send via mesh router
        val sent = meshRouter.sendMessage(packet)
        database.messageDao().updateStatus(msgId, if (sent) "SENT" else "FAILED")

        return msgId
    }

    // ── Incoming Message Handling ─────────────────────────────────────

    private suspend fun handleLocalDelivery(packet: MeshPacket) {
        when (packet.type) {
            MeshPacket.PacketType.HANDSHAKE -> {
                handleHandshake(packet)
            }
            MeshPacket.PacketType.DATA -> {
                handleDataMessage(packet)
            }
            else -> {
                Log.d(TAG, "Received ${packet.type} packet from ${packet.senderId}")
            }
        }
    }

    private suspend fun handleHandshake(packet: MeshPacket) {
        val payload = org.json.JSONObject(packet.payload)
        val handshakeType = payload.getString("handshake_type")

        when (handshakeType) {
            "intro" -> {
                val response = handshakeProtocol.processIntro(packet, deviceId, identityKeyPair)
                if (response != null) {
                    meshRouter.sendMessage(response)
                    Log.i(TAG, "🤝 Handshake completed (responder) with ${packet.senderId.take(8)}")
                }
            }
            "intro-resp" -> {
                val success = handshakeProtocol.processIntroResponse(packet)
                if (success) {
                    Log.i(TAG, "🤝 Handshake completed (initiator) with ${packet.senderId.take(8)}")
                    database.peerDao().updateSessionStatus(packet.senderId, true)
                }
            }
        }
    }

    private suspend fun handleDataMessage(packet: MeshPacket) {
        val sessionKey = sessionStore.getSessionKey(packet.senderId)
        val content: String

        if (sessionKey != null) {
            // Decrypt
            content = try {
                CryptoEngine.decryptFromBase64(packet.payload, sessionKey, packet.senderId, deviceId)
            } catch (e: Exception) {
                Log.e(TAG, "Decryption failed from ${packet.senderId}: ${e.message}")
                packet.payload // fallback to raw payload
            }
        } else {
            // No session — plaintext or unreadable
            content = packet.payload
        }

        // Persist
        database.messageDao().insert(
            MessageEntity(
                msgId = packet.msgId.ifEmpty { UUID.randomUUID().toString() },
                senderId = packet.senderId,
                receiverId = deviceId,
                content = content,
                status = "DELIVERED",
                hopCount = packet.hopCount,
                isOutgoing = false
            )
        )
        database.peerDao().incrementMessageCount(packet.senderId)

        Log.i(TAG, "📨 Message from ${packet.senderId.take(8)}: ${content.take(50)}")
        onMessageReceived?.invoke(packet.senderId, content, packet.msgId)
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private fun buildCapabilityFlags(): Byte {
        var flags: Byte = 0
        if (awareTransport != null) flags = (flags.toInt() or BleTransport.FLAG_WIFI_AWARE.toInt()).toByte()
        if (directTransport != null) flags = (flags.toInt() or BleTransport.FLAG_WIFI_DIRECT.toInt()).toByte()
        flags = (flags.toInt() or BleTransport.FLAG_RELAY_WILLING.toInt()).toByte()
        return flags
    }

    private suspend fun persistPeer(peer: PeerInfo) {
        database.peerDao().upsert(
            PeerEntity(
                deviceId = peer.deviceId,
                displayName = peer.displayName,
                publicKey = peer.publicKey,
                capabilities = peer.capabilities.joinToString(",") { it.name },
                hasSession = peer.hasSession,
                lastSeenMs = peer.lastSeenMs
            )
        )
    }

    /** Get network stats for display. */
    fun getStats(): Map<String, Any> = meshRouter.stats() + mapOf(
        "transports" to transportManager.transportStatus(),
        "sessions" to sessionStore.sessionCount,
        "atse_decisions" to decisionLogger.totalDecisions()
    )
}
