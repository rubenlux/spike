package spike.hybrid.transport.domain

import spike.encounter.domain.EncounterId
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

/**
 * Pure, deterministic lifecycle and state transition services for SPEC-006 domain.
 * Contains no dependencies on I/O, Android framework, or concrete network adapters.
 */

class LogicalLinkLifecycleService {

    fun create(
        logicalLinkId: LogicalLinkId,
        localNodeId: NodeId,
        remoteNodeId: NodeId,
        encounterId: EncounterId,
        secureSessionId: SecureSessionId,
        now: Long = System.currentTimeMillis()
    ): LogicalLink {
        return LogicalLink(
            logicalLinkId = logicalLinkId,
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            encounterId = encounterId,
            secureSessionId = secureSessionId,
            state = LogicalLinkState.CREATING,
            createdAt = now,
            lastActivityAt = now
        )
    }

    fun establishControl(link: LogicalLink, controlTransportId: PhysicalLinkId, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.CREATING, LogicalLinkState.CONTROL_ONLY)
        link.controlTransportId = controlTransportId
        if (!link.availableTransportIds.contains(controlTransportId)) {
            link.availableTransportIds.add(controlTransportId)
        }
        link.state = LogicalLinkState.CONTROL_ONLY
        link.lastActivityAt = now
        return link
    }

    fun requestUpgrade(link: LogicalLink, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.CONTROL_ONLY, LogicalLinkState.UPGRADING)
        link.state = LogicalLinkState.UPGRADING
        link.lastActivityAt = now
        return link
    }

    fun completeUpgrade(link: LogicalLink, dataTransportId: PhysicalLinkId, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.UPGRADING, LogicalLinkState.HYBRID_ACTIVE)
        link.dataTransportId = dataTransportId
        if (!link.availableTransportIds.contains(dataTransportId)) {
            link.availableTransportIds.add(dataTransportId)
        }
        link.state = LogicalLinkState.HYBRID_ACTIVE
        link.lastActivityAt = now
        return link
    }

    fun cancelOrFailUpgrade(link: LogicalLink, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.UPGRADING, LogicalLinkState.CONTROL_ONLY)
        link.state = LogicalLinkState.CONTROL_ONLY
        link.lastActivityAt = now
        return link
    }

    fun markDegraded(link: LogicalLink, reason: String, now: Long = System.currentTimeMillis()): LogicalLink {
        if (link.state != LogicalLinkState.HYBRID_ACTIVE && link.state != LogicalLinkState.CONTROL_ONLY) {
            throw HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition(
                "Cannot degrade LogicalLink from state ${link.state}"
            )
        }
        link.state = LogicalLinkState.DEGRADED
        link.failureReason = reason
        link.lastActivityAt = now
        return link
    }

    fun recoverDegraded(link: LogicalLink, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.DEGRADED, if (link.dataTransportId != null) LogicalLinkState.HYBRID_ACTIVE else LogicalLinkState.CONTROL_ONLY)
        link.state = if (link.dataTransportId != null) LogicalLinkState.HYBRID_ACTIVE else LogicalLinkState.CONTROL_ONLY
        link.failureReason = null
        link.lastActivityAt = now
        return link
    }

    fun startFallback(link: LogicalLink, reason: String, now: Long = System.currentTimeMillis()): LogicalLink {
        if (link.state != LogicalLinkState.HYBRID_ACTIVE && link.state != LogicalLinkState.DEGRADED) {
            throw HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition(
                "Cannot initiate fallback from state ${link.state}"
            )
        }
        link.state = LogicalLinkState.FALLING_BACK
        link.failureReason = reason
        link.lastActivityAt = now
        return link
    }

    fun completeFallback(link: LogicalLink, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.FALLING_BACK, LogicalLinkState.CONTROL_ONLY)
        link.dataTransportId?.let { link.availableTransportIds.remove(it) }
        link.dataTransportId = null
        link.transportEpoch = link.transportEpoch.next()
        link.state = LogicalLinkState.CONTROL_ONLY
        link.failureReason = null
        link.lastActivityAt = now
        return link
    }

    fun requestSwitch(link: LogicalLink, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.HYBRID_ACTIVE, LogicalLinkState.SWITCHING)
        link.state = LogicalLinkState.SWITCHING
        link.lastActivityAt = now
        return link
    }

    fun completeSwitch(link: LogicalLink, newDataTransportId: PhysicalLinkId, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.SWITCHING, LogicalLinkState.HYBRID_ACTIVE)
        link.dataTransportId?.let { link.availableTransportIds.remove(it) }
        link.dataTransportId = newDataTransportId
        if (!link.availableTransportIds.contains(newDataTransportId)) {
            link.availableTransportIds.add(newDataTransportId)
        }
        link.transportEpoch = link.transportEpoch.next()
        link.state = LogicalLinkState.HYBRID_ACTIVE
        link.lastActivityAt = now
        return link
    }

    fun failSwitch(link: LogicalLink, fallbackViable: Boolean, reason: String, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.SWITCHING, if (fallbackViable) LogicalLinkState.FALLING_BACK else LogicalLinkState.FAILED)
        link.failureReason = reason
        link.lastActivityAt = now
        link.state = if (fallbackViable) LogicalLinkState.FALLING_BACK else LogicalLinkState.FAILED
        return link
    }

    fun startClosing(link: LogicalLink, reason: String, now: Long = System.currentTimeMillis()): LogicalLink {
        if (link.state == LogicalLinkState.CLOSED || link.state == LogicalLinkState.FAILED || link.state == LogicalLinkState.CLOSING) {
            throw HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition(
                "Cannot initiate closing from terminal/closing state ${link.state}"
            )
        }
        link.state = LogicalLinkState.CLOSING
        link.failureReason = reason
        link.lastActivityAt = now
        return link
    }

    fun close(link: LogicalLink, now: Long = System.currentTimeMillis()): LogicalLink {
        ensureTransition(link, LogicalLinkState.CLOSING, LogicalLinkState.CLOSED)
        link.state = LogicalLinkState.CLOSED
        link.lastActivityAt = now
        return link
    }

    fun fail(link: LogicalLink, reason: String, now: Long = System.currentTimeMillis()): LogicalLink {
        if (link.state == LogicalLinkState.CLOSED || link.state == LogicalLinkState.FAILED) {
            throw HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition(
                "Cannot fail already terminal LogicalLink (${link.state})"
            )
        }
        link.state = LogicalLinkState.FAILED
        link.failureReason = reason
        link.lastActivityAt = now
        return link
    }

    private fun ensureTransition(link: LogicalLink, from: LogicalLinkState, to: LogicalLinkState) {
        if (link.state != from) {
            throw HybridTransportError.StateTransitionError.InvalidLogicalLinkTransition(
                "Invalid transition for LogicalLink ${link.logicalLinkId.value}: cannot transition from ${link.state} to $to"
            )
        }
    }
}

