package com.example.mach_ui_1.transport

import android.util.Log
import com.example.mach_ui_1.core.MeshPacket
import com.example.mach_ui_1.core.PeerInfo
import com.example.mach_ui_1.core.TransportType

/**
 * Adaptive Transport Selection Engine (ATSE)
 *
 * Scores available transports and selects the optimal one for each
 * peer/message combination. Uses a weighted multi-factor scoring algorithm.
 *
 * Future: Replace rule-based scoring with an on-device ML model trained
 * on transport decision logs.
 */
class TransportScorer {

    companion object {
        private const val TAG = "ATSE"

        // Scoring weights (must sum to 1.0)
        private const val W_THROUGHPUT = 0.25f
        private const val W_LATENCY   = 0.20f
        private const val W_RANGE     = 0.15f
        private const val W_BATTERY   = 0.20f
        private const val W_AVAILABLE = 0.10f
        private const val W_SETUP     = 0.10f
    }

    /**
     * Score a transport for a given peer and message context.
     *
     * @param transport The transport to score.
     * @param peer Target peer info (capabilities, distance, etc.).
     * @param payloadSize Message payload size in bytes.
     * @param myBatteryLevel This device's battery level (0–100).
     * @param metrics Current link metrics (null if not measured yet).
     * @return Composite score 0–100, higher is better.
     */
    fun score(
        transport: Transport,
        peer: PeerInfo,
        payloadSize: Int,
        myBatteryLevel: Int,
        metrics: LinkMetrics?
    ): Float {
        // Availability check — hard zero if not available
        if (!transport.isAvailable) return 0f
        if (transport.type !in peer.capabilities) return 0f

        val throughputScore = scoreThroughput(transport.type, payloadSize)
        val latencyScore = scoreLatency(transport.type, metrics)
        val rangeScore = scoreRange(transport.type, peer)
        val batteryScore = scoreBattery(transport.type, myBatteryLevel)
        val availabilityScore = 1.0f  // Already checked above
        val setupScore = scoreSetupCost(transport.type)

        val composite = (W_THROUGHPUT * throughputScore +
                W_LATENCY * latencyScore +
                W_RANGE * rangeScore +
                W_BATTERY * batteryScore +
                W_AVAILABLE * availabilityScore +
                W_SETUP * setupScore) * 100f

        Log.d(TAG, "${transport.type}: score=${"%.1f".format(composite)} " +
                "(tput=${"%.2f".format(throughputScore)} lat=${"%.2f".format(latencyScore)} " +
                "range=${"%.2f".format(rangeScore)} bat=${"%.2f".format(batteryScore)} " +
                "setup=${"%.2f".format(setupScore)})")

        return composite
    }

    /**
     * Select the best transport from available options.
     *
     * @return The highest-scoring transport, or null if none available.
     */
    fun selectBest(
        transports: List<Transport>,
        peer: PeerInfo,
        payloadSize: Int,
        myBatteryLevel: Int
    ): Transport? {
        val scored = transports.map { t ->
            val metrics = t.getMetrics(peer.deviceId)
            t to score(t, peer, payloadSize, myBatteryLevel, metrics)
        }.filter { it.second > 0f }
            .sortedByDescending { it.second }

        if (scored.isEmpty()) {
            Log.w(TAG, "No suitable transport for peer ${peer.deviceId}")
            return null
        }

        val best = scored.first()
        Log.i(TAG, "Selected ${best.first.type} (score=${"%.1f".format(best.second)}) for ${peer.shortId}")
        return best.first
    }

    // ── Individual Factor Scorers ────────────────────────────────────

    private fun scoreThroughput(type: TransportType, payloadSize: Int): Float {
        return when (type) {
            TransportType.WIFI_AWARE -> if (payloadSize > 200) 0.95f else 0.7f
            TransportType.WIFI_DIRECT -> if (payloadSize > 200) 0.85f else 0.6f
            TransportType.BLE -> if (payloadSize <= 200) 0.5f else 0.05f
        }
    }

    private fun scoreLatency(type: TransportType, metrics: LinkMetrics?): Float {
        // Use measured latency if available, else use defaults
        if (metrics != null && metrics.latencyMs > 0) {
            return when {
                metrics.latencyMs < 50 -> 0.95f
                metrics.latencyMs < 200 -> 0.7f
                metrics.latencyMs < 1000 -> 0.4f
                else -> 0.1f
            }
        }
        return when (type) {
            TransportType.WIFI_AWARE -> 0.95f
            TransportType.WIFI_DIRECT -> 0.7f
            TransportType.BLE -> 0.4f
        }
    }

    private fun scoreRange(type: TransportType, peer: PeerInfo): Float {
        val distance = peer.estimatedDistanceMeters
        return when (type) {
            TransportType.BLE -> if (distance in 0f..30f) 0.8f else 0.2f
            TransportType.WIFI_AWARE -> if (distance in 0f..100f) 0.9f else 0.5f
            TransportType.WIFI_DIRECT -> if (distance in 0f..100f) 0.9f else 0.5f
        }
    }

    private fun scoreBattery(type: TransportType, batteryLevel: Int): Float {
        val batteryFactor = batteryLevel / 100f
        return when (type) {
            TransportType.BLE -> 0.9f  // Low power always
            TransportType.WIFI_AWARE -> 0.5f + 0.3f * batteryFactor
            TransportType.WIFI_DIRECT -> 0.3f + 0.3f * batteryFactor
        }
    }

    private fun scoreSetupCost(type: TransportType): Float {
        return when (type) {
            TransportType.BLE -> 0.95f          // Instant — already scanning
            TransportType.WIFI_AWARE -> 0.75f    // Fast setup
            TransportType.WIFI_DIRECT -> 0.35f   // GO negotiation delay
        }
    }
}
