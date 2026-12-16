package spike.hybrid.transport.application

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.crypto.SessionCryptoProvider
import spike.hybrid.transport.contracts.TransportActivateAckFrame
import spike.hybrid.transport.contracts.TransportActivateFrame
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SecureSessionError
import spike.secure.session.domain.SecureSessionSnapshot

class TransportActivationServiceTest {

    private val fakeCrypto = object : SessionCryptoProvider {
        override fun generateEphemeralKeyPair(): spike.crypto.EphemeralKeyPair = error("Not needed")
        override fun calculateSharedSecret(localPrivateKey: spike.crypto.EphemeralPrivateKey, remotePublicKey: spike.crypto.EphemeralPublicKey): ByteArray = error("Not needed")
        override fun hkdfExtract(salt: ByteArray, IKM: ByteArray): ByteArray = error("Not needed")
        override fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray = error("Not needed")
        override fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = error("Not needed")
        override fun secureRandomBytes(length: Int): ByteArray = ByteArray(length) { (it + 7).toByte() }
        override fun aeadEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray = error("Not needed")
        override fun aeadDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray = error("Not needed")
        override fun sha256(data: ByteArray): ByteArray = error("Not needed")
    }

    private class FakeSecureSessionCore : SecureSessionCore {
        val encryptedPayloads = mutableListOf<ByteArray>()
        val encryptedRecordTypes = mutableListOf<SecureRecordType>()

        // Fake wire format: [0xEE][recordType ordinal][plaintext]
        override suspend fun encrypt(sessionId: String, recordType: SecureRecordType, plaintext: ByteArray): ByteArray {
            val enc = byteArrayOf(0xEE.toByte(), recordType.ordinal.toByte()) + plaintext
            encryptedPayloads.add(enc)
            encryptedRecordTypes.add(recordType)
            return enc
        }

        override suspend fun decrypt(
            sessionId: String,
            secureRecordBytes: ByteArray,
            expectedRecordType: SecureRecordType
        ): ByteArray {
            require(secureRecordBytes.size >= 2 && secureRecordBytes[0] == 0xEE.toByte()) { "Invalid header" }
            val actualType = SecureRecordType.values()[secureRecordBytes[1].toInt()]
            if (actualType != expectedRecordType) {
                throw SecureSessionError.SecureRecordError.RecordTypeMismatch(
                    "Record type mismatch: expected ${expectedRecordType.name}, got ${actualType.name}"
                )
            }
            return secureRecordBytes.copyOfRange(2, secureRecordBytes.size)
        }

        override suspend fun exportKeyMaterial(sessionId: String, label: String, context: ByteArray, length: Int): ByteArray = error("Not needed")
        override suspend fun createSession(encounterId: String, remoteNodeId: String): SecureSessionSnapshot = error("Not needed")
        override suspend fun acceptSession(encounterId: String, remoteNodeId: String): SecureSessionSnapshot = error("Not needed")
        override suspend fun processHandshakeFrame(sessionId: String, frame: ByteArray): ByteArray? = error("Not needed")
        override suspend fun getSession(sessionId: String): SecureSessionSnapshot? = null
        override suspend fun getSessionSnapshot(sessionId: String): SecureSessionSnapshot? = null
        override suspend fun requestRekey(sessionId: String) {}
        override suspend fun closeSession(sessionId: String, reason: String) {}
        override suspend fun handleTransportLoss(sessionId: String, reason: String) {}
        override suspend fun recover() {}
        override fun subscribeEvents(listener: spike.secure.session.contracts.SecureSessionEventListener) {}
    }

    private val fakeCore = FakeSecureSessionCore()
    private val service = TransportActivationService(fakeCore, fakeCrypto)

    private val linkId = LogicalLinkId("ll-act-001")
    private val attemptId = UpgradeAttemptId("up-act-001")
    private val phyId = PhysicalLinkId("phy-act-001")
    private val epoch = TransportEpoch(1L)
    private val localNode = NodeId("node:v1:sha256:" + "1".repeat(64))
    private val remoteNode = NodeId("node:v1:sha256:" + "2".repeat(64))
    private val nonce = ByteArray(32) { (it + 1).toByte() }

    @Test
    fun `encryptActivateFrame and decryptActivateFrame work roundtrip`() = runTest {
        val frame = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = localNode,
            activationNonce = nonce
        )

        val encrypted = service.encryptActivateFrame("session-01", frame)
        assertTrue(encrypted.isNotEmpty())

