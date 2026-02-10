package com.example.mach_ui_1.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.*
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Core cryptographic engine for the MACH mesh network.
 *
 * Security model (matching Black-main PROTOCOL.md):
 * - Identity:  ECDSA P-256 key pair (signing, device identity)
 * - Exchange:  ECDH P-256 ephemeral key pairs (session key derivation)
 * - Symmetric: AES-256-GCM (message encryption)
 * - KDF:       HKDF-SHA256 (derive symmetric key from ECDH shared secret)
 *
 * Note: We use P-256 (secp256r1) instead of Ed25519/X25519 because Android's
 * built-in KeyStore and java.security natively support P-256 without external
 * libraries. The security level is equivalent (128-bit).
 */
object CryptoEngine {

    private const val KEY_ALIAS = "mach_identity_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val EC_CURVE = "secp256r1"
    private const val SIGNATURE_ALG = "SHA256withECDSA"
    private const val KDF_INFO = "mach-mesh-offline-messaging"
    private const val AES_GCM_TAG_BITS = 128
    private const val AES_GCM_IV_BYTES = 12
    private const val DERIVED_KEY_BYTES = 32

    // ── Identity Key Management ──────────────────────────────────────

    /**
     * Get or generate the device's long-term ECDSA identity key pair.
     * Stored in Android Keystore (hardware-backed when available).
     */
    fun getOrCreateIdentityKeyPair(): KeyPair {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        if (ks.containsAlias(KEY_ALIAS)) {
            val privateKey = ks.getKey(KEY_ALIAS, null) as PrivateKey
            val publicKey = ks.getCertificate(KEY_ALIAS).publicKey
            return KeyPair(publicKey, privateKey)
        }

        // Generate new ECDSA key pair in Android Keystore
        val kpg = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEYSTORE
        )
        kpg.initialize(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(ECGenParameterSpec(EC_CURVE))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return kpg.generateKeyPair()
    }

    /**
     * Derive the device ID from the identity public key.
     * deviceId = SHA256(publicKey.encoded).hex()
     */
    fun deriveDeviceId(publicKey: PublicKey): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(publicKey.encoded).joinToString("") { "%02x".format(it) }
    }

    /**
     * Export public key as Base64 string for transmission.
     */
    fun exportPublicKey(publicKey: PublicKey): String {
        return Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
    }

    // ── Ephemeral Key Exchange (ECDH) ────────────────────────────────

    /**
     * Generate an ephemeral ECDH key pair for session key derivation.
     * NOT stored in Keystore — ephemeral by design.
     */
    fun generateEphemeralKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(EC_CURVE))
        return kpg.generateKeyPair()
    }

    /**
     * Perform ECDH key agreement to compute a shared secret.
     */
    fun performECDH(myPrivateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myPrivateKey)
        ka.doPhase(peerPublicKey, true)
        return ka.generateSecret()
    }

    /**
     * Derive a 256-bit symmetric key from the ECDH shared secret using HKDF-SHA256.
     */
    fun deriveSessionKey(sharedSecret: ByteArray, salt: ByteArray? = null): ByteArray {
        return hkdfSha256(
            ikm = sharedSecret,
            salt = salt,
            info = KDF_INFO.toByteArray(Charsets.UTF_8),
            length = DERIVED_KEY_BYTES
        )
    }

    // ── Signing / Verification ───────────────────────────────────────

    /**
     * Sign data with the identity private key (ECDSA-SHA256).
     */
    fun sign(data: ByteArray, privateKey: PrivateKey): ByteArray {
        val sig = Signature.getInstance(SIGNATURE_ALG)
        sig.initSign(privateKey)
        sig.update(data)
        return sig.sign()
    }

    /**
     * Verify a signature against a public key.
     */
    fun verify(data: ByteArray, signature: ByteArray, publicKey: PublicKey): Boolean {
        val sig = Signature.getInstance(SIGNATURE_ALG)
        sig.initVerify(publicKey)
        sig.update(data)
        return sig.verify(signature)
    }

    /**
     * Sign data and return Base64-encoded signature.
     */
    fun signBase64(data: ByteArray, privateKey: PrivateKey): String {
        return Base64.encodeToString(sign(data, privateKey), Base64.NO_WRAP)
    }

    // ── AES-256-GCM Encryption / Decryption ──────────────────────────

    /**
     * Encrypt plaintext with AES-256-GCM.
     *
     * @param plaintext The data to encrypt.
     * @param key 256-bit symmetric key.
     * @param aad Additional authenticated data (e.g., "senderId:receiverId").
     * @return IV (12 bytes) || ciphertext (with GCM tag appended).
     */
    fun encrypt(plaintext: ByteArray, key: ByteArray, aad: ByteArray): ByteArray {
        val iv = ByteArray(AES_GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(AES_GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        // Return IV || ciphertext+tag
        return iv + ciphertext
    }

    /**
     * Decrypt AES-256-GCM ciphertext.
     *
     * @param ivAndCiphertext IV (12 bytes) || ciphertext (with GCM tag).
     * @param key 256-bit symmetric key.
     * @param aad Additional authenticated data (must match what was used during encryption).
     * @return Decrypted plaintext.
     */
    fun decrypt(ivAndCiphertext: ByteArray, key: ByteArray, aad: ByteArray): ByteArray {
        val iv = ivAndCiphertext.sliceArray(0 until AES_GCM_IV_BYTES)
        val ciphertext = ivAndCiphertext.sliceArray(AES_GCM_IV_BYTES until ivAndCiphertext.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(AES_GCM_TAG_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    /**
     * Encrypt plaintext string; return Base64-encoded result.
     */
    fun encryptToBase64(plaintext: String, key: ByteArray, senderId: String, receiverId: String): String {
        val aad = "$senderId:$receiverId".toByteArray(Charsets.UTF_8)
        val encrypted = encrypt(plaintext.toByteArray(Charsets.UTF_8), key, aad)
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    /**
     * Decrypt Base64-encoded ciphertext; return plaintext string.
     */
    fun decryptFromBase64(ciphertextBase64: String, key: ByteArray, senderId: String, receiverId: String): String {
        val aad = "$senderId:$receiverId".toByteArray(Charsets.UTF_8)
        val encrypted = Base64.decode(ciphertextBase64, Base64.NO_WRAP)
        return String(decrypt(encrypted, key, aad), Charsets.UTF_8)
    }

    // ── HKDF-SHA256 Implementation ───────────────────────────────────

    /**
     * HKDF (RFC 5869) using HMAC-SHA256.
     * Extract-then-Expand approach.
     */
    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int): ByteArray {
        // Extract
        val hmacKey = salt ?: ByteArray(32) // if no salt, use zero-filled
        val prk = hmacSha256(hmacKey, ikm)

        // Expand
        var t = ByteArray(0)
        val okm = ByteArray(length)
        var offset = 0
        var counter: Byte = 1

        while (offset < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter))
            val toCopy = minOf(t.size, length - offset)
            t.copyInto(okm, offset, 0, toCopy)
            offset += toCopy
            counter++
        }
        return okm
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
