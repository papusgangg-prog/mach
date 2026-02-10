package com.example.mach_ui_1.crypto

import android.util.Base64
import android.util.Log
import com.example.mach_ui_1.core.MeshPacket
import org.json.JSONObject
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * Implements the MACH handshake protocol for establishing E2E encrypted sessions.
 *
 * Flow (matching Black-main PROTOCOL.md adapted for ECDSA/ECDH P-256):
 * 1. A → B: INTRO { identity_pub, ephemeral_pub, signature(ephemeral_pub) }
 * 2. B verifies signature, generates own ephemeral, sends INTRO-RESP
 * 3. Both compute: sharedSecret = ECDH(myEphemeral, peerEphemeral)
 * 4. Both derive: sessionKey = HKDF-SHA256(sharedSecret, info="mach-mesh-offline-messaging")
 */
class HandshakeProtocol(
    private val sessionStore: SessionStore
) {
    companion object {
        private const val TAG = "HandshakeProtocol"
    }

    /**
     * Create an INTRO packet to initiate a handshake with a peer.
     *
     * @param myDeviceId Our device ID.
     * @param peerDeviceId Target peer's device ID.
     * @param identityKeyPair Our long-term identity key pair.
     * @return MeshPacket with type HANDSHAKE containing the intro payload.
     */
    fun createIntro(
        myDeviceId: String,
        peerDeviceId: String,
        identityKeyPair: java.security.KeyPair
    ): MeshPacket {
        // Generate ephemeral key pair for this handshake
        val ephemeralKeyPair = CryptoEngine.generateEphemeralKeyPair()

        // Store ephemeral key pair for when we receive the response
        sessionStore.storePendingHandshake(peerDeviceId, ephemeralKeyPair)

        // Sign the ephemeral public key with our identity key
        val ephemeralPubBytes = ephemeralKeyPair.public.encoded
        val signature = CryptoEngine.sign(ephemeralPubBytes, identityKeyPair.private)

        // Build intro payload
        val payload = JSONObject().apply {
            put("handshake_type", "intro")
            put("identity_pub", Base64.encodeToString(identityKeyPair.public.encoded, Base64.NO_WRAP))
            put("ephemeral_pub", Base64.encodeToString(ephemeralPubBytes, Base64.NO_WRAP))
            put("signature", Base64.encodeToString(signature, Base64.NO_WRAP))
        }

        return MeshPacket(
            senderId = myDeviceId,
            receiverId = peerDeviceId,
            type = MeshPacket.PacketType.HANDSHAKE,
            payload = payload.toString()
        )
    }

    /**
     * Process a received INTRO and generate an INTRO-RESP.
     *
     * @return MeshPacket INTRO-RESP to send back, or null if verification failed.
     */
    fun processIntro(
        introPacket: MeshPacket,
        myDeviceId: String,
        identityKeyPair: java.security.KeyPair
    ): MeshPacket? {
        try {
            val payload = JSONObject(introPacket.payload)
            val peerIdentityPubBytes = Base64.decode(payload.getString("identity_pub"), Base64.NO_WRAP)
            val peerEphemeralPubBytes = Base64.decode(payload.getString("ephemeral_pub"), Base64.NO_WRAP)
            val signatureBytes = Base64.decode(payload.getString("signature"), Base64.NO_WRAP)

            // Reconstruct peer's identity public key
            val peerIdentityPub = decodePublicKey(peerIdentityPubBytes)

            // Verify: peer signed their ephemeral key with their identity key
            if (!CryptoEngine.verify(peerEphemeralPubBytes, signatureBytes, peerIdentityPub)) {
                Log.w(TAG, "Intro from ${introPacket.senderId}: signature verification FAILED")
                return null
            }

            Log.d(TAG, "Intro from ${introPacket.senderId}: signature verified ✓")

            // Store peer's identity public key
            sessionStore.storePeerPublicKey(introPacket.senderId, peerIdentityPub)

            // Generate our ephemeral key pair
            val myEphemeralKeyPair = CryptoEngine.generateEphemeralKeyPair()

            // Perform ECDH to derive shared secret
            val peerEphemeralPub = decodePublicKey(peerEphemeralPubBytes)
            val sharedSecret = CryptoEngine.performECDH(myEphemeralKeyPair.private, peerEphemeralPub)

            // Derive session key via HKDF
            val sessionKey = CryptoEngine.deriveSessionKey(sharedSecret)
            sessionStore.storeSession(introPacket.senderId, sessionKey)

            Log.d(TAG, "Session established with ${introPacket.senderId} (responder)")

            // Sign our ephemeral public key
            val myEphemeralPubBytes = myEphemeralKeyPair.public.encoded
            val mySignature = CryptoEngine.sign(myEphemeralPubBytes, identityKeyPair.private)

            // Build intro-resp payload
            val respPayload = JSONObject().apply {
                put("handshake_type", "intro-resp")
                put("identity_pub", Base64.encodeToString(identityKeyPair.public.encoded, Base64.NO_WRAP))
                put("ephemeral_pub", Base64.encodeToString(myEphemeralPubBytes, Base64.NO_WRAP))
                put("signature", Base64.encodeToString(mySignature, Base64.NO_WRAP))
            }

            return MeshPacket(
                senderId = myDeviceId,
                receiverId = introPacket.senderId,
                type = MeshPacket.PacketType.HANDSHAKE,
                payload = respPayload.toString()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process intro: ${e.message}", e)
            return null
        }
    }

    /**
     * Process a received INTRO-RESP to complete the handshake.
     *
     * @return True if session was established successfully.
     */
    fun processIntroResponse(respPacket: MeshPacket): Boolean {
        try {
            val payload = JSONObject(respPacket.payload)
            val peerIdentityPubBytes = Base64.decode(payload.getString("identity_pub"), Base64.NO_WRAP)
            val peerEphemeralPubBytes = Base64.decode(payload.getString("ephemeral_pub"), Base64.NO_WRAP)
            val signatureBytes = Base64.decode(payload.getString("signature"), Base64.NO_WRAP)

            // Reconstruct peer's identity public key
            val peerIdentityPub = decodePublicKey(peerIdentityPubBytes)

            // Verify signature
            if (!CryptoEngine.verify(peerEphemeralPubBytes, signatureBytes, peerIdentityPub)) {
                Log.w(TAG, "Intro-resp from ${respPacket.senderId}: signature verification FAILED")
                return false
            }

            // Store peer's identity public key
            sessionStore.storePeerPublicKey(respPacket.senderId, peerIdentityPub)

            // Retrieve our pending ephemeral key pair
            val myEphemeralKeyPair = sessionStore.consumePendingHandshake(respPacket.senderId)
                ?: run {
                    Log.w(TAG, "No pending handshake for ${respPacket.senderId}")
                    return false
                }

            // Perform ECDH
            val peerEphemeralPub = decodePublicKey(peerEphemeralPubBytes)
            val sharedSecret = CryptoEngine.performECDH(myEphemeralKeyPair.private, peerEphemeralPub)

            // Derive session key
            val sessionKey = CryptoEngine.deriveSessionKey(sharedSecret)
            sessionStore.storeSession(respPacket.senderId, sessionKey)

            Log.d(TAG, "Session established with ${respPacket.senderId} (initiator)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process intro-resp: ${e.message}", e)
            return false
        }
    }

    /** Decode a public key from its encoded bytes (X.509 SubjectPublicKeyInfo format). */
    private fun decodePublicKey(encoded: ByteArray): PublicKey {
        val keySpec = X509EncodedKeySpec(encoded)
        val keyFactory = KeyFactory.getInstance("EC")
        return keyFactory.generatePublic(keySpec)
    }
}
