package spike.hybrid.transport.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.encounter.domain.EncounterId
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

class LogicalLinkLifecycleTest {

    private val service = LogicalLinkLifecycleService()
    private val linkId = LogicalLinkId("ll-test-1")
    private val localNode = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
    private val remoteNode = NodeId("node:v1:sha256:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
    private val encounterId = EncounterId("enc-test-1")
    private val sessionId = SecureSessionId("sess-test-1")

    private fun createLink(): LogicalLink = service.create(
        logicalLinkId = linkId,
        localNodeId = localNode,
        remoteNodeId = remoteNode,
        encounterId = encounterId,
        secureSessionId = sessionId
    )

    @Test
    fun `new logical link starts in CREATING state with initial epoch`() {
        val link = createLink()
        assertEquals(LogicalLinkState.CREATING, link.state)
        assertEquals(TransportEpoch.initial(), link.transportEpoch)
        assertEquals(0L, link.transportEpoch.value)
        assertNull(link.controlTransportId)
        assertNull(link.dataTransportId)
        assertTrue(link.availableTransportIds.isEmpty())
        assertNull(link.failureReason)
    }

    @Test
    fun `establishControl transitions from CREATING to CONTROL_ONLY`() {
        val link = createLink()
        val controlId = PhysicalLinkId("phy-ble-1")

        service.establishControl(link, controlId)

        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertEquals(controlId, link.controlTransportId)
        assertTrue(link.availableTransportIds.contains(controlId))
    }

    @Test
    fun `establishControl fails when not in CREATING state`() {
        val link = createLink()
        val controlId = PhysicalLinkId("phy-ble-1")
        service.establishControl(link, controlId)

        assertThrows<HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition> {
            service.establishControl(link, PhysicalLinkId("phy-ble-2"))
        }
    }

    @Test
    fun `successful upgrade flow transitions CONTROL_ONLY to UPGRADING to HYBRID_ACTIVE`() {
        val link = createLink()
        val controlId = PhysicalLinkId("phy-ble-1")
        val dataId = PhysicalLinkId("phy-wifi-1")

        service.establishControl(link, controlId)
        service.requestUpgrade(link)
        assertEquals(LogicalLinkState.UPGRADING, link.state)

        service.completeUpgrade(link, dataId)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, link.state)
        assertEquals(dataId, link.dataTransportId)
        assertTrue(link.availableTransportIds.contains(controlId))
        assertTrue(link.availableTransportIds.contains(dataId))
    }

    @Test
    fun `failed upgrade returns from UPGRADING to CONTROL_ONLY`() {
        val link = createLink()
        service.establishControl(link, PhysicalLinkId("phy-ble-1"))
        service.requestUpgrade(link)

        service.cancelOrFailUpgrade(link)
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertNull(link.dataTransportId)
    }

