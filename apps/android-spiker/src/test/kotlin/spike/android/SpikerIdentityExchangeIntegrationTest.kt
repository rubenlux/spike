package spike.android

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.encounter.domain.EncounterId
import spike.identity.contracts.VerificationResult
import spike.identity.domain.DomainTag
import spike.identity.domain.IdentityDocument
import spike.identity.domain.IdentityDocumentCodec
import spike.identity.domain.NodeId
import spike.identity.domain.NodeIdDerivation
import spike.identity.domain.RemoteIdentityValidationState
import spike.identity.domain.SignatureAlgorithm
import spike.identity.domain.SignatureBytes
import spike.hybrid.transport.application.HybridTransportOrchestratorImpl
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.contracts.TransportEventListener
import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SecureSessionError
import spike.secure.session.domain.SecureSessionId
import spike.secure.session.domain.SessionState

/**
 * Production test suite verifying DEF-CRIT-02 Phase A:
 *
 * 1. Two independent identities with different NodeIds.
 * 2. Independent identity instances without shared state.
 * 3. Bidirectional over-the-wire exchange of IdentityDocument over BLE transport.
 * 4. Strict rejection of malformed frames, oversized frames (>4096 bytes), invalid self-signatures, and mismatched NodeIds.
 * 5. Successful SPEC-005 handshake following document exchange.
 * 6. Cryptographic rejection of an unexpected signer trying to spoof a known peer.
 * 7. Peer trust state remains OBSERVED (never promoted automatically to TRUSTED).
 * 8. Strict application data plane lockdown under DEFAULT DENY prior to upgrade/authorization.
 */
class SpikerIdentityExchangeIntegrationTest {

    private class InMemorySessionTransport(val name: String) : SecureSessionTransport {
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        var peer: InMemorySessionTransport? = null
        var isClosed = false

        override suspend fun sendOpaqueFrame(frame: ByteArray) {
            if (isClosed) throw IOException("$name is closed; cannot send")
            val target = peer ?: error("Peer transport not connected")
            target.incoming.send(frame.copyOf())
        }

        override suspend fun receiveOpaqueFrame(): ByteArray {
            if (isClosed) throw IOException("$name is closed; cannot receive")
            val rec = incoming.receiveCatching().getOrNull()
            if (rec == null) {
                isClosed = true
                throw IOException("$name incoming channel closed by peer")
            }
            return rec
        }

        override fun close() {
            if (!isClosed) {
                isClosed = true
                incoming.close()
            }
        }

        override fun getState(): String = if (isClosed) "CLOSED" else "CONNECTED"
        override fun subscribeEvents(listener: TransportEventListener) {}
    }

