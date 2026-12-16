package spike.hybrid.transport.application

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.contracts.DataPlaneRecord
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole

class DataPlaneSecurityServiceTest {

    private val crypto = FakeSessionCryptoProvider()
    private val service = DataPlaneSecurityService(crypto)

    private val secret = byteArrayOf(
        1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
        17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32
    )

    private val linkId = LogicalLinkId("ll-data-1")
    private val phyId = PhysicalLinkId("phy-data-1")
    private val epoch = TransportEpoch(1L)

    @Test
    fun `derived keys are complementary between GROUP_OWNER and GROUP_CLIENT`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        // Owner's send key == Client's receive key
        assertArrayEquals(keysOwner.sendKey, keysClient.receiveKey)
        // Owner's receive key == Client's send key
        assertArrayEquals(keysOwner.receiveKey, keysClient.sendKey)
        // Owner's send nonce base == Client's receive nonce base
        assertArrayEquals(keysOwner.sendNonceBase, keysClient.receiveNonceBase)
        // Owner's receive nonce base == Client's send nonce base
        assertArrayEquals(keysOwner.receiveNonceBase, keysClient.sendNonceBase)

        // Keys are not self-identical (directionally distinct)
        assertFalse(keysOwner.sendKey.contentEquals(keysOwner.receiveKey))
    }

    @Test
    fun `encrypt and decrypt roundtrip matches plaintext`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        val plaintext = "Hello High-Throughput Wi-Fi Direct Data Plane!".encodeToByteArray()

        val record = service.encryptPayload(
            keyMaterial = keysOwner,
            recordVersion = 1,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            keyEpoch = 0,
            sequenceNumber = 42L,
            streamType = 1,
            plaintext = plaintext
        )

        assertEquals(42L, record.sequenceNumber)
        assertEquals(plaintext.size, record.ciphertextLength)

        val decrypted = service.decryptPayload(keysClient, record)
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun `tampered ciphertext throws DataPlaneAeadFailure`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        val plaintext = "Secret payload".encodeToByteArray()
        val record = service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, plaintext)

        // Tamper ciphertext
        record.ciphertext[0] = (record.ciphertext[0].toInt() xor 0xFF).toByte()

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
            service.decryptPayload(keysClient, record)
        }
    }

    @Test
    fun `tampered sequence number throws DataPlaneAeadFailure`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        val plaintext = "Secret payload".encodeToByteArray()
        val record = service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, plaintext)

        val modifiedRecord = record.copy(sequenceNumber = 2L)

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
            service.decryptPayload(keysClient, modifiedRecord)
        }
    }

    @Test
    fun `tampered authentication tag throws DataPlaneAeadFailure`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        val plaintext = "Secret payload".encodeToByteArray()
        val record = service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, plaintext)

        record.authenticationTag[0] = (record.authenticationTag[0].toInt() xor 0xFF).toByte()

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
            service.decryptPayload(keysClient, record)
        }
    }

    @Test
    fun `mismatched transportEpoch throws DataPlaneEpochMismatch`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        val plaintext = "Secret payload".encodeToByteArray()
        val record = service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, plaintext)

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneEpochMismatch> {
            service.decryptPayload(keysClient, record, expectedEpoch = TransportEpoch(99L))
        }
    }

    @Test
    fun `mismatched logicalLinkId or physicalLinkId throws BindingError`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val keysClient = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_CLIENT)

        val plaintext = "Secret payload".encodeToByteArray()
        val record = service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, plaintext)

        assertThrows<HybridTransportError.BindingError.BindingLogicalLinkMismatch> {
            service.decryptPayload(keysClient, record, expectedLogicalLinkId = LogicalLinkId("different-link"))
        }

        assertThrows<HybridTransportError.BindingError.BindingPhysicalLinkMismatch> {
            service.decryptPayload(keysClient, record, expectedPhysicalLinkId = PhysicalLinkId("different-phy"))
        }
    }

    @Test
    fun `plaintext exceeding maximum record size throws DataPlaneRecordTooLarge`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val oversizedPlaintext = ByteArray(DataPlaneSecurityService.MAX_DATA_PLANE_RECORD_SIZE + 1)

        assertThrows<HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge> {
            service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, oversizedPlaintext)
        }
    }

    @Test
    fun `directional key separation prevents decryption with matching sendKey`() {
        val keysOwner = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        val plaintext = "Secret payload".encodeToByteArray()
        val record = service.encryptPayload(keysOwner, 1, linkId, phyId, epoch, 0, 1L, 1, plaintext)

        // Owner cannot decrypt its own packet with its own receive key (it was encrypted with sendKey)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
            service.decryptPayload(keysOwner, record)
        }
    }

    @Test
    fun `DataPlaneReplayWindow accepts sequential packets`() {
        val window = DataPlaneReplayWindow(64)
        window.checkAndMark(1L)
        window.checkAndMark(2L)
        window.checkAndMark(3L)
    }

    @Test
    fun `DataPlaneReplayWindow accepts out of order packets within window`() {
        val window = DataPlaneReplayWindow(64)
        window.checkAndMark(5L)
        window.checkAndMark(3L)
        window.checkAndMark(4L)
        window.checkAndMark(1L)
        window.checkAndMark(2L)
    }

    @Test
    fun `DataPlaneReplayWindow rejects duplicate packets`() {
        val window = DataPlaneReplayWindow(64)
        window.checkAndMark(10L)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneReplayDetected> {
            window.check(10L)
        }

        window.checkAndMark(5L)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneReplayDetected> {
            window.check(5L)
        }
    }

    @Test
    fun `DataPlaneReplayWindow rejects packets older than window size`() {
        val window = DataPlaneReplayWindow(64)
        window.checkAndMark(100L)

        // 100 - 64 = 36 is outside window of size 64
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneSequenceViolation> {
            window.check(36L)
        }

        // 37 is within window (diff = 63 < 64)
        window.checkAndMark(37L)
    }

    @Test
    fun `DataPlaneReplayWindow resets properly on large sequence jump`() {
        val window = DataPlaneReplayWindow(64)
        window.checkAndMark(1L)
        window.checkAndMark(1000L) // Jump > 64

        // 1L is now far outside the window
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneSequenceViolation> {
            window.check(1L)
        }
        // 937 is within window (1000 - 937 = 63 < 64)
        window.checkAndMark(937L)
    }

    @Test
    fun `DataPlaneReplayWindow rejects zero or negative sequence numbers`() {
        val window = DataPlaneReplayWindow(64)
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneSequenceViolation> {
            window.check(0L)
        }
        assertThrows<HybridTransportError.DataPlaneError.DataPlaneSequenceViolation> {
            window.check(-5L)
        }
    }

    @Test
    fun `DataPlaneRecordCodec rejects truncated frames`() {
        val record = DataPlaneRecord(
            recordVersion = 1,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            keyEpoch = 0,
            sequenceNumber = 1L,
            streamType = 1,
            ciphertextLength = 4,
            ciphertext = byteArrayOf(1, 2, 3, 4),
            authenticationTag = ByteArray(16) { 1 }
        )
        val encoded = DataPlaneRecordCodec.encode(record)
        val truncated = encoded.copyOfRange(0, encoded.size - 5)

        assertThrows<IllegalArgumentException> {
            DataPlaneRecordCodec.decode(truncated)
        }
    }

    @Test
    fun `DataPlaneRecordCodec rejects unsupported version`() {
        val record = DataPlaneRecord(
            recordVersion = 2,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            keyEpoch = 0,
            sequenceNumber = 1L,
            streamType = 1,
            ciphertextLength = 4,
            ciphertext = byteArrayOf(1, 2, 3, 4),
            authenticationTag = ByteArray(16) { 1 }
        )
        val encoded = DataPlaneRecordCodec.encode(record)

        assertThrows<HybridTransportError.CapabilityError.UnsupportedTransportVersion> {
            DataPlaneRecordCodec.decode(encoded)
        }
    }

    @Test
    fun `DataPlaneRecordCodec rejects extraneous trailing bytes`() {
        val record = DataPlaneRecord(
            recordVersion = 1,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            keyEpoch = 0,
            sequenceNumber = 1L,
            streamType = 1,
            ciphertextLength = 4,
            ciphertext = byteArrayOf(1, 2, 3, 4),
            authenticationTag = ByteArray(16) { 1 }
        )
        val encoded = DataPlaneRecordCodec.encode(record)
        val withTrailing = encoded + byteArrayOf(99)

        assertThrows<IllegalArgumentException> {
            DataPlaneRecordCodec.decode(withTrailing)
        }
    }

    @Test
    fun `destroy zeroes all key material buffers`() {
        val keys = service.deriveDataPlaneKeys(secret, TransportRole.GROUP_OWNER)
        keys.destroy()

        assertTrue(keys.sendKey.all { it == 0.toByte() })
        assertTrue(keys.receiveKey.all { it == 0.toByte() })
        assertTrue(keys.sendNonceBase.all { it == 0.toByte() })
        assertTrue(keys.receiveNonceBase.all { it == 0.toByte() })
        assertTrue(keys.rekeySecret.all { it == 0.toByte() })
    }

    @Test
    fun `DataPlaneRecordCodec roundtrip encoding and decoding`() {
        val record = DataPlaneRecord(
            recordVersion = 1,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            keyEpoch = 0,
            sequenceNumber = 99L,
            streamType = 2,
            ciphertextLength = 4,
            ciphertext = byteArrayOf(10, 20, 30, 40),
            authenticationTag = ByteArray(16) { 0x55.toByte() }
        )

        val encoded = DataPlaneRecordCodec.encode(record)
        val decoded = DataPlaneRecordCodec.decode(encoded)

        assertEquals(record, decoded)
    }
}