class PhysicalLinkLifecycleService {

    fun create(
        physicalLinkId: PhysicalLinkId,
        logicalLinkId: LogicalLinkId,
        transportType: TransportType,
        epoch: TransportEpoch = TransportEpoch.initial(),
        now: Long = System.currentTimeMillis()
    ): PhysicalLink {
        return PhysicalLink(
            physicalLinkId = physicalLinkId,
            logicalLinkId = logicalLinkId,
            transportType = transportType,
            state = PhysicalLinkState.NEW,
            bindingState = BindingState.UNBOUND,
            transportEpoch = epoch,
            lastActivityAt = now
        )
    }

    fun startEstablishing(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        ensureTransition(link, PhysicalLinkState.NEW, PhysicalLinkState.ESTABLISHING)
        link.state = PhysicalLinkState.ESTABLISHING
        link.lastActivityAt = now
        return link
    }

    fun physicalConnect(
        link: PhysicalLink,
        transportReference: String,
        localRole: TransportRole,
        remoteRole: TransportRole,
        now: Long = System.currentTimeMillis()
    ): PhysicalLink {
        ensureTransition(link, PhysicalLinkState.ESTABLISHING, PhysicalLinkState.PHYSICALLY_CONNECTED)
        link.transportReference = transportReference
        link.localRole = localRole
        link.remoteRole = remoteRole
        link.establishedAt = now
        link.state = PhysicalLinkState.PHYSICALLY_CONNECTED
        link.lastActivityAt = now
        return link
    }

    fun startBinding(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        ensureTransition(link, PhysicalLinkState.PHYSICALLY_CONNECTED, PhysicalLinkState.BINDING)
        link.bindingState = BindingState.BINDING_IN_PROGRESS
        link.state = PhysicalLinkState.BINDING
        link.lastActivityAt = now
        return link
    }

    fun bound(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        ensureTransition(link, PhysicalLinkState.BINDING, PhysicalLinkState.BOUND)
        link.bindingState = BindingState.BOUND
        link.boundAt = now
        link.state = PhysicalLinkState.BOUND
        link.lastActivityAt = now
        return link
    }

