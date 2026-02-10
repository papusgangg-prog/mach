package com.example.mach_ui_1.transport

import com.example.mach_ui_1.core.TransportType
import java.util.concurrent.ConcurrentHashMap

/**
 * Collects and aggregates link quality metrics across all transports.
 *
 * Maintains a rolling window of measurements for each peer/transport combination,
 * used by the ATSE to make informed transport selection decisions.
 */
class LinkMetricsCollector {

    companion object {
        /** Maximum measurements to retain per peer/transport. */
        private const val MAX_HISTORY = 50
    }

    data class Measurement(
        val timestamp: Long = System.currentTimeMillis(),
        val rssi: Int = 0,
        val latencyMs: Long = 0,
        val throughputBps: Long = 0,
        val packetLoss: Float = 0f,
        val success: Boolean = true
    )

    /** (peerId, transportType) → measurements. */
    private val history = ConcurrentHashMap<Pair<String, TransportType>, MutableList<Measurement>>()

    /**
     * Record a new measurement.
     */
    fun record(peerId: String, transport: TransportType, measurement: Measurement) {
        val key = peerId to transport
        val list = history.getOrPut(key) { mutableListOf() }
        synchronized(list) {
            list.add(measurement)
            if (list.size > MAX_HISTORY) {
                list.removeAt(0)
            }
        }
    }

    /**
     * Record a send result (success/failure + latency).
     */
    fun recordSendResult(peerId: String, transport: TransportType, success: Boolean, latencyMs: Long) {
        record(peerId, transport, Measurement(
            latencyMs = latencyMs,
            success = success,
            packetLoss = if (success) 0f else 1f
        ))
    }

    /**
     * Get aggregated metrics for a peer/transport.
     */
    fun getAggregated(peerId: String, transport: TransportType): LinkMetrics? {
        val key = peerId to transport
        val list = history[key] ?: return null

        synchronized(list) {
            if (list.isEmpty()) return null

            val recent = list.takeLast(10) // Last 10 measurements
            return LinkMetrics(
                transport = transport,
                rssi = recent.map { it.rssi }.filter { it != 0 }.average().toInt().takeIf { it != 0 } ?: 0,
                throughputBps = recent.map { it.throughputBps }.filter { it > 0 }.average().toLong().takeIf { it > 0 } ?: 0,
                latencyMs = recent.map { it.latencyMs }.filter { it > 0 }.average().toLong().takeIf { it > 0 } ?: 0,
                packetLoss = recent.map { it.packetLoss }.average().toFloat(),
                isUsable = recent.last().success
            )
        }
    }

    /**
     * Get success rate for a peer/transport combination.
     */
    fun successRate(peerId: String, transport: TransportType): Float {
        val key = peerId to transport
        val list = history[key] ?: return 0.5f
        synchronized(list) {
            if (list.isEmpty()) return 0.5f
            return list.count { it.success }.toFloat() / list.size
        }
    }

    /** Clear all metrics. */
    fun clear() = history.clear()
}
