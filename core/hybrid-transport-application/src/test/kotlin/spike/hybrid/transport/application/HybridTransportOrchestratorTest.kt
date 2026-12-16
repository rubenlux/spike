package spike.hybrid.transport.application

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.contracts.HybridTransportEventListener
import spike.hybrid.transport.contracts.TransportEvent
import spike.hybrid.transport.contracts.TransportEventType
import spike.hybrid.transport.contracts.TransportOperationContext
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptState
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

class HybridTransportOrchestratorTest {

    private val localNode = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
    private val remoteNode = NodeId("node:v1:sha256:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
    private val encounterId = EncounterId("enc-test-1")
    private val sessionId = SecureSessionId("sess-test-1")
    private val linkId = LogicalLinkId("ll-orch-1")

    private val crypto = FakeSessionCryptoProvider()
    private val exporter = FakeSecureSessionExporter()

    private fun createOrchestrator(
        resolver: (suspend (SecureSessionId) -> NodeId?)? = { remoteNode }
    ): HybridTransportOrchestratorImpl {
        val orch = HybridTransportOrchestratorImpl(
            localNodeId = localNode,
            secureSessionExporter = exporter,
            cryptoProvider = crypto,
            remoteNodeResolver = resolver
        )
        orch.registerAdapter(FakeTransportAdapter(
            transportType = TransportType.BLE,
            defaultSessionExporter = exporter,
            defaultCryptoProvider = crypto,
            defaultSessionId = sessionId,
            defaultRemoteNodeId = remoteNode
        ))
        orch.registerAdapter(FakeTransportAdapter(
            transportType = TransportType.WIFI_DIRECT,
            defaultSessionExporter = exporter,
            defaultCryptoProvider = crypto,
            defaultSessionId = sessionId,
            defaultRemoteNodeId = remoteNode
        ))
        return orch
    }

    @Test
    fun `full hybrid upgrade lifecycle from CONTROL_ONLY to HYBRID_ACTIVE`() = runBlocking {
        val orch = createOrchestrator()
        val emittedEvents = mutableListOf<TransportEventType>()
        orch.subscribeEvents(object : HybridTransportEventListener {
            override fun onEvent(event: TransportEvent) {
                emittedEvents.add(event.eventType)
            }
        })

        // 1. Create logical link with peers
        val controlPhyId = PhysicalLinkId("phy-ble-1")
        val link = orch.createLogicalLinkWithPeers(
            linkId = linkId,
            remoteNodeId = remoteNode,
            encounterId = encounterId,
            secureSessionId = sessionId,
            controlPhysicalLinkId = controlPhyId
        )

        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertEquals(controlPhyId, link.controlTransportId)
        assertNull(link.dataTransportId)

        // 2. Exchange capabilities
        val localFrame = orch.exchangeCapabilities(linkId)
        assertEquals(localNode, localFrame.nodeId)
        assertTrue(localFrame.supportedTransports.contains(TransportType.WIFI_DIRECT))

        // Remote peer capabilities
        orch.registerRemoteCapabilities(linkId, localFrame.copy(nodeId = remoteNode))

        // 3. Evaluate transport policy
        val policy = orch.evaluateTransportPolicy(linkId, TransportOperationContext(expectedPayloadSize = 1_000_000L))
        assertTrue(policy.upgradeRecommended)
        assertEquals(TransportType.WIFI_DIRECT, policy.preferredDataTransport)

        // 4. Request upgrade
        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        assertEquals(LogicalLinkState.UPGRADING, link.state)

        // 5. Accept upgrade
        orch.acceptUpgrade(attempt.upgradeAttemptId)

        // 6. Role resolution
        val agreement = orch.resolveTransportRoles(attempt.upgradeAttemptId)
        assertNotNull(agreement.agreedLocalRole)
        assertNotNull(agreement.agreedRemoteRole)

        // 7. Establish transport
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        assertEquals(PhysicalLinkState.PHYSICALLY_CONNECTED, phyLink.state)
        assertEquals(BindingState.UNBOUND, phyLink.bindingState)

        // 8. Bind physical link with real bidirectional wire exchange (SEC-02)
        orch.bindPhysicalLink(phyLink.physicalLinkId)
        assertEquals(PhysicalLinkState.BOUND, phyLink.state)
        assertEquals(BindingState.BOUND, phyLink.bindingState)
        assertNotNull(orch.getDataPlaneKeyMaterial(phyLink.physicalLinkId))

        // 9. Activate transport
        orch.activateTransport(phyLink.physicalLinkId)
        assertEquals(PhysicalLinkState.ACTIVE, phyLink.state)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, link.state)
        assertEquals(phyLink.physicalLinkId, link.dataTransportId)

        // Verify event emission sequence
        assertTrue(emittedEvents.contains(TransportEventType.LOGICAL_LINK_CREATED))
        assertTrue(emittedEvents.contains(TransportEventType.TRANSPORT_UPGRADE_RECOMMENDED))
        assertTrue(emittedEvents.contains(TransportEventType.TRANSPORT_PHYSICALLY_CONNECTED))
        assertTrue(emittedEvents.contains(TransportEventType.TRANSPORT_BINDING_SUCCEEDED))
        assertTrue(emittedEvents.contains(TransportEventType.TRANSPORT_ACTIVATED))
        assertTrue(emittedEvents.contains(TransportEventType.LOGICAL_LINK_HYBRID_ACTIVE))
    }

