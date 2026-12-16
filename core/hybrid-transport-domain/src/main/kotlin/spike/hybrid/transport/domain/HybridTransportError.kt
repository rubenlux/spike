package spike.hybrid.transport.domain

/**
 * Domain Error Taxonomy for Hybrid Transport Orchestration Protocol (SPEC-006 §68).
 */
sealed class HybridTransportError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    sealed class CapabilityError(message: String) : HybridTransportError(message) {
        class InvalidTransportCapabilities(message: String) : CapabilityError(message)
        class CapabilityNodeMismatch(message: String) : CapabilityError(message)
        class UnsupportedTransportVersion(message: String) : CapabilityError(message)
        class NoCompatibleTransport(message: String) : CapabilityError(message)
    }

    sealed class PolicyError(message: String) : HybridTransportError(message) {
        class TransportPolicyEvaluationFailure(message: String) : PolicyError(message)
        class NoViableTransport(message: String) : PolicyError(message)
        class TransportPolicyConflict(message: String) : PolicyError(message)
    }

    sealed class RoleResolutionError(message: String) : HybridTransportError(message) {
        class WifiDirectRoleConflict(message: String) : RoleResolutionError(message)
        class InvalidRoleProposal(message: String) : RoleResolutionError(message)
        class RoleResolutionTimeout(message: String) : RoleResolutionError(message)
        class NonDeterministicRoleResolution(message: String) : RoleResolutionError(message)
    }

    sealed class UpgradeError(message: String) : HybridTransportError(message) {
        class UpgradeAlreadyInProgress(message: String) : UpgradeError(message)
        class UpgradeRejected(message: String) : UpgradeError(message)
        class UpgradeCancelled(message: String) : UpgradeError(message)
        class UpgradeTimeout(message: String) : UpgradeError(message)
        class DuplicateUpgradeConflict(message: String) : UpgradeError(message)
    }

    sealed class EstablishmentError(message: String) : HybridTransportError(message) {
        class TransportAdapterUnavailable(message: String) : EstablishmentError(message)
        class PhysicalConnectionFailure(message: String) : EstablishmentError(message)
        class PhysicalConnectionTimeout(message: String) : EstablishmentError(message)
        class UnexpectedPhysicalPeer(message: String) : EstablishmentError(message)
    }

    sealed class BindingError(message: String) : HybridTransportError(message) {
        class BindingProtocolMismatch(message: String) : BindingError(message)
        class BindingLogicalLinkMismatch(message: String) : BindingError(message)
        class BindingUpgradeAttemptMismatch(message: String) : BindingError(message)
        class BindingPhysicalLinkMismatch(message: String) : BindingError(message)
        class BindingNodeMismatch(message: String) : BindingError(message)
        class BindingTransportMismatch(message: String) : BindingError(message)
        class BindingEpochMismatch(message: String) : BindingError(message)
        class BindingReplayDetected(message: String) : BindingError(message)
        class InvalidBindingToken(message: String) : BindingError(message)
        class BindingConfirmationFailure(message: String) : BindingError(message)
    }

    sealed class ActivationError(message: String) : HybridTransportError(message) {
        class TransportNotBound(message: String) : ActivationError(message)
        class ActivationRejected(message: String) : ActivationError(message)
        class ActivationTimeout(message: String) : ActivationError(message)
        class ActivationStateConflict(message: String) : ActivationError(message)
        class ActivationParameterMismatch(message: String) : ActivationError(message)
        class ActivationReplayDetected(message: String) : ActivationError(message)
        class ActivationProtocolMismatch(message: String) : ActivationError(message)
    }

    sealed class DataPlaneError(message: String) : HybridTransportError(message) {
        class DataPlaneKeyDerivationFailure(message: String) : DataPlaneError(message)
        class DataPlaneRecordTooLarge(message: String) : DataPlaneError(message)
        class DataPlaneReplayDetected(message: String) : DataPlaneError(message)
        class DataPlaneSequenceViolation(message: String) : DataPlaneError(message)
        class DataPlaneAeadFailure(message: String) : DataPlaneError(message)
        class DataPlaneEpochMismatch(message: String) : DataPlaneError(message)
    }

    sealed class FallbackError(message: String) : HybridTransportError(message) {
        class FallbackUnavailable(message: String) : FallbackError(message)
        class FallbackRejected(message: String) : FallbackError(message)
        class FallbackActivationFailure(message: String) : FallbackError(message)
        class NoFallbackTransport(message: String) : FallbackError(message)
    }

    sealed class SwitchError(message: String) : HybridTransportError(message) {
        class TransportSwitchConflict(message: String) : SwitchError(message)
        class NewLinkPreparationFailure(message: String) : SwitchError(message)
        class OldLinkDrainFailure(message: String) : SwitchError(message)
        class TransportSwitchRollbackFailure(message: String) : SwitchError(message)
        class TransportSwitchStateConflict(message: String) : SwitchError(message)
    }

    sealed class RecoveryError(message: String) : HybridTransportError(message) {
        class LogicalLinkRecoveryFailure(message: String) : RecoveryError(message)
        class PhysicalLinkRecoveryFailure(message: String) : RecoveryError(message)
        class TransportStateInconsistency(message: String) : RecoveryError(message)
    }

    sealed class StateTransitionError(message: String) : HybridTransportError(message) {
        class InvalidLogicalLinkTransition(message: String) : StateTransitionError(message)
        class InvalidPhysicalLinkTransition(message: String) : StateTransitionError(message)
        class InvalidUpgradeAttemptTransition(message: String) : StateTransitionError(message)
        class InvalidTransportSwitchTransition(message: String) : StateTransitionError(message)
    }
}
