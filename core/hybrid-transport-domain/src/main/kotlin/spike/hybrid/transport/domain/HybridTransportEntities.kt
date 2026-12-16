package spike.hybrid.transport.domain

import spike.encounter.domain.EncounterId
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

/**
 * Domain Entities for Hybrid Transport Orchestration Protocol (SPEC-006).
 */

enum class LogicalLinkState {
    CREATING,
    CONTROL_ONLY,
    UPGRADING,
    HYBRID_ACTIVE,
    DEGRADED,
    FALLING_BACK,
    SWITCHING,
    CLOSING,
    CLOSED,
    FAILED
}

enum class PhysicalLinkState {
    NEW,
    ESTABLISHING,
    PHYSICALLY_CONNECTED,
    BINDING,
    BOUND,
    ACTIVATING,
    ACTIVE,
    DEGRADED,
    DISCONNECTING,
    DISCONNECTED,
    FAILED
}

enum class UpgradeAttemptState {
    PROPOSED,
    NEGOTIATING,
    ROLE_RESOLVING,
    ESTABLISHING,
    PHYSICAL_CONNECTED,
    BINDING,
    BOUND,
    ACTIVATING,
    ACTIVE,
    REJECTED,
    CANCELLED,
    FAILED,
    TIMED_OUT
}

enum class TransportSwitchState {
    REQUESTED,
    PREPARING_NEW_LINK,
    NEW_LINK_BOUND,
    NEW_LINK_ACTIVE,
    DRAINING_OLD_LINK,
    OLD_LINK_CLOSED,
    COMPLETED,
    ROLLED_BACK,
    FAILED
}

/**
 * Enduring logical communication link between two authenticated nodes (§18).
 */
data class LogicalLink(
    val logicalLinkId: LogicalLinkId,
    val localNodeId: NodeId,
    val remoteNodeId: NodeId,
    val encounterId: EncounterId,
    val secureSessionId: SecureSessionId,
    var state: LogicalLinkState = LogicalLinkState.CREATING,
    var controlTransportId: PhysicalLinkId? = null,
    var dataTransportId: PhysicalLinkId? = null,
    val availableTransportIds: MutableList<PhysicalLinkId> = mutableListOf(),
    var transportEpoch: TransportEpoch = TransportEpoch.initial(),
    val createdAt: Long = System.currentTimeMillis(),
    var lastActivityAt: Long = System.currentTimeMillis(),
    var failureReason: String? = null
)

/**
 * Concrete physical transport connection (§21).
 */
data class PhysicalLink(
    val physicalLinkId: PhysicalLinkId,
    val logicalLinkId: LogicalLinkId,
    val transportType: TransportType,
    var localRole: TransportRole? = null,
    var remoteRole: TransportRole? = null,
    var state: PhysicalLinkState = PhysicalLinkState.NEW,
    var transportReference: String? = null,
    var bindingState: BindingState = BindingState.UNBOUND,
    var transportEpoch: TransportEpoch = TransportEpoch.initial(),
    var establishedAt: Long? = null,
    var boundAt: Long? = null,
    var activatedAt: Long? = null,
    var lastActivityAt: Long = System.currentTimeMillis(),
    var healthSnapshot: TransportHealthSnapshot? = null,
    var failureReason: String? = null
)

/**
 * Transactional upgrade attempt to a higher-throughput transport (§31).
 */
data class TransportUpgradeAttempt(
    val upgradeAttemptId: UpgradeAttemptId,
    val logicalLinkId: LogicalLinkId,
    val requestedTransportType: TransportType,
    val initiatorNodeId: NodeId,
    var state: UpgradeAttemptState = UpgradeAttemptState.PROPOSED,
    var localRole: TransportRole? = null,
    var remoteRole: TransportRole? = null,
    val createdAt: Long = System.currentTimeMillis(),
    var establishmentStartedAt: Long? = null,
    var physicalConnectedAt: Long? = null,
    var boundAt: Long? = null,
    var activatedAt: Long? = null,
    var failureReason: String? = null
)

/**
 * Coordinated data plane switch between physical links (§58).
 */
data class TransportSwitch(
    val switchId: TransportSwitchId,
    val logicalLinkId: LogicalLinkId,
    val fromPhysicalLinkId: PhysicalLinkId,
    val toPhysicalLinkId: PhysicalLinkId,
    val reason: String,
    var state: TransportSwitchState = TransportSwitchState.REQUESTED,
    val startedAt: Long = System.currentTimeMillis(),
    var completedAt: Long? = null,
    var failureReason: String? = null
)

/**
 * Declared capability model for a transport (§14).
 */
data class TransportCapability(
    val transportType: TransportType,
    val protocolVersion: Int,
    val roleCapabilities: Set<TransportRole>,
    val maxFrameSize: Int,
    val estimatedThroughputClass: ThroughputClass,
    val energyCostClass: EnergyCostClass,
    val setupLatencyClass: SetupLatencyClass,
    val supportsControlPlane: Boolean,
    val supportsDataPlane: Boolean,
    val supportsBidirectionalTraffic: Boolean,
    val supportsPersistentConnection: Boolean,
    val adapterCapabilities: Map<String, String> = emptyMap()
)

/**
 * Point-in-time health metrics of a physical link (§53).
 */
data class TransportHealthSnapshot(
    val transportType: TransportType,
    val physicalLinkId: PhysicalLinkId,
    val observedAt: Long = System.currentTimeMillis(),
    val state: HealthState = HealthState.HEALTHY,
    val latencyEstimateMs: Long? = null,
    val throughputEstimateBytesPerSec: Long? = null,
    val errorRateEstimate: Double? = null,
    val recentFailures: Int = 0,
    val lastSuccessfulActivityAt: Long = System.currentTimeMillis(),
    val energyCostClass: EnergyCostClass = EnergyCostClass.LOW,
    val adapterSignals: Map<String, String> = emptyMap()
)
