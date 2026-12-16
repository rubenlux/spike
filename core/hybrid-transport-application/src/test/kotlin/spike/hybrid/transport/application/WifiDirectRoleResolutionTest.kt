package spike.hybrid.transport.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.contracts.RoleAgreementDisposition
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.TransportUpgradeAttempt
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

class WifiDirectRoleResolutionTest {

    private val crypto = FakeSessionCryptoProvider()
    private val service = WifiDirectRoleResolutionService(crypto)

    private val nodeA = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
    private val nodeB = NodeId("node:v1:sha256:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
    private val linkId = LogicalLinkId("ll-1")
    private val attemptId = UpgradeAttemptId("up-1")

    @Test
    fun `higher power capability wins GROUP_OWNER role`() {
        val scoreA = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeA, powerCapability = 200, batteryLevelPercent = 100)
        val scoreB = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeB, powerCapability = 100, batteryLevelPercent = 100)

        val (roleA, roleB) = service.resolveRoles(scoreA, scoreB)
        assertEquals(TransportRole.GROUP_OWNER, roleA)
        assertEquals(TransportRole.GROUP_CLIENT, roleB)
    }

    @Test
    fun `existing group owner has decisive priority`() {
        val scoreA = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeA, isExistingGroupOwner = true, powerCapability = 50)
        val scoreB = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeB, isExistingGroupOwner = false, powerCapability = 100)

        val (roleA, roleB) = service.resolveRoles(scoreA, scoreB)
        assertEquals(TransportRole.GROUP_OWNER, roleA)
        assertEquals(TransportRole.GROUP_CLIENT, roleB)
    }

    @Test
    fun `equal scores resolve via canonical NodeId tie breaker`() {
        val scoreA = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeA, powerCapability = 100)
        val scoreB = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeB, powerCapability = 100)

        val (roleA, roleB) = service.resolveRoles(scoreA, scoreB)

        // nodeB has 'f...' > nodeA '0...', so nodeB wins GROUP_OWNER
        assertTrue(nodeB.value > nodeA.value)
        assertEquals(TransportRole.GROUP_CLIENT, roleA)
        assertEquals(TransportRole.GROUP_OWNER, roleB)
    }

    @Test
    fun `createProposal and evaluateProposal matching succeeds`() {
        val scoreA = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeA, powerCapability = 150)
        val scoreB = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeB, powerCapability = 100)

        val proposal = service.createProposal(attemptId, linkId, scoreA, scoreB)
        assertEquals(TransportRole.GROUP_OWNER, proposal.proposedLocalRole)
        assertEquals(TransportRole.GROUP_CLIENT, proposal.proposedRemoteRole)
        assertEquals(16, proposal.proposalNonce.size)

        val agreement = service.evaluateProposal(proposal, localScore = scoreB, remoteScore = scoreA)
        assertEquals(RoleAgreementDisposition.ACCEPT, agreement.disposition)
        assertEquals(TransportRole.GROUP_CLIENT, agreement.agreedLocalRole)
        assertEquals(TransportRole.GROUP_OWNER, agreement.agreedRemoteRole)
    }

    @Test
    fun `evaluateProposal throws on NodeId mismatch`() {
        val scoreA = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeA)
        val scoreB = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = nodeB)

        val proposal = service.createProposal(attemptId, linkId, scoreA, scoreB)

        val thirdNode = NodeId("node:v1:sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val scoreThird = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = thirdNode)

        assertThrows<HybridTransportError.RoleResolutionError.InvalidRoleProposal> {
            service.evaluateProposal(proposal, localScore = scoreB, remoteScore = scoreThird)
        }
    }

    @Test
    fun `simultaneous upgrade resolution selects lowest canonical attempt ID`() {
        val attempt1 = TransportUpgradeAttempt(
            upgradeAttemptId = UpgradeAttemptId("up-attempt-100"),
            logicalLinkId = linkId,
            requestedTransportType = TransportType.WIFI_DIRECT,
            initiatorNodeId = nodeA
        )
        val attempt2 = TransportUpgradeAttempt(
            upgradeAttemptId = UpgradeAttemptId("up-attempt-200"),
            logicalLinkId = linkId,
            requestedTransportType = TransportType.WIFI_DIRECT,
            initiatorNodeId = nodeB
        )

        val (winner, loser) = service.resolveSimultaneousAttempts(attempt1, attempt2)
        assertEquals("up-attempt-100", winner.upgradeAttemptId.value)
        assertEquals("up-attempt-200", loser.upgradeAttemptId.value)
    }
}
