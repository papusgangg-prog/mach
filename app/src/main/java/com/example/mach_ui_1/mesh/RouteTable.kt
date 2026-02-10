package com.example.mach_ui_1.mesh

import com.example.mach_ui_1.core.TransportType
import java.util.concurrent.ConcurrentHashMap

/**
 * Routing table for the mesh network.
 *
 * Maps destination device IDs to the best known next-hop peer and transport.
 * Routes are learned from:
 * - Direct peer discovery (1-hop)
 * - Received packets' hopPath (multi-hop route learning)
 * - ACK return paths
 */
class RouteTable {

    data class RouteEntry(
        /** Device ID of the next hop toward the destination. */
        val nextHopId: String,
        /** Which transport to use for the next hop. */
        val transport: TransportType?,
        /** Total hop count to reach the destination. */
        val hopCount: Int,
        /** When this route was last confirmed (Unix ms). */
        val lastConfirmedMs: Long = System.currentTimeMillis(),
        /** Number of successful sends via this route. */
        val successCount: Int = 0,
        /** Number of failed sends via this route. */
        val failureCount: Int = 0
    ) {
        /** Route quality score — higher is better. */
        val quality: Float get() {
            val ageMs = System.currentTimeMillis() - lastConfirmedMs
            val agePenalty = (ageMs / ROUTE_STALE_MS.toFloat()).coerceAtMost(1f)
            val successRate = if (successCount + failureCount > 0)
                successCount.toFloat() / (successCount + failureCount) else 0.5f
            return (1f - agePenalty) * successRate * (1f / hopCount)
        }
    }

    companion object {
        /** Routes older than this are considered stale. */
        const val ROUTE_STALE_MS = 5 * 60 * 1000L // 5 minutes

        /** Routes older than this are evicted. */
        const val ROUTE_EXPIRE_MS = 30 * 60 * 1000L // 30 minutes
    }

    /** destinationId → list of route entries (may have multiple paths). */
    private val routes = ConcurrentHashMap<String, MutableList<RouteEntry>>()

    /**
     * Add or update a route to a destination.
     */
    fun addRoute(destinationId: String, nextHopId: String, transport: TransportType?, hopCount: Int) {
        val entry = RouteEntry(nextHopId, transport, hopCount)
        val existing = routes.getOrPut(destinationId) { mutableListOf() }

        synchronized(existing) {
            // Update existing route via same next hop, or add new
            val idx = existing.indexOfFirst { it.nextHopId == nextHopId }
            if (idx >= 0) {
                // Update only if new route is better (fewer hops)
                if (hopCount <= existing[idx].hopCount) {
                    existing[idx] = entry
                }
            } else {
                existing.add(entry)
            }
        }
    }

    /**
     * Get the best route to a destination.
     * Prefers routes with fewer hops, higher quality, and freshness.
     */
    fun getBestRoute(destinationId: String): RouteEntry? {
        val entries = routes[destinationId] ?: return null
        synchronized(entries) {
            return entries
                .filter { !isExpired(it) }
                .maxByOrNull { it.quality }
        }
    }

    /**
     * Get all known routes to a destination.
     */
    fun getRoutes(destinationId: String): List<RouteEntry> {
        val entries = routes[destinationId] ?: return emptyList()
        synchronized(entries) {
            return entries.filter { !isExpired(it) }.toList()
        }
    }

    /**
     * Check if we have any route to a destination.
     */
    fun hasRoute(destinationId: String): Boolean {
        return getBestRoute(destinationId) != null
    }

    /**
     * Record a successful send on a route.
     */
    fun recordSuccess(destinationId: String, nextHopId: String) {
        val entries = routes[destinationId] ?: return
        synchronized(entries) {
            val idx = entries.indexOfFirst { it.nextHopId == nextHopId }
            if (idx >= 0) {
                val e = entries[idx]
                entries[idx] = e.copy(
                    successCount = e.successCount + 1,
                    lastConfirmedMs = System.currentTimeMillis()
                )
            }
        }
    }

    /**
     * Record a failed send on a route.
     */
    fun recordFailure(destinationId: String, nextHopId: String) {
        val entries = routes[destinationId] ?: return
        synchronized(entries) {
            val idx = entries.indexOfFirst { it.nextHopId == nextHopId }
            if (idx >= 0) {
                val e = entries[idx]
                entries[idx] = e.copy(failureCount = e.failureCount + 1)
            }
        }
    }

    /**
     * Learn routes from a received packet's hop path.
     * Each node in the path teaches us about reachability.
     */
    fun learnFromPacket(senderId: String, hopPath: List<String>, receivedFrom: String, transport: TransportType?) {
        // Direct neighbor is always 1 hop away
        addRoute(receivedFrom, receivedFrom, transport, 1)

        // Sender is reachable via the first hop in the path
        if (hopPath.isNotEmpty()) {
            addRoute(senderId, receivedFrom, transport, hopPath.size + 1)
        } else {
            // Sender IS the direct neighbor
            addRoute(senderId, senderId, transport, 1)
        }

        // Each intermediate relay is also reachable
        for (i in hopPath.indices) {
            val nodeId = hopPath[i]
            val hopsFromUs = hopPath.size - i
            addRoute(nodeId, receivedFrom, transport, hopsFromUs)
        }
    }

    /**
     * Remove all routes through a specific next hop (e.g., peer disconnected).
     */
    fun removeRoutesVia(nextHopId: String) {
        routes.forEach { (_, entries) ->
            synchronized(entries) {
                entries.removeAll { it.nextHopId == nextHopId }
            }
        }
    }

    /** Evict expired routes. */
    fun evictExpired() {
        routes.forEach { (_, entries) ->
            synchronized(entries) {
                entries.removeAll { isExpired(it) }
            }
        }
        // Remove empty destination entries
        routes.entries.removeAll { it.value.isEmpty() }
    }

    /** Get total number of known destinations. */
    val size: Int get() = routes.size

    /** Clear all routes. */
    fun clear() = routes.clear()

    private fun isExpired(entry: RouteEntry): Boolean {
        return (System.currentTimeMillis() - entry.lastConfirmedMs) > ROUTE_EXPIRE_MS
    }
}