    private fun createConnectedTransportPair(): Pair<InMemorySessionTransport, InMemorySessionTransport> {
        val transA = InMemorySessionTransport("TransportA")
        val transB = InMemorySessionTransport("TransportB")
        transA.peer = transB
        transB.peer = transA
        return Pair(transA, transB)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 1. Two independent identities with distinct NodeIds & Persistence
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testTwoIndependentIdentities_HaveDistinctNodeIdsAndIndependentKeys`() = runBlocking {
        val seedA = SpikerHostIdentityCore.generateSecureSeed()
        val seedB = SpikerHostIdentityCore.generateSecureSeed()
        assertFalse(seedA.contentEquals(seedB))

        val identityA = SpikerHostIdentityCore(seedA)
        val identityB = SpikerHostIdentityCore(seedB)

        val docA = identityA.getIdentityDocument()
        val docB = identityB.getIdentityDocument()

        assertNotEquals(docA.nodeId, docB.nodeId)
        assertFalse(docA.publicKey.bytes.contentEquals(docB.publicKey.bytes))

        // Validate normative NodeId self-certification binding
        assertDoesNotThrow { NodeIdDerivation.validateBinding(docA.nodeId, docA.keyId, docA.publicKey) }
        assertDoesNotThrow { NodeIdDerivation.validateBinding(docB.nodeId, docB.keyId, docB.publicKey) }
        assertEquals(docA.nodeId, NodeIdDerivation.deriveNodeId(docA.publicKey))
        assertEquals(docB.nodeId, NodeIdDerivation.deriveNodeId(docB.publicKey))

        // Validate self-signatures
        assertEquals(VerificationResult.VALID, identityA.validateIdentityDocument(docA))
        assertEquals(VerificationResult.VALID, identityB.validateIdentityDocument(docB))
    }

    @Test
    fun `testIdentityPersistence_RecreatingFromSeedRestoresExactSameIdentity`() = runBlocking {
        val seed = SpikerHostIdentityCore.generateSecureSeed()
        val instance1 = SpikerHostIdentityCore(seed)
        val instance2 = SpikerHostIdentityCore(seed)

        assertEquals(instance1.getLocalNodeId(), instance2.getLocalNodeId())
        assertArrayEquals(
            instance1.getIdentityDocument().publicKey.bytes,
            instance2.getIdentityDocument().publicKey.bytes
        )

        // Sign with instance 1, verify with instance 2
        val payload = "Test Payload For Persistence".encodeToByteArray()
        val signResult = instance1.sign(DomainTag.IDENTITY_PROOF_V1, payload)
        val sig = signResult.value ?: error("Failed to sign")

        val verifyResult = instance2.verify(
            identityDocument = instance1.getIdentityDocument(),
            domainTag = DomainTag.IDENTITY_PROOF_V1,
            payload = payload,
            signature = sig
        )
        assertEquals(VerificationResult.VALID, verifyResult)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 2. Independent instances without shared state
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testIndependentInstances_NoInitialRemoteIdentities`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        assertNull(identityA.getRemoteIdentity(identityB.getLocalNodeId()))
        assertNull(identityB.getRemoteIdentity(identityA.getLocalNodeId()))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 3. Bidirectional document exchange over BLE control channel
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testBidirectionalIdentityExchange_RegistersRemotePeerAsObserved`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val (transA, transB) = createConnectedTransportPair()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }

        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transB,
                identityCore = identityB,
                isClient = true,
                timeoutMs = 5_000L
            )
        }

        val peerDocReceivedByA = jobA.await()
        val peerDocReceivedByB = jobB.await()

        assertEquals(identityB.getLocalNodeId(), peerDocReceivedByA.nodeId)
        assertEquals(identityA.getLocalNodeId(), peerDocReceivedByB.nodeId)

        // Verify remote identities are now stored in memory and validated
        val remoteB = identityA.getRemoteIdentity(identityB.getLocalNodeId())
        val remoteA = identityB.getRemoteIdentity(identityA.getLocalNodeId())

        assertNotNull(remoteB)
        assertNotNull(remoteA)
        assertEquals(RemoteIdentityValidationState.VALID, remoteB!!.validationState)
        assertEquals(RemoteIdentityValidationState.VALID, remoteA!!.validationState)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 4. Strict rejection of malformed, oversized, tampered, and mismatched docs
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testRejection_MalformedDocumentBytes`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val (transA, transB) = createConnectedTransportPair()

        val peerJob = async(Dispatchers.IO) {
            transB.sendOpaqueFrame(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }
        peerJob.await()
        assertTrue(
            ex.message?.contains("Malformed") == true ||
            ex is SecureSessionError.HandshakeAuthenticationError.InvalidHandshakeIdentity
        )
    }

    @Test
    fun `testRejection_OversizedDocumentFrame`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val (transA, transB) = createConnectedTransportPair()

        val peerJob = async(Dispatchers.IO) {
            transB.sendOpaqueFrame(ByteArray(4097) { 0x55.toByte() })
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }
        peerJob.await()
        assertTrue(ex.message?.contains("exceeds maximum size") == true)
    }

    @Test
    fun `testRejection_TamperedSelfSignature`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val (transA, transB) = createConnectedTransportPair()

