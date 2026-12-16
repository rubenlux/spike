package spike.hybrid.transport.application

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.contracts.WifiDirectGroupConfigFrame
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.contracts.SecureSessionEventListener
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SecureSessionSnapshot
import spike.secure.session.domain.SessionRole
import spike.secure.session.domain.SessionState

class WifiDirectGroupConfigExchangeTest {

    private val crypto = FakeSessionCryptoProvider()

    /**
     * Minimal fake implementation of SecureSessionCore providing real AEAD authenticated
     * encryption and decryption for testing control channel exchange.
     */
    private class FakeSecureSessionCore(
        private val crypto: FakeSessionCryptoProvider,
        val sessionId: String = "session-test-01"
    ) : SecureSessionCore {
        private val sessionKey = crypto.sha256("session-key-$sessionId".encodeToByteArray())
        private var sendNonceCounter = 1L
        private var isClosed = false

        override suspend fun exportKeyMaterial(
            sessionId: String,
            label: String,
            context: ByteArray,
            length: Int
        ): ByteArray {
            val key = "$sessionId:$label:${context.joinToString("") { "%02x".format(it) }}"
            return crypto.hkdfExpand(sessionKey, key.encodeToByteArray(), length)
        }

        private fun dummySnapshot(role: SessionRole) = SecureSessionSnapshot(
            sessionId = sessionId,
            encounterId = "enc-1",
            localNodeId = "local",
            remoteNodeId = "remote",
            role = role,
            protocolVersion = 1,
            suiteId = "suite-1",
            state = SessionState.ESTABLISHED,
            keyEpoch = 0,
            recordsSent = 0,
            recordsReceived = 0,
            bytesSent = 0,
            bytesReceived = 0,
            createdAt = 0L,
            establishedAt = 0L,
            lastActivityAt = 0L,
            closedAt = null,
            failureReason = null
        )

        override suspend fun createSession(encounterId: String, remoteNodeId: String): SecureSessionSnapshot {
            return dummySnapshot(SessionRole.INITIATOR)
        }

        override suspend fun acceptSession(encounterId: String, remoteNodeId: String): SecureSessionSnapshot {
            return dummySnapshot(SessionRole.RESPONDER)
        }

        override suspend fun processHandshakeFrame(sessionId: String, frame: ByteArray): ByteArray? = null
        override suspend fun getSession(sessionId: String): SecureSessionSnapshot? = null
        override suspend fun getSessionSnapshot(sessionId: String): SecureSessionSnapshot? = null

        override suspend fun encrypt(sessionId: String, recordType: SecureRecordType, plaintext: ByteArray): ByteArray {
            if (isClosed) error("Session $sessionId is closed")
            val nonce = ByteArray(12) { i -> ((sendNonceCounter shr (i * 8)) and 0xFF).toByte() }
            sendNonceCounter++
            val aad = byteArrayOf(recordType.ordinal.toByte())
            val ciphertextWithTag = crypto.aeadEncrypt(sessionKey, nonce, plaintext, aad)
            // Wire record: [12 bytes nonce][ciphertext + 16 bytes tag]
            return nonce + ciphertextWithTag
        }

        override suspend fun decrypt(
            sessionId: String,
            secureRecordBytes: ByteArray,
            expectedRecordType: SecureRecordType
        ): ByteArray {
            if (isClosed) error("Session $sessionId is closed")
            require(secureRecordBytes.size >= 12 + 16) { "Ciphertext record too short" }
            val nonce = secureRecordBytes.copyOfRange(0, 12)
            val ciphertextWithTag = secureRecordBytes.copyOfRange(12, secureRecordBytes.size)
            val aad = byteArrayOf(expectedRecordType.ordinal.toByte())
            return crypto.aeadDecrypt(sessionKey, nonce, ciphertextWithTag, aad)
        }

        override suspend fun requestRekey(sessionId: String) {}
        override suspend fun closeSession(sessionId: String, reason: String) {
            isClosed = true
        }
        override suspend fun handleTransportLoss(sessionId: String, reason: String) {
            isClosed = true
        }
        override suspend fun recover() {}
        override fun subscribeEvents(listener: SecureSessionEventListener) {}
    }

    private val attemptId = UpgradeAttemptId("upgrade-attempt-phase2c-01")
    private val networkName = "DIRECT-Spike-Host-42"
    private val secretPassphrase = "SuperSecretWpa2Passphrase"
    private val goAddress = "192.168.49.1"
    private val goPort = 8988

    @Test
    fun `roundtrip of frame through simulated secure control channel succeeds`() = runBlocking {
        val sessionCoreA = FakeSecureSessionCore(crypto, "sess-ab")
        val sessionCoreB = FakeSecureSessionCore(crypto, "sess-ab")

        val serviceA = WifiDirectGroupConfigExchangeService(sessionCoreA)
        val serviceB = WifiDirectGroupConfigExchangeService(sessionCoreB)

        val originalFrame = WifiDirectGroupConfigFrame(
            protocolVersion = 1,
            upgradeAttemptId = attemptId,
            networkName = networkName,
            passphrase = secretPassphrase,
            groupOwnerAddress = goAddress,
            groupOwnerPort = goPort
        )

        // Simulated asynchronous BLE control pipe
        val blePipe = Channel<ByteArray>(Channel.RENDEZVOUS)

        val senderJob = launch(Dispatchers.IO) {
            val encryptedBytes = serviceA.encryptConfigFrame("sess-ab", originalFrame)
            blePipe.send(encryptedBytes)
        }

        val receivedFrame = serviceB.decryptAndValidateConfigFrame(
            sessionId = "sess-ab",
            encryptedRecord = blePipe.receive(),
            expectedUpgradeAttemptId = attemptId
        )

        senderJob.join()

        assertEquals(originalFrame, receivedFrame)
        assertEquals(originalFrame.networkName, receivedFrame.networkName)
        assertEquals(originalFrame.passphrase, receivedFrame.passphrase)
        assertEquals(originalFrame.groupOwnerAddress, receivedFrame.groupOwnerAddress)
        assertEquals(originalFrame.groupOwnerPort, receivedFrame.groupOwnerPort)
    }

