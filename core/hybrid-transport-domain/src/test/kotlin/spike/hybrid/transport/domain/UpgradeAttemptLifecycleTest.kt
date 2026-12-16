package spike.hybrid.transport.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.identity.domain.NodeId

class UpgradeAttemptLifecycleTest {

    private val service = UpgradeAttemptLifecycleService()
    private val attemptId = UpgradeAttemptId("upgrade-1")
    private val logicalLinkId = LogicalLinkId("ll-1")
    private val initiatorId = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")

    private fun createAttempt(): TransportUpgradeAttempt = service.propose(
        upgradeAttemptId = attemptId,
        logicalLinkId = logicalLinkId,
        requestedTransportType = TransportType.WIFI_DIRECT,
        initiatorNodeId = initiatorId
    )

    @Test
    fun `successful upgrade attempt progression to ACTIVE`() {
        val attempt = createAttempt()
        assertEquals(UpgradeAttemptState.PROPOSED, attempt.state)
        assertEquals(attemptId, attempt.upgradeAttemptId)
        assertEquals(TransportType.WIFI_DIRECT, attempt.requestedTransportType)
        assertNull(attempt.localRole)
        assertNull(attempt.remoteRole)

        service.startNegotiating(attempt)
        assertEquals(UpgradeAttemptState.NEGOTIATING, attempt.state)

        service.startRoleResolving(attempt)
        assertEquals(UpgradeAttemptState.ROLE_RESOLVING, attempt.state)

        service.rolesResolved(
            attempt = attempt,
            localRole = TransportRole.GROUP_OWNER,
            remoteRole = TransportRole.GROUP_CLIENT
        )
        assertEquals(UpgradeAttemptState.ESTABLISHING, attempt.state)
        assertEquals(TransportRole.GROUP_OWNER, attempt.localRole)
        assertEquals(TransportRole.GROUP_CLIENT, attempt.remoteRole)
        assertNotNull(attempt.establishmentStartedAt)

        service.physicalConnected(attempt)
        assertEquals(UpgradeAttemptState.PHYSICAL_CONNECTED, attempt.state)
        assertNotNull(attempt.physicalConnectedAt)

        service.startBinding(attempt)
        assertEquals(UpgradeAttemptState.BINDING, attempt.state)

        service.bound(attempt)
        assertEquals(UpgradeAttemptState.BOUND, attempt.state)
        assertNotNull(attempt.boundAt)

        service.startActivating(attempt)
        assertEquals(UpgradeAttemptState.ACTIVATING, attempt.state)

        service.activate(attempt)
        assertEquals(UpgradeAttemptState.ACTIVE, attempt.state)
        assertNotNull(attempt.activatedAt)
    }

    @Test
    fun `reject upgrade attempt from PROPOSED and NEGOTIATING`() {
        val attempt1 = createAttempt()
        service.reject(attempt1, "Unsupported transport")
        assertEquals(UpgradeAttemptState.REJECTED, attempt1.state)
        assertEquals("Unsupported transport", attempt1.failureReason)

        val attempt2 = createAttempt()
        service.startNegotiating(attempt2)
        service.reject(attempt2, "Role negotiation rejected")
        assertEquals(UpgradeAttemptState.REJECTED, attempt2.state)
    }

    @Test
    fun `reject from invalid state throws exception`() {
        val attempt = createAttempt()
        service.startNegotiating(attempt)
        service.startRoleResolving(attempt)

        assertThrows<HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition> {
            service.reject(attempt, "Too late to reject")
        }
    }

    @Test
    fun `cancel upgrade attempt`() {
        val attempt = createAttempt()
        service.startNegotiating(attempt)
        service.cancel(attempt, "User cancelled")
        assertEquals(UpgradeAttemptState.CANCELLED, attempt.state)
        assertEquals("User cancelled", attempt.failureReason)

        assertThrows<HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition> {
            service.cancel(attempt, "Cancel again")
        }
    }

    @Test
    fun `timeout upgrade attempt`() {
        val attempt = createAttempt()
        service.startNegotiating(attempt)
        service.timeout(attempt)
        assertEquals(UpgradeAttemptState.TIMED_OUT, attempt.state)
        assertEquals("Upgrade timed out", attempt.failureReason)
    }

    @Test
    fun `fail upgrade attempt`() {
        val attempt = createAttempt()
        service.startNegotiating(attempt)
        service.fail(attempt, "Internal socket error")
        assertEquals(UpgradeAttemptState.FAILED, attempt.state)
        assertEquals("Internal socket error", attempt.failureReason)
    }

    // --- Negative transitions: terminal ACTIVE attempt must not be mutated ---

    private fun activeAttempt(): TransportUpgradeAttempt {
        val attempt = service.propose(attemptId, logicalLinkId, TransportType.WIFI_DIRECT, initiatorId, now = 1_000L)
        service.startNegotiating(attempt)
        service.startRoleResolving(attempt)
        service.rolesResolved(attempt, TransportRole.GROUP_OWNER, TransportRole.GROUP_CLIENT, now = 1_100L)
        service.physicalConnected(attempt, now = 1_200L)
        service.startBinding(attempt)
        service.bound(attempt, now = 1_300L)
        service.startActivating(attempt)
        service.activate(attempt, now = 1_400L)
        assertEquals(UpgradeAttemptState.ACTIVE, attempt.state)
        return attempt
    }

    @Test
    fun `timeout is rejected when attempt is ACTIVE without mutation`() {
        val attempt = activeAttempt()
        val before = attempt.copy()

        assertThrows<HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition> {
            service.timeout(attempt)
        }

        assertEquals(before, attempt)
        assertEquals(UpgradeAttemptState.ACTIVE, attempt.state)
        assertNull(attempt.failureReason)
    }

    @Test
    fun `fail is rejected when attempt is ACTIVE without mutation`() {
        val attempt = activeAttempt()
        val before = attempt.copy()

        assertThrows<HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition> {
            service.fail(attempt, "late failure")
        }

        assertEquals(before, attempt)
        assertEquals(UpgradeAttemptState.ACTIVE, attempt.state)
        assertNull(attempt.failureReason)
    }
}
