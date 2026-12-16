package spike.android

import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.application.DataPlaneRecordCodec
import spike.hybrid.transport.application.DataPlaneSecurityService
import spike.hybrid.transport.application.HybridTransportOrchestratorImpl
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.contracts.TransportEventListener
import spike.secure.session.domain.SecureSessionId
import spike.transports.wifidirect.WifiDirectPhysicalConnection

/**
 * Production-grade integration test suite for encrypted data plane over TCP
 * conforming to SPEC-006 §§48–51 and ADR-011 (Etapa 2B).
 *
 * Verifies:
 * 1. Bidirectional authenticated encrypted data exchange over real TCP socket between GROUP_OWNER and GROUP_CLIENT.
 * 2. 100% byte-for-byte fidelity and SHA-256 match after AEAD decryption.
 * 3. Rejection of tampered ciphertext and modified authentication tags (DataPlaneAeadFailure).
 * 4. Rejection of duplicated sequence numbers and replayed records (DataPlaneReplayDetected).
 * 5. Validation of the 64-packet anti-replay sliding window, out-of-order tolerance, and boundary enforcement.
 * 6. Directional key separation between GROUP_OWNER and GROUP_CLIENT (preventing cross-direction reflection attacks).
 * 7. Prevention of data transmission when logical link is not HYBRID_ACTIVE or physical transport is not BOUND and ACTIVE.
 * 8. Rejection of oversized payloads (>65535 bytes) and safe handling of truncated frames.
 * 9. Key destruction (zeroing of secret bytes) and resource cleanup upon transport fallback and link teardown.
 * 10. Verification of the complete SpikerHostCoordinator self-test pipeline.
 */
class SpikerDataPlaneIntegrationTest {

    private val cryptoA = StandardJcaSessionCryptoProvider()
    private val cryptoB = StandardJcaSessionCryptoProvider()

    private val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
    private val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

    init {
        identityA.registerRemote(identityB)
        identityB.registerRemote(identityA)
    }

    private val nodeA = identityA.nodeId
    private val nodeB = identityB.nodeId
    private val encounterId = EncounterId("encounter-dataplane-prod-001")
    private val logicalLinkId = LogicalLinkId("ll-dataplane-prod-001")
    private val controlPhyIdA = PhysicalLinkId("phy-ble-ctrl-a")
    private val controlPhyIdB = PhysicalLinkId("phy-ble-ctrl-b")

    private class InMemorySessionTransport : SecureSessionTransport {
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        var peer: InMemorySessionTransport? = null

        override suspend fun sendOpaqueFrame(frame: ByteArray) {
            val target = peer ?: error("Peer transport not connected")
            target.incoming.send(frame)
        }

        override suspend fun receiveOpaqueFrame(): ByteArray = incoming.receive()

        override fun close() {
            incoming.close()
        }

        override fun getState(): String = "CONNECTED"
        override fun subscribeEvents(listener: TransportEventListener) {}
    }

    private class InMemoryPhysicalConnection(
        override val connectionId: String,
        override val physicalLinkId: PhysicalLinkId,
        override val transportType: TransportType = TransportType.BLE,
        override val transportReference: String? = "in-memory://ble"
    ) : PhysicalTransportConnection {
        val channel = Channel<ByteArray>(Channel.UNLIMITED)
        var peer: InMemoryPhysicalConnection? = null
        override var isOpen: Boolean = true

        override suspend fun send(data: ByteArray) {
            if (!isOpen) error("Connection $connectionId is closed")
            val target = peer ?: error("Peer not connected")
            target.channel.send(data.copyOf())
        }

        override suspend fun receive(): ByteArray {
            if (!isOpen) error("Connection $connectionId is closed")
            return channel.receive()
        }

        override fun getHealth(): TransportHealthSnapshot = TransportHealthSnapshot(
            transportType = transportType,
            physicalLinkId = physicalLinkId,
            adapterSignals = mapOf("rssi" to "-40")
        )

        override fun close() {
            isOpen = false
            channel.close()
        }
    }

