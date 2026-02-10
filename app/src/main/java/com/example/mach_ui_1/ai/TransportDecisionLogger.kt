package com.example.mach_ui_1.ai

import android.util.Log
import com.example.mach_ui_1.core.TransportType
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Logs every transport selection decision for future AI model training.
 *
 * Captures the context (peer capabilities, signal strength, payload size, battery,
 * etc.) and the outcome (which transport was selected, whether delivery succeeded).
 * This data can be exported and used to train an edge ML model.
 */
class TransportDecisionLogger(private val logDir: File) {

    companion object {
        private const val TAG = "ATSELogger"
        private const val LOG_FILE = "transport_decisions.jsonl"
        private const val MAX_BUFFER_SIZE = 100
    }

    data class DecisionRecord(
        val timestamp: Long = System.currentTimeMillis(),
        val peerId: String,
        val peerCapabilities: Set<TransportType>,
        val peerRssi: Int,
        val peerDistance: Float,
        val peerBattery: Int,
        val nearbyPeerCount: Int,
        val payloadSizeBytes: Int,
        val myBatteryLevel: Int,
        val selectedTransport: TransportType,
        val transportScore: Float,
        val deliverySuccess: Boolean? = null,  // null = not yet known
        val deliveryLatencyMs: Long? = null
    )

    private val buffer = ConcurrentLinkedQueue<DecisionRecord>()

    /**
     * Log a transport decision.
     */
    fun logDecision(record: DecisionRecord) {
        buffer.add(record)
        if (buffer.size >= MAX_BUFFER_SIZE) {
            flushToDisk()
        }
    }

    /**
     * Update the delivery outcome for the most recent matching decision.
     */
    fun updateOutcome(peerId: String, success: Boolean, latencyMs: Long? = null) {
        // Find the most recent decision for this peer and update it
        val recent = buffer.findLast { it.peerId == peerId && it.deliverySuccess == null }
        if (recent != null) {
            buffer.remove(recent)
            buffer.add(recent.copy(deliverySuccess = success, deliveryLatencyMs = latencyMs))
        }
    }

    /**
     * Flush buffered decisions to disk as JSONL (one JSON object per line).
     */
    fun flushToDisk() {
        if (buffer.isEmpty()) return

        try {
            logDir.mkdirs()
            val file = File(logDir, LOG_FILE)
            file.appendText(buildString {
                while (buffer.isNotEmpty()) {
                    val record = buffer.poll() ?: break
                    append(recordToJson(record).toString())
                    append("\n")
                }
            })
            Log.d(TAG, "Flushed decisions to ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to flush decisions: ${e.message}")
        }
    }

    /**
     * Export all logged decisions as a JSON array (for training data export).
     */
    fun exportAll(): String {
        val file = File(logDir, LOG_FILE)
        if (!file.exists()) return "[]"

        val array = JSONArray()
        file.readLines().forEach { line ->
            if (line.isNotBlank()) {
                try {
                    array.put(JSONObject(line))
                } catch (e: Exception) { /* skip malformed */ }
            }
        }
        return array.toString(2)
    }

    /**
     * Get count of logged decisions.
     */
    fun totalDecisions(): Int {
        val file = File(logDir, LOG_FILE)
        if (!file.exists()) return buffer.size
        return file.readLines().count { it.isNotBlank() } + buffer.size
    }

    private fun recordToJson(record: DecisionRecord): JSONObject {
        return JSONObject().apply {
            put("ts", record.timestamp)
            put("peer_id", record.peerId)
            put("peer_caps", JSONArray(record.peerCapabilities.map { it.name }))
            put("rssi", record.peerRssi)
            put("distance", record.peerDistance.toDouble())
            put("peer_battery", record.peerBattery)
            put("nearby_peers", record.nearbyPeerCount)
            put("payload_bytes", record.payloadSizeBytes)
            put("my_battery", record.myBatteryLevel)
            put("selected", record.selectedTransport.name)
            put("score", record.transportScore.toDouble())
            put("success", record.deliverySuccess)
            put("latency_ms", record.deliveryLatencyMs)
        }
    }
}
