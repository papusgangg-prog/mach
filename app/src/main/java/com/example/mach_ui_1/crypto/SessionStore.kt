package com.example.mach_ui_1.crypto

import java.security.KeyFactory
import java.security.KeyPair
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import android.util.Base64

/**
 * Manages per-peer encrypted sessions.
 *
 * After a successful ECDH handshake with a peer, the derived symmetric key
 * is stored here. All subsequent messages to/from that peer are encrypted
 * with their session key.
 */
class SessionStore {

    /** peerId → 256-bit AES session key. */
    private val sessions = ConcurrentHashMap<String, ByteArray>()

    /** peerId → peer's ECDSA public key (for signature verification). */
    private val peerPublicKeys = ConcurrentHashMap<String, PublicKey>()

    /** peerId → our ephemeral key pair (used during handshake). */
    private val pendingHandshakes = ConcurrentHashMap<String, KeyPair>()

    // ── Session Management ───────────────────────────────────────────

    /** Store a derived session key for a peer. */
    fun storeSession(peerId: String, sessionKey: ByteArray) {
        sessions[peerId] = sessionKey.clone()
    }

    /** Retrieve the session key for a peer, or null if no session exists. */
    fun getSessionKey(peerId: String): ByteArray? = sessions[peerId]?.clone()

    /** Check if we have an active session with a peer. */
    fun hasSession(peerId: String): Boolean = sessions.containsKey(peerId)

    /** Remove a session (e.g., on disconnection or key rotation). */
    fun removeSession(peerId: String) {
        sessions.remove(peerId)
    }

    // ── Peer Public Keys ─────────────────────────────────────────────

    /** Store a peer's identity public key (received during handshake). */
    fun storePeerPublicKey(peerId: String, publicKey: PublicKey) {
        peerPublicKeys[peerId] = publicKey
    }

    /** Store a peer's public key from Base64-encoded format. */
    fun storePeerPublicKeyBase64(peerId: String, publicKeyBase64: String) {
        val keyBytes = Base64.decode(publicKeyBase64, Base64.NO_WRAP)
        val keySpec = X509EncodedKeySpec(keyBytes)
        val keyFactory = KeyFactory.getInstance("EC")
        val publicKey = keyFactory.generatePublic(keySpec)
        peerPublicKeys[peerId] = publicKey
    }

    /** Get a peer's identity public key for verifying signatures. */
    fun getPeerPublicKey(peerId: String): PublicKey? = peerPublicKeys[peerId]

    // ── Pending Handshakes ───────────────────────────────────────────

    /** Store our ephemeral key pair while waiting for handshake response. */
    fun storePendingHandshake(peerId: String, ephemeralKeyPair: KeyPair) {
        pendingHandshakes[peerId] = ephemeralKeyPair
    }

    /** Retrieve and remove the pending ephemeral key pair for a peer. */
    fun consumePendingHandshake(peerId: String): KeyPair? {
        return pendingHandshakes.remove(peerId)
    }

    /** Check if there's an outstanding handshake with a peer. */
    fun hasPendingHandshake(peerId: String): Boolean = pendingHandshakes.containsKey(peerId)

    // ── Utilities ────────────────────────────────────────────────────

    /** Get all peer IDs with active sessions. */
    fun getSessionPeerIds(): Set<String> = sessions.keys.toSet()

    /** Get count of active sessions. */
    val sessionCount: Int get() = sessions.size

    /** Clear all sessions and keys (e.g., on app reset). */
    fun clearAll() {
        sessions.clear()
        peerPublicKeys.clear()
        pendingHandshakes.clear()
    }
}
