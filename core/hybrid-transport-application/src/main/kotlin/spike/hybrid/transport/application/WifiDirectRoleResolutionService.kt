package spike.hybrid.transport.application

import spike.crypto.SessionCryptoProvider
import spike.hybrid.transport.contracts.RoleAgreementDisposition
import spike.hybrid.transport.contracts.WifiDirectRoleAgreement
import spike.hybrid.transport.contracts.WifiDirectRoleProposal
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportUpgradeAttempt
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

/**
 * Deterministic Wi-Fi Direct role resolution service (SPEC-006 §§24–27).
 */
class WifiDirectRoleResolutionService(
    private val cryptoProvider: SessionCryptoProvider
) {

    data class NodeRoleScore(
        val nodeId: NodeId,
        val powerCapability: Int = 100,
        val batteryLevelPercent: Int = 100,
        val platformScore: Int = 100,
        val isExistingGroupOwner: Boolean = false
    ) {
        val totalScore: Long
            get() = (if (isExistingGroupOwner) 1_000_000L else 0L) +
                (powerCapability * 10L) +
                batteryLevelPercent +
                platformScore
    }

    /**
     * Resolves roles deterministically between two nodes (§24).
     * Returns Pair(localRole, remoteRole).
     */
    fun resolveRoles(localScore: NodeRoleScore, remoteScore: NodeRoleScore): Pair<TransportRole, TransportRole> {
        val scoreDiff = localScore.totalScore - remoteScore.totalScore
        val localIsOwner: Boolean = when {
            scoreDiff > 0 -> true
            scoreDiff < 0 -> false
            else -> {
                // Stable tie breaker: canonical byte/string comparison (§24)
                localScore.nodeId.value > remoteScore.nodeId.value
            }
        }

        return if (localIsOwner) {
            TransportRole.GROUP_OWNER to TransportRole.GROUP_CLIENT
        } else {
            TransportRole.GROUP_CLIENT to TransportRole.GROUP_OWNER
        }
    }

    /**
     * Generates a role proposal (§25).
     */
    fun createProposal(
        upgradeAttemptId: UpgradeAttemptId,
        logicalLinkId: LogicalLinkId,
        localScore: NodeRoleScore,
        remoteScore: NodeRoleScore
    ): WifiDirectRoleProposal {
        val (localRole, remoteRole) = resolveRoles(localScore, remoteScore)
        val nonce = cryptoProvider.secureRandomBytes(16)

        return WifiDirectRoleProposal(
            upgradeAttemptId = upgradeAttemptId,
            logicalLinkId = logicalLinkId,
            proposerNodeId = localScore.nodeId,
            proposedLocalRole = localRole,
            proposedRemoteRole = remoteRole,
            roleScoreSummary = mapOf(
                "localScore" to localScore.totalScore.toString(),
                "remoteScore" to remoteScore.totalScore.toString()
            ),
            proposalNonce = nonce
        )
    }

    /**
     * Evaluates a role proposal received from the remote peer (§26).
     */
    fun evaluateProposal(
        proposal: WifiDirectRoleProposal,
        localScore: NodeRoleScore,
        remoteScore: NodeRoleScore
    ): WifiDirectRoleAgreement {
        if (proposal.proposerNodeId != remoteScore.nodeId) {
            throw HybridTransportError.RoleResolutionError.InvalidRoleProposal(
                "Proposal proposer NodeId ${proposal.proposerNodeId.value} does not match remote peer ${remoteScore.nodeId.value}"
            )
        }

        val (expectedLocalRole, expectedRemoteRole) = resolveRoles(localScore, remoteScore)

        // Proposal specifies proposedLocalRole for sender (remote) and proposedRemoteRole for receiver (local)
        val matches = proposal.proposedLocalRole == expectedRemoteRole &&
            proposal.proposedRemoteRole == expectedLocalRole

        return if (matches) {
            WifiDirectRoleAgreement(
                upgradeAttemptId = proposal.upgradeAttemptId,
                disposition = RoleAgreementDisposition.ACCEPT,
                agreedLocalRole = expectedLocalRole,
                agreedRemoteRole = expectedRemoteRole
            )
        } else {
            WifiDirectRoleAgreement(
                upgradeAttemptId = proposal.upgradeAttemptId,
                disposition = RoleAgreementDisposition.REJECT,
                reason = "Role resolution conflict between calculated scores"
            )
        }
    }

    /**
     * Resolves simultaneous upgrade requests deterministically (§27).
     * Lowest canonical UUID/string wins. The other attempt is cancelled.
     */
    fun resolveSimultaneousAttempts(
        attemptA: TransportUpgradeAttempt,
        attemptB: TransportUpgradeAttempt
    ): Pair<TransportUpgradeAttempt, TransportUpgradeAttempt> {
        return if (attemptA.upgradeAttemptId.value <= attemptB.upgradeAttemptId.value) {
            attemptA to attemptB // (winning, losing)
        } else {
            attemptB to attemptA
        }
    }
}
