package com.example.mach_ui_1.core

/**
 * Lifecycle status of a message in the mesh network.
 */
enum class MessageStatus {
    /** Created locally, not yet sent. */
    PENDING,

    /** Handed off to transport layer. */
    SENT,

    /** Stored in offline queue (recipient not reachable). */
    QUEUED,

    /** Forwarded by at least one relay hop. */
    RELAYED,

    /** Confirmed received by recipient device. */
    DELIVERED,

    /** Recipient has opened / viewed the message. */
    READ,

    /** Delivery failed after all retry attempts. */
    FAILED
}