    @Test
    fun `security invariant - cannot activate physical link before binding completes`() = runBlocking {
        val orch = createOrchestrator()
        orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, PhysicalLinkId("phy-ble-1"))

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)

        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        assertEquals(PhysicalLinkState.PHYSICALLY_CONNECTED, phyLink.state)
        assertEquals(BindingState.UNBOUND, phyLink.bindingState)

        // Attempting to activate unbound transport must fail (§22, §35)
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            orch.activateTransport(phyLink.physicalLinkId)
        }
        Unit
    }

    @Test
    fun `fallback returns logical link to CONTROL_ONLY and cleans data plane keys`() = runBlocking {
        val orch = createOrchestrator()
        val controlPhyId = PhysicalLinkId("phy-ble-1")
        val link = orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, controlPhyId)

        // Perform full upgrade
        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        orch.bindPhysicalLink(phyLink.physicalLinkId)
        orch.activateTransport(phyLink.physicalLinkId)

        val epochBefore = link.transportEpoch
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, link.state)

        // Execute fallback
        orch.requestFallback(linkId, "Wi-Fi Direct link degraded")

        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertNull(link.dataTransportId)
        assertEquals(epochBefore.next(), link.transportEpoch)
        assertNull(orch.getDataPlaneKeyMaterial(phyLink.physicalLinkId))
    }

    @Test
    fun `SEC-08 - fallback from DEGRADED state properly transitions physical link`() = runBlocking {
        val orch = createOrchestrator()
        val controlPhyId = PhysicalLinkId("phy-ble-1")
        val link = orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, controlPhyId)

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        orch.bindPhysicalLink(phyLink.physicalLinkId)
        orch.activateTransport(phyLink.physicalLinkId)

        // Mark phyLink as DEGRADED
        phyLink.state = PhysicalLinkState.DEGRADED

        // Fallback must successfully transition DEGRADED -> DISCONNECTED
        orch.requestFallback(linkId, "Health monitor degraded transport")
        assertEquals(PhysicalLinkState.DISCONNECTED, phyLink.state)
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
    }

    @Test
    fun `LogicalLinkHandle routes data over data plane when active and strictly blocks data when in CONTROL_ONLY`() = runBlocking {
        val orch = createOrchestrator()
        val controlPhyId = PhysicalLinkId("phy-ble-1")
        val fakeBleConn = FakePhysicalConnection("ble-conn", controlPhyId, TransportType.BLE)
        orch.registerConnection(controlPhyId, fakeBleConn)

        orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, controlPhyId)
        val handle = orch.getLogicalLinkHandle(linkId)
        assertNotNull(handle)

        val streamId = handle!!.openDataStream()

        // 1. While in CONTROL_ONLY, sending application data is strictly rejected with zero bytes sent
        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle.sendData(streamId, byteArrayOf(1, 2, 3))
        }
        assertEquals(0, fakeBleConn.sentFrames.size) // Verify no bytes transmitted over control plane

        // 2. Upgrade to HYBRID_ACTIVE
        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        orch.bindPhysicalLink(phyLink.physicalLinkId)
        orch.activateTransport(phyLink.physicalLinkId)

        val fakeWifiConn = orch.getConnection(phyLink.physicalLinkId) as FakePhysicalConnection

        // 3. While HYBRID_ACTIVE, data is encrypted and sent over Wi-Fi Direct data plane
        handle.sendData(streamId, byteArrayOf(7, 8, 9))
        // Connection contains 3 binding handshake frames + 1 data frame
        assertEquals(4, fakeWifiConn.sentFrames.size)
        // Verify frame was sent as an encrypted DataPlaneRecord
        val record = DataPlaneRecordCodec.decode(fakeWifiConn.sentFrames.last())
        assertEquals(linkId, record.logicalLinkId)
        assertEquals(phyLink.physicalLinkId, record.physicalLinkId)

        // 4. Close handle
        handle.close("Shutdown")
        val closedLink = orch.getLogicalLink(linkId)
        assertEquals(LogicalLinkState.CLOSED, closedLink?.state)
    }

    @Test
    fun `SEC-01 - multi-stream concurrent emissions share single monotonic sequence space without collision`() = runBlocking {
        val orch = createOrchestrator()
        val controlPhyId = PhysicalLinkId("phy-ble-1")
        orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, controlPhyId)

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        orch.bindPhysicalLink(phyLink.physicalLinkId)
        orch.activateTransport(phyLink.physicalLinkId)

        val handle = orch.getLogicalLinkHandle(linkId)!!
        val streamCount = 10
        val packetsPerStream = 20
        val streams = (1..streamCount).map { handle.openDataStream() }

        // Send concurrently from 10 streams
        val jobs = streams.map { sId ->
            async {
                for (i in 1..packetsPerStream) {
                    handle.sendData(sId, "payload-$sId-$i".encodeToByteArray())
                }
            }
        }
        jobs.awaitAll()

        val wifiConn = orch.getConnection(phyLink.physicalLinkId) as FakePhysicalConnection
        val totalExpected = streamCount * packetsPerStream
        // Connection contains 3 handshake frames + data frames
        val dataFrames = wifiConn.sentFrames.drop(3)
        assertEquals(totalExpected, dataFrames.size)

        // Decode all records and verify sequences are unique and strictly in range [1..totalExpected]
        val sequences = dataFrames.map { frame ->
            DataPlaneRecordCodec.decode(frame).sequenceNumber
        }
        val uniqueSequences = sequences.toSet()
        assertEquals(totalExpected, uniqueSequences.size)
        assertEquals(1L, sequences.minOrNull())
        assertEquals(totalExpected.toLong(), sequences.maxOrNull())
    }

    @Test
    fun `SEC-02 - wire binding rejects invalid remote proof token`() = runBlocking {
        val orch = createOrchestrator()
        val link = orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, PhysicalLinkId("phy-ble-1"))

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)

        // Disable auto-responder and feed invalid proof
        val conn = orch.getConnection(phyLink.physicalLinkId) as FakePhysicalConnection
        conn.autoBindingResponder = null

        // Enqueue valid remote hello
        val remoteHello = TransportBindingCodec.encodeHello(
            spike.hybrid.transport.contracts.TransportBindHello(
                bindingProtocolVersion = 1,
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyLink.physicalLinkId,
                transportType = TransportType.WIFI_DIRECT,
                transportEpoch = link.transportEpoch,
                senderNodeId = remoteNode,
                receiverNodeId = localNode,
                bindingNonce = ByteArray(32) { 1 }
            )
        )
        conn.inQueue.add(remoteHello)

        // Enqueue invalid remote proof with wrong token
        val invalidProof = TransportBindingCodec.encodeProof(
            spike.hybrid.transport.contracts.TransportBindProof(
                logicalLinkId = linkId,
                upgradeAttemptId = attempt.upgradeAttemptId,
                physicalLinkId = phyLink.physicalLinkId,
                transportEpoch = link.transportEpoch,
                senderNodeId = remoteNode,
                bindingNonce = ByteArray(32) { 1 },
                bindingToken = ByteArray(32) { 0xFF.toByte() }
            )
        )
        conn.inQueue.add(invalidProof)

        assertThrows<HybridTransportError.BindingError.InvalidBindingToken> {
            orch.bindPhysicalLink(phyLink.physicalLinkId)
        }

        assertEquals(BindingState.BINDING_FAILED, phyLink.bindingState)
        assertEquals(PhysicalLinkState.FAILED, phyLink.state)
    }

    @Test
    fun `SEC-04 - authentic remote NodeId resolution fails fast when resolver cannot resolve identity`() = runBlocking {
        // Orchestrator without a valid resolver
        val orch = createOrchestrator(resolver = { null })

        assertThrows<HybridTransportError.EstablishmentError.UnexpectedPhysicalPeer> {
            orch.createLogicalLink(encounterId, sessionId)
        }
    }

    @Test
    fun `SEC-04 - authentic remote NodeId is populated on logical link`() = runBlocking {
        val orch = createOrchestrator(resolver = { remoteNode })
        val link = orch.createLogicalLink(encounterId, sessionId)

        assertEquals(remoteNode, link.remoteNodeId)
        assertEquals(localNode, link.localNodeId)
    }

    @Test
    fun `SEC-07 - serialized logical link lifecycle under concurrent operations`() = runBlocking {
        val orch = createOrchestrator()
        val link = orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, PhysicalLinkId("phy-ble-1"))

        // Launch concurrent capability exchanges and policy evaluations
        val jobs = (1..20).map {
            async {
                orch.exchangeCapabilities(linkId)
                orch.evaluateTransportPolicy(linkId, TransportOperationContext())
            }
        }
        val results = jobs.awaitAll()
        assertEquals(20, results.size)
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
    }

    @Test
    fun `upgrade request fails when logical link is in CREATING without control transport`() = runBlocking {
        val orch = HybridTransportOrchestratorImpl(
            localNodeId = localNode,
            secureSessionExporter = exporter,
            cryptoProvider = crypto,
            remoteNodeResolver = { remoteNode }
        )
        // Without BLE adapter or controlPhysicalLinkId, createLogicalLink leaves link in CREATING
        val link = orch.createLogicalLink(encounterId, sessionId)
        assertEquals(LogicalLinkState.CREATING, link.state)
        assertNull(link.controlTransportId)

        val error = assertThrows<HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition> {
            orch.requestUpgrade(link.logicalLinkId, TransportType.WIFI_DIRECT)
        }
        assertTrue(error.message?.contains("cannot transition from CREATING to UPGRADING") == true)
    }

    @Test
    fun `createLogicalLinkWithPeers with controlPhysicalLinkId establishes CONTROL_ONLY and enables upgrade`() = runBlocking {
        val orch = createOrchestrator()
        val controlPhyId = PhysicalLinkId("phy-ctrl-test")
        val link = orch.createLogicalLinkWithPeers(
            linkId = linkId,
            remoteNodeId = remoteNode,
            encounterId = encounterId,
            secureSessionId = sessionId,
            controlPhysicalLinkId = controlPhyId
        )
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertEquals(controlPhyId, link.controlTransportId)

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        assertNotNull(attempt)
        assertEquals(UpgradeAttemptState.PROPOSED, attempt.state)
    }
}