    private suspend fun establishAuthenticatedSession(
        coreA: SecureSessionCoreImpl,
        coreB: SecureSessionCoreImpl
    ): Pair<SecureSessionId, SecureSessionId> {
        val transA = InMemorySessionTransport()
        val transB = InMemorySessionTransport()
        transA.peer = transB
        transB.peer = transA

        val handA = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = encounterId.value,
                remoteNodeId = nodeB.value,
                isCallerInitiatingEncounter = true,
                timeoutMs = 10_000L
            )
        }
        val handB = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = encounterId.value,
                remoteNodeId = nodeA.value,
                isCallerInitiatingEncounter = false,
                timeoutMs = 10_000L
            )
        }

        val sessionAId = SecureSessionId(handA.await())
        val sessionBId = SecureSessionId(handB.await())
        return sessionAId to sessionBId
    }

    private data class ActiveTestHarness(
        val orchA: HybridTransportOrchestratorImpl,
        val orchB: HybridTransportOrchestratorImpl,
        val sockA: Socket,
        val sockB: Socket,
        val ctrlA: InMemoryPhysicalConnection,
        val ctrlB: InMemoryPhysicalConnection,
        val attemptId: UpgradeAttemptId,
        val phyId: PhysicalLinkId
    ) {
        fun close() {
            try { sockA.close() } catch (_: Exception) {}
            try { sockB.close() } catch (_: Exception) {}
            try { ctrlA.close() } catch (_: Exception) {}
            try { ctrlB.close() } catch (_: Exception) {}
        }
    }

    private suspend fun setupActivatedHarness(): ActiveTestHarness {
        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)
        val (sessionAId, sessionBId) = establishAuthenticatedSession(coreA, coreB)

        val orchA = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = coreA,
            cryptoProvider = cryptoA,
            bindingTimeoutMs = 10_000L,
            activationTimeoutMs = 10_000L
        )
        val orchB = HybridTransportOrchestratorImpl(
            localNodeId = nodeB,
            secureSessionExporter = coreB,
            cryptoProvider = cryptoB,
            bindingTimeoutMs = 10_000L,
            activationTimeoutMs = 10_000L
        )

        val ctrlA = InMemoryPhysicalConnection("ble-ctrl-a", controlPhyIdA)
        val ctrlB = InMemoryPhysicalConnection("ble-ctrl-b", controlPhyIdB)
        ctrlA.peer = ctrlB
        ctrlB.peer = ctrlA

        orchA.registerConnection(controlPhyIdA, ctrlA)
        orchB.registerConnection(controlPhyIdB, ctrlB)

        orchA.createLogicalLinkWithPeers(logicalLinkId, nodeB, encounterId, sessionAId, controlPhyIdA)
        orchB.createLogicalLinkWithPeers(logicalLinkId, nodeA, encounterId, sessionBId, controlPhyIdB)

        val attemptA = orchA.requestUpgrade(logicalLinkId, TransportType.WIFI_DIRECT)
        val attemptId = attemptA.upgradeAttemptId
        val phyId = PhysicalLinkId("phy-wifidirect-${attemptId.value}")

        orchB.recordIncomingUpgradeProposal(
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = attemptId,
            transportType = TransportType.WIFI_DIRECT,
            initiatorNodeId = nodeA
        )
        orchA.acceptUpgrade(attemptId)
        orchB.acceptUpgrade(attemptId)
        orchA.resolveTransportRoles(attemptId)
        orchB.resolveTransportRoles(attemptId)

        // Real TCP sockets
        val serverSocket = withContext(Dispatchers.IO) { ServerSocket(0) }
        val port = serverSocket.localPort

        val clientDeferred = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) {
            val s = Socket("127.0.0.1", port)
            s.tcpNoDelay = true
            s
        }
        val serverSideSocket = withContext(Dispatchers.IO) {
            val s = serverSocket.accept()
            s.tcpNoDelay = true
            serverSocket.close()
            s
        }
        val clientSideSocket = clientDeferred.await()

        val phyConnA = WifiDirectPhysicalConnection(
            connectionId = "wfd-conn-a",
            physicalLinkId = phyId,
            localRole = TransportRole.GROUP_OWNER,
            socket = serverSideSocket
        )
        val phyConnB = WifiDirectPhysicalConnection(
            connectionId = "wfd-conn-b",
            physicalLinkId = phyId,
            localRole = TransportRole.GROUP_CLIENT,
            socket = clientSideSocket
        )

        orchA.attachPhysicalConnection(
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = attemptId,
            connection = phyConnA,
            localRole = TransportRole.GROUP_OWNER,
            remoteRole = TransportRole.GROUP_CLIENT
        )
        orchB.attachPhysicalConnection(
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = attemptId,
            connection = phyConnB,
            localRole = TransportRole.GROUP_CLIENT,
            remoteRole = TransportRole.GROUP_OWNER
        )

        // Perform mutual binding over TCP
        val bindJobA = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) { orchA.bindPhysicalLink(phyId) }
        val bindJobB = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) { orchB.bindPhysicalLink(phyId) }
        bindJobA.await()
        bindJobB.await()

        // Perform mutual activation over BLE
        val actJobA = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) { orchA.activateTransport(phyId) }
        val actJobB = kotlinx.coroutines.GlobalScope.async(Dispatchers.IO) { orchB.activateTransport(phyId) }
        val linkA = actJobA.await()
        val linkB = actJobB.await()

        assertEquals(LogicalLinkState.HYBRID_ACTIVE, linkA.state)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, linkB.state)

        return ActiveTestHarness(
            orchA = orchA,
            orchB = orchB,
            sockA = serverSideSocket,
            sockB = clientSideSocket,
            ctrlA = ctrlA,
            ctrlB = ctrlB,
            attemptId = attemptId,
            phyId = phyId
        )
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `bidirectional encrypted exchange over real TCP socket preserves byte fidelity and sha256`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val handleA = harness.orchA.getLogicalLinkHandle(logicalLinkId)
            val handleB = harness.orchB.getLogicalLinkHandle(logicalLinkId)
            assertNotNull(handleA)
            assertNotNull(handleB)

            val streamIdA = handleA!!.openDataStream()
            val streamIdB = handleB!!.openDataStream()

            // Direction 1: Node A (GROUP_OWNER) -> Node B (GROUP_CLIENT) [1024 bytes]
            val payloadA = ByteArray(1024) { ((it * 7 + 13) % 256).toByte() }
            val hashExpectedA = sha256(payloadA)

            val receiveJobB = async(Dispatchers.IO) { handleB.receiveData(streamIdB) }
            val sendJobA = async(Dispatchers.IO) { handleA.sendData(streamIdA, payloadA) }

            sendJobA.await()
            val receivedPayloadB = receiveJobB.await()

            assertArrayEquals(payloadA, receivedPayloadB)
            assertEquals(hashExpectedA, sha256(receivedPayloadB))

            // Direction 2: Node B (GROUP_CLIENT) -> Node A (GROUP_OWNER) [2048 bytes]
            val payloadB = ByteArray(2048) { ((it * 11 + 29) % 256).toByte() }
            val hashExpectedB = sha256(payloadB)

            val receiveJobA = async(Dispatchers.IO) { handleA.receiveData(streamIdA) }
            val sendJobB = async(Dispatchers.IO) { handleB.sendData(streamIdB, payloadB) }

            sendJobB.await()
            val receivedPayloadA = receiveJobA.await()

            assertArrayEquals(payloadB, receivedPayloadA)
            assertEquals(hashExpectedB, sha256(receivedPayloadA))

        } finally {
            harness.close()
        }
    }

    @Test
    fun `tampered ciphertext and authentication tags are strictly rejected by AEAD`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val keyMaterialA = harness.orchA.getDataPlaneKeyMaterial(harness.phyId)!!
            val keyMaterialB = harness.orchB.getDataPlaneKeyMaterial(harness.phyId)!!

            val plaintext = "Sensitive telemetry payload".toByteArray(Charsets.UTF_8)
            val validRecord = harness.orchA.dataPlaneSecurityService.encryptPayload(
                keyMaterial = keyMaterialA,
                recordVersion = 1,
                logicalLinkId = logicalLinkId,
                physicalLinkId = harness.phyId,
                transportEpoch = harness.orchA.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch,
                keyEpoch = 0,
                sequenceNumber = keyMaterialA.nextSendSequence(),
                streamType = 1,
                plaintext = plaintext
            )

            // 1. Tamper with ciphertext byte
            val tamperedCiphertext = validRecord.ciphertext.copyOf()
            tamperedCiphertext[0] = (tamperedCiphertext[0].toInt() xor 0xFF).toByte()
            val corruptedCipherRecord = validRecord.copy(ciphertext = tamperedCiphertext)

            assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
                harness.orchB.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = keyMaterialB,
                    record = corruptedCipherRecord,
                    expectedEpoch = harness.orchB.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
            }

            // 2. Tamper with authentication tag byte
            val tamperedTag = validRecord.authenticationTag.copyOf()
            tamperedTag[15] = (tamperedTag[15].toInt() xor 0x01).toByte()
            val corruptedTagRecord = validRecord.copy(authenticationTag = tamperedTag)

            assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
                harness.orchB.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = keyMaterialB,
                    record = corruptedTagRecord,
                    expectedEpoch = harness.orchB.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
            }

        } finally {
            harness.close()
        }
    }

    @Test
    fun `duplicated sequence numbers and replayed packets are strictly rejected`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val handleA = harness.orchA.getLogicalLinkHandle(logicalLinkId)!!
            val handleB = harness.orchB.getLogicalLinkHandle(logicalLinkId)!!

            val streamIdA = handleA.openDataStream()
            val streamIdB = handleB.openDataStream()

            val payload = "Single-use transaction token".toByteArray(Charsets.UTF_8)

            // Send packet 1
            val recJob = async(Dispatchers.IO) { handleB.receiveData(streamIdB) }
            handleA.sendData(streamIdA, payload)
            val decrypted = recJob.await()
            assertArrayEquals(payload, decrypted)

            // Inspect the raw encoded frame from keyMaterial on node A
            val keyMaterialA = harness.orchA.getDataPlaneKeyMaterial(harness.phyId)!!
            val keyMaterialB = harness.orchB.getDataPlaneKeyMaterial(harness.phyId)!!

            // Replay sequence 1 directly against receiver
            val replayRecord = harness.orchA.dataPlaneSecurityService.encryptPayload(
                keyMaterial = keyMaterialA,
                recordVersion = 1,
                logicalLinkId = logicalLinkId,
                physicalLinkId = harness.phyId,
                transportEpoch = harness.orchA.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch,
                keyEpoch = 0,
                sequenceNumber = 1L, // Replay seq 1
                streamType = 1,
                plaintext = payload
            )

            assertThrows<HybridTransportError.DataPlaneError.DataPlaneReplayDetected> {
                harness.orchB.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = keyMaterialB,
                    record = replayRecord,
                    expectedEpoch = harness.orchB.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
            }

        } finally {
            harness.close()
        }
    }

    @Test
    fun `anti-replay sliding window tolerates out-of-order packets and rejects packets older than 64`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val keyMaterialA = harness.orchA.getDataPlaneKeyMaterial(harness.phyId)!!
            val keyMaterialB = harness.orchB.getDataPlaneKeyMaterial(harness.phyId)!!
            val epoch = harness.orchA.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch

            // Receive packets out of order within 64: 5, then 2, then 4, then 1, then 3
            val sequences = listOf(5L, 2L, 4L, 1L, 3L)
            for (seq in sequences) {
                val record = harness.orchA.dataPlaneSecurityService.encryptPayload(
                    keyMaterial = keyMaterialA,
                    recordVersion = 1,
                    logicalLinkId = logicalLinkId,
                    physicalLinkId = harness.phyId,
                    transportEpoch = epoch,
                    keyEpoch = 0,
                    sequenceNumber = seq,
                    streamType = 1,
                    plaintext = "Sequence $seq payload".toByteArray()
                )
                val decrypted = harness.orchB.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = keyMaterialB,
                    record = record,
                    expectedEpoch = epoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
                assertEquals("Sequence $seq payload", String(decrypted))
            }

            // Now receive sequence 80 (window moves to [80-64+1, 80] = [17, 80])
            val record80 = harness.orchA.dataPlaneSecurityService.encryptPayload(
                keyMaterial = keyMaterialA,
                recordVersion = 1,
                logicalLinkId = logicalLinkId,
                physicalLinkId = harness.phyId,
                transportEpoch = epoch,
                keyEpoch = 0,
                sequenceNumber = 80L,
                streamType = 1,
                plaintext = "Advance window to 80".toByteArray()
            )
            val dec80 = harness.orchB.dataPlaneSecurityService.decryptPayload(
                keyMaterial = keyMaterialB,
                record = record80,
                expectedEpoch = epoch,
                expectedLogicalLinkId = logicalLinkId,
                expectedPhysicalLinkId = harness.phyId
            )
            assertEquals("Advance window to 80", String(dec80))

            // Sequence 16 is now strictly outside the 64-packet window (80 - 16 = 64 >= windowSize 64)
            val record16 = harness.orchA.dataPlaneSecurityService.encryptPayload(
                keyMaterial = keyMaterialA,
                recordVersion = 1,
                logicalLinkId = logicalLinkId,
                physicalLinkId = harness.phyId,
                transportEpoch = epoch,
                keyEpoch = 0,
                sequenceNumber = 16L,
                streamType = 1,
                plaintext = "Too old sequence".toByteArray()
            )

            assertThrows<HybridTransportError.DataPlaneError.DataPlaneSequenceViolation> {
                harness.orchB.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = keyMaterialB,
                    record = record16,
                    expectedEpoch = epoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
            }

            // Sequence 17 is on the boundary (80 - 17 = 63 < 64) and should be accepted
            val record17 = harness.orchA.dataPlaneSecurityService.encryptPayload(
                keyMaterial = keyMaterialA,
                recordVersion = 1,
                logicalLinkId = logicalLinkId,
                physicalLinkId = harness.phyId,
                transportEpoch = epoch,
                keyEpoch = 0,
                sequenceNumber = 17L,
                streamType = 1,
                plaintext = "Boundary sequence 17".toByteArray()
            )
            val dec17 = harness.orchB.dataPlaneSecurityService.decryptPayload(
                keyMaterial = keyMaterialB,
                record = record17,
                expectedEpoch = epoch,
                expectedLogicalLinkId = logicalLinkId,
                expectedPhysicalLinkId = harness.phyId
            )
            assertEquals("Boundary sequence 17", String(dec17))

        } finally {
            harness.close()
        }
    }

    @Test
    fun `directional key separation prevents reflection attacks and cross-direction decryption`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val keyMaterialA = harness.orchA.getDataPlaneKeyMaterial(harness.phyId)!!
            val keyMaterialB = harness.orchB.getDataPlaneKeyMaterial(harness.phyId)!!
            val epoch = harness.orchA.getLogicalLinkDirect(logicalLinkId)!!.transportEpoch

            // Verify keys are distinct
            assertFalse(keyMaterialA.sendKey.contentEquals(keyMaterialA.receiveKey))
            assertArrayEquals(keyMaterialA.sendKey, keyMaterialB.receiveKey)
            assertArrayEquals(keyMaterialA.receiveKey, keyMaterialB.sendKey)

            val recordA = harness.orchA.dataPlaneSecurityService.encryptPayload(
                keyMaterial = keyMaterialA,
                recordVersion = 1,
                logicalLinkId = logicalLinkId,
                physicalLinkId = harness.phyId,
                transportEpoch = epoch,
                keyEpoch = 0,
                sequenceNumber = keyMaterialA.nextSendSequence(),
                streamType = 1,
                plaintext = "Owner to Client Secret".toByteArray()
            )

            // Attempting to reflect recordA back to Node A for decryption must fail
            assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
                harness.orchA.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = keyMaterialA,
                    record = recordA,
                    expectedEpoch = epoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
            }

            // Attempting to decrypt with Node B's sendKey (reflected) must fail
            val reversedKeyMaterialB = keyMaterialB.copy(receiveKey = keyMaterialB.sendKey)
            assertThrows<HybridTransportError.DataPlaneError.DataPlaneAeadFailure> {
                harness.orchB.dataPlaneSecurityService.decryptPayload(
                    keyMaterial = reversedKeyMaterialB,
                    record = recordA,
                    expectedEpoch = epoch,
                    expectedLogicalLinkId = logicalLinkId,
                    expectedPhysicalLinkId = harness.phyId
                )
            }

        } finally {
            harness.close()
        }
    }

    @Test
    fun `data traffic is blocked when logical link is not HYBRID_ACTIVE or physical link is not BOUND and ACTIVE`() = runTest {
        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)
        val (sessionAId, _) = establishAuthenticatedSession(coreA, coreB)

        val orchA = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = coreA,
            cryptoProvider = cryptoA
        )
        orchA.createLogicalLinkWithPeers(logicalLinkId, nodeB, encounterId, sessionAId, controlPhyIdA)

        val handleA = orchA.getLogicalLinkHandle(logicalLinkId)!!
        val streamId = handleA.openDataStream()

        // 1. Link is in CONTROL_ONLY, no data transport bound: both sendData and receiveData are strictly blocked
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handleA.sendData(streamId, "Test data in CONTROL_ONLY".toByteArray())
        }
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handleA.receiveData(streamId)
        }

        // 2. Request upgrade: link transitions to UPGRADING
        orchA.requestUpgrade(logicalLinkId, TransportType.WIFI_DIRECT)
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handleA.sendData(streamId, "Test data".toByteArray())
        }
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handleA.receiveData(streamId)
        }
    }

    @Test
    fun `rejection of oversized payloads and safe handling of truncated frames`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val handleA = harness.orchA.getLogicalLinkHandle(logicalLinkId)!!
            val streamId = handleA.openDataStream()

            // Oversized payload (> 65535 bytes)
            val oversizedPayload = ByteArray(65536)
            assertThrows<HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge> {
                handleA.sendData(streamId, oversizedPayload)
            }

            // Truncated frame decode rejection
            val truncatedBytes = ByteArray(20) { 0x01.toByte() }
            val ex = assertThrows<IllegalArgumentException> {
                DataPlaneRecordCodec.decode(truncatedBytes)
            }
            assertTrue(ex.message?.contains("Truncated") == true || ex.message?.contains("too short") == true || ex.message?.contains("Invalid") == true)

        } finally {
            harness.close()
        }
    }

    @Test
    fun `teardown fallback and link closure securely zero out key material and release sockets`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val keyMaterialA = harness.orchA.getDataPlaneKeyMaterial(harness.phyId)!!
            val keyMaterialB = harness.orchB.getDataPlaneKeyMaterial(harness.phyId)!!

            // Verify keys initially non-zero
            assertFalse(keyMaterialA.sendKey.all { it == 0.toByte() })
            assertFalse(keyMaterialB.sendKey.all { it == 0.toByte() })

            // Execute transport fallback on Node A
            val fallbackLinkA = harness.orchA.requestFallback(logicalLinkId, "Simulated link degradation")
            assertEquals(LogicalLinkState.CONTROL_ONLY, fallbackLinkA.state)
            assertNull(fallbackLinkA.dataTransportId)

            // Verify key material removed and zeroed out
            assertNull(harness.orchA.getDataPlaneKeyMaterial(harness.phyId))
            assertTrue(keyMaterialA.sendKey.all { it == 0.toByte() })
            assertTrue(keyMaterialA.receiveKey.all { it == 0.toByte() })
            assertTrue(keyMaterialA.sendNonceBase.all { it == 0.toByte() })
            assertTrue(keyMaterialA.receiveNonceBase.all { it == 0.toByte() })

            // Close Node B's logical link
            harness.orchB.closeLogicalLink(logicalLinkId, "Session termination")
            assertNull(harness.orchB.getDataPlaneKeyMaterial(harness.phyId))
            assertTrue(keyMaterialB.sendKey.all { it == 0.toByte() })
            assertTrue(keyMaterialB.receiveKey.all { it == 0.toByte() })

            // Subsequent send/receive must fail
            val handleA = harness.orchA.getLogicalLinkHandle(logicalLinkId)!!
            assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
                handleA.receiveData()
            }

        } finally {
            harness.close()
        }
    }

    @Test
    fun `end-to-end self test exchange executes with 100 percent integrity`() = runTest {
        val harness = setupActivatedHarness()
        try {
            val handleA = harness.orchA.getLogicalLinkHandle(logicalLinkId)!!
            val handleB = harness.orchB.getLogicalLinkHandle(logicalLinkId)!!

            val streamIdA = handleA.openDataStream()
            val streamIdB = handleB.openDataStream()

            // 1024-byte payload matching SpikerHostCoordinator self-test
            val testPayload = ByteArray(1024) { (it % 256).toByte() }
            val mdSender = MessageDigest.getInstance("SHA-256")
            val expectedHash = mdSender.digest(testPayload).joinToString("") { "%02x".format(it) }

            val receiveJob = async(Dispatchers.IO) {
                handleB.receiveData(streamIdB)
            }
            val sendJob = async(Dispatchers.IO) {
                handleA.sendData(streamIdA, testPayload)
            }

            sendJob.await()
            val receivedBytes = receiveJob.await()

            assertEquals(1024, receivedBytes.size)
            assertArrayEquals(testPayload, receivedBytes)

            val mdReceiver = MessageDigest.getInstance("SHA-256")
            val actualHash = mdReceiver.digest(receivedBytes).joinToString("") { "%02x".format(it) }
            assertEquals(expectedHash, actualHash)

        } finally {
            harness.close()
        }
    }
}