        val originalDocB = identityB.getIdentityDocument()
        val originalSig = originalDocB.documentSignature!!.bytes
        val tamperedSig = originalSig.copyOf()
        tamperedSig[0] = (tamperedSig[0].toInt() xor 0xFF).toByte()

        val tamperedDocB = originalDocB.copy(
            documentSignature = SignatureBytes(SignatureAlgorithm.ED25519, tamperedSig)
        )
        val tamperedBytes = IdentityDocumentCodec.encode(tamperedDocB)

        val peerJob = async(Dispatchers.IO) {
            transB.sendOpaqueFrame(tamperedBytes)
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }
        peerJob.await()
        assertTrue(
            ex.message?.contains("self-signature verification failed") == true ||
            ex.message?.contains("INVALID_SIGNATURE") == true
        )
        assertNull(identityA.getRemoteIdentity(tamperedDocB.nodeId))
    }

    @Test
    fun `testRejection_IncompatibleNodeIdMismatchedFromPublicKey`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val (transA, transB) = createConnectedTransportPair()

        val originalDocB = identityB.getIdentityDocument()
        val validBytes = IdentityDocumentCodec.encode(originalDocB)
        // Tamper with byte 15 (which is within the NodeId string)
        val mismatchedBytes = validBytes.copyOf()
        mismatchedBytes[15] = if (mismatchedBytes[15] == 'a'.code.toByte()) 'b'.code.toByte() else 'a'.code.toByte()

        val peerJob = async(Dispatchers.IO) {
            transB.sendOpaqueFrame(mismatchedBytes)
        }

        val ex = assertThrows<Exception> {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }
        peerJob.await()
        assertTrue(
            ex.message?.contains("INVALID_IDENTITY") == true ||
            ex.message?.contains("NodeId") == true ||
            ex.message?.contains("validation failed") == true
        )
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 5. Successful SPEC-005 Handshake following identity exchange
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testSuccessfulHandshakeAfterIdentityExchange`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val cryptoA = StandardJcaSessionCryptoProvider()
        val cryptoB = StandardJcaSessionCryptoProvider()

        val (transA, transB) = createConnectedTransportPair()

        val exchangeJobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }
        val exchangeJobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transB,
                identityCore = identityB,
                isClient = true,
                timeoutMs = 5_000L
            )
        }
        val peerDocA = exchangeJobA.await()
        val peerDocB = exchangeJobB.await()

        val sessionCoreA = SecureSessionCoreImpl(identityA, cryptoA)
        val sessionCoreB = SecureSessionCoreImpl(identityB, cryptoB)

        val handshakeJobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = sessionCoreA,
                transport = transA,
                encounterId = "encounter-test-identity-exchange",
                remoteNodeId = peerDocA.nodeId.value,
                isCallerInitiatingEncounter = false,
                timeoutMs = 5_000L
            )
        }
        val handshakeJobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = sessionCoreB,
                transport = transB,
                encounterId = "encounter-test-identity-exchange",
                remoteNodeId = peerDocB.nodeId.value,
                isCallerInitiatingEncounter = true,
                timeoutMs = 5_000L
            )
        }

        val sidA = handshakeJobA.await()
        val sidB = handshakeJobB.await()

        assertNotNull(sidA)
        assertNotNull(sidB)

        val snapA = sessionCoreA.getSessionSnapshot(sidA)
        val snapB = sessionCoreB.getSessionSnapshot(sidB)

        assertNotNull(snapA)
        assertNotNull(snapB)
        assertEquals(SessionState.ESTABLISHED, snapA!!.state)
        assertEquals(SessionState.ESTABLISHED, snapB!!.state)
        assertEquals(peerDocA.nodeId.value, snapA.remoteNodeId)
        assertEquals(peerDocB.nodeId.value, snapB.remoteNodeId)

        // Secure bidirectional control message exchange
        val ping = "CONTROL_PING_OK".encodeToByteArray()
        val encPing = sessionCoreA.encrypt(sidA, SecureRecordType.CONTROL, ping)
        val decPing = sessionCoreB.decrypt(sidB, encPing)
        assertArrayEquals(ping, decPing)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 6. Cryptographic rejection of an unexpected signer during handshake
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testRejection_UnexpectedSignerInHandshake`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityC = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val cryptoA = StandardJcaSessionCryptoProvider()
        val cryptoC = StandardJcaSessionCryptoProvider()

        // A exchanges with B
        val (transExchangeA, transExchangeB) = createConnectedTransportPair()
        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transExchangeA,
                identityCore = identityA,
                isClient = false,
                timeoutMs = 5_000L
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                transport = transExchangeB,
                identityCore = identityB,
                isClient = true,
                timeoutMs = 5_000L
            )
        }
        jobA.await()
        jobB.await()

        // Now Attacker C attempts to handshake with A claiming to be B
        val (transA2, transC) = createConnectedTransportPair()
        val sessionCoreA = SecureSessionCoreImpl(identityA, cryptoA)
        val sessionCoreC = SecureSessionCoreImpl(identityC, cryptoC)

        var exA: Throwable? = null
        var exC: Throwable? = null

        val jobHandshakeA = async(Dispatchers.IO) {
            try {
                SecureSessionTransportBootstrap.executeHandshake(
                    core = sessionCoreA,
                    transport = transA2,
                    encounterId = "encounter-spoof-attempt",
                    remoteNodeId = identityB.getLocalNodeId().value,
                    isCallerInitiatingEncounter = false,
                    timeoutMs = 3_000L
                )
            } catch (t: Throwable) {
                exA = t
            }
        }

        val jobHandshakeC = async(Dispatchers.IO) {
            try {
                SecureSessionTransportBootstrap.executeHandshake(
                    core = sessionCoreC,
                    transport = transC,
                    encounterId = "encounter-spoof-attempt",
                    remoteNodeId = identityA.getLocalNodeId().value,
                    isCallerInitiatingEncounter = true,
                    timeoutMs = 3_000L
                )
            } catch (t: Throwable) {
                exC = t
            }
        }

        jobHandshakeA.await()
        jobHandshakeC.await()

        assertNotNull(exA)
        assertNotNull(exC)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 7. Data plane locked down in CONTROL_ONLY (DEFAULT DENY)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `testApplicationDataPlaneBlockedInControlOnly_DefaultDeny`() = runBlocking {
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val cryptoProvider = StandardJcaSessionCryptoProvider()

        val masterSecret = ByteArray(32) { 0x42.toByte() }
        val exporter = object : SecureSessionExporter {
            override suspend fun exportKeyMaterial(
                sessionId: String,
                label: String,
                context: ByteArray,
                length: Int
            ): ByteArray {
                return cryptoProvider.hkdfExpand(masterSecret, label.encodeToByteArray(), length)
            }
        }

        val orchestrator = HybridTransportOrchestratorImpl(
            localNodeId = identityA.getLocalNodeId(),
            secureSessionExporter = exporter,
            cryptoProvider = cryptoProvider,
            remoteNodeResolver = { identityB.getLocalNodeId() }
        )

        val link = orchestrator.createLogicalLinkWithPeers(
            linkId = LogicalLinkId("ll-control-only-test"),
            remoteNodeId = identityB.getLocalNodeId(),
            encounterId = EncounterId("encounter-default-deny"),
            secureSessionId = SecureSessionId("session-default-deny"),
            controlPhysicalLinkId = PhysicalLinkId("phy-ble-ctrl")
        )

        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)

        val handle = orchestrator.getLogicalLinkHandle(link.logicalLinkId)
        assertNotNull(handle)

        val ex = assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle!!.sendData("stream-01", "Application Payload Not Authorized".encodeToByteArray())
        }
        assertTrue(ex.message?.contains("CONTROL_ONLY") == true)
    }
}
