package spike.android

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import spike.crypto.EphemeralKeyPair
import spike.crypto.EphemeralPrivateKey
import spike.crypto.EphemeralPublicKey
import spike.crypto.SessionCryptoProvider

/**
 * Android-compatible JCA/BouncyCastle implementation of SessionCryptoProvider.
 *
 * Implements:
 * - Ephemeral Key Agreement: X25519 (RFC 7748) via BouncyCastle
 * - Hash: SHA-256 (MessageDigest)
 * - HMAC: HmacSHA256 (RFC 2104)
 * - HKDF: HKDF-SHA256 extract and expand (RFC 5869)
 * - AEAD: AES/GCM/NoPadding (128-bit authentication tag, 12-byte nonce)
 *   (Supported uniformly across Android API 19+)
 */
class StandardJcaSessionCryptoProvider : SessionCryptoProvider {

    private val secureRandom = SecureRandom()

    override fun generateEphemeralKeyPair(): EphemeralKeyPair {
        val privBytes = ByteArray(32)
        secureRandom.nextBytes(privBytes)
        val privParams = X25519PrivateKeyParameters(privBytes, 0)
        val pubBytes = privParams.generatePublicKey().encoded
        return EphemeralKeyPair(EphemeralPublicKey(pubBytes), EphemeralPrivateKey(privBytes))
    }

    override fun calculateSharedSecret(
        localPrivateKey: EphemeralPrivateKey,
        remotePublicKey: EphemeralPublicKey
    ): ByteArray {
        require(localPrivateKey.bytes.size == 32) { "X25519 private key must be 32 bytes (got ${localPrivateKey.bytes.size})" }
        require(remotePublicKey.bytes.size == 32) { "X25519 public key must be 32 bytes (got ${remotePublicKey.bytes.size})" }

        val privParams = X25519PrivateKeyParameters(localPrivateKey.bytes, 0)
        val pubParams = X25519PublicKeyParameters(remotePublicKey.bytes, 0)

        val agreement = X25519Agreement()
        agreement.init(privParams)
        val sharedSecret = ByteArray(32)
        agreement.calculateAgreement(pubParams, sharedSecret, 0)

        require(!sharedSecret.all { it == 0.toByte() }) {
            "X25519 shared secret is all zeroes (invalid remote public key)"
        }
        return sharedSecret
    }

    override fun hkdfExtract(salt: ByteArray, IKM: ByteArray): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        return hmacSha256(effectiveSalt, IKM)
    }

    override fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val secretKey = SecretKeySpec(prk, "HmacSHA256")
        val hashLen = 32
        val n = (length + hashLen - 1) / hashLen
        require(n <= 255) { "HKDF expand length too large ($length)" }
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        for (i in 1..n) {
            mac.init(secretKey)
            mac.update(t)
            mac.update(info)
            mac.update(i.toByte())
            t = mac.doFinal()
            val toCopy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, okm, offset, toCopy)
            offset += toCopy
        }
        return okm
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    override fun aeadEncrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        require(key.size == 32) { "AES-256 key must be 32 bytes (got ${key.size})" }
        require(nonce.size == 12) { "AES-GCM nonce must be 12 bytes (got ${nonce.size})" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val keySpec = SecretKeySpec(key, "AES")
        val gcmSpec = GCMParameterSpec(128, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(plaintext)
    }

    override fun aeadDecrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        require(key.size == 32) { "AES-256 key must be 32 bytes (got ${key.size})" }
        require(nonce.size == 12) { "AES-GCM nonce must be 12 bytes (got ${nonce.size})" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val keySpec = SecretKeySpec(key, "AES")
        val gcmSpec = GCMParameterSpec(128, nonce)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(ciphertext)
    }

    override fun secureRandomBytes(length: Int): ByteArray {
        val bytes = ByteArray(length)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    override fun sha256(data: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(data)
    }
}
