package com.example.mach_ui_1.transport.ble

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.app.ActivityCompat
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType
import com.example.mach_ui_1.transport.LinkMetrics
import com.example.mach_ui_1.transport.Transport
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * BLE Transport — handles both discovery beaconing and short message transfer.
 *
 * Responsibilities:
 * - Advertise MACH beacons (device ID, capabilities, battery)
 * - Scan for other MACH devices
 * - Send short encrypted packets via manufacturer data (≤ 200 bytes)
 * - Provide peer discovery to the TransportManager
 *
 * Manufacturer data format (ID 0xFFFF):
 * [1B version][6B deviceId][1B flags][1B battery][remaining: packet data]
 */
class BleTransport(private val context: Context) : Transport {

    companion object {
        private const val TAG = "BleTransport"
        private const val MANUFACTURER_ID = 0xFFFF
        private const val PROTOCOL_VERSION: Byte = 0x01
        private const val DEVICE_ID_BYTES = 6

        // Capability flags
        const val FLAG_WIFI_AWARE: Byte = 0x01
        const val FLAG_WIFI_DIRECT: Byte = 0x02
        const val FLAG_RELAY_WILLING: Byte = 0x04

        val SERVICE_UUID: ParcelUuid = ParcelUuid(
            UUID.fromString("0000FFFF-0000-1000-8000-00805F9B34FB")
        )
    }

    override val type = TransportType.BLE
    override val maxPayloadBytes = 200

    override val isAvailable: Boolean
        get() {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            return btManager?.adapter?.isEnabled == true
        }

    override var isActive: Boolean = false
        private set

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private var packetCallback: ((MeshPacket, PeerInfo) -> Unit)? = null
    private var peerCallback: ((PeerInfo) -> Unit)? = null
    private var peerLostCallback: ((String) -> Unit)? = null

    /** Known peers with RSSI and last-seen time. */
    private val peers = ConcurrentHashMap<String, PeerInfo>()

    /** Our device ID (first 6 bytes hex) for beacons. */
    var myDeviceId: String = ""
    var myCapabilities: Byte = 0
    var myBatteryLevel: Int = 100

    // ── Transport Interface ──────────────────────────────────────────

    override fun start() {
        if (!hasPermissions()) {
            Log.w(TAG, "Missing BLE permissions")
            return
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter ?: return

        advertiser = adapter.bluetoothLeAdvertiser
        scanner = adapter.bluetoothLeScanner

        startBeaconing()
        startScanning()
        isActive = true
        Log.i(TAG, "BLE transport started")
    }

    override fun stop() {
        stopBeaconing()
        stopScanning()
        isActive = false
        Log.i(TAG, "BLE transport stopped")
    }

    override suspend fun send(peer: PeerInfo, packet: MeshPacket): Boolean {
        // For BLE, "send" means advertising the packet data
        // The intended recipient will pick it up during scanning
        val data = buildDataPayload(packet)
        if (data.size > maxPayloadBytes) {
            Log.w(TAG, "Packet too large for BLE: ${data.size} bytes")
            return false
        }
        advertiseData(data)
        return true
    }

    override suspend fun broadcast(packet: MeshPacket, excludePeerIds: Set<String>): Int {
        val data = buildDataPayload(packet)
        if (data.size > maxPayloadBytes) {
            Log.w(TAG, "Packet too large for BLE broadcast: ${data.size} bytes")
            return 0
        }
        advertiseData(data)
        // BLE broadcast reaches all scanners within range
        return peers.size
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
        val peer = peers[peerId] ?: return null
        return LinkMetrics(
            transport = TransportType.BLE,
            rssi = peer.rssi,
            throughputBps = 15_000, // ~15 KB/s typical BLE
            latencyMs = 150,
            isUsable = !peer.isStale()
        )
    }

    override fun getConnectedPeers(): List<PeerInfo> = peers.values.toList()

    // ── Beaconing (Advertise) ────────────────────────────────────────

    private fun startBeaconing() {
        if (!hasPermissions()) return

        val beacon = buildBeaconPayload()
        val data = AdvertiseData.Builder()
            .addManufacturerData(MANUFACTURER_ID, beacon)
            .build()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        try {
            advertiser?.startAdvertising(settings, data, advertiseCallback)
            Log.d(TAG, "Beaconing started")
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE advertise permission denied", e)
        }
    }

    private fun stopBeaconing() {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE stop advertise error", e)
        }
    }

