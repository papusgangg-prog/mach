package com.example.mach_ui_1.transport.direct

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.*
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType
import com.example.mach_ui_1.transport.LinkMetrics
import com.example.mach_ui_1.transport.Transport
import java.io.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Wi-Fi Direct Transport — P2P group-based data channel.
 *
 * Fallback when Wi-Fi Aware is not available. Uses Android Wi-Fi P2P API:
 * - Discover peers via Wi-Fi Direct
 * - Form P2P group (one device becomes Group Owner)
 * - Exchange MeshPackets over TCP sockets
 * - Group Owner can act as local hub/relay between clients
 */
class DirectTransport(private val context: Context) : Transport {

    companion object {
        private const val TAG = "DirectTransport"
        private const val TCP_PORT = 9200
    }

    override val type = TransportType.WIFI_DIRECT
    override val maxPayloadBytes = 1_048_576 // 1 MB

    override val isAvailable: Boolean
        get() = context.packageManager.hasSystemFeature("android.hardware.wifi.direct")

    override var isActive: Boolean = false
        private set

    private var wifiP2pManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null

    private val connections = ConcurrentHashMap<String, Socket>()
    private val peers = ConcurrentHashMap<String, PeerInfo>()

    private var packetCallback: ((MeshPacket, PeerInfo) -> Unit)? = null
    private var peerCallback: ((PeerInfo) -> Unit)? = null
    private var peerLostCallback: ((String) -> Unit)? = null

    private var isGroupOwner = false
    private var groupOwnerAddress: String? = null
    private var serverSocket: ServerSocket? = null

    // ── Transport Interface ──────────────────────────────────────────

    override fun start() {
        wifiP2pManager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        channel = wifiP2pManager?.initialize(context, context.mainLooper, null)

        registerReceiver()
        discoverPeers()
        isActive = true
        Log.i(TAG, "Wi-Fi Direct transport started")
    }

