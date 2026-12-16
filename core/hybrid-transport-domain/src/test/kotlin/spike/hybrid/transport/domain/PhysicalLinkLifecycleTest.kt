package spike.hybrid.transport.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PhysicalLinkLifecycleTest {

    private val service = PhysicalLinkLifecycleService()
    private val physicalLinkId = PhysicalLinkId("phy-test-1")
    private val logicalLinkId = LogicalLinkId("ll-test-1")

    private fun createLink(): PhysicalLink = service.create(
        physicalLinkId = physicalLinkId,
        logicalLinkId = logicalLinkId,
        transportType = TransportType.WIFI_DIRECT
    )

    @Test
    fun `initial physical link state is NEW and UNBOUND`() {
        val link = createLink()
        assertEquals(PhysicalLinkState.NEW, link.state)
        assertEquals(BindingState.UNBOUND, link.bindingState)
        assertEquals(TransportEpoch.initial(), link.transportEpoch)
        assertNull(link.transportReference)
        assertNull(link.localRole)
        assertNull(link.remoteRole)
        assertNull(link.establishedAt)
        assertNull(link.boundAt)
        assertNull(link.activatedAt)
    }

    @Test
    fun `full establishment and activation sequence`() {
        val link = createLink()

        service.startEstablishing(link)
        assertEquals(PhysicalLinkState.ESTABLISHING, link.state)

        service.physicalConnect(
            link = link,
            transportReference = "192.168.49.1:8888",
            localRole = TransportRole.GROUP_OWNER,
            remoteRole = TransportRole.GROUP_CLIENT
        )
        assertEquals(PhysicalLinkState.PHYSICALLY_CONNECTED, link.state)
        assertEquals("192.168.49.1:8888", link.transportReference)
        assertEquals(TransportRole.GROUP_OWNER, link.localRole)
        assertEquals(TransportRole.GROUP_CLIENT, link.remoteRole)
        assertNotNull(link.establishedAt)

        service.startBinding(link)
        assertEquals(PhysicalLinkState.BINDING, link.state)
        assertEquals(BindingState.BINDING_IN_PROGRESS, link.bindingState)

        service.bound(link)
        assertEquals(PhysicalLinkState.BOUND, link.state)
        assertEquals(BindingState.BOUND, link.bindingState)
        assertNotNull(link.boundAt)

        service.startActivating(link)
        assertEquals(PhysicalLinkState.ACTIVATING, link.state)

        service.activate(link)
        assertEquals(PhysicalLinkState.ACTIVE, link.state)
        assertNotNull(link.activatedAt)
    }

    @Test
    fun `activation invariant - cannot activate or startActivating without being BOUND`() {
        val link = createLink()
        service.startEstablishing(link)
        service.physicalConnect(
            link = link,
            transportReference = "192.168.49.1:8888",
            localRole = TransportRole.GROUP_OWNER,
            remoteRole = TransportRole.GROUP_CLIENT
        )

        // Attempting to activate directly from PHYSICALLY_CONNECTED without binding
        val ex1 = assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            service.startActivating(link)
        }
        assertNotNull(ex1.message)

        val ex2 = assertThrows<HybridTransportError.ActivationError.TransportNotBound> {
            service.activate(link)
        }
        assertNotNull(ex2.message)
    }

    @Test
    fun `degraded and recovery lifecycle`() {
        val link = createLink()
        service.startEstablishing(link)
        service.physicalConnect(link, "ref", TransportRole.INITIATOR, TransportRole.ACCEPTOR)
        service.startBinding(link)
        service.bound(link)
        service.startActivating(link)
        service.activate(link)

        service.markDegraded(link)
        assertEquals(PhysicalLinkState.DEGRADED, link.state)

        service.recoverDegraded(link)
        assertEquals(PhysicalLinkState.ACTIVE, link.state)
    }

    @Test
    fun `disconnecting and disconnected lifecycle`() {
        val link = createLink()
        service.startEstablishing(link)
        service.physicalConnect(link, "ref", TransportRole.INITIATOR, TransportRole.ACCEPTOR)
        service.startBinding(link)
        service.bound(link)
        service.startActivating(link)
        service.activate(link)

        service.startDisconnecting(link)
        assertEquals(PhysicalLinkState.DISCONNECTING, link.state)

        service.disconnect(link)
        assertEquals(PhysicalLinkState.DISCONNECTED, link.state)
    }

    @Test
    fun `failure updates binding state and transitions to FAILED`() {
        val link = createLink()
        service.startEstablishing(link)
        service.physicalConnect(link, "ref", TransportRole.INITIATOR, TransportRole.ACCEPTOR)

        service.fail(link, "Physical link lost")
        assertEquals(PhysicalLinkState.FAILED, link.state)
        assertEquals(BindingState.BINDING_FAILED, link.bindingState)
        assertEquals("Physical link lost", link.failureReason)

        // Terminal link cannot fail again
        assertThrows<HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition> {
            service.fail(link, "Second failure")
        }
    }

    // --- Negative transitions: invalid operations must throw and not mutate ---

    private data class PhysicalSnapshot(
        val state: PhysicalLinkState,
        val bindingState: BindingState,
        val transportReference: String?,
        val establishedAt: Long?,
        val boundAt: Long?,
        val activatedAt: Long?,
        val lastActivityAt: Long,
        val failureReason: String?
    )

    private fun snapshot(link: PhysicalLink) = PhysicalSnapshot(
        state = link.state,
        bindingState = link.bindingState,
        transportReference = link.transportReference,
        establishedAt = link.establishedAt,
        boundAt = link.boundAt,
        activatedAt = link.activatedAt,
        lastActivityAt = link.lastActivityAt,
        failureReason = link.failureReason
    )

    @Test
    fun `startEstablishing is rejected from ESTABLISHING and ACTIVE without mutation`() {
        val establishing = service.create(physicalLinkId, logicalLinkId, TransportType.WIFI_DIRECT, now = 1_000L)
        service.startEstablishing(establishing, now = 1_100L)

        val active = service.create(physicalLinkId, logicalLinkId, TransportType.WIFI_DIRECT, now = 1_000L)
        service.startEstablishing(active, now = 1_100L)
        service.physicalConnect(active, "ref", TransportRole.GROUP_OWNER, TransportRole.GROUP_CLIENT, now = 1_200L)
        service.startBinding(active, now = 1_300L)
        service.bound(active, now = 1_400L)
        service.startActivating(active, now = 1_500L)
        service.activate(active, now = 1_600L)

        for (link in listOf(establishing, active)) {
            val before = snapshot(link)
            assertThrows<HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition> {
                service.startEstablishing(link, now = 9_999L)
            }
            assertEquals(before, snapshot(link), "PhysicalLink mutated after rejected startEstablishing from ${before.state}")
        }
    }

    @Test
    fun `bound is rejected from NEW and PHYSICALLY_CONNECTED without mutation`() {
        val fresh = service.create(physicalLinkId, logicalLinkId, TransportType.WIFI_DIRECT, now = 1_000L)

        val connected = service.create(physicalLinkId, logicalLinkId, TransportType.WIFI_DIRECT, now = 1_000L)
        service.startEstablishing(connected, now = 1_100L)
        service.physicalConnect(connected, "ref", TransportRole.GROUP_OWNER, TransportRole.GROUP_CLIENT, now = 1_200L)

        for (link in listOf(fresh, connected)) {
            val before = snapshot(link)
            assertThrows<HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition> {
                service.bound(link, now = 9_999L)
            }
            assertEquals(before, snapshot(link), "PhysicalLink mutated after rejected bound from ${before.state}")
            assertEquals(BindingState.UNBOUND, link.bindingState)
            assertNull(link.boundAt)
        }
    }
}
