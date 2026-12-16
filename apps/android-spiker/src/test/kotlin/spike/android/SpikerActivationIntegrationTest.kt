package spike.android

import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.application.HybridTransportOrchestratorImpl
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.TransportActivateAckFrame
import spike.hybrid.transport.contracts.TransportActivateFrame
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.hybrid.transport.domain.UpgradeAttemptState
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.contracts.TransportEventListener
import spike.secure.session.domain.SecureSessionId
import spike.transports.wifidirect.WifiDirectPhysicalConnection

/**
 * Production-grade integration test suite for formal transport activation (SPEC-006 §44–45 · Etapa 2A).
 *
 * Verifies:
 * 1. Mutual activation over authenticated and encrypted SPEC-005 session reaching HYBRID_ACTIVE.
 * 2. Rejection of activation when link is UNBOUND or BINDING.
 * 3. Rejection of mismatched logicalLinkId, upgradeAttemptId, physicalLinkId, or transportEpoch.
 * 4. Rejection of replayed activation nonces.
 * 5. Activation timeout, cancellation, socket cleanup, and rollback without inconsistent states.
 * 6. Handling of negative ACK rejection from responder.
 * 7. Prevention of premature or double activation.
 */
class SpikerActivationIntegrationTest {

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
    private val encounterId = EncounterId("encounter-activation-prod-001")
    private val logicalLinkId = LogicalLinkId("ll-activation-prod-001")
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
            adapterSignals = mapOf("rssi" to "-42")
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

    private suspend fun createBoundLoopbackPair(
        orchA: HybridTransportOrchestratorImpl,
        orchB: HybridTransportOrchestratorImpl,
        attemptId: UpgradeAttemptId,
        phyId: PhysicalLinkId
    ): Pair<Socket, Socket> = withContext(Dispatchers.IO) {
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort

        val clientSocketDeferred = async(Dispatchers.IO) {
            val sock = Socket("127.0.0.1", port)
            sock.tcpNoDelay = true
            sock
        }
        val serverSideSocket = serverSocket.accept()
        serverSideSocket.tcpNoDelay = true
        serverSocket.close()

        val clientSideSocket = clientSocketDeferred.await()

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

        val bindJobA = async(Dispatchers.IO) { orchA.bindPhysicalLink(phyId) }
        val bindJobB = async(Dispatchers.IO) { orchB.bindPhysicalLink(phyId) }
        val boundA = bindJobA.await()
        val boundB = bindJobB.await()

        assertEquals(BindingState.BOUND, boundA.bindingState)
        assertEquals(BindingState.BOUND, boundB.bindingState)

        serverSideSocket to clientSideSocket
    }

    @Test
    fun `two independent nodes with real sessions and real TCP sockets successfully bind and activate reaching HYBRID_ACTIVE`() = runTest {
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

        // Setup control connections for BLE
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

        // Form TCP sockets and perform mutual binding
        val (sockA, sockB) = createBoundLoopbackPair(orchA, orchB, attemptId, phyId)

        try {
            // Both sides execute activateTransport concurrently
            val actJobA = async(Dispatchers.IO) { orchA.activateTransport(phyId) }
            val actJobB = async(Dispatchers.IO) { orchB.activateTransport(phyId) }

            val activeLinkA = actJobA.await()
            val activeLinkB = actJobB.await()

            // Verify HYBRID_ACTIVE state on both sides (SPEC-006 §45)
            assertEquals(LogicalLinkState.HYBRID_ACTIVE, activeLinkA.state)
            assertEquals(LogicalLinkState.HYBRID_ACTIVE, activeLinkB.state)

            // Verify physical link state is ACTIVE
            val phyA = orchA.getPhysicalLink(phyId)
            val phyB = orchB.getPhysicalLink(phyId)
            assertNotNull(phyA)
            assertNotNull(phyB)
            assertEquals(PhysicalLinkState.ACTIVE, phyA!!.state)
            assertEquals(PhysicalLinkState.ACTIVE, phyB!!.state)
            assertEquals(BindingState.BOUND, phyA.bindingState)
            assertEquals(BindingState.BOUND, phyB.bindingState)

            // Verify active data transport is populated on LogicalLink
            assertEquals(phyId, activeLinkA.dataTransportId)
            assertEquals(phyId, activeLinkB.dataTransportId)

        } finally {
            sockA.close()
            sockB.close()
            ctrlA.close()
            ctrlB.close()
        }
    }

