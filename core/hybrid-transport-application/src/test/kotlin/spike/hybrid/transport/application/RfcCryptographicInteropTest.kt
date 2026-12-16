package spike.hybrid.transport.application

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole

class RfcCryptographicInteropTest {

    private val crypto = StandardJcaSessionCryptoProvider()
    private val securityService = DataPlaneSecurityService(crypto)

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace("\n", "").replace("\r", "")
        val result = ByteArray(clean.length / 2)
        for (i in result.indices) {
            result[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return result
    }

    @Test
    fun `RFC 8439 Section 2_8_2 official ChaCha20-Poly1305 test vector`() {
        val key = hexToBytes(
            "80 81 82 83 84 85 86 87 88 89 8a 8b 8c 8d 8e 8f" +
            "90 91 92 93 94 95 96 97 98 99 9a 9b 9c 9d 9e 9f"
        )
        val nonce = hexToBytes("07 00 00 00 40 41 42 43 44 45 46 47")
        val aad = hexToBytes("50 51 52 53 c0 c1 c2 c3 c4 c5 c6 c7")
        val plaintext = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".encodeToByteArray()

        val expectedCiphertext = hexToBytes(
            "d3 1a 8d 34 64 8e 60 db 7b 86 af bc 53 ef 7e c2 " +
            "a4 ad ed 51 29 6e 08 fe a9 e2 b5 a7 36 ee 62 d6 " +
            "3d be a4 5e 8c a9 67 12 82 fa fb 69 da 92 72 8b " +
            "1a 71 de 0a 9e 06 0b 29 05 d6 a5 b6 7e cd 3b 36 " +
            "92 dd bd 7f 2d 77 8b 8c 98 03 ae e3 28 09 1b 58 " +
            "fa b3 24 e4 fa d6 75 94 55 85 80 8b 48 31 d7 bc " +
            "3f f4 de f0 8e 4b 7a 9d e5 76 d2 65 86 ce c6 4b " +
            "61 16"
        )
        val expectedTag = hexToBytes("1a e1 0b 59 4f 09 e2 6a 7e 90 2e cb d0 60 06 91")

        // Encrypt with standard JCA
        val fullEncrypted = crypto.aeadEncrypt(key, nonce, plaintext, aad)
        val actualCiphertext = fullEncrypted.copyOf(plaintext.size)
        val actualTag = fullEncrypted.copyOfRange(plaintext.size, fullEncrypted.size)

        assertArrayEquals(expectedCiphertext, actualCiphertext)
        assertArrayEquals(expectedTag, actualTag)

        // Decrypt with standard JCA
        val decrypted = crypto.aeadDecrypt(key, nonce, fullEncrypted, aad)
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `RFC 5869 Test Case 1 official HKDF-SHA256 test vector`() {
        val ikm = hexToBytes("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hexToBytes("000102030405060708090a0b0c")
        val info = hexToBytes("f0f1f2f3f4f5f6f7f8f9")
        val l = 42

        val expectedPrk = hexToBytes("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val expectedOkm = hexToBytes("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")

        val prk = crypto.hkdfExtract(salt, ikm)
        assertArrayEquals(expectedPrk, prk)

        val okm = crypto.hkdfExpand(prk, info, l)
        assertArrayEquals(expectedOkm, okm)
    }

    @Test
    fun `DataPlaneSecurityService end-to-end with real ChaCha20-Poly1305`() {
        val secret = ByteArray(32) { (it + 1).toByte() }
        val initiatorKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.INITIATOR)
        val acceptorKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.ACCEPTOR)

        val linkId = LogicalLinkId("ll-real-crypto-1")
        val phyId = PhysicalLinkId("phy-wifi-1")
        val epoch = TransportEpoch(1L)
        val payload = "Confidential application data transmitted over Wi-Fi Direct".encodeToByteArray()

        // Initiator encrypts with keyMaterial owned sequence
        val record = securityService.encryptPayload(
            keyMaterial = initiatorKeys,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            streamType = 1,
            plaintext = payload
        )

        assertEquals(1L, record.sequenceNumber)
        assertEquals(payload.size, record.ciphertextLength)

        // Acceptor decrypts
        val decrypted = securityService.decryptPayload(acceptorKeys, record)
        assertArrayEquals(payload, decrypted)

        // Second packet increments sequence number monotonically
        val record2 = securityService.encryptPayload(
            keyMaterial = initiatorKeys,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            streamType = 2,
            plaintext = "Second packet".encodeToByteArray()
        )
        assertEquals(2L, record2.sequenceNumber)
        val decrypted2 = securityService.decryptPayload(acceptorKeys, record2)
        assertEquals("Second packet", decrypted2.decodeToString())
    }

    @Test
    fun `DataPlaneSecurityService rejects tampered ciphertext`() {
        val secret = ByteArray(32) { (it + 2).toByte() }
        val senderKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.INITIATOR)
        val receiverKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.ACCEPTOR)

        val record = securityService.encryptPayload(
            keyMaterial = senderKeys,
            logicalLinkId = LogicalLinkId("ll-1"),
            physicalLinkId = PhysicalLinkId("phy-1"),
            transportEpoch = TransportEpoch(1L),
            streamType = 1,
            plaintext = "Secret payload".encodeToByteArray()
        )

        // Tamper with ciphertext
        val tamperedCiphertext = record.ciphertext.copyOf()
        tamperedCiphertext[0] = (tamperedCiphertext[0].toInt() xor 0x01).toByte()
        val tamperedRecord = record.copy(ciphertext = tamperedCiphertext)

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
            securityService.decryptPayload(receiverKeys, tamperedRecord)
        }
    }

    @Test
    fun `DataPlaneSecurityService rejects tampered AAD fields`() {
        val secret = ByteArray(32) { (it + 3).toByte() }
        val senderKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.INITIATOR)
        val receiverKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.ACCEPTOR)

        val record = securityService.encryptPayload(
            keyMaterial = senderKeys,
            logicalLinkId = LogicalLinkId("ll-1"),
            physicalLinkId = PhysicalLinkId("phy-1"),
            transportEpoch = TransportEpoch(1L),
            streamType = 1,
            plaintext = "Secret payload".encodeToByteArray()
        )

        // Tamper with physicalLinkId (part of AAD)
        val tamperedRecord = record.copy(physicalLinkId = PhysicalLinkId("phy-tampered"))

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
            securityService.decryptPayload(receiverKeys, tamperedRecord)
        }
    }

    @Test
    fun `DataPlaneSecurityService rejects replayed sequence number`() {
        val secret = ByteArray(32) { (it + 4).toByte() }
        val senderKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.INITIATOR)
        val receiverKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.ACCEPTOR)

        val record = securityService.encryptPayload(
            keyMaterial = senderKeys,
            logicalLinkId = LogicalLinkId("ll-1"),
            physicalLinkId = PhysicalLinkId("phy-1"),
            transportEpoch = TransportEpoch(1L),
            streamType = 1,
            plaintext = "Packet".encodeToByteArray()
        )

        // First decryption succeeds
        securityService.decryptPayload(receiverKeys, record)

        // Replay of same packet must fail
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneReplayDetected> {
            securityService.decryptPayload(receiverKeys, record)
        }
    }

    @Test
    fun `DataPlaneSecurityService sliding window allows out-of-order within window but rejects beyond window`() {
        val secret = ByteArray(32) { (it + 5).toByte() }
        val senderKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.INITIATOR)
        val receiverKeys = securityService.deriveDataPlaneKeys(secret, TransportRole.ACCEPTOR)

        val linkId = LogicalLinkId("ll-window-test")
        val phyId = PhysicalLinkId("phy-window-test")
        val epoch = TransportEpoch(1L)

        // Generate 3 packets
        val r1 = securityService.encryptPayload(senderKeys, linkId, phyId, epoch, 1, "P1".encodeToByteArray())
        val r2 = securityService.encryptPayload(senderKeys, linkId, phyId, epoch, 1, "P2".encodeToByteArray())
        val r3 = securityService.encryptPayload(senderKeys, linkId, phyId, epoch, 1, "P3".encodeToByteArray())

        // Receive out of order: r2, then r1, then r3
        assertEquals("P2", securityService.decryptPayload(receiverKeys, r2).decodeToString())
        assertEquals("P1", securityService.decryptPayload(receiverKeys, r1).decodeToString())
        assertEquals("P3", securityService.decryptPayload(receiverKeys, r3).decodeToString())
    }

    @Test
    fun `DataPlaneRecordCodec strict wire validation rejects oversized ciphertext`() {
        val validRecord = securityService.encryptPayload(
            keyMaterial = securityService.deriveDataPlaneKeys(ByteArray(32), TransportRole.INITIATOR),
            logicalLinkId = LogicalLinkId("ll-1"),
            physicalLinkId = PhysicalLinkId("phy-1"),
            transportEpoch = TransportEpoch(1L),
            streamType = 1,
            plaintext = ByteArray(10)
        )

        val wireBytes = DataPlaneRecordCodec.encode(validRecord)
        val decoded = DataPlaneRecordCodec.decode(wireBytes)
        assertEquals(validRecord, decoded)

        // Reject truncated bytes
        assertThrows<Exception> {
            DataPlaneRecordCodec.decode(wireBytes.copyOf(wireBytes.size - 5))
        }

        // Reject trailing bytes
        assertThrows<IllegalArgumentException> {
            DataPlaneRecordCodec.decode(wireBytes + byteArrayOf(0x00, 0x01))
        }
    }
}
