package com.example.mach_ui_1.transport.aware

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.*
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType
import com.example.mach_ui_1.transport.LinkMetrics
import com.example.mach_ui_1.transport.Transport
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Wi-Fi Aware Transport — high-throughput, low-latency data channel.
 *
 * Uses Android Wi-Fi Aware (Neighbor Awareness Networking) API:
 * - Publish a "mach-mesh" service
 * - Subscribe to discover peers
 * - Create network connections for TCP data transfer
 * - Exchange MeshPackets over TCP sockets (4-byte length + JSON)
 *
 * Requires Android 8.0+ (API 26) and hardware support.
 */
@RequiresApi(Build.VERSION_CODES.O)
class AwareTransport(private val context: Context) : Transport {

    companion object {
        private const val TAG = "AwareTransport"
        private const val SERVICE_NAME = "mach-mesh"
        private const val TCP_PORT = 9100
    }

    override val type = TransportType.WIFI_AWARE
    override val maxPayloadBytes = 1_048_576 // 1 MB

    override val isAvailable: Boolean
        get() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            return context.packageManager.hasSystemFeature("android.hardware.wifi.aware")
        }

    override var isActive: Boolean = false
        private set

    private var wifiAwareSession: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    private var subscribeSession: SubscribeDiscoverySession? = null

    /** Peer ID → active TCP socket. */
    private val connections = ConcurrentHashMap<String, Socket>()

    /** Peer ID → PeerInfo. */
    private val peers = ConcurrentHashMap<String, PeerInfo>()

    /** Peer ID → PeerHandle. */
    private val peerHandles = ConcurrentHashMap<String, PeerHandle>()

    private var packetCallback: ((MeshPacket, PeerInfo) -> Unit)? = null
    private var peerCallback: ((PeerInfo) -> Unit)? = null
    private var peerLostCallback: ((String) -> Unit)? = null

    private var serverSocket: ServerSocket? = null

    // ── Transport Interface ──────────────────────────────────────────

    override fun start() {
        if (!isAvailable) {
            Log.w(TAG, "Wi-Fi Aware not available on this device")
            return
        }

        val wifiAwareManager = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        if (wifiAwareManager == null) {
            Log.e(TAG, "WifiAwareManager is null")
            return
        }

        wifiAwareManager.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                wifiAwareSession = session
                startPublish(session)
                startSubscribe(session)
                startTcpServer()
                isActive = true
                Log.i(TAG, "Wi-Fi Aware attached and active")
            }

            override fun onAttachFailed() {
                Log.e(TAG, "Wi-Fi Aware attach failed")
                isActive = false
            }
        }, null)
    }

    override fun stop() {
        publishSession?.close()
        subscribeSession?.close()
        wifiAwareSession?.close()
        connections.values.forEach { it.close() }
        connections.clear()
        serverSocket?.close()
        isActive = false
        Log.i(TAG, "Wi-Fi Aware stopped")
    }

    override suspend fun send(peer: PeerInfo, packet: MeshPacket): Boolean {
        val socket = connections[peer.deviceId] ?: run {
            // Try to establish connection
            val established = connectToPeer(peer.deviceId)
            if (!established) return false
            connections[peer.deviceId] ?: return false
        }

        return try {
            writePacketToSocket(socket, packet)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Send to ${peer.shortId} failed: ${e.message}")
            connections.remove(peer.deviceId)
            false
        }
    }

    override suspend fun broadcast(packet: MeshPacket, excludePeerIds: Set<String>): Int {
        var sent = 0
        connections.forEach { (peerId, socket) ->
            if (peerId !in excludePeerIds) {
                try {
                    writePacketToSocket(socket, packet)
                    sent++
                } catch (e: Exception) {
                    Log.e(TAG, "Broadcast to $peerId failed: ${e.message}")
                    connections.remove(peerId)
                }
            }
        }
        return sent
    }

    override fun onPacketReceived(callback: (MeshPacket, PeerInfo) -> Unit) {
        packetCallback = callback
    }

    override fun onPeerDiscovered(callback: (PeerInfo) -> Unit) {
        peerCallback = callback
    }

    override fun onPeerLost(callback: (String) -> Unit) {
        peerLostCallback = callback
    }

    override fun getMetrics(peerId: String): LinkMetrics? {
        if (!connections.containsKey(peerId)) return null
        return LinkMetrics(
            transport = TransportType.WIFI_AWARE,
            rssi = -40,
            throughputBps = 250_000_000, // ~250 Mbps
            latencyMs = 10,
            isUsable = true
        )
    }

    override fun getConnectedPeers(): List<PeerInfo> = peers.values.toList()

    // ── Publish / Subscribe ──────────────────────────────────────────

    private fun startPublish(session: WifiAwareSession) {
        val config = PublishConfig.Builder()
            .setServiceName(SERVICE_NAME)
            .setPublishType(PublishConfig.PUBLISH_TYPE_UNSOLICITED)
            .build()

        session.publish(config, object : DiscoverySessionCallback() {
            override fun onPublishStarted(session: PublishDiscoverySession) {
                publishSession = session
                Log.d(TAG, "Publishing '$SERVICE_NAME'")
            }

            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                handleDiscoveryMessage(peerHandle, message)
            }
        }, null)
    }

    private fun startSubscribe(session: WifiAwareSession) {
        val config = SubscribeConfig.Builder()
            .setServiceName(SERVICE_NAME)
            .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_PASSIVE)
            .build()

        session.subscribe(config, object : DiscoverySessionCallback() {
            override fun onServiceDiscovered(
                peerHandle: PeerHandle,
                serviceSpecificInfo: ByteArray?,
                matchFilter: MutableList<ByteArray>?
            ) {
                val peerId = "aware_${peerHandle.hashCode()}"
                peerHandles[peerId] = peerHandle

                val peer = PeerInfo(
                    deviceId = peerId,
                    capabilities = setOf(TransportType.WIFI_AWARE, TransportType.BLE),
                    isOnline = true
                )
                peers[peerId] = peer
                peerCallback?.invoke(peer)

                Log.i(TAG, "Discovered Wi-Fi Aware peer: $peerId")

                // Request network connection
                requestNetwork(peerHandle, peerId)
            }

            override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                val peerId = "aware_${peerHandle.hashCode()}"
                peers.remove(peerId)
                connections.remove(peerId)?.close()
                peerLostCallback?.invoke(peerId)
                Log.i(TAG, "Wi-Fi Aware peer lost: $peerId")
            }

            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                handleDiscoveryMessage(peerHandle, message)
            }
        }, null)
    }

    // ── Network / TCP ────────────────────────────────────────────────

    private fun requestNetwork(peerHandle: PeerHandle, peerId: String) {
        val session = publishSession ?: subscribeSession ?: return

        val networkSpecifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiAwareNetworkSpecifier.Builder(session, peerHandle)
                .setPskPassphrase("mach-mesh-secure")
                .build()
        } else {
            return
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .setNetworkSpecifier(networkSpecifier)
            .build()

        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        connectivityManager.requestNetwork(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                Log.i(TAG, "Wi-Fi Aware network available for $peerId")
                // Connect TCP socket over this network
                Thread {
                    try {
                        val socket = network.socketFactory.createSocket("192.168.49.1", TCP_PORT)
                        connections[peerId] = socket
                        startReadLoop(socket, peerId)
                    } catch (e: Exception) {
                        Log.e(TAG, "TCP connect to $peerId failed: ${e.message}")
                    }
                }.start()
            }

            override fun onLost(network: android.net.Network) {
                connections.remove(peerId)?.close()
                peerLostCallback?.invoke(peerId)
            }
        })
    }

    private fun startTcpServer() {
        Thread {
            try {
                serverSocket = ServerSocket(TCP_PORT)
                Log.i(TAG, "TCP server listening on port $TCP_PORT")
                while (isActive) {
                    val clientSocket = serverSocket?.accept() ?: break
                    val peerId = "aware_${clientSocket.remoteSocketAddress.hashCode()}"
                    connections[peerId] = clientSocket
                    Thread { startReadLoop(clientSocket, peerId) }.start()
                }
            } catch (e: Exception) {
                if (isActive) Log.e(TAG, "TCP server error: ${e.message}")
            }
        }.start()
    }

    private fun startReadLoop(socket: Socket, peerId: String) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            while (!socket.isClosed) {
                val packet = readPacketFromSocket(input) ?: break
                val peer = peers[peerId] ?: PeerInfo(deviceId = peerId)
                packetCallback?.invoke(packet, peer)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Read loop ended for $peerId: ${e.message}")
        } finally {
            connections.remove(peerId)
        }
    }

    // ── Wire Protocol (4-byte length + JSON) ─────────────────────────

    private fun writePacketToSocket(socket: Socket, packet: MeshPacket) {
        val output = socket.getOutputStream()
        val wireBytes = packet.toWireBytes()
        output.write(wireBytes)
        output.flush()
    }

    private fun readPacketFromSocket(input: InputStream): MeshPacket? {
        val lenBuf = ByteArray(4)
        if (input.read(lenBuf) != 4) return null

        val length = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                ((lenBuf[1].toInt() and 0xFF) shl 16) or
                ((lenBuf[2].toInt() and 0xFF) shl 8) or
                (lenBuf[3].toInt() and 0xFF)

        if (length <= 0 || length > MeshPacket.MAX_PACKET_SIZE) return null

        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n <= 0) return null
            read += n
        }

        return try {
            MeshPacket.fromJson(String(buf, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse packet: ${e.message}")
            null
        }
    }

    private fun handleDiscoveryMessage(peerHandle: PeerHandle, message: ByteArray) {
        try {
            val packet = MeshPacket.fromJson(String(message, Charsets.UTF_8))
            val peerId = "aware_${peerHandle.hashCode()}"
            val peer = peers[peerId] ?: PeerInfo(deviceId = peerId)
            packetCallback?.invoke(packet, peer)
        } catch (e: Exception) {
            Log.v(TAG, "Non-packet discovery message")
        }
    }

    private fun connectToPeer(peerId: String): Boolean {
        val handle = peerHandles[peerId] ?: return false
        requestNetwork(handle, peerId)
        // Connection is async — return false for now; will be connected via callback
        return false
    }
}
