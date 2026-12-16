package spike.hybrid.transport.application

import java.security.MessageDigest
import spike.crypto.SessionCryptoProvider
import spike.hybrid.transport.contracts.EstablishmentRequest
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.TransportAdapter
import spike.hybrid.transport.contracts.TransportAdapterEventListener
import spike.hybrid.transport.contracts.TransportBindConfirm
import spike.hybrid.transport.contracts.TransportBindHello
import spike.hybrid.transport.domain.EnergyCostClass
import spike.hybrid.transport.domain.HealthState
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.SetupLatencyClass
import spike.hybrid.transport.domain.ThroughputClass
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.domain.SecureSessionId

class FakeSecureSessionExporter : SecureSessionExporter {
    val exportedSecrets = mutableMapOf<String, ByteArray>()
    var shouldFailExport: Boolean = false

    override suspend fun exportKeyMaterial(
        sessionId: String,
        label: String,
        context: ByteArray,
        length: Int
    ): ByteArray {
        if (shouldFailExport) {
            error("Simulated secure session export failure for testing")
        }
        val key = "$sessionId:$label:${context.joinToString("") { "%02x".format(it) }}"
        return exportedSecrets.computeIfAbsent(key) {
            val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
            digest.copyOf(length)
        }.copyOf()
    }
}

class FakePhysicalConnection(
    override val connectionId: String,
    override val physicalLinkId: PhysicalLinkId,
    override val transportType: TransportType,
    override val transportReference: String = "fake://$transportType",
    override var isOpen: Boolean = true
) : PhysicalTransportConnection {

    val sentFrames = mutableListOf<ByteArray>()
    val inQueue = ArrayDeque<ByteArray>()
    var peerConnection: FakePhysicalConnection? = null
    var autoBindingResponder: (suspend (FakePhysicalConnection, ByteArray) -> Unit)? = null
    var simulatedPeerNodeId: NodeId? = null
    var simulatedPeerExporter: SecureSessionExporter? = null
    var simulatedPeerCrypto: SessionCryptoProvider? = null
    var simulatedSessionId: SecureSessionId? = null
    var lastRemoteNonce: ByteArray? = null

    fun pairWith(peer: FakePhysicalConnection) {
        this.peerConnection = peer
        peer.peerConnection = this
    }

    override suspend fun send(data: ByteArray) {
        if (!isOpen) error("Connection $connectionId is closed")
        sentFrames.add(data.copyOf())
        val peer = peerConnection
        if (peer != null) {
            if (peer.isOpen) {
                peer.inQueue.add(data.copyOf())
            }
        } else {
            autoBindingResponder?.invoke(this, data)
        }
    }

    override suspend fun receive(): ByteArray {
        if (!isOpen) error("Connection $connectionId is closed")
        return inQueue.removeFirstOrNull() ?: byteArrayOf()
    }

    override fun getHealth(): TransportHealthSnapshot = TransportHealthSnapshot(
        transportType = transportType,
        physicalLinkId = physicalLinkId,
        state = if (isOpen) HealthState.HEALTHY else HealthState.UNAVAILABLE
    )

    override fun close() {
        isOpen = false
    }
}