    @Test
    fun `rejection of wrong upgradeAttemptId throws mismatch error without credential leakage`() = runBlocking {
        val sessionCoreA = FakeSecureSessionCore(crypto, "sess-mismatch")
        val sessionCoreB = FakeSecureSessionCore(crypto, "sess-mismatch")

        val serviceA = WifiDirectGroupConfigExchangeService(sessionCoreA)
        val serviceB = WifiDirectGroupConfigExchangeService(sessionCoreB)

        val frameWithAttemptA = WifiDirectGroupConfigFrame(
            upgradeAttemptId = UpgradeAttemptId("attempt-id-AAA"),
            networkName = networkName,
            passphrase = secretPassphrase,
            groupOwnerAddress = goAddress,
            groupOwnerPort = goPort
        )

        val encryptedBytes = serviceA.encryptConfigFrame("sess-mismatch", frameWithAttemptA)

        val expectedAttemptB = UpgradeAttemptId("attempt-id-BBB")

        val error = assertThrows<HybridTransportError.BindingError.BindingUpgradeAttemptMismatch> {
            serviceB.decryptAndValidateConfigFrame(
                sessionId = "sess-mismatch",
                encryptedRecord = encryptedBytes,
                expectedUpgradeAttemptId = expectedAttemptB
            )
        }

        assertTrue(error.message?.contains("attempt-id-AAA") == true)
        assertTrue(error.message?.contains("attempt-id-BBB") == true)
        assertFalse(error.message?.contains(secretPassphrase) == true, "Exception must never leak passphrase")
    }

    @Test
    fun `rejection of tampered ciphertext and malformed frames`() = runBlocking {
        val sessionCoreA = FakeSecureSessionCore(crypto, "sess-tamper")
        val sessionCoreB = FakeSecureSessionCore(crypto, "sess-tamper")

        val serviceA = WifiDirectGroupConfigExchangeService(sessionCoreA)
        val serviceB = WifiDirectGroupConfigExchangeService(sessionCoreB)

        val originalFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = networkName,
            passphrase = secretPassphrase,
            groupOwnerAddress = goAddress,
            groupOwnerPort = goPort
        )

        val validEncrypted = serviceA.encryptConfigFrame("sess-tamper", originalFrame)

        // 1. Tampered ciphertext byte
        val tamperedBytes = validEncrypted.clone()
        tamperedBytes[tamperedBytes.size - 5] = (tamperedBytes[tamperedBytes.size - 5].toInt() xor 0xFF).toByte()

        assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure>("Tampered AEAD ciphertext must be rejected") {
            serviceB.decryptAndValidateConfigFrame("sess-tamper", tamperedBytes, attemptId)
        }

        // 2. Truncated record
        assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure>("Truncated record must be rejected") {
            serviceB.decryptAndValidateConfigFrame("sess-tamper", ByteArray(15), attemptId)
        }
    }

    @Test
    fun `policy rejection when open group received but passphrase required`() = runBlocking {
        val sessionCoreA = FakeSecureSessionCore(crypto, "sess-policy")
        val sessionCoreB = FakeSecureSessionCore(crypto, "sess-policy")

        val serviceA = WifiDirectGroupConfigExchangeService(sessionCoreA)
        val serviceB = WifiDirectGroupConfigExchangeService(sessionCoreB)

        val openFrame = WifiDirectGroupConfigFrame(
            upgradeAttemptId = attemptId,
            networkName = networkName,
            passphrase = null,
            groupOwnerAddress = goAddress,
            groupOwnerPort = goPort
        )

        val encryptedBytes = serviceA.encryptConfigFrame("sess-policy", openFrame)

        // When allowOpenGroup = true, it succeeds
        val accepted = serviceB.decryptAndValidateConfigFrame("sess-policy", encryptedBytes, attemptId, allowOpenGroup = true)
        assertNull(accepted.passphrase)

        // When allowOpenGroup = false, it is rejected by security policy
        val error = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            serviceB.decryptAndValidateConfigFrame("sess-policy", encryptedBytes, attemptId, allowOpenGroup = false)
        }
        assertTrue(error.message?.contains("Security policy violation") == true)
    }

    @Test
    fun `cancellation and resource cleanup when control channel is aborted`() = runBlocking {
        val sessionCoreA = FakeSecureSessionCore(crypto, "sess-cancel")
        val pipe = Channel<ByteArray>(Channel.RENDEZVOUS)

        val workerJob = launch(Dispatchers.IO) {
            try {
                // Wait on pipe indefinitely
                pipe.receive()
            } catch (e: CancellationException) {
                // Expected cleanup
                pipe.close()
                sessionCoreA.closeSession("sess-cancel", "Operation cancelled")
            }
        }

        // Cancel the worker job
        workerJob.cancel()
        workerJob.join()

        assertTrue(pipe.isClosedForReceive, "Pipe should be closed after cancellation")
        assertTrue(pipe.isClosedForSend, "Pipe should be closed after cancellation")

        // Verifying session was closed and cannot encrypt anymore
        assertThrows<IllegalStateException> {
            sessionCoreA.encrypt("sess-cancel", SecureRecordType.CONTROL, "test".encodeToByteArray())
        }
    }
}
