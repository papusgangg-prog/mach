package com.example.mach_ui_1.mesh

import com.example.mach_ui_1.core.MeshPacket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Store-and-forward queue for offline peers.
 *
 * When a message can't be delivered because the recipient (or next-hop)
 * is unreachable, it's stored here. When the peer comes online, queued
 * messages are delivered automatically.
 */
class OfflineQueue {

    private val queue = ConcurrentHashMap<String, ConcurrentLinkedQueue<MeshPacket>>()

    companion object {
        /** Maximum messages to store per peer. */
        const val MAX_PER_PEER = 100
        /** Maximum total messages across all peers. */
        const val MAX_TOTAL = 1000
    }

    /**
     * Enqueue a packet for a currently-unreachable peer.
     * @return true if stored, false if queue is full.
     */
    fun enqueue(peerId: String, packet: MeshPacket): Boolean {
        val peerQueue = queue.getOrPut(peerId) { ConcurrentLinkedQueue() }

        if (peerQueue.size >= MAX_PER_PEER) return false
        if (totalSize() >= MAX_TOTAL) return false

        peerQueue.add(packet)
        return true
    }

    /**
     * Dequeue all messages for a peer that just came online.
     * @return List of packets to deliver (in order), empty if none queued.
     */
    fun dequeueAll(peerId: String): List<MeshPacket> {
        val peerQueue = queue.remove(peerId) ?: return emptyList()
        return peerQueue.toList()
    }

    /**
     * Peek at queued messages without removing them.
     */
    fun peek(peerId: String): List<MeshPacket> {
        return queue[peerId]?.toList() ?: emptyList()
    }

    /** Check if there are messages queued for a specific peer. */
    fun hasMessages(peerId: String): Boolean {
        return queue[peerId]?.isNotEmpty() == true
    }

    /** Get count of queued messages for a peer. */
    fun countFor(peerId: String): Int = queue[peerId]?.size ?: 0

    /** Get count of all queued messages. */
    fun totalSize(): Int = queue.values.sumOf { it.size }

    /** Get all peer IDs that have queued messages. */
    fun getPeerIds(): Set<String> = queue.keys.toSet()

    /** Remove all queued messages. */
    fun clear() = queue.clear()

    /** Remove expired packets (TTL <= 0 or too old). */
    fun evictExpired(maxAgeMs: Long = 24 * 60 * 60 * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        queue.forEach { (_, peerQueue) ->
            peerQueue.removeAll { it.isExpired() || it.timestamp < cutoff }
        }
        queue.entries.removeAll { it.value.isEmpty() }
    }
}
