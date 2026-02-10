package com.example.mach_ui_1.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persisted peer entity — stores known devices across app restarts.
 */
@Entity(tableName = "peers")
data class PeerEntity(
    @PrimaryKey
    val deviceId: String,

    /** User-chosen or auto-generated display name. */
    val displayName: String,

    /** Identity public key (Base64 encoded). Null before handshake. */
    val publicKey: String? = null,

    /** Comma-separated capability flags: BLE,WIFI_AWARE,WIFI_DIRECT. */
    val capabilities: String = "BLE",

    /** Whether we have an active encrypted session. */
    val hasSession: Boolean = false,

    /** Last time this peer was seen (Unix millis). */
    val lastSeenMs: Long = System.currentTimeMillis(),

    /** Number of messages exchanged with this peer. */
    val messageCount: Int = 0,

    /** Whether this peer is trusted (user explicitly verified). */
    val isTrusted: Boolean = false
)