        val decrypted = service.decryptActivateFrame("session-01", encrypted)
        assertEquals(frame, decrypted)
    }

    @Test
    fun `encryptActivateAckFrame and decryptActivateAckFrame work roundtrip`() = runTest {
        val ack = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce,
            acknowledged = true,
            failureReason = null
        )

        val encrypted = service.encryptActivateAckFrame("session-01", ack)
        assertTrue(encrypted.isNotEmpty())

        val decrypted = service.decryptActivateAckFrame("session-01", encrypted)
        assertEquals(ack, decrypted)
    }

    @Test
    fun `validateActivateFrame succeeds with matching parameters`() {
        val frame = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce
        )

        service.validateActivateFrame(
            frame = frame,
            expectedLogicalLinkId = linkId,
            expectedUpgradeAttemptId = attemptId,
            expectedPhysicalLinkId = phyId,
            expectedTransportEpoch = epoch,
            expectedSenderNodeId = remoteNode
        )
    }

    @Test
    fun `validateActivateFrame rejects replayed nonce for same attempt`() {
        val frame = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce
        )

        service.validateActivateFrame(
            frame = frame,
            expectedLogicalLinkId = linkId,
            expectedUpgradeAttemptId = attemptId,
            expectedPhysicalLinkId = phyId,
            expectedTransportEpoch = epoch,
            expectedSenderNodeId = remoteNode
        )

        // Second submission with identical nonce
        assertThrows<HybridTransportError.ActivationError.ActivationReplayDetected> {
            service.validateActivateFrame(
                frame = frame,
                expectedLogicalLinkId = linkId,
                expectedUpgradeAttemptId = attemptId,
                expectedPhysicalLinkId = phyId,
                expectedTransportEpoch = epoch,
                expectedSenderNodeId = remoteNode
            )
        }
    }

    @Test
    fun `validateActivateFrame rejects mismatched parameters`() {
        val frame = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = ByteArray(32) { (it + 50).toByte() }
        )

        assertThrows<HybridTransportError.ActivationError.ActivationParameterMismatch> {
            service.validateActivateFrame(frame, LogicalLinkId("other-link"), attemptId, phyId, epoch, remoteNode)
        }
        assertThrows<HybridTransportError.ActivationError.ActivationParameterMismatch> {
            service.validateActivateFrame(frame, linkId, UpgradeAttemptId("other-attempt"), phyId, epoch, remoteNode)
        }
        assertThrows<HybridTransportError.ActivationError.ActivationParameterMismatch> {
            service.validateActivateFrame(frame, linkId, attemptId, PhysicalLinkId("other-phy"), epoch, remoteNode)
        }
        assertThrows<HybridTransportError.ActivationError.ActivationParameterMismatch> {
            service.validateActivateFrame(frame, linkId, attemptId, phyId, TransportEpoch(99L), remoteNode)
        }
        assertThrows<HybridTransportError.ActivationError.ActivationParameterMismatch> {
            service.validateActivateFrame(frame, linkId, attemptId, phyId, epoch, NodeId("node:v1:sha256:" + "9".repeat(64)))
        }
    }

    @Test
    fun `validateActivateAck succeeds when acknowledged and nonce matches`() {
        val ack = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce,
            acknowledged = true,
            failureReason = null
        )

        service.validateActivateAck(
            ack = ack,
            expectedLogicalLinkId = linkId,
            expectedUpgradeAttemptId = attemptId,
            expectedPhysicalLinkId = phyId,
            expectedTransportEpoch = epoch,
            expectedSenderNodeId = remoteNode,
            expectedNonce = nonce
        )
    }

    @Test
    fun `validateActivateAck rejects when acknowledged is false`() {
        val ack = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce,
            acknowledged = false,
            failureReason = "Physical link timeout"
        )

        val ex = assertThrows<HybridTransportError.ActivationError.ActivationRejected> {
            service.validateActivateAck(
                ack = ack,
                expectedLogicalLinkId = linkId,
                expectedUpgradeAttemptId = attemptId,
                expectedPhysicalLinkId = phyId,
                expectedTransportEpoch = epoch,
                expectedSenderNodeId = remoteNode,
                expectedNonce = nonce
            )
        }
        assertTrue(ex.message!!.contains("Physical link timeout"))
    }

    @Test
    fun `validateActivateAck rejects when echoed nonce does not match`() {
        val ack = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = ByteArray(32) { (it + 99).toByte() }, // mismatched nonce
            acknowledged = true,
            failureReason = null
        )

        assertThrows<HybridTransportError.ActivationError.ActivationParameterMismatch> {
            service.validateActivateAck(
                ack = ack,
                expectedLogicalLinkId = linkId,
                expectedUpgradeAttemptId = attemptId,
                expectedPhysicalLinkId = phyId,
                expectedTransportEpoch = epoch,
                expectedSenderNodeId = remoteNode,
                expectedNonce = nonce
            )
        }
    }

    @Test
    fun `DEF-SEC-03 activation frames and ACKs are emitted as TRANSPORT_UPGRADE records`() = runTest {
        val frame = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = localNode,
            activationNonce = nonce
        )
        val ack = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce,
            acknowledged = true,
            failureReason = null
        )

        service.encryptActivateFrame("session-01", frame)
        service.encryptActivateAckFrame("session-01", ack)

        assertEquals(
            listOf(SecureRecordType.TRANSPORT_UPGRADE, SecureRecordType.TRANSPORT_UPGRADE),
            fakeCore.encryptedRecordTypes
        )
    }

    @Test
    fun `DEF-SEC-03 activation receivers reject records of any other type`() = runTest {
        val frame = TransportActivateFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = localNode,
            activationNonce = nonce
        )
        val ack = TransportActivateAckFrame(
            protocolVersion = 1,
            logicalLinkId = linkId,
            upgradeAttemptId = attemptId,
            physicalLinkId = phyId,
            transportEpoch = epoch,
            senderNodeId = remoteNode,
            activationNonce = nonce,
            acknowledged = true,
            failureReason = null
        )
        val activatePlaintext = spike.hybrid.transport.contracts.TransportActivationCodec.encodeActivate(frame)
        val ackPlaintext = spike.hybrid.transport.contracts.TransportActivationCodec.encodeActivateAck(ack)

        for (wrongType in listOf(SecureRecordType.CONTROL, SecureRecordType.IDENTITY_VERIFICATION)) {
            val wrongActivate = fakeCore.encrypt("session-01", wrongType, activatePlaintext)
            val wrongAck = fakeCore.encrypt("session-01", wrongType, ackPlaintext)

            val activateEx = assertThrows<HybridTransportError.ActivationError.ActivationRejected> {
                service.decryptActivateFrame("session-01", wrongActivate)
            }
            assertTrue(activateEx.message!!.contains("Record type mismatch"), activateEx.message)

            val ackEx = assertThrows<HybridTransportError.ActivationError.ActivationRejected> {
                service.decryptActivateAckFrame("session-01", wrongAck)
            }
            assertTrue(ackEx.message!!.contains("Record type mismatch"), ackEx.message)
        }
    }
}