    fun startActivating(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        // INVARIANT §22: Must be BOUND before activating
        if (link.bindingState != BindingState.BOUND) {
            throw HybridTransportError.ActivationError.TransportNotBound(
                "PhysicalLink ${link.physicalLinkId.value} cannot activate without being BOUND (current bindingState=${link.bindingState})"
            )
        }
        ensureTransition(link, PhysicalLinkState.BOUND, PhysicalLinkState.ACTIVATING)
        link.state = PhysicalLinkState.ACTIVATING
        link.lastActivityAt = now
        return link
    }

    fun activate(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        if (link.bindingState != BindingState.BOUND) {
            throw HybridTransportError.ActivationError.TransportNotBound(
                "PhysicalLink ${link.physicalLinkId.value} cannot become ACTIVE without being BOUND"
            )
        }
        ensureTransition(link, PhysicalLinkState.ACTIVATING, PhysicalLinkState.ACTIVE)
        link.activatedAt = now
        link.state = PhysicalLinkState.ACTIVE
        link.lastActivityAt = now
        return link
    }

    fun markDegraded(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        ensureTransition(link, PhysicalLinkState.ACTIVE, PhysicalLinkState.DEGRADED)
        link.state = PhysicalLinkState.DEGRADED
        link.lastActivityAt = now
        return link
    }

    fun recoverDegraded(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        ensureTransition(link, PhysicalLinkState.DEGRADED, PhysicalLinkState.ACTIVE)
        link.state = PhysicalLinkState.ACTIVE
        link.lastActivityAt = now
        return link
    }

    fun startDisconnecting(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        if (link.state != PhysicalLinkState.ACTIVE &&
            link.state != PhysicalLinkState.DEGRADED &&
            link.state != PhysicalLinkState.BOUND &&
            link.state != PhysicalLinkState.PHYSICALLY_CONNECTED
        ) {
            throw HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition(
                "Cannot disconnect PhysicalLink from state ${link.state}"
            )
        }
        link.state = PhysicalLinkState.DISCONNECTING
        link.lastActivityAt = now
        return link
    }

    fun disconnect(link: PhysicalLink, now: Long = System.currentTimeMillis()): PhysicalLink {
        if (link.state != PhysicalLinkState.DISCONNECTING &&
            link.state != PhysicalLinkState.ESTABLISHING &&
            link.state != PhysicalLinkState.PHYSICALLY_CONNECTED
        ) {
            throw HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition(
                "Cannot complete disconnect from state ${link.state}"
            )
        }
        link.state = PhysicalLinkState.DISCONNECTED
        link.lastActivityAt = now
        return link
    }

    fun fail(link: PhysicalLink, reason: String, now: Long = System.currentTimeMillis()): PhysicalLink {
        if (link.state == PhysicalLinkState.DISCONNECTED || link.state == PhysicalLinkState.FAILED) {
            throw HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition(
                "Cannot fail already terminal PhysicalLink (${link.state})"
            )
        }
        link.state = PhysicalLinkState.FAILED
        link.bindingState = BindingState.BINDING_FAILED
        link.failureReason = reason
        link.lastActivityAt = now
        return link
    }

    private fun ensureTransition(link: PhysicalLink, from: PhysicalLinkState, to: PhysicalLinkState) {
        if (link.state != from) {
            throw HybridTransportError.StateTransitionError.InvalidPhysicalLinkTransition(
                "Invalid transition for PhysicalLink ${link.physicalLinkId.value}: cannot transition from ${link.state} to $to"
            )
        }
    }
}

class UpgradeAttemptLifecycleService {

    fun propose(
        upgradeAttemptId: UpgradeAttemptId,
        logicalLinkId: LogicalLinkId,
        requestedTransportType: TransportType,
        initiatorNodeId: NodeId,
        now: Long = System.currentTimeMillis()
    ): TransportUpgradeAttempt {
        return TransportUpgradeAttempt(
            upgradeAttemptId = upgradeAttemptId,
            logicalLinkId = logicalLinkId,
            requestedTransportType = requestedTransportType,
            initiatorNodeId = initiatorNodeId,
            state = UpgradeAttemptState.PROPOSED,
            createdAt = now
        )
    }