    override fun stop() {
        unregisterReceiver()
        connections.values.forEach { it.close() }
        connections.clear()
        serverSocket?.close()

        try {
            if (hasPermissions()) {
                wifiP2pManager?.removeGroup(channel, null)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Remove group error", e)
        }

        isActive = false
        Log.i(TAG, "Wi-Fi Direct transport stopped")
    }

    override suspend fun send(peer: PeerInfo, packet: MeshPacket): Boolean {
        val socket = connections[peer.deviceId] ?: return false
        return try {
            writePacket(socket, packet)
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
                    writePacket(socket, packet)
                    sent++
                } catch (e: Exception) {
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
            transport = TransportType.WIFI_DIRECT,
            rssi = -50,
            throughputBps = 100_000_000, // ~100 Mbps
            latencyMs = 30,
            isUsable = true
        )
    }

    override fun getConnectedPeers(): List<PeerInfo> = peers.values.toList()

    // ── Peer Discovery ───────────────────────────────────────────────

    private fun discoverPeers() {
        if (!hasPermissions()) return

        try {
            wifiP2pManager?.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "Peer discovery initiated")
                }

                override fun onFailure(reason: Int) {
                    Log.e(TAG, "Peer discovery failed: $reason")
                }
            })
        } catch (e: SecurityException) {
            Log.e(TAG, "Discover peers permission denied", e)
        }
    }

    // ── Connection ───────────────────────────────────────────────────

    /**
     * Initiate a Wi-Fi Direct connection to a peer.
     */
    fun connectToPeer(deviceAddress: String) {
        if (!hasPermissions()) return

        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
        }

        try {
            wifiP2pManager?.connect(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "Wi-Fi Direct connection initiated to $deviceAddress")
                }

                override fun onFailure(reason: Int) {
                    Log.e(TAG, "Wi-Fi Direct connection failed: $reason")
                }
            })
        } catch (e: SecurityException) {
            Log.e(TAG, "Connect permission denied", e)
        }
    }

    private fun onConnectionEstablished(info: WifiP2pInfo) {
        isGroupOwner = info.isGroupOwner
        groupOwnerAddress = info.groupOwnerAddress?.hostAddress

        if (isGroupOwner) {
            // Start TCP server — clients will connect to us
            startTcpServer()
            Log.i(TAG, "I am Group Owner — TCP server starting")
        } else {
            // Connect to Group Owner's TCP server
            val goAddr = groupOwnerAddress ?: return
            Thread {
                try {
                    val socket = Socket()
                    socket.connect(InetSocketAddress(goAddr, TCP_PORT), 5000)
                    val peerId = "direct_${goAddr}"
                    connections[peerId] = socket
                    val peer = PeerInfo(
                        deviceId = peerId,
                        capabilities = setOf(TransportType.WIFI_DIRECT),
                        isOnline = true
                    )
                    peers[peerId] = peer
                    peerCallback?.invoke(peer)
                    startReadLoop(socket, peerId)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to connect to GO: ${e.message}")
                }
            }.start()
        }
    }

    // ── TCP Server / Client ──────────────────────────────────────────

    private fun startTcpServer() {
        Thread {
            try {
                serverSocket = ServerSocket(TCP_PORT)
                Log.i(TAG, "Wi-Fi Direct TCP server on port $TCP_PORT")
                while (isActive) {
                    val client = serverSocket?.accept() ?: break
                    val peerId = "direct_${client.remoteSocketAddress}"
                    connections[peerId] = client
                    val peer = PeerInfo(
                        deviceId = peerId,
                        capabilities = setOf(TransportType.WIFI_DIRECT),
                        isOnline = true
                    )
                    peers[peerId] = peer
                    peerCallback?.invoke(peer)
                    Thread { startReadLoop(client, peerId) }.start()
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
                val packet = readPacket(input) ?: break
                val peer = peers[peerId] ?: PeerInfo(deviceId = peerId)
                packetCallback?.invoke(packet, peer)
            }
        } catch (e: Exception) {
            Log.d(TAG, "Read loop ended for $peerId: ${e.message}")
        } finally {
            connections.remove(peerId)
        }
    }

    // ── Wire Protocol ────────────────────────────────────────────────

    private fun writePacket(socket: Socket, packet: MeshPacket) {
        val output = socket.getOutputStream()
        output.write(packet.toWireBytes())
        output.flush()
    }

    private fun readPacket(input: InputStream): MeshPacket? {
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

    // ── Broadcast Receiver ───────────────────────────────────────────

    private fun registerReceiver() {
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        if (!hasPermissions()) return
                        try {
                            wifiP2pManager?.requestPeers(channel) { peerList ->
                                handlePeerList(peerList)
                            }
                        } catch (e: SecurityException) {
                            Log.e(TAG, "Request peers denied", e)
                        }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                        }
                        if (info?.groupFormed == true) {
                            onConnectionEstablished(info)
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }

        context.registerReceiver(receiver, filter)
    }

    private fun unregisterReceiver() {
        receiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (e: Exception) {
                Log.e(TAG, "Unregister receiver error", e)
            }
        }
    }

    private fun handlePeerList(peerList: WifiP2pDeviceList) {
        peerList.deviceList.forEach { device ->
            val peerId = "direct_${device.deviceAddress}"
            val peer = PeerInfo(
                deviceId = peerId,
                displayName = device.deviceName,
                capabilities = setOf(TransportType.WIFI_DIRECT),
                isOnline = device.status == WifiP2pDevice.AVAILABLE
            )
            val isNew = !peers.containsKey(peerId)
            peers[peerId] = peer
            if (isNew) {
                peerCallback?.invoke(peer)
                Log.i(TAG, "Discovered Wi-Fi Direct peer: ${device.deviceName} (${device.deviceAddress})")
            }
        }
    }

    // ── Permissions ──────────────────────────────────────────────────

    private fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ActivityCompat.checkSelfPermission(
                context, Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
        }
        return ActivityCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }
}
