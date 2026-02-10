package com.example.mach_ui_1.mesh

import java.util.LinkedHashMap

/**
 * LRU-based deduplication cache for MeshPacket IDs.
 *
 * Prevents the same packet from being processed multiple times
 * as it floods through the mesh network. Uses an LRU eviction
 * strategy to bound memory usage.
 */
class DedupCache(private val maxSize: Int = 10_000) {

    /** packetId → timestamp when first seen. */
    private val cache = object : LinkedHashMap<String, Long>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean {
            return size > maxSize
        }
    }

    /**
     * Check if a packet ID has been seen before.
     * If not seen, mark it as seen and return false (not duplicate).
     * If already seen, return true (duplicate — should be dropped).
     *
     * @return true if this is a DUPLICATE (should drop), false if first time seen.
     */
    @Synchronized
    fun isDuplicate(packetId: String): Boolean {
        if (cache.containsKey(packetId)) {
            return true
        }
        cache[packetId] = System.currentTimeMillis()
        return false
    }

    /** Check without marking as seen. */
    @Synchronized
    fun hasSeen(packetId: String): Boolean = cache.containsKey(packetId)

    /** Current cache size. */
    val size: Int @Synchronized get() = cache.size

    /** Clear the cache. */
    @Synchronized
    fun clear() = cache.clear()

    /**
     * Evict entries older than the given duration.
     * Call periodically to clean up very old entries.
     */
    @Synchronized
    fun evictOlderThan(maxAgeMs: Long) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        cache.entries.removeAll { it.value < cutoff }
    }
}