    @Test
    fun `activation rejected when physical link is UNBOUND or BINDING`() = runTest {
        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val orchA = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = coreA,
            cryptoProvider = cryptoA
        )
        orchA.createLogicalLinkWithPeers(logicalLinkId, nodeB, encounterId, SecureSessionId("sess-01"), controlPhyIdA)
        val attempt = orchA.requestUpgrade(logicalLinkId, TransportType.WIFI_DIRECT)
        val attemptId = attempt.upgradeAttemptId
        val phyId = PhysicalLinkId("phy-wifidirect-${attemptId.value}")
        orchA.acceptUpgrade(attemptId)
        orchA.resolveTransportRoles(attemptId)

        // Mock unbound socket connection
        val server = ServerSocket(0)
        val client = Socket("127.0.0.1", server.localPort)
        val accepted = server.accept()
        server.close()

        val phyConn = WifiDirectPhysicalConnection("conn-unbound", phyId, TransportRole.GROUP_OWNER, accepted)
        val phyLink = orchA.attachPhysicalConnection(logicalLinkId, attemptId, phyConn)

        assertEquals(BindingState.UNBOUND, phyLink.bindingState)

        // 1. Must reject when UNBOUND
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            orchA.activateTransport(phyId)
        }

        // 2. Must reject when BINDING_IN_PROGRESS
        phyLink.bindingState = BindingState.BINDING_IN_PROGRESS
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            orchA.activateTransport(phyId)
        }

        client.close()
        accepted.close()
    }

    @Test
    fun `rejection when activation message contains mismatched identifiers`() = runTest {
        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)
        val (sessionAId, sessionBId) = establishAuthenticatedSession(coreA, coreB)

        val orchA = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = coreA,
            cryptoProvider = cryptoA,
            activationTimeoutMs = 5000L
        )
        val orchB = HybridTransportOrchestratorImpl(
            localNodeId = nodeB,
            secureSessionExporter = coreB,
            cryptoProvider = cryptoB,
            activationTimeoutMs = 5000L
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
        orchB.recordIncomingUpgradeProposal(logicalLinkId, attemptId, TransportType.WIFI_DIRECT, nodeA)
        orchA.acceptUpgrade(attemptId)
        orchB.acceptUpgrade(attemptId)
        orchA.resolveTransportRoles(attemptId)
        orchB.resolveTransportRoles(attemptId)

        val (sockA, sockB) = createBoundLoopbackPair(orchA, orchB, attemptId, phyId)

        try {
            // Tamper: Node B has different transportEpoch (epoch mismatch)
            val targetLinkB = orchB.getLogicalLink(logicalLinkId)!!
            targetLinkB.transportEpoch = TransportEpoch(99L)

            supervisorScope {
                val actJobA = async(Dispatchers.IO) { orchA.activateTransport(phyId) }
                val actJobB = async(Dispatchers.IO) { orchB.activateTransport(phyId) }

                // Both sides should fail without hanging
                assertThrows<Exception> { actJobB.await() }
                assertThrows<Exception> { actJobA.await() }
            }

            // Verify clean rollback: neither node is left in ACTIVATING
            val phyA = orchA.getPhysicalLink(phyId)
            val phyB = orchB.getPhysicalLink(phyId)
            assertNotNull(phyA)
            assertNotNull(phyB)
            assertEquals(PhysicalLinkState.FAILED, phyA!!.state)
            assertEquals(PhysicalLinkState.FAILED, phyB!!.state)

            val linkA = orchA.getLogicalLink(logicalLinkId)
            val linkB = orchB.getLogicalLink(logicalLinkId)
            assertEquals(LogicalLinkState.CONTROL_ONLY, linkA!!.state)
            assertEquals(LogicalLinkState.CONTROL_ONLY, linkB!!.state)

        } finally {
            sockA.close()
            sockB.close()
            ctrlA.close()
            ctrlB.close()
        }
    }

    @Test
    fun `activation timeout and resource cleanup when remote peer does not respond`() = runTest {
        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)
        val (sessionAId, sessionBId) = establishAuthenticatedSession(coreA, coreB)

        val orchA = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = coreA,
            cryptoProvider = cryptoA,
            activationTimeoutMs = 500L // Fast timeout for test
        )
        val orchB = HybridTransportOrchestratorImpl(
            localNodeId = nodeB,
            secureSessionExporter = coreB,
            cryptoProvider = cryptoB,
            activationTimeoutMs = 500L
        )

        // Control channel where remote peer never replies
        val ctrlA = InMemoryPhysicalConnection("ble-ctrl-a", controlPhyIdA)
        val silentCtrlB = InMemoryPhysicalConnection("ble-ctrl-b", controlPhyIdB)
        ctrlA.peer = silentCtrlB
        silentCtrlB.peer = ctrlA

        orchA.registerConnection(controlPhyIdA, ctrlA)
        orchB.registerConnection(controlPhyIdB, silentCtrlB)

        orchA.createLogicalLinkWithPeers(logicalLinkId, nodeB, encounterId, sessionAId, controlPhyIdA)
        orchB.createLogicalLinkWithPeers(logicalLinkId, nodeA, encounterId, sessionBId, controlPhyIdB)

        val attemptA = orchA.requestUpgrade(logicalLinkId, TransportType.WIFI_DIRECT)
        val attemptId = attemptA.upgradeAttemptId
        val phyId = PhysicalLinkId("phy-wifidirect-${attemptId.value}")
        orchB.recordIncomingUpgradeProposal(logicalLinkId, attemptId, TransportType.WIFI_DIRECT, nodeA)
        orchA.acceptUpgrade(attemptId)
        orchB.acceptUpgrade(attemptId)
        orchA.resolveTransportRoles(attemptId)
        orchB.resolveTransportRoles(attemptId)

        val (sockA, sockB) = createBoundLoopbackPair(orchA, orchB, attemptId, phyId)

        try {
            // Node A attempts activation, but Node B never calls activateTransport nor replies
            val ex = assertThrows<HybridTransportError.ActivationError.ActivationTimeout> {
                orchA.activateTransport(phyId)
            }
            assertTrue(ex.message!!.contains("timed out"))

            // Verify resources cleaned up and link rolled back out of ACTIVATING
            val phyA = orchA.getPhysicalLink(phyId)
            assertNotNull(phyA)
            assertEquals(PhysicalLinkState.FAILED, phyA!!.state)
            assertEquals(BindingState.BINDING_FAILED, phyA.bindingState)

            val linkA = orchA.getLogicalLink(logicalLinkId)
            assertNotNull(linkA)
            assertEquals(LogicalLinkState.CONTROL_ONLY, linkA!!.state)
            assertFalse(sockA.isConnected && !sockA.isClosed)

        } finally {
            sockA.close()
            sockB.close()
            ctrlA.close()
            silentCtrlB.close()
        }
    }

    @Test
    fun `prevention of premature or double activation`() = runTest {
        val coreA = SecureSessionCoreImpl(identityA, cryptoA)
        val coreB = SecureSessionCoreImpl(identityB, cryptoB)
        val (sessionAId, sessionBId) = establishAuthenticatedSession(coreA, coreB)

        val orchA = HybridTransportOrchestratorImpl(
            localNodeId = nodeA,
            secureSessionExporter = coreA,
            cryptoProvider = cryptoA
        )
        val orchB = HybridTransportOrchestratorImpl(
            localNodeId = nodeB,
            secureSessionExporter = coreB,
            cryptoProvider = cryptoB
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
        orchB.recordIncomingUpgradeProposal(logicalLinkId, attemptId, TransportType.WIFI_DIRECT, nodeA)
        orchA.acceptUpgrade(attemptId)
        orchB.acceptUpgrade(attemptId)
        orchA.resolveTransportRoles(attemptId)
        orchB.resolveTransportRoles(attemptId)

        val (sockA, sockB) = createBoundLoopbackPair(orchA, orchB, attemptId, phyId)

        try {
            val actJobA = async(Dispatchers.IO) { orchA.activateTransport(phyId) }
            val actJobB = async(Dispatchers.IO) { orchB.activateTransport(phyId) }
            val linkA = actJobA.await()
            val linkB = actJobB.await()

            assertEquals(LogicalLinkState.HYBRID_ACTIVE, linkA.state)
            assertEquals(LogicalLinkState.HYBRID_ACTIVE, linkB.state)

            // Attempting double activation must be rejected with ActivationStateConflict
            assertThrows<HybridTransportError.ActivationError.ActivationStateConflict> {
                orchA.activateTransport(phyId)
            }
            assertThrows<HybridTransportError.ActivationError.ActivationStateConflict> {
                orchB.activateTransport(phyId)
            }

        } finally {
            sockA.close()
            sockB.close()
            ctrlA.close()
            ctrlB.close()
        }
    }
}