    fun startNegotiating(attempt: TransportUpgradeAttempt): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.PROPOSED, UpgradeAttemptState.NEGOTIATING)
        attempt.state = UpgradeAttemptState.NEGOTIATING
        return attempt
    }

    fun startRoleResolving(attempt: TransportUpgradeAttempt): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.NEGOTIATING, UpgradeAttemptState.ROLE_RESOLVING)
        attempt.state = UpgradeAttemptState.ROLE_RESOLVING
        return attempt
    }

    fun rolesResolved(
        attempt: TransportUpgradeAttempt,
        localRole: TransportRole,
        remoteRole: TransportRole,
        now: Long = System.currentTimeMillis()
    ): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.ROLE_RESOLVING, UpgradeAttemptState.ESTABLISHING)
        attempt.localRole = localRole
        attempt.remoteRole = remoteRole
        attempt.establishmentStartedAt = now
        attempt.state = UpgradeAttemptState.ESTABLISHING
        return attempt
    }

    fun physicalConnected(attempt: TransportUpgradeAttempt, now: Long = System.currentTimeMillis()): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.ESTABLISHING, UpgradeAttemptState.PHYSICAL_CONNECTED)
        attempt.physicalConnectedAt = now
        attempt.state = UpgradeAttemptState.PHYSICAL_CONNECTED
        return attempt
    }

    fun startBinding(attempt: TransportUpgradeAttempt): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.PHYSICAL_CONNECTED, UpgradeAttemptState.BINDING)
        attempt.state = UpgradeAttemptState.BINDING
        return attempt
    }

    fun bound(attempt: TransportUpgradeAttempt, now: Long = System.currentTimeMillis()): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.BINDING, UpgradeAttemptState.BOUND)
        attempt.boundAt = now
        attempt.state = UpgradeAttemptState.BOUND
        return attempt
    }

    fun startActivating(attempt: TransportUpgradeAttempt): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.BOUND, UpgradeAttemptState.ACTIVATING)
        attempt.state = UpgradeAttemptState.ACTIVATING
        return attempt
    }

    fun activate(attempt: TransportUpgradeAttempt, now: Long = System.currentTimeMillis()): TransportUpgradeAttempt {
        ensureTransition(attempt, UpgradeAttemptState.ACTIVATING, UpgradeAttemptState.ACTIVE)
        attempt.activatedAt = now
        attempt.state = UpgradeAttemptState.ACTIVE
        return attempt
    }

    fun reject(attempt: TransportUpgradeAttempt, reason: String): TransportUpgradeAttempt {
        if (attempt.state != UpgradeAttemptState.PROPOSED && attempt.state != UpgradeAttemptState.NEGOTIATING) {
            throw HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition(
                "Cannot reject upgrade attempt from state ${attempt.state}"
            )
        }
        attempt.failureReason = reason
        attempt.state = UpgradeAttemptState.REJECTED
        return attempt
    }

    fun cancel(attempt: TransportUpgradeAttempt, reason: String): TransportUpgradeAttempt {
        if (isTerminal(attempt.state)) {
            throw HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition(
                "Cannot cancel terminal upgrade attempt (${attempt.state})"
            )
        }
        attempt.failureReason = reason
        attempt.state = UpgradeAttemptState.CANCELLED
        return attempt
    }

    fun timeout(attempt: TransportUpgradeAttempt): TransportUpgradeAttempt {
        if (isTerminal(attempt.state)) {
            throw HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition(
                "Cannot timeout terminal upgrade attempt (${attempt.state})"
            )
        }
        attempt.failureReason = "Upgrade timed out"
        attempt.state = UpgradeAttemptState.TIMED_OUT
        return attempt
    }

    fun fail(attempt: TransportUpgradeAttempt, reason: String): TransportUpgradeAttempt {
        if (isTerminal(attempt.state)) {
            throw HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition(
                "Cannot fail terminal upgrade attempt (${attempt.state})"
            )
        }
        attempt.failureReason = reason
        attempt.state = UpgradeAttemptState.FAILED
        return attempt
    }

    private fun isTerminal(state: UpgradeAttemptState): Boolean = when (state) {
        UpgradeAttemptState.ACTIVE,
        UpgradeAttemptState.REJECTED,
        UpgradeAttemptState.CANCELLED,
        UpgradeAttemptState.FAILED,
        UpgradeAttemptState.TIMED_OUT -> true
        else -> false
    }

    private fun ensureTransition(attempt: TransportUpgradeAttempt, from: UpgradeAttemptState, to: UpgradeAttemptState) {
        if (attempt.state != from) {
            throw HybridTransportError.StateTransitionError.InvalidUpgradeAttemptTransition(
                "Invalid transition for UpgradeAttempt ${attempt.upgradeAttemptId.value}: cannot transition from ${attempt.state} to $to"
            )
        }
    }
}

