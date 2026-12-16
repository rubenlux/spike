package spike.hybrid.transport.contracts

import spike.encounter.domain.EncounterId
import spike.hybrid.transport.domain.LogicalLink
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLink
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportSwitch
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.TransportUpgradeAttempt
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

/**
 * Normative interfaces and contracts for Hybrid Transport Orchestration Protocol (SPEC-006).
 */

/**
 * Handle to an active or establishing physical transport connection (SPEC-006 §34, §74).
 */
interface PhysicalTransportConnection {
    val connectionId: String
    val physicalLinkId: PhysicalLinkId
    val transportType: TransportType
    val transportReference: String?
    val isOpen: Boolean

    suspend fun send(data: ByteArray)
    suspend fun receive(): ByteArray
    fun getHealth(): TransportHealthSnapshot?
    fun close()
}

/**
 * Listener for events emitted by individual transport adapters (SPEC-006 §33, §74).
 */
interface TransportAdapterEventListener {
    fun onAdapterEvent(event: TransportAdapterEvent)
}

/**
 * Listener for global or link-level hybrid transport events (SPEC-006 §67, §72).
 */
interface HybridTransportEventListener {
    fun onEvent(event: TransportEvent)
}

/**
 * Listener for periodic or change-triggered transport health snapshots (SPEC-006 §53, §72).
 */
interface TransportHealthListener {
    fun onHealthChanged(snapshot: TransportHealthSnapshot)
}

/**
 * Contract implemented by physical transport adapters (e.g. BLE, Wi-Fi Direct) (SPEC-006 §74).
 * Transport adapters MUST NOT depend on application logic, node identity, or session cryptography (§75, §76).
 */
interface TransportAdapter {
    val transportType: TransportType
    val capabilities: TransportCapability

    suspend fun establish(request: EstablishmentRequest): PhysicalTransportConnection
    suspend fun accept(request: EstablishmentRequest): PhysicalTransportConnection
    suspend fun openChannel(reference: String): PhysicalTransportConnection
    suspend fun send(connection: PhysicalTransportConnection, data: ByteArray)
    suspend fun receive(connection: PhysicalTransportConnection): ByteArray
    fun getHealth(connection: PhysicalTransportConnection): TransportHealthSnapshot?
    fun close(connection: PhysicalTransportConnection)
    fun subscribeEvents(listener: TransportAdapterEventListener)
}

/**
 * Stable, high-level communication abstraction exposed to upper protocol layers (SPEC-006 §73).
 * Shields upper layers (e.g., Transfer, RPC) from physical transport switching, upgrade, and fallback.
 */
interface LogicalLinkHandle {
    val logicalLinkId: LogicalLinkId
    val remoteNodeId: NodeId
    val state: LogicalLinkState
    val activeControlTransportId: PhysicalLinkId?
    val activeDataTransportId: PhysicalLinkId?

    suspend fun sendControl(frame: ByteArray)
    suspend fun openDataStream(streamMetadata: Map<String, String> = emptyMap()): String
    suspend fun sendData(streamId: String, data: ByteArray)
    suspend fun receiveData(streamId: String? = null): ByteArray
    suspend fun closeDataStream(streamId: String)
    suspend fun requestTransportUpgrade(transportType: TransportType): TransportUpgradeAttempt
    suspend fun requestFallback(reason: String)
    fun subscribeLinkEvents(listener: HybridTransportEventListener)
    suspend fun close(reason: String)
}

/**
 * Primary orchestrator contract for managing hybrid transport lifecycle, negotiation,
 * binding, activation, fallback, and health evaluation (SPEC-006 §3, §11, §72).
 */
interface HybridTransportOrchestrator {
    suspend fun createLogicalLink(encounterId: EncounterId, secureSessionId: SecureSessionId): LogicalLink
    suspend fun exchangeCapabilities(logicalLinkId: LogicalLinkId): TransportCapabilitiesFrame
    suspend fun evaluateTransportPolicy(logicalLinkId: LogicalLinkId, operationContext: TransportOperationContext): TransportPolicyDecision
    suspend fun requestUpgrade(logicalLinkId: LogicalLinkId, transportType: TransportType): TransportUpgradeAttempt
    suspend fun acceptUpgrade(upgradeAttemptId: UpgradeAttemptId): TransportUpgradeAttempt
    suspend fun rejectUpgrade(upgradeAttemptId: UpgradeAttemptId, reason: String): TransportUpgradeAttempt
    suspend fun resolveTransportRoles(upgradeAttemptId: UpgradeAttemptId): WifiDirectRoleAgreement
    suspend fun establishTransport(upgradeAttemptId: UpgradeAttemptId): PhysicalLink
    suspend fun bindPhysicalLink(physicalLinkId: PhysicalLinkId): PhysicalLink
    suspend fun activateTransport(physicalLinkId: PhysicalLinkId): LogicalLink
    suspend fun getLogicalLink(logicalLinkId: LogicalLinkId): LogicalLink?
    suspend fun getPhysicalLink(physicalLinkId: PhysicalLinkId): PhysicalLink?
    suspend fun getActiveTransports(logicalLinkId: LogicalLinkId): List<PhysicalLink>
    suspend fun getTransportHealth(physicalLinkId: PhysicalLinkId): TransportHealthSnapshot?
    suspend fun requestFallback(logicalLinkId: LogicalLinkId, reason: String): LogicalLink
    suspend fun requestSwitch(logicalLinkId: LogicalLinkId, targetTransport: TransportType): TransportSwitch
    suspend fun closePhysicalLink(physicalLinkId: PhysicalLinkId, reason: String)
    suspend fun closeLogicalLink(logicalLinkId: LogicalLinkId, reason: String)
    suspend fun recover(): List<LogicalLink>
    fun subscribeEvents(listener: HybridTransportEventListener)
    fun subscribeHealth(listener: TransportHealthListener)
}

/**
 * Typealias preserving literal name from SPEC-006 §72 (HybridTransportCore).
 */
typealias HybridTransportCore = HybridTransportOrchestrator
