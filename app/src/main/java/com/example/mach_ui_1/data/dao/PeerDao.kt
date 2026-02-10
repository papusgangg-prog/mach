package com.example.mach_ui_1.data.dao

import androidx.room.*
import com.example.mach_ui_1.data.entity.PeerEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data access object for peers.
 */
@Dao
interface PeerDao {

    /** Get all known peers, ordered by last seen. */
    @Query("SELECT * FROM peers ORDER BY lastSeenMs DESC")
    fun getAllPeers(): Flow<List<PeerEntity>>

    /** Get a specific peer by ID. */
    @Query("SELECT * FROM peers WHERE deviceId = :deviceId")
    suspend fun getPeer(deviceId: String): PeerEntity?

    /** Get peers with active sessions (can send encrypted messages). */
    @Query("SELECT * FROM peers WHERE hasSession = 1 ORDER BY lastSeenMs DESC")
    fun getPeersWithSessions(): Flow<List<PeerEntity>>

    /** Insert or update a peer. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(peer: PeerEntity)

    /** Update session status. */
    @Query("UPDATE peers SET hasSession = :hasSession WHERE deviceId = :deviceId")
    suspend fun updateSessionStatus(deviceId: String, hasSession: Boolean)

    /** Update last seen timestamp. */
    @Query("UPDATE peers SET lastSeenMs = :lastSeenMs WHERE deviceId = :deviceId")
    suspend fun updateLastSeen(deviceId: String, lastSeenMs: Long)

    /** Increment message count. */
    @Query("UPDATE peers SET messageCount = messageCount + 1 WHERE deviceId = :deviceId")
    suspend fun incrementMessageCount(deviceId: String)

    /** Get total peer count. */
    @Query("SELECT COUNT(*) FROM peers")
    suspend fun getCount(): Int

    /** Delete a peer. */
    @Delete
    suspend fun delete(peer: PeerEntity)
}
