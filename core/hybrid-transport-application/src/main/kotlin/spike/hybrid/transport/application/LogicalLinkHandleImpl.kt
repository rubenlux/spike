package spike.hybrid.transport.application

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import spike.hybrid.transport.contracts.HybridTransportEventListener
import spike.hybrid.transport.contracts.LogicalLinkHandle
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLink
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.TransportUpgradeAttempt
import spike.identity.domain.NodeId

/**
 * Implementation of LogicalLinkHandle for upper layers (SPEC-006 §73).
 */
class LogicalLinkHandleImpl(
    private val orchestrator: HybridTransportOrchestratorImpl,
    private val initialLink: LogicalLink
) : LogicalLinkHandle {

    private val currentLink: LogicalLink
        get() = orchestrator.getLogicalLinkDirect(initialLink.logicalLinkId) ?: initialLink

    override val logicalLinkId: LogicalLinkId
        get() = currentLink.logicalLinkId

    override val remoteNodeId: NodeId
        get() = currentLink.remoteNodeId

    override val state: LogicalLinkState
        get() = currentLink.state

    override val activeControlTransportId: PhysicalLinkId?
        get() = currentLink.controlTransportId

    override val activeDataTransportId: PhysicalLinkId?
        get() = currentLink.dataTransportId

    private val activeStreams = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override suspend fun sendControl(frame: ByteArray) {
        val link = currentLink
        val controlId = link.controlTransportId
            ?: error("LogicalLink ${link.logicalLinkId.value} has no active control transport")
        val conn = orchestrator.getConnection(controlId)
            ?: error("No physical connection for control transport ${controlId.value}")
        conn.send(frame)
    }

    override suspend fun openDataStream(streamMetadata: Map<String, String>): String {
        val streamId = "stream-${System.currentTimeMillis()}-${(1000..9999).random()}"
        activeStreams.add(streamId)
        return streamId
    }

    override suspend fun sendData(streamId: String, data: ByteArray) {
        val link = currentLink
        val dataId = link.dataTransportId
        if (dataId != null && link.state == LogicalLinkState.HYBRID_ACTIVE) {
            val phyLink = orchestrator.getPhysicalLink(dataId)
            val conn = orchestrator.getConnection(dataId)
            val keyMaterial = orchestrator.getDataPlaneKeyMaterial(dataId)
            if (phyLink != null && phyLink.bindingState == BindingState.BOUND && phyLink.state == PhysicalLinkState.ACTIVE && conn != null && keyMaterial != null) {
                if (data.size > DataPlaneSecurityService.MAX_DATA_PLANE_RECORD_SIZE) {
                    throw HybridTransportError.DataPlaneError.DataPlaneRecordTooLarge(
                        "Payload size ${data.size} exceeds maximum data plane record size (${DataPlaneSecurityService.MAX_DATA_PLANE_RECORD_SIZE})"
                    )
                }
                val seq = keyMaterial.nextSendSequence()
                val record = orchestrator.dataPlaneSecurityService.encryptPayload(
                    keyMaterial = keyMaterial,
                    recordVersion = 1,
                    logicalLinkId = link.logicalLinkId,
                    physicalLinkId = dataId,
                    transportEpoch = link.transportEpoch,
                    keyEpoch = 0,
                    sequenceNumber = seq,
                    streamType = 1,
                    plaintext = data
                )
                val encodedRecord = DataPlaneRecordCodec.encode(record)
                conn.send(encodedRecord)
                return
            }
        }

        if (link.state != LogicalLinkState.HYBRID_ACTIVE) {
            throw HybridTransportError.ActivationError.TransportNotBound(
                "Cannot send application data: LogicalLink ${link.logicalLinkId.value} is in state ${link.state} (requires HYBRID_ACTIVE)"
            )
        }

        throw HybridTransportError.ActivationError.TransportNotBound(
            "Cannot send application data: Physical data transport $dataId is not BOUND and ACTIVE"
        )
    }

    override suspend fun receiveData(streamId: String?): ByteArray {
        val link = currentLink
        val dataId = link.dataTransportId
        if (dataId == null || link.state != LogicalLinkState.HYBRID_ACTIVE) {
            throw HybridTransportError.ActivationError.TransportNotBound(
                "Cannot receive data: LogicalLink ${link.logicalLinkId.value} is not in HYBRID_ACTIVE state (current: ${link.state})"
            )
        }
        val phyLink = orchestrator.getPhysicalLink(dataId)
        if (phyLink == null || phyLink.bindingState != BindingState.BOUND || phyLink.state != PhysicalLinkState.ACTIVE) {
            throw HybridTransportError.ActivationError.TransportNotBound(
                "Physical transport ${dataId.value} is not BOUND and ACTIVE (bindingState=${phyLink?.bindingState}, state=${phyLink?.state})"
            )
        }
        val conn = orchestrator.getConnection(dataId)
            ?: throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "No physical connection found for data transport ${dataId.value}"
            )
        val keyMaterial = orchestrator.getDataPlaneKeyMaterial(dataId)
            ?: throw HybridTransportError.DataPlaneError.DataPlaneKeyDerivationFailure(
                "No data plane key material found for data transport ${dataId.value}"
            )

        val frameBytes = conn.receive()
        if (frameBytes.isEmpty()) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Connection closed or empty frame received")
        }

        val record = DataPlaneRecordCodec.decode(frameBytes)

        return orchestrator.dataPlaneSecurityService.decryptPayload(
            keyMaterial = keyMaterial,
            record = record,
            expectedEpoch = link.transportEpoch,
            expectedLogicalLinkId = link.logicalLinkId,
            expectedPhysicalLinkId = dataId
        )
    }

    override suspend fun closeDataStream(streamId: String) {
        activeStreams.remove(streamId)
    }

    override suspend fun requestTransportUpgrade(transportType: TransportType): TransportUpgradeAttempt {
        return orchestrator.requestUpgrade(currentLink.logicalLinkId, transportType)
    }

    override suspend fun requestFallback(reason: String) {
        orchestrator.requestFallback(currentLink.logicalLinkId, reason)
    }

    override fun subscribeLinkEvents(listener: HybridTransportEventListener) {
        val targetLinkId = initialLink.logicalLinkId
        orchestrator.subscribeEvents(object : HybridTransportEventListener {
            override fun onEvent(event: spike.hybrid.transport.contracts.TransportEvent) {
                if (event.logicalLinkId == targetLinkId) {
                    listener.onEvent(event)
                }
            }
        })
    }

    override suspend fun close(reason: String) {
        orchestrator.closeLogicalLink(currentLink.logicalLinkId, reason)
    }
}