    @Test
    fun `degraded lifecycle from HYBRID_ACTIVE and recovery`() {
        val link = createLink()
        val controlId = PhysicalLinkId("phy-ble-1")
        val dataId = PhysicalLinkId("phy-wifi-1")

        service.establishControl(link, controlId)
        service.requestUpgrade(link)
        service.completeUpgrade(link, dataId)

        service.markDegraded(link, "High packet loss")
        assertEquals(LogicalLinkState.DEGRADED, link.state)
        assertEquals("High packet loss", link.failureReason)

        service.recoverDegraded(link)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, link.state)
        assertNull(link.failureReason)
    }

    @Test
    fun `fallback unsets data transport and increments transportEpoch`() {
        val link = createLink()
        val controlId = PhysicalLinkId("phy-ble-1")
        val dataId = PhysicalLinkId("phy-wifi-1")

        service.establishControl(link, controlId)
        service.requestUpgrade(link)
        service.completeUpgrade(link, dataId)

        val epochBefore = link.transportEpoch
        service.startFallback(link, "Wi-Fi link dropped")
        assertEquals(LogicalLinkState.FALLING_BACK, link.state)

        service.completeFallback(link)
        assertEquals(LogicalLinkState.CONTROL_ONLY, link.state)
        assertNull(link.dataTransportId)
        assertFalse(link.availableTransportIds.contains(dataId))
        assertTrue(link.availableTransportIds.contains(controlId))
        assertEquals(epochBefore.next(), link.transportEpoch)
    }

    @Test
    fun `switch transitions through SWITCHING to HYBRID_ACTIVE and increments transportEpoch`() {
        val link = createLink()
        val controlId = PhysicalLinkId("phy-ble-1")
        val dataId1 = PhysicalLinkId("phy-wifi-1")
        val dataId2 = PhysicalLinkId("phy-wifi-2")

        service.establishControl(link, controlId)
        service.requestUpgrade(link)
        service.completeUpgrade(link, dataId1)

        val epochBefore = link.transportEpoch
        service.requestSwitch(link)
        assertEquals(LogicalLinkState.SWITCHING, link.state)

        service.completeSwitch(link, dataId2)
        assertEquals(LogicalLinkState.HYBRID_ACTIVE, link.state)
        assertEquals(dataId2, link.dataTransportId)
        assertFalse(link.availableTransportIds.contains(dataId1))
        assertTrue(link.availableTransportIds.contains(dataId2))
        assertEquals(epochBefore.next(), link.transportEpoch)
    }

    @Test
    fun `failSwitch transitions to FALLING_BACK if fallbackViable is true`() {
        val link = createLink()
        service.establishControl(link, PhysicalLinkId("phy-ble-1"))
        service.requestUpgrade(link)
        service.completeUpgrade(link, PhysicalLinkId("phy-wifi-1"))

        service.requestSwitch(link)
        service.failSwitch(link, fallbackViable = true, reason = "New Wi-Fi connection timed out")

        assertEquals(LogicalLinkState.FALLING_BACK, link.state)
        assertEquals("New Wi-Fi connection timed out", link.failureReason)
    }

    @Test
    fun `failSwitch transitions to FAILED if fallbackViable is false`() {
        val link = createLink()
        service.establishControl(link, PhysicalLinkId("phy-ble-1"))
        service.requestUpgrade(link)
        service.completeUpgrade(link, PhysicalLinkId("phy-wifi-1"))

        service.requestSwitch(link)
        service.failSwitch(link, fallbackViable = false, reason = "Control plane also severed")

        assertEquals(LogicalLinkState.FAILED, link.state)
        assertEquals("Control plane also severed", link.failureReason)
    }

    @Test
    fun `closing and closed lifecycle`() {
        val link = createLink()
        service.establishControl(link, PhysicalLinkId("phy-ble-1"))

        service.startClosing(link, "Node shutdown")
        assertEquals(LogicalLinkState.CLOSING, link.state)

        service.close(link)
        assertEquals(LogicalLinkState.CLOSED, link.state)

        assertThrows<HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition> {
            service.startClosing(link, "Again")
        }
    }

    @Test
    fun `terminal link cannot fail again`() {
        val link = createLink()
        service.fail(link, "Initial failure")
        assertEquals(LogicalLinkState.FAILED, link.state)

        assertThrows<HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition> {
            service.fail(link, "Second failure")
        }
    }

    // --- Negative transitions: invalid operations must throw and not mutate ---

    private data class LinkSnapshot(
        val state: LogicalLinkState,
        val controlTransportId: PhysicalLinkId?,
        val dataTransportId: PhysicalLinkId?,
        val availableTransportIds: List<PhysicalLinkId>,
        val transportEpoch: TransportEpoch,
        val lastActivityAt: Long,
        val failureReason: String?
    )

    private fun snapshot(link: LogicalLink) = LinkSnapshot(
        state = link.state,
        controlTransportId = link.controlTransportId,
        dataTransportId = link.dataTransportId,
        availableTransportIds = link.availableTransportIds.toList(),
        transportEpoch = link.transportEpoch,
        lastActivityAt = link.lastActivityAt,
        failureReason = link.failureReason
    )

    private fun linkIn(state: LogicalLinkState): LogicalLink {
        val link = service.create(linkId, localNode, remoteNode, encounterId, sessionId, now = 1_000L)
        when (state) {
            LogicalLinkState.CREATING -> Unit
            LogicalLinkState.CONTROL_ONLY ->
                service.establishControl(link, PhysicalLinkId("phy-ble-1"), now = 1_100L)
            LogicalLinkState.CLOSED -> {
                service.establishControl(link, PhysicalLinkId("phy-ble-1"), now = 1_100L)
                service.startClosing(link, "shutdown", now = 1_200L)
                service.close(link, now = 1_300L)
            }
            LogicalLinkState.FAILED ->
                service.fail(link, "fatal", now = 1_100L)
            else -> error("Unsupported test setup state $state")
        }
        assertEquals(state, link.state)
        return link
    }

    @Test
    fun `markDegraded is rejected from CREATING CLOSED and FAILED without mutation`() {
        for (state in listOf(LogicalLinkState.CREATING, LogicalLinkState.CLOSED, LogicalLinkState.FAILED)) {
            val link = linkIn(state)
            val before = snapshot(link)

            assertThrows<HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition> {
                service.markDegraded(link, "should not apply", now = 9_999L)
            }

            assertEquals(before, snapshot(link), "LogicalLink mutated after rejected markDegraded from $state")
        }
    }

    @Test
    fun `startFallback is rejected from CREATING CONTROL_ONLY and CLOSED without mutation`() {
        for (state in listOf(LogicalLinkState.CREATING, LogicalLinkState.CONTROL_ONLY, LogicalLinkState.CLOSED)) {
            val link = linkIn(state)
            val before = snapshot(link)

            assertThrows<HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition> {
                service.startFallback(link, "should not apply", now = 9_999L)
            }

            assertEquals(before, snapshot(link), "LogicalLink mutated after rejected startFallback from $state")
        }
    }
}
