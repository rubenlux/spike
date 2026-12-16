package spike.hybrid.transport.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class TransportSwitchLifecycleTest {

    private val service = TransportSwitchLifecycleService()
    private val switchId = TransportSwitchId("switch-1")
    private val logicalLinkId = LogicalLinkId("ll-1")
    private val fromLinkId = PhysicalLinkId("phy-link-old")
    private val toLinkId = PhysicalLinkId("phy-link-new")

    private fun createSwitch(): TransportSwitch = service.request(
        switchId = switchId,
        logicalLinkId = logicalLinkId,
        fromPhysicalLinkId = fromLinkId,
        toPhysicalLinkId = toLinkId,
        reason = "Signal degradation on old link"
    )

    @Test
    fun `successful switch lifecycle to COMPLETED`() {
        val op = createSwitch()
        assertEquals(TransportSwitchState.REQUESTED, op.state)
        assertEquals(switchId, op.switchId)
        assertNull(op.completedAt)

        service.startPreparingNewLink(op)
        assertEquals(TransportSwitchState.PREPARING_NEW_LINK, op.state)

        service.newLinkBound(op)
        assertEquals(TransportSwitchState.NEW_LINK_BOUND, op.state)

        service.newLinkActive(op)
        assertEquals(TransportSwitchState.NEW_LINK_ACTIVE, op.state)

        service.startDrainingOldLink(op)
        assertEquals(TransportSwitchState.DRAINING_OLD_LINK, op.state)

        service.oldLinkClosed(op)
        assertEquals(TransportSwitchState.OLD_LINK_CLOSED, op.state)

        service.complete(op)
        assertEquals(TransportSwitchState.COMPLETED, op.state)
        assertNotNull(op.completedAt)
    }

    @Test
    fun `rollback switch operation`() {
        val op = createSwitch()
        service.startPreparingNewLink(op)

        service.rollback(op, "New link handshake rejected")
        assertEquals(TransportSwitchState.ROLLED_BACK, op.state)
        assertEquals("New link handshake rejected", op.failureReason)

        assertThrows<HybridTransportError.StateTransitionError.InvalidTransportSwitchTransition> {
            service.rollback(op, "Cannot rollback again")
        }
    }

    @Test
    fun `fail switch operation`() {
        val op = createSwitch()
        service.startPreparingNewLink(op)
        service.newLinkBound(op)

        service.fail(op, "Fatal network interface error")
        assertEquals(TransportSwitchState.FAILED, op.state)
        assertEquals("Fatal network interface error", op.failureReason)

        assertThrows<HybridTransportError.StateTransitionError.InvalidTransportSwitchTransition> {
            service.fail(op, "Cannot fail again")
        }
    }

    @Test
    fun `invalid transitions throw exception`() {
        val op = createSwitch()
        assertThrows<HybridTransportError.StateTransitionError.InvalidTransportSwitchTransition> {
            service.complete(op)
        }
    }
}