class FakeTransportAdapter(
    override val transportType: TransportType,
    override val capabilities: TransportCapability = defaultCapability(transportType),
    var autoRespondBinding: Boolean = true,
    var defaultSessionExporter: SecureSessionExporter? = null,
    var defaultCryptoProvider: SessionCryptoProvider? = null,
    var defaultSessionId: SecureSessionId? = null,
    var defaultRemoteNodeId: NodeId? = null
) : TransportAdapter {

    val activeConnections = mutableMapOf<String, FakePhysicalConnection>()
    var nextEstablishmentReference: String = "fake://${transportType.name.lowercase()}-ref"
    var shouldFailEstablishment: Boolean = false

    companion object {
        fun defaultCapability(type: TransportType) = TransportCapability(
            transportType = type,
            protocolVersion = 1,
            roleCapabilities = setOf(TransportRole.INITIATOR, TransportRole.ACCEPTOR, TransportRole.GROUP_OWNER, TransportRole.GROUP_CLIENT),
            maxFrameSize = if (type == TransportType.BLE) 512 else 65535,
            estimatedThroughputClass = if (type == TransportType.BLE) ThroughputClass.LOW else ThroughputClass.HIGH,
            energyCostClass = if (type == TransportType.BLE) EnergyCostClass.LOW else EnergyCostClass.HIGH,
            setupLatencyClass = if (type == TransportType.BLE) SetupLatencyClass.LOW else SetupLatencyClass.MEDIUM,
            supportsControlPlane = type == TransportType.BLE,
            supportsDataPlane = true,
            supportsBidirectionalTraffic = true,
            supportsPersistentConnection = true
        )
    }

    override suspend fun establish(request: EstablishmentRequest): PhysicalTransportConnection {
        if (shouldFailEstablishment) {
            error("Simulated adapter establishment failure")
        }
        val physicalLinkId = PhysicalLinkId("phy-${transportType.name.lowercase()}-${request.upgradeAttemptId.value}")
        val conn = FakePhysicalConnection(
            connectionId = "conn-${request.upgradeAttemptId.value}",
            physicalLinkId = physicalLinkId,
            transportType = transportType,
            transportReference = nextEstablishmentReference
        )
        conn.simulatedPeerNodeId = defaultRemoteNodeId ?: request.targetNodeId
        conn.simulatedSessionId = defaultSessionId
        conn.simulatedPeerExporter = defaultSessionExporter
        conn.simulatedPeerCrypto = defaultCryptoProvider
        if (autoRespondBinding) {
            setupAutoBindingResponder(conn, request)
        }
        activeConnections[conn.connectionId] = conn
        return conn
    }

    override suspend fun accept(request: EstablishmentRequest): PhysicalTransportConnection {
        return establish(request)
    }

    override suspend fun openChannel(reference: String): PhysicalTransportConnection {
        val physicalLinkId = PhysicalLinkId("phy-${transportType.name.lowercase()}-chan")
        val conn = FakePhysicalConnection(
            connectionId = "conn-chan-${System.currentTimeMillis()}",
            physicalLinkId = physicalLinkId,
            transportType = transportType,
            transportReference = reference
        )
        activeConnections[conn.connectionId] = conn
        return conn
    }

    override suspend fun send(connection: PhysicalTransportConnection, data: ByteArray) {
        connection.send(data)
    }

    override suspend fun receive(connection: PhysicalTransportConnection): ByteArray {
        return connection.receive()
    }

    override fun getHealth(connection: PhysicalTransportConnection): TransportHealthSnapshot? {
        return connection.getHealth()
    }

    override fun close(connection: PhysicalTransportConnection) {
        connection.close()
        activeConnections.remove(connection.connectionId)
    }

    override fun subscribeEvents(listener: TransportAdapterEventListener) {}

    private fun setupAutoBindingResponder(conn: FakePhysicalConnection, request: EstablishmentRequest) {
        var handshakeComplete = false
        conn.autoBindingResponder = { connection, frame ->
            if (!handshakeComplete && frame.isNotEmpty()) {
                when (frame[0]) {
                    TransportBindingCodec.FRAME_TYPE_HELLO -> {
                        val localHello = TransportBindingCodec.decodeHello(frame)
                        val remoteNonce = ByteArray(32) { (it + 7).toByte() }
                        connection.lastRemoteNonce = remoteNonce
                        val remoteHello = TransportBindHello(
                            bindingProtocolVersion = 1,
                            logicalLinkId = localHello.logicalLinkId,
                            upgradeAttemptId = localHello.upgradeAttemptId,
                            physicalLinkId = localHello.physicalLinkId,
                            transportType = localHello.transportType,
                            transportEpoch = localHello.transportEpoch,
                            senderNodeId = localHello.receiverNodeId,
                            receiverNodeId = localHello.senderNodeId,
                            bindingNonce = remoteNonce
                        )
                        connection.inQueue.add(TransportBindingCodec.encodeHello(remoteHello))
                    }
                    TransportBindingCodec.FRAME_TYPE_PROOF -> {
                        val localProof = TransportBindingCodec.decodeProof(frame)
                        val exporter = connection.simulatedPeerExporter ?: defaultSessionExporter ?: FakeSecureSessionExporter()
                        val crypto = connection.simulatedPeerCrypto ?: defaultCryptoProvider ?: FakeSessionCryptoProvider()
                        val helperService = TransportBindingService(exporter, crypto)
                        val targetNode = connection.simulatedPeerNodeId ?: request.targetNodeId
                        val secret = helperService.exportBindingSecret(
                            sessionId = connection.simulatedSessionId ?: defaultSessionId ?: SecureSessionId("sess-test-1"),
                            localNodeId = localProof.senderNodeId,
                            remoteNodeId = targetNode,
                            logicalLinkId = localProof.logicalLinkId,
                            upgradeAttemptId = localProof.upgradeAttemptId,
                            transportType = connection.transportType,
                            transportEpoch = localProof.transportEpoch
                        )
                        val remoteProof = helperService.createProof(
                            transportBindingSecret = secret,
                            logicalLinkId = localProof.logicalLinkId,
                            upgradeAttemptId = localProof.upgradeAttemptId,
                            physicalLinkId = localProof.physicalLinkId,
                            transportType = connection.transportType,
                            transportEpoch = localProof.transportEpoch,
                            localNodeId = targetNode,
                            remoteNodeId = localProof.senderNodeId,
                            bindingNonce = connection.lastRemoteNonce ?: ByteArray(32) { (it + 7).toByte() }
                        )
                        secret.fill(0)
                        connection.inQueue.add(TransportBindingCodec.encodeProof(remoteProof))
                    }
                    TransportBindingCodec.FRAME_TYPE_CONFIRM -> {
                        val localConfirm = TransportBindingCodec.decodeConfirm(frame)
                        val targetNode = connection.simulatedPeerNodeId ?: request.targetNodeId
                        val remoteConfirm = TransportBindConfirm(
                            logicalLinkId = localConfirm.logicalLinkId,
                            upgradeAttemptId = localConfirm.upgradeAttemptId,
                            physicalLinkId = localConfirm.physicalLinkId,
                            transportEpoch = localConfirm.transportEpoch,
                            senderNodeId = targetNode,
                            confirmed = true,
                            failureReason = null
                        )
                        connection.inQueue.add(TransportBindingCodec.encodeConfirm(remoteConfirm))
                        handshakeComplete = true
                    }
                }
            }
        }
    }
}
