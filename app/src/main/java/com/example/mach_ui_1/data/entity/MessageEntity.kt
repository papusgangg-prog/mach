package com.example.mach_ui_1.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persisted message entity in the Room database.
 */
@Entity(tableName = "messages")
data class MessageEntity(
    @PrimaryKey
    val msgId: String,

    /** Sender device ID. */
    val senderId: String,

    /** Receiver device ID. */
    val receiverId: String,

    /** Decrypted plaintext (only stored if we are sender or recipient). */
    val content: String,

    /** Delivery status: PENDING, SENT, DELIVERED, READ, FAILED. */
    val status: String = "PENDING",

    /** Unix millis when the message was created. */
    val timestamp: Long = System.currentTimeMillis(),

    /** Number of hops the message traveled (0 = direct). */
    val hopCount: Int = 0,

    /** Whether this message was sent by the local device. */
    val isOutgoing: Boolean = true,

    /** Group ID if this is a group message, null for direct. */
    val groupId: String? = null
)
