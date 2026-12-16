package spike.hybrid.transport.application

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import spike.crypto.EphemeralKeyPair
import spike.crypto.EphemeralPrivateKey
import spike.crypto.EphemeralPublicKey
import spike.crypto.SessionCryptoProvider

/**
 * Deterministic fake crypto provider for testing hybrid transport application layer.
 */
class FakeSessionCryptoProvider(
    private val randomSeed: Byte = 0x42
) : SessionCryptoProvider {

    private var randomCounter: Int = 0

    override fun generateEphemeralKeyPair(): EphemeralKeyPair {
        val priv = ByteArray(32) { i -> (randomSeed + randomCounter + i).toByte() }
        randomCounter++
        val pub = ByteArray(32) { i -> (priv[i].toInt() xor 0xAA).toByte() }
        return EphemeralKeyPair(EphemeralPublicKey(pub), EphemeralPrivateKey(priv))
    }

    override fun calculateSharedSecret(
        localPrivateKey: EphemeralPrivateKey,
        remotePublicKey: EphemeralPublicKey
    ): ByteArray {
        val mixed = ByteArray(32) { i ->
            (localPrivateKey.bytes[i].toInt() xor remotePublicKey.bytes[i].toInt()).toByte()
        }
        if (mixed.all { it == 0.toByte() }) mixed[0] = 1
        return sha256(mixed)
    }

    override fun hkdfExtract(salt: ByteArray, IKM: ByteArray): ByteArray {
        return hmacSha256(salt, IKM)
    }

    override fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val out = mutableListOf<Byte>()
        var t = ByteArray(0)
        var counter = 1
        while (out.size < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            for (b in t) out.add(b)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    override fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val keyStream = hkdfExpand(key, nonce + aad, plaintext.size)
        val ciphertext = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor keyStream[i].toInt()).toByte() }
        val mac = hmacSha256(key, ciphertext + aad).copyOf(16)
        return ciphertext + mac
    }

    override fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        if (ciphertext.size < 16) throw IllegalArgumentException("Ciphertext too short")
        val body = ciphertext.copyOf(ciphertext.size - 16)
        val tag = ciphertext.copyOfRange(ciphertext.size - 16, ciphertext.size)
        val expectedTag = hmacSha256(key, body + aad).copyOf(16)
        if (!tag.contentEquals(expectedTag)) {
            throw javax.crypto.AEADBadTagException("AEAD authentication tag mismatch")
        }
        val keyStream = hkdfExpand(key, nonce + aad, body.size)
        return ByteArray(body.size) { i -> (body[i].toInt() xor keyStream[i].toInt()).toByte() }
    }

    override fun secureRandomBytes(length: Int): ByteArray {
        val bytes = ByteArray(length) { i -> (randomSeed + randomCounter + i).toByte() }
        randomCounter++
        return bytes
    }

    override fun sha256(data: ByteArray): ByteArray {
        return MessageDigest.getInstance("SHA-256").digest(data)
    }
}