class TransportSwitchLifecycleService {

    fun request(
        switchId: TransportSwitchId,
        logicalLinkId: LogicalLinkId,
        fromPhysicalLinkId: PhysicalLinkId,
        toPhysicalLinkId: PhysicalLinkId,
        reason: String,
        now: Long = System.currentTimeMillis()
    ): TransportSwitch {
        return TransportSwitch(
            switchId = switchId,
            logicalLinkId = logicalLinkId,
            fromPhysicalLinkId = fromPhysicalLinkId,
            toPhysicalLinkId = toPhysicalLinkId,
            reason = reason,
            state = TransportSwitchState.REQUESTED,
            startedAt = now
        )
    }

    fun startPreparingNewLink(switchOp: TransportSwitch): TransportSwitch {
        ensureTransition(switchOp, TransportSwitchState.REQUESTED, TransportSwitchState.PREPARING_NEW_LINK)
        switchOp.state = TransportSwitchState.PREPARING_NEW_LINK
        return switchOp
    }

    fun newLinkBound(switchOp: TransportSwitch): TransportSwitch {
        ensureTransition(switchOp, TransportSwitchState.PREPARING_NEW_LINK, TransportSwitchState.NEW_LINK_BOUND)
        switchOp.state = TransportSwitchState.NEW_LINK_BOUND
        return switchOp
    }

    fun newLinkActive(switchOp: TransportSwitch): TransportSwitch {
        ensureTransition(switchOp, TransportSwitchState.NEW_LINK_BOUND, TransportSwitchState.NEW_LINK_ACTIVE)
        switchOp.state = TransportSwitchState.NEW_LINK_ACTIVE
        return switchOp
    }

    fun startDrainingOldLink(switchOp: TransportSwitch): TransportSwitch {
        ensureTransition(switchOp, TransportSwitchState.NEW_LINK_ACTIVE, TransportSwitchState.DRAINING_OLD_LINK)
        switchOp.state = TransportSwitchState.DRAINING_OLD_LINK
        return switchOp
    }

    fun oldLinkClosed(switchOp: TransportSwitch): TransportSwitch {
        ensureTransition(switchOp, TransportSwitchState.DRAINING_OLD_LINK, TransportSwitchState.OLD_LINK_CLOSED)
        switchOp.state = TransportSwitchState.OLD_LINK_CLOSED
        return switchOp
    }

    fun complete(switchOp: TransportSwitch, now: Long = System.currentTimeMillis()): TransportSwitch {
        ensureTransition(switchOp, TransportSwitchState.OLD_LINK_CLOSED, TransportSwitchState.COMPLETED)
        switchOp.completedAt = now
        switchOp.state = TransportSwitchState.COMPLETED
        return switchOp
    }

    fun rollback(switchOp: TransportSwitch, reason: String): TransportSwitch {
        if (switchOp.state == TransportSwitchState.COMPLETED ||
            switchOp.state == TransportSwitchState.ROLLED_BACK ||
            switchOp.state == TransportSwitchState.FAILED
        ) {
            throw HybridTransportError.StateTransitionError.InvalidTransportSwitchTransition(
                "Cannot rollback terminal switch operation (${switchOp.state})"
            )
        }
        switchOp.failureReason = reason
        switchOp.state = TransportSwitchState.ROLLED_BACK
        return switchOp
    }

    fun fail(switchOp: TransportSwitch, reason: String): TransportSwitch {
        if (switchOp.state == TransportSwitchState.COMPLETED ||
            switchOp.state == TransportSwitchState.ROLLED_BACK ||
            switchOp.state == TransportSwitchState.FAILED
        ) {
            throw HybridTransportError.StateTransitionError.InvalidTransportSwitchTransition(
                "Cannot fail terminal switch operation (${switchOp.state})"
            )
        }
        switchOp.failureReason = reason
        switchOp.state = TransportSwitchState.FAILED
        return switchOp
    }

    private fun ensureTransition(switchOp: TransportSwitch, from: TransportSwitchState, to: TransportSwitchState) {
        if (switchOp.state != from) {
            throw HybridTransportError.StateTransitionError.InvalidTransportSwitchTransition(
                "Invalid transition for TransportSwitch ${switchOp.switchId.value}: cannot transition from ${switchOp.state} to $to"
            )
        }
    }
}
