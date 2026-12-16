package spike.hybrid.transport.application

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import spike.crypto.SessionCryptoProvider
import spike.hybrid.transport.contracts.TransportBindConfirm
import spike.hybrid.transport.contracts.TransportBindHello
import spike.hybrid.transport.contracts.TransportBindProof
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.domain.SecureSessionId

/**
 * Cryptographic transport binding protocol service (SPEC-006 §§37–43).
 */
class TransportBindingService(
    private val secureSessionExporter: SecureSessionExporter,
    private val cryptoProvider: SessionCryptoProvider
) {

    companion object {
        const val BINDING_LABEL: String = "OFFLINE_PROTOCOL_TRANSPORT_BINDING_V1"
        const val BINDING_TOKEN_DOMAIN_TAG: String = "OFFLINE_PROTOCOL_TRANSPORT_BINDING_TOKEN_V1"
        const val BINDING_SECRET_LENGTH: Int = 32
        const val BINDING_NONCE_LENGTH: Int = 32
        const val MAX_BINDING_NONCES: Int = 1000
    }

    // Cache of observed nonces per UpgradeAttemptId to prevent replay attacks (§43)
    private val observedNonces = ConcurrentHashMap<UpgradeAttemptId, MutableSet<String>>()

    /**
     * Builds canonical derivation context (§37).
     * Node IDs are canonically ordered to ensure both peers derive identical secrets.
     */
    fun buildBindingContext(
        localNodeId: NodeId,
        remoteNodeId: NodeId,
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        transportType: TransportType,
        transportEpoch: TransportEpoch
    ): ByteArray {
        val (firstNode, secondNode) = if (localNodeId.value <= remoteNodeId.value) {
            localNodeId to remoteNodeId
        } else {
            remoteNodeId to localNodeId
        }
        val contextStr = "${firstNode.value}:${secondNode.value}:${logicalLinkId.value}:${upgradeAttemptId.value}:${transportType.name}:${transportEpoch.value}"
        return contextStr.encodeToByteArray()
    }

    /**
     * Exports the symmetric Transport Binding Secret from SPEC-005 (§37).
     */
    suspend fun exportBindingSecret(
        sessionId: SecureSessionId,
        localNodeId: NodeId,
        remoteNodeId: NodeId,
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        transportType: TransportType,
        transportEpoch: TransportEpoch
    ): ByteArray {
        val context = buildBindingContext(
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            transportType = transportType,
            transportEpoch = transportEpoch
        )
        return secureSessionExporter.exportKeyMaterial(
            sessionId = sessionId.value,
            label = BINDING_LABEL,
            context = context,
            length = BINDING_SECRET_LENGTH
        )
    }

    /**
     * Generates fresh binding nonce (§38).
     */
    fun generateNonce(): ByteArray = cryptoProvider.secureRandomBytes(BINDING_NONCE_LENGTH)

    /**
     * Computes binding token HMAC-SHA-256 (§38).
     */
    fun computeBindingToken(
        transportBindingSecret: ByteArray,
        senderNodeId: NodeId,
        receiverNodeId: NodeId,
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        physicalLinkId: PhysicalLinkId,
        transportType: TransportType,
        transportEpoch: TransportEpoch,
        bindingNonce: ByteArray
    ): ByteArray {
        val prefix = "$BINDING_TOKEN_DOMAIN_TAG:${senderNodeId.value}:${receiverNodeId.value}:${logicalLinkId.value}:${upgradeAttemptId.value}:${physicalLinkId.value}:${transportType.name}:${transportEpoch.value}:"
        val payload = prefix.encodeToByteArray() + bindingNonce
        return cryptoProvider.hmacSha256(transportBindingSecret, payload)
    }

    /**
     * Creates TRANSPORT_BIND_HELLO message (§40).
     */
    fun createHello(
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        physicalLinkId: PhysicalLinkId,
        transportType: TransportType,
        transportEpoch: TransportEpoch,
        localNodeId: NodeId,
        remoteNodeId: NodeId
    ): Pair<TransportBindHello, ByteArray> {
        val nonce = generateNonce()
        val hello = TransportBindHello(
            bindingProtocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportType = transportType,
            transportEpoch = transportEpoch,
            senderNodeId = localNodeId,
            receiverNodeId = remoteNodeId,
            bindingNonce = nonce
        )
        return hello to nonce
    }

    /**
     * Creates TRANSPORT_BIND_PROOF message (§41).
     */
    fun createProof(
        transportBindingSecret: ByteArray,
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        physicalLinkId: PhysicalLinkId,
        transportType: TransportType,
        transportEpoch: TransportEpoch,
        localNodeId: NodeId,
        remoteNodeId: NodeId,
        bindingNonce: ByteArray
    ): TransportBindProof {
        val token = computeBindingToken(
            transportBindingSecret = transportBindingSecret,
            senderNodeId = localNodeId,
            receiverNodeId = remoteNodeId,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportType = transportType,
            transportEpoch = transportEpoch,
            bindingNonce = bindingNonce
        )
        return TransportBindProof(
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = transportEpoch,
            senderNodeId = localNodeId,
            bindingNonce = bindingNonce,
            bindingToken = token
        )
    }

    /**
     * Validates an inbound TRANSPORT_BIND_PROOF (§42, §43).
     */
    fun verifyProof(
        proof: TransportBindProof,
        transportBindingSecret: ByteArray,
        expectedLogicalLinkId: LogicalLinkId,
        expectedUpgradeAttemptId: UpgradeAttemptId,
        expectedPhysicalLinkId: PhysicalLinkId,
        expectedTransportType: TransportType,
        expectedTransportEpoch: TransportEpoch,
        localNodeId: NodeId,
        remoteNodeId: NodeId
    ): TransportBindConfirm {
        if (proof.logicalLinkId != expectedLogicalLinkId) {
            throw HybridTransportError.BindingError.BindingLogicalLinkMismatch(
                "Proof logical link ${proof.logicalLinkId.value} != expected ${expectedLogicalLinkId.value}"
            )
        }
        if (proof.upgradeAttemptId != expectedUpgradeAttemptId) {
            throw HybridTransportError.BindingError.BindingUpgradeAttemptMismatch(
                "Proof upgrade attempt ${proof.upgradeAttemptId.value} != expected ${expectedUpgradeAttemptId.value}"
            )
        }
        if (proof.physicalLinkId != expectedPhysicalLinkId) {
            throw HybridTransportError.BindingError.BindingPhysicalLinkMismatch(
                "Proof physical link ${proof.physicalLinkId.value} != expected ${expectedPhysicalLinkId.value}"
            )
        }
        if (proof.transportEpoch != expectedTransportEpoch) {
            throw HybridTransportError.BindingError.BindingEpochMismatch(
                "Proof epoch ${proof.transportEpoch.value} != expected ${expectedTransportEpoch.value}"
            )
        }
        if (proof.senderNodeId != remoteNodeId) {
            throw HybridTransportError.BindingError.BindingNodeMismatch(
                "Proof sender ${proof.senderNodeId.value} != expected remote peer ${remoteNodeId.value}"
            )
        }

        // Directional token validation (§38): sender is remote, receiver is local
        val expectedToken = computeBindingToken(
            transportBindingSecret = transportBindingSecret,
            senderNodeId = remoteNodeId,
            receiverNodeId = localNodeId,
            logicalLinkId = expectedLogicalLinkId,
            upgradeAttemptId = expectedUpgradeAttemptId,
            physicalLinkId = expectedPhysicalLinkId,
            transportType = expectedTransportType,
            transportEpoch = expectedTransportEpoch,
            bindingNonce = proof.bindingNonce
        )

        if (!MessageDigest.isEqual(proof.bindingToken, expectedToken)) {
            throw HybridTransportError.BindingError.InvalidBindingToken(
                "Binding token HMAC verification failed for physical link ${expectedPhysicalLinkId.value}"
            )
        }

        // Replay protection (§43): recorded ONLY after token HMAC is verified to prevent unauthenticated DoS
        val nonceKey = proof.bindingNonce.joinToString("") { "%02x".format(it) }
        val attemptNonces = observedNonces.computeIfAbsent(proof.upgradeAttemptId) { ConcurrentHashMap.newKeySet() }
        if (attemptNonces.size >= MAX_BINDING_NONCES || !attemptNonces.add(nonceKey)) {
            throw HybridTransportError.BindingError.BindingReplayDetected(
                "Binding nonce $nonceKey was already used in attempt ${proof.upgradeAttemptId.value}"
            )
        }

        return TransportBindConfirm(
            logicalLinkId = expectedLogicalLinkId,
            upgradeAttemptId = expectedUpgradeAttemptId,
            physicalLinkId = expectedPhysicalLinkId,
            transportEpoch = expectedTransportEpoch,
            senderNodeId = localNodeId,
            confirmed = true
        )
    }

    /**
     * Cleans cached replay state for completed or failed upgrade attempt.
     */
    fun clearAttemptState(upgradeAttemptId: UpgradeAttemptId) {
        observedNonces.remove(upgradeAttemptId)
    }
}