    private fun advertiseData(data: ByteArray) {
        if (!hasPermissions()) return

        val advData = AdvertiseData.Builder()
            .addManufacturerData(MANUFACTURER_ID, data)
            .build()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(5000) // 5 second advertisement burst
            .build()

        try {
            advertiser?.startAdvertising(settings, advData, dataAdvertiseCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE advertise data error", e)
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.d(TAG, "Beacon advertising started")
        }
        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "Beacon advertising failed: $errorCode")
        }
    }

    private val dataAdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.d(TAG, "Data advertisement sent")
        }
    }

    // ── Scanning ─────────────────────────────────────────────────────

    private fun startScanning() {
        if (!hasPermissions()) return

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner?.startScan(null, settings, scanCallback)
            Log.d(TAG, "BLE scanning started")
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE scan permission denied", e)
        }
    }

    private fun stopScanning() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: SecurityException) {
            Log.e(TAG, "BLE stop scan error", e)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getManufacturerSpecificData(MANUFACTURER_ID) ?: return
            if (data.isEmpty()) return

            val version = data[0]
            if (version != PROTOCOL_VERSION) return // Not a MACH packet

            if (data.size >= 9) {
                // Parse beacon
                val peerIdBytes = data.sliceArray(1..6)
                val peerShortId = peerIdBytes.joinToString("") { "%02x".format(it) }
                val flags = data[7]
                val battery = data[8].toInt() and 0xFF

                val capabilities = mutableSetOf(TransportType.BLE)
                if (flags.toInt() and FLAG_WIFI_AWARE.toInt() != 0) capabilities.add(TransportType.WIFI_AWARE)
                if (flags.toInt() and FLAG_WIFI_DIRECT.toInt() != 0) capabilities.add(TransportType.WIFI_DIRECT)

                val rssi = result.rssi
                val distance = PeerInfo.estimateDistance(rssi)

                val peer = PeerInfo(
                    deviceId = peerShortId,
                    shortId = peerShortId,
                    capabilities = capabilities,
                    rssi = rssi,
                    estimatedDistanceMeters = distance,
                    batteryLevel = battery,
                    isOnline = true,
                    lastSeenMs = System.currentTimeMillis()
                )

                val isNew = !peers.containsKey(peerShortId)
                peers[peerShortId] = peer

                if (isNew) {
                    Log.i(TAG, "Discovered peer: $peerShortId (${distance}m, RSSI=$rssi)")
                    peerCallback?.invoke(peer)
                }

                // Check if there's packet data after the beacon header
                if (data.size > 9) {
                    val packetData = data.sliceArray(9 until data.size)
                    try {
                        val packetJson = String(packetData, Charset.forName("UTF-8"))
                        val packet = MeshPacket.fromJson(packetJson)
                        packetCallback?.invoke(packet, peer)
                    } catch (e: Exception) {
                        // Not a valid packet — might be a short message
                        Log.v(TAG, "Non-packet BLE data from $peerShortId")
                    }
                }
            }
        }
    }

    // ── Payload Building ─────────────────────────────────────────────

    /**
     * Build a beacon payload (discovery advertisement).
     * [1B version][6B deviceId][1B flags][1B battery]
     */
    private fun buildBeaconPayload(): ByteArray {
        val buf = ByteBuffer.allocate(9)
        buf.put(PROTOCOL_VERSION)

        // Device ID — first 6 bytes of the hex string decoded
        val idBytes = myDeviceId.take(12).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val padded = ByteArray(DEVICE_ID_BYTES)
        idBytes.copyInto(padded, 0, 0, minOf(idBytes.size, DEVICE_ID_BYTES))
        buf.put(padded)

        buf.put(myCapabilities)
        buf.put(myBatteryLevel.coerceIn(0, 100).toByte())

        return buf.array()
    }

    /**
     * Build a data payload (beacon header + packet JSON).
     */
    private fun buildDataPayload(packet: MeshPacket): ByteArray {
        val header = buildBeaconPayload()
        val packetBytes = packet.toJson().toByteArray(Charset.forName("UTF-8"))
        return header + packetBytes
    }

    // ── Permissions ──────────────────────────────────────────────────

    private fun hasPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ActivityCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED &&
                    ActivityCompat.checkSelfPermission(
                        context, Manifest.permission.BLUETOOTH_ADVERTISE
                    ) == PackageManager.PERMISSION_GRANTED
        }
        return ActivityCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }
}
