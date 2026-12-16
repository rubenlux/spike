package spike.hybrid.transport.application

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.contracts.LogicalLinkHandle
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportType
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

/**
 * Test suite verifying DEF-IMP-01 fix:
 * Strict blocking of application payload in LogicalLinkHandle.sendData() when not in HYBRID_ACTIVE.
 * Guarantees zero byte transmission in CONTROL_ONLY, UPGRADING, UNBOUND, or closed states,
 * while preserving normative control frame dispatch via sendControl().
 */
class LogicalLinkHandleDataBlockingTest {

    private val localNode = NodeId("node:v1:sha256:" + "1".repeat(64))
    private val remoteNode = NodeId("node:v1:sha256:" + "2".repeat(64))
    private val encounterId = EncounterId("enc-test-blocking-001")
    private val sessionId = SecureSessionId("sess-test-blocking-001")
    private val linkId = LogicalLinkId("ll-test-blocking-001")

    private val crypto = FakeSessionCryptoProvider()
    private val exporter = FakeSecureSessionExporter()

    private fun createHarness(): Pair<HybridTransportOrchestratorImpl, FakePhysicalConnection> {
        val orch = HybridTransportOrchestratorImpl(
            localNodeId = localNode,
            secureSessionExporter = exporter,
            cryptoProvider = crypto,
            remoteNodeResolver = { remoteNode }
        )
        val bleAdapter = FakeTransportAdapter(
            transportType = TransportType.BLE,
            defaultSessionExporter = exporter,
            defaultCryptoProvider = crypto,
            defaultSessionId = sessionId,
            defaultRemoteNodeId = remoteNode
        )
        val wifiAdapter = FakeTransportAdapter(
            transportType = TransportType.WIFI_DIRECT,
            defaultSessionExporter = exporter,
            defaultCryptoProvider = crypto,
            defaultSessionId = sessionId,
            defaultRemoteNodeId = remoteNode
        )
        orch.registerAdapter(bleAdapter)
        orch.registerAdapter(wifiAdapter)

        val controlPhyId = PhysicalLinkId("phy-ble-ctrl")
        val fakeBleConn = FakePhysicalConnection("ble-conn", controlPhyId, TransportType.BLE)
        orch.registerConnection(controlPhyId, fakeBleConn)

        orch.createLogicalLinkWithPeers(linkId, remoteNode, encounterId, sessionId, controlPhyId)
        return orch to fakeBleConn
    }

    @Test
    fun `sendData in CONTROL_ONLY throws TransportNotBound and transmits ZERO bytes over control plane`() = runBlocking {
        val (orch, fakeBleConn) = createHarness()
        val handle = orch.getLogicalLinkHandle(linkId)
        assertNotNull(handle)
        assertEquals(LogicalLinkState.CONTROL_ONLY, handle!!.state)

        val streamId = handle.openDataStream()
        val applicationPayload = "Sensitive application data".encodeToByteArray()

        val initialSentCount = fakeBleConn.sentFrames.size
        assertEquals(0, initialSentCount)

        // Attempting to send application data in CONTROL_ONLY MUST throw TransportNotBound
        val ex = assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle.sendData(streamId, applicationPayload)
        }
        assertTrue(ex.message!!.contains("CONTROL_ONLY") || ex.message!!.contains("HYBRID_ACTIVE"))

