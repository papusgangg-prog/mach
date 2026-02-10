package com.example.mach_ui_1.data.dao

import androidx.room.*
import com.example.mach_ui_1.data.entity.MessageEntity
import kotlinx.coroutines.flow.Flow

/**
 * Data access object for messages.
 */
@Dao
interface MessageDao {

    /** Get all messages for a conversation (peer or group), ordered by time. */
    @Query("SELECT * FROM messages WHERE (senderId = :peerId OR receiverId = :peerId) ORDER BY timestamp ASC")
    fun getMessagesForPeer(peerId: String): Flow<List<MessageEntity>>

    /** Get all messages for a group. */
    @Query("SELECT * FROM messages WHERE groupId = :groupId ORDER BY timestamp ASC")
    fun getMessagesForGroup(groupId: String): Flow<List<MessageEntity>>

    /** Get most recent message per conversation (for chat list). */
    @Query("""
        SELECT * FROM messages 
        WHERE msgId IN (
            SELECT msgId FROM messages 
            GROUP BY CASE WHEN isOutgoing THEN receiverId ELSE senderId END
            ORDER BY MAX(timestamp) DESC
        )
        ORDER BY timestamp DESC
    """)
    fun getRecentConversations(): Flow<List<MessageEntity>>

    /** Insert a new message. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    /** Update message status (e.g., SENT → DELIVERED). */
    @Query("UPDATE messages SET status = :status WHERE msgId = :msgId")
    suspend fun updateStatus(msgId: String, status: String)

    /** Get total message count. */
    @Query("SELECT COUNT(*) FROM messages")
    suspend fun getCount(): Int

    /** Delete old messages (cleanup). */
    @Query("DELETE FROM messages WHERE timestamp < :beforeMs")
    suspend fun deleteOlderThan(beforeMs: Long)
}