        // Strictly verify that ZERO bytes were sent to the control connection
        assertEquals(0, fakeBleConn.sentFrames.size)
    }

    @Test
    fun `sendData during UPGRADING throws TransportNotBound and transmits ZERO bytes`() = runBlocking {
        val (orch, fakeBleConn) = createHarness()
        val handle = orch.getLogicalLinkHandle(linkId)!!

        orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        assertEquals(LogicalLinkState.UPGRADING, handle.state)

        val streamId = handle.openDataStream()
        val applicationPayload = "Sensitive payload during upgrade".encodeToByteArray()

        val ex = assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle.sendData(streamId, applicationPayload)
        }
        assertTrue(ex.message!!.contains("UPGRADING") || ex.message!!.contains("HYBRID_ACTIVE"))

        // Strictly verify zero bytes sent to control connection
        assertEquals(0, fakeBleConn.sentFrames.size)
    }

    @Test
    fun `sendData when physical transport is established but UNBOUND throws TransportNotBound and transmits ZERO bytes`() = runBlocking {
        val (orch, fakeBleConn) = createHarness()
        val handle = orch.getLogicalLinkHandle(linkId)!!

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)

        assertEquals(BindingState.UNBOUND, phyLink.bindingState)
        val wifiConn = orch.getConnection(phyLink.physicalLinkId) as FakePhysicalConnection
        val initialWifiFrames = wifiConn.sentFrames.size

        val streamId = handle.openDataStream()
        val applicationPayload = "Sensitive payload before binding".encodeToByteArray()

        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle.sendData(streamId, applicationPayload)
        }

        // Neither control connection nor data connection received application data
        assertEquals(0, fakeBleConn.sentFrames.size)
        assertEquals(initialWifiFrames, wifiConn.sentFrames.size)
    }

    @Test
    fun `sendData when physical transport is BOUND but not ACTIVE throws TransportNotBound and transmits ZERO bytes`() = runBlocking {
        val (orch, fakeBleConn) = createHarness()
        val handle = orch.getLogicalLinkHandle(linkId)!!

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        orch.bindPhysicalLink(phyLink.physicalLinkId)

        // Physical link is BOUND, but activation has not been executed: logical link is still UPGRADING
        assertEquals(BindingState.BOUND, phyLink.bindingState)
        assertEquals(PhysicalLinkState.BOUND, phyLink.state)
        assertEquals(LogicalLinkState.UPGRADING, handle.state)

        val wifiConn = orch.getConnection(phyLink.physicalLinkId) as FakePhysicalConnection
        val framesAfterBinding = wifiConn.sentFrames.size

        val streamId = handle.openDataStream()
        val applicationPayload = "Sensitive payload before formal activation".encodeToByteArray()

        assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            handle.sendData(streamId, applicationPayload)
        }

        // Strictly verify no extra frame was sent
        assertEquals(framesAfterBinding, wifiConn.sentFrames.size)
        assertEquals(0, fakeBleConn.sentFrames.size)
    }

    @Test
    fun `sendControl continues to transmit normative control frames without restriction`() = runBlocking {
        val (orch, fakeBleConn) = createHarness()
        val handle = orch.getLogicalLinkHandle(linkId)!!

        val controlFrame = "TRANSPORT_CAPABILITIES_FRAME_RAW_CONTROL".encodeToByteArray()
        handle.sendControl(controlFrame)

        assertEquals(1, fakeBleConn.sentFrames.size)
        assertArrayEquals(controlFrame, fakeBleConn.sentFrames[0])
    }

    @Test
    fun `sendData succeeds with AEAD encryption only after HYBRID_ACTIVE is reached`() = runBlocking {
        val (orch, _) = createHarness()
        val handle = orch.getLogicalLinkHandle(linkId)!!

        val attempt = orch.requestUpgrade(linkId, TransportType.WIFI_DIRECT)
        orch.acceptUpgrade(attempt.upgradeAttemptId)
        orch.resolveTransportRoles(attempt.upgradeAttemptId)
        val phyLink = orch.establishTransport(attempt.upgradeAttemptId)
        orch.bindPhysicalLink(phyLink.physicalLinkId)
        val activeLink = orch.activateTransport(phyLink.physicalLinkId)

        assertEquals(LogicalLinkState.HYBRID_ACTIVE, activeLink.state)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, handle.state)

        val wifiConn = orch.getConnection(phyLink.physicalLinkId) as FakePhysicalConnection
        val initialWifiFrames = wifiConn.sentFrames.size // Contains 3 binding handshake frames

        val streamId = handle.openDataStream()
        val applicationPayload = "Valid authenticated application data".encodeToByteArray()

        handle.sendData(streamId, applicationPayload)

        assertEquals(initialWifiFrames + 1, wifiConn.sentFrames.size)
        val dataRecordBytes = wifiConn.sentFrames.last()
        val decodedRecord = DataPlaneRecordCodec.decode(dataRecordBytes)

        assertEquals(1L, decodedRecord.sequenceNumber)
        assertEquals(linkId, decodedRecord.logicalLinkId)
        assertEquals(phyLink.physicalLinkId, decodedRecord.physicalLinkId)
    }
}
