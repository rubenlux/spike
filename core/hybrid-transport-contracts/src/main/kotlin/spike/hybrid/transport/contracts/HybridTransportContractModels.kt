package spike.hybrid.transport.contracts

import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId

/**
 * Data models and wire-level protocol structures for Hybrid Transport Contracts (SPEC-006).
 */

/**
 * Transport capability exchange frame transmitted over secure control channel (SPEC-006 §16).
 */
data class TransportCapabilitiesFrame(
    val protocolVersion: Int = 1,
    val logicalLinkId: LogicalLinkId,
    val nodeId: NodeId,
    val supportedTransports: List<TransportType>,
    val transportCapabilities: List<TransportCapability>,
    val policyHints: Map<String, String> = emptyMap(),
    val capabilityNonce: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransportCapabilitiesFrame) return false
        return protocolVersion == other.protocolVersion &&
            logicalLinkId == other.logicalLinkId &&
            nodeId == other.nodeId &&
            supportedTransports == other.supportedTransports &&
            transportCapabilities == other.transportCapabilities &&
            policyHints == other.policyHints &&
            capabilityNonce.contentEquals(other.capabilityNonce)
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + logicalLinkId.hashCode()
        result = 31 * result + nodeId.hashCode()
        result = 31 * result + supportedTransports.hashCode()
        result = 31 * result + transportCapabilities.hashCode()
        result = 31 * result + policyHints.hashCode()
        result = 31 * result + capabilityNonce.contentHashCode()
        return result
    }
}

/**
 * Proposal for Wi-Fi Direct peer roles (SPEC-006 §25).
 */
data class WifiDirectRoleProposal(
    val upgradeAttemptId: UpgradeAttemptId,
    val logicalLinkId: LogicalLinkId,
    val proposerNodeId: NodeId,
    val proposedLocalRole: TransportRole,
    val proposedRemoteRole: TransportRole,
    val roleScoreSummary: Map<String, String> = emptyMap(),
    val proposalNonce: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WifiDirectRoleProposal) return false
        return upgradeAttemptId == other.upgradeAttemptId &&
            logicalLinkId == other.logicalLinkId &&
            proposerNodeId == other.proposerNodeId &&
            proposedLocalRole == other.proposedLocalRole &&
            proposedRemoteRole == other.proposedRemoteRole &&
            roleScoreSummary == other.roleScoreSummary &&
            proposalNonce.contentEquals(other.proposalNonce)
    }

    override fun hashCode(): Int {
        var result = upgradeAttemptId.hashCode()
        result = 31 * result + logicalLinkId.hashCode()
        result = 31 * result + proposerNodeId.hashCode()
        result = 31 * result + proposedLocalRole.hashCode()
        result = 31 * result + proposedRemoteRole.hashCode()
        result = 31 * result + roleScoreSummary.hashCode()
        result = 31 * result + proposalNonce.contentHashCode()
        return result
    }
}

/**
 * Role agreement disposition (SPEC-006 §26).
 */
enum class RoleAgreementDisposition {
    ACCEPT,
    COUNTER,
    REJECT
}

/**
 * Finalized or proposed role agreement (SPEC-006 §26).
 */
data class WifiDirectRoleAgreement(
    val upgradeAttemptId: UpgradeAttemptId,
    val disposition: RoleAgreementDisposition,
    val agreedLocalRole: TransportRole? = null,
    val agreedRemoteRole: TransportRole? = null,
    val reason: String? = null
)

/**
 * Contextual input for transport policy evaluation (SPEC-006 §28).
 */
data class TransportOperationContext(
    val expectedPayloadSize: Long? = null,
    val operationPriority: Int = 0,
    val energyPolicy: String? = null,
    val userPolicyOverrides: Map<String, String> = emptyMap()
)

/**
 * Decision output from the Transport Policy Engine (SPEC-006 §28).
 */
data class TransportPolicyDecision(
    val preferredControlTransport: TransportType,
    val preferredDataTransport: TransportType,
    val upgradeRecommended: Boolean,
    val fallbackOrder: List<TransportType>,
    val reasonCodes: List<String> = emptyList(),
    val policyVersion: Int = 1
)

/**
 * Parameters for establishing a physical transport connection (SPEC-006 §33, §74).
 */
data class EstablishmentRequest(
    val upgradeAttemptId: UpgradeAttemptId,
    val logicalLinkId: LogicalLinkId,
    val targetNodeId: NodeId,
    val transportType: TransportType,
    val assignedRole: TransportRole,
    val roleScoreSummary: Map<String, String> = emptyMap(),
    val parameters: Map<String, String> = emptyMap()
)

/**
 * Result of establishing a physical transport connection (SPEC-006 §33, §74).
 */
data class EstablishmentResult(
    val isSuccess: Boolean,
    val connection: PhysicalTransportConnection? = null,
    val transportReference: String? = null,
    val assignedRole: TransportRole? = null,
    val failureReason: String? = null
)

/**
 * Initial binding handshake message sent over the newly established physical link (SPEC-006 §40).
 */
data class TransportBindHello(
    val bindingProtocolVersion: Int = 1,
    val logicalLinkId: LogicalLinkId,
    val upgradeAttemptId: UpgradeAttemptId,
    val physicalLinkId: PhysicalLinkId,
    val transportType: TransportType,
    val transportEpoch: TransportEpoch,
    val senderNodeId: NodeId,
    val receiverNodeId: NodeId,
    val bindingNonce: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransportBindHello) return false
        return bindingProtocolVersion == other.bindingProtocolVersion &&
            logicalLinkId == other.logicalLinkId &&
            upgradeAttemptId == other.upgradeAttemptId &&
            physicalLinkId == other.physicalLinkId &&
            transportType == other.transportType &&
            transportEpoch == other.transportEpoch &&
            senderNodeId == other.senderNodeId &&
            receiverNodeId == other.receiverNodeId &&
            bindingNonce.contentEquals(other.bindingNonce)
    }

    override fun hashCode(): Int {
        var result = bindingProtocolVersion
        result = 31 * result + logicalLinkId.hashCode()
        result = 31 * result + upgradeAttemptId.hashCode()
        result = 31 * result + physicalLinkId.hashCode()
        result = 31 * result + transportType.hashCode()
        result = 31 * result + transportEpoch.hashCode()
        result = 31 * result + senderNodeId.hashCode()
        result = 31 * result + receiverNodeId.hashCode()
        result = 31 * result + bindingNonce.contentHashCode()
        return result
    }
}

/**
 * Proof containing HMAC binding token sent over the new physical link (SPEC-006 §41).
 */
data class TransportBindProof(
    val logicalLinkId: LogicalLinkId,
    val upgradeAttemptId: UpgradeAttemptId,
    val physicalLinkId: PhysicalLinkId,
    val transportEpoch: TransportEpoch,
    val senderNodeId: NodeId,
    val bindingNonce: ByteArray,
    val bindingToken: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransportBindProof) return false
        return logicalLinkId == other.logicalLinkId &&
            upgradeAttemptId == other.upgradeAttemptId &&
            physicalLinkId == other.physicalLinkId &&
            transportEpoch == other.transportEpoch &&
            senderNodeId == other.senderNodeId &&
            bindingNonce.contentEquals(other.bindingNonce) &&
            bindingToken.contentEquals(other.bindingToken)
    }

    override fun hashCode(): Int {
        var result = logicalLinkId.hashCode()
        result = 31 * result + upgradeAttemptId.hashCode()
        result = 31 * result + physicalLinkId.hashCode()
        result = 31 * result + transportEpoch.hashCode()
        result = 31 * result + senderNodeId.hashCode()
        result = 31 * result + bindingNonce.contentHashCode()
        result = 31 * result + bindingToken.contentHashCode()
        return result
    }
}

/**
 * Binding confirmation message confirming cryptographic binding completion (SPEC-006 §39).
 */
data class TransportBindConfirm(
    val logicalLinkId: LogicalLinkId,
    val upgradeAttemptId: UpgradeAttemptId,
    val physicalLinkId: PhysicalLinkId,
    val transportEpoch: TransportEpoch,
    val senderNodeId: NodeId,
    val confirmed: Boolean,
    val failureReason: String? = null
)

/**
 * AEAD encrypted data frame transmitted over the active data plane (SPEC-006 §50).
 */
data class DataPlaneRecord(
    val recordVersion: Int = 1,
    val logicalLinkId: LogicalLinkId,
    val physicalLinkId: PhysicalLinkId,
    val transportEpoch: TransportEpoch,
    val keyEpoch: Int,
    val sequenceNumber: Long,
    val streamType: Int,
    val ciphertextLength: Int,
    val ciphertext: ByteArray,
    val authenticationTag: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DataPlaneRecord) return false
        return recordVersion == other.recordVersion &&
            logicalLinkId == other.logicalLinkId &&
            physicalLinkId == other.physicalLinkId &&
            transportEpoch == other.transportEpoch &&
            keyEpoch == other.keyEpoch &&
            sequenceNumber == other.sequenceNumber &&
            streamType == other.streamType &&
            ciphertextLength == other.ciphertextLength &&
            ciphertext.contentEquals(other.ciphertext) &&
            authenticationTag.contentEquals(other.authenticationTag)
    }

    override fun hashCode(): Int {
        var result = recordVersion
        result = 31 * result + logicalLinkId.hashCode()
        result = 31 * result + physicalLinkId.hashCode()
        result = 31 * result + transportEpoch.hashCode()
        result = 31 * result + keyEpoch.hashCode()
        result = 31 * result + sequenceNumber.hashCode()
        result = 31 * result + streamType.hashCode()
        result = 31 * result + ciphertextLength
        result = 31 * result + ciphertext.contentHashCode()
        result = 31 * result + authenticationTag.contentHashCode()
        return result
    }
}

/**
 * Normative event types for hybrid transport orchestration (SPEC-006 §67).
 */
enum class TransportEventType {
    LOGICAL_LINK_CREATION_STARTED,
    LOGICAL_LINK_CREATED,
    TRANSPORT_CAPABILITIES_SENT,
    TRANSPORT_CAPABILITIES_RECEIVED,
    TRANSPORT_CAPABILITIES_VALIDATED,
    TRANSPORT_POLICY_EVALUATED,
    TRANSPORT_UPGRADE_RECOMMENDED,
    TRANSPORT_UPGRADE_PROPOSED,
    TRANSPORT_UPGRADE_ACCEPTED,
    TRANSPORT_UPGRADE_REJECTED,
    TRANSPORT_ROLE_RESOLUTION_STARTED,
    TRANSPORT_ROLE_RESOLVED,
    TRANSPORT_ESTABLISHMENT_STARTED,
    TRANSPORT_PHYSICALLY_CONNECTED,
    TRANSPORT_BINDING_STARTED,
    TRANSPORT_BIND_HELLO_SENT,
    TRANSPORT_BIND_HELLO_RECEIVED,
    TRANSPORT_BIND_PROOF_SENT,
    TRANSPORT_BIND_PROOF_RECEIVED,
    TRANSPORT_BINDING_SUCCEEDED,
    TRANSPORT_BINDING_FAILED,
    TRANSPORT_ACTIVATION_STARTED,
    TRANSPORT_ACTIVATED,
    LOGICAL_LINK_HYBRID_ACTIVE,
    TRANSPORT_HEALTH_DEGRADED,
    TRANSPORT_HEALTH_UNSTABLE,
    TRANSPORT_CONNECTION_LOST,
    TRANSPORT_FALLBACK_STARTED,
    TRANSPORT_FALLBACK_COMPLETED,
    TRANSPORT_FALLBACK_FAILED,
    TRANSPORT_SWITCH_STARTED,
    TRANSPORT_SWITCH_COMPLETED,
    TRANSPORT_SWITCH_ROLLED_BACK,
    TRANSPORT_SWITCH_FAILED,
    PHYSICAL_LINK_CLOSED,
    LOGICAL_LINK_CLOSED,
    LOGICAL_LINK_FAILED
}

/**
 * Structured transport event record (SPEC-006 §67, §71).
 */
data class TransportEvent(
    val eventId: String,
    val eventType: TransportEventType,
    val logicalLinkId: LogicalLinkId? = null,
    val physicalLinkId: PhysicalLinkId? = null,
    val upgradeAttemptId: UpgradeAttemptId? = null,
    val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    val metadata: Map<String, String> = emptyMap()
)

/**
 * Events emitted by concrete transport adapters (SPEC-006 §33).
 */
enum class TransportAdapterEventType {
    ESTABLISHMENT_STARTED,
    PEER_DISCOVERED,
    ROLE_ASSIGNED,
    PHYSICAL_CONNECTED,
    CONNECTION_FAILED,
    CONNECTION_LOST
}

/**
 * Event notification from an underlying transport adapter (SPEC-006 §33).
 */
data class TransportAdapterEvent(
    val eventType: TransportAdapterEventType,
    val transportType: TransportType,
    val transportReference: String? = null,
    val assignedRole: TransportRole? = null,
    val occurredAtEpochMillis: Long = System.currentTimeMillis(),
    val errorMessage: String? = null,
    val metadata: Map<String, String> = emptyMap()
)

/**
 * Formal configuration and credentials frame for Wi-Fi Direct Autonomous Group (SPEC-006 §§33–34).
 *
 * Exchanged between Group Owner and Group Client over the secure control channel
 * prior to physical socket connection.
 *
 * Security Notice:
 * - The passphrase is strictly masked in [toString] to avoid accidental plaintext leakage in application logs.
 * - Transport of this frame must be authorized and protected by an authenticated [SecureSession] (SPEC-005).
 */
data class WifiDirectGroupConfigFrame(
    val protocolVersion: Int = 1,
    val upgradeAttemptId: UpgradeAttemptId,
    val networkName: String,
    val passphrase: String? = null,
    val groupOwnerAddress: String,
    val groupOwnerPort: Int
) {
    init {
        require(protocolVersion == 1) { "Unsupported protocol version: $protocolVersion" }
        require(upgradeAttemptId.value.isNotBlank()) { "UpgradeAttemptId must not be blank" }
        require(upgradeAttemptId.value.length <= 128) {
            "UpgradeAttemptId exceeds maximum length of 128 characters: ${upgradeAttemptId.value.length}"
        }
        require(networkName.isNotBlank()) { "Network name (SSID) must not be blank" }
        val ssidBytes = networkName.encodeToByteArray()
        require(ssidBytes.size in 1..64) {
            "Network name (SSID) size out of bounds (1..64 bytes): ${ssidBytes.size}"
        }
        if (passphrase != null) {
            require(passphrase.length in 8..63) {
                "Passphrase must be between 8 and 63 characters (was ${passphrase.length})"
            }
            require(passphrase.all { it.code in 32..126 }) {
                "Passphrase must contain only printable ASCII characters"
            }
        }
        require(isValidIpAddress(groupOwnerAddress)) {
            "Invalid group owner IP address: $groupOwnerAddress"
        }
        require(groupOwnerPort in 1..65535) {
            "Port must be in range 1..65535: $groupOwnerPort"
        }
    }

    fun encode(): ByteArray = WifiDirectGroupConfigCodec.encode(this)

    override fun toString(): String {
        val maskedPassphrase = if (passphrase != null) "[PROTECTED]" else "null"
        return "WifiDirectGroupConfigFrame(protocolVersion=$protocolVersion, upgradeAttemptId=$upgradeAttemptId, networkName='$networkName', passphrase=$maskedPassphrase, groupOwnerAddress='$groupOwnerAddress', groupOwnerPort=$groupOwnerPort)"
    }

    companion object {
        fun decode(bytes: ByteArray): WifiDirectGroupConfigFrame = WifiDirectGroupConfigCodec.decode(bytes)

        fun isValidIpAddress(address: String): Boolean {
            if (address.isBlank()) return false
            val trimmed = address.trim()
            val parts = trimmed.split(".")
            if (parts.size == 4) {
                return parts.all { part ->
                    if (part.isEmpty() || part.length > 3) return@all false
                    if (part.length > 1 && part.startsWith("0")) return@all false
                    val num = part.toIntOrNull() ?: return@all false
                    num in 0..255
                }
            }
            if (trimmed.contains(":")) {
                return try {
                    val addr = java.net.InetAddress.getByName(trimmed)
                    addr.address.size == 16
                } catch (_: Exception) {
                    false
                }
            }
            return false
        }
    }
}

/**
 * Transport activation frame sent over authenticated BLE control channel (SPEC-006 §44).
 */
data class TransportActivateFrame(
    val protocolVersion: Int = 1,
    val logicalLinkId: LogicalLinkId,
    val upgradeAttemptId: UpgradeAttemptId,
    val physicalLinkId: PhysicalLinkId,
    val transportEpoch: TransportEpoch,
    val senderNodeId: NodeId,
    val activationNonce: ByteArray
) {
    init {
        require(protocolVersion == 1) { "Unsupported protocol version: $protocolVersion" }
        require(activationNonce.size == 32) { "Activation nonce must be 32 bytes (was ${activationNonce.size})" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransportActivateFrame) return false
        return protocolVersion == other.protocolVersion &&
            logicalLinkId == other.logicalLinkId &&
            upgradeAttemptId == other.upgradeAttemptId &&
            physicalLinkId == other.physicalLinkId &&
            transportEpoch == other.transportEpoch &&
            senderNodeId == other.senderNodeId &&
            activationNonce.contentEquals(other.activationNonce)
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + logicalLinkId.hashCode()
        result = 31 * result + upgradeAttemptId.hashCode()
        result = 31 * result + physicalLinkId.hashCode()
        result = 31 * result + transportEpoch.hashCode()
        result = 31 * result + senderNodeId.hashCode()
        result = 31 * result + activationNonce.contentHashCode()
        return result
    }
}

/**
 * Transport activation acknowledgement frame sent over authenticated BLE control channel (SPEC-006 §44).
 */
data class TransportActivateAckFrame(
    val protocolVersion: Int = 1,
    val logicalLinkId: LogicalLinkId,
    val upgradeAttemptId: UpgradeAttemptId,
    val physicalLinkId: PhysicalLinkId,
    val transportEpoch: TransportEpoch,
    val senderNodeId: NodeId,
    val activationNonce: ByteArray,
    val acknowledged: Boolean,
    val failureReason: String? = null
) {
    init {
        require(protocolVersion == 1) { "Unsupported protocol version: $protocolVersion" }
        require(activationNonce.size == 32) { "Activation nonce must be 32 bytes (was ${activationNonce.size})" }
        if (!acknowledged) {
            require(!failureReason.isNullOrBlank()) { "Failure reason must be provided when acknowledged is false" }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransportActivateAckFrame) return false
        return protocolVersion == other.protocolVersion &&
            logicalLinkId == other.logicalLinkId &&
            upgradeAttemptId == other.upgradeAttemptId &&
            physicalLinkId == other.physicalLinkId &&
            transportEpoch == other.transportEpoch &&
            senderNodeId == other.senderNodeId &&
            activationNonce.contentEquals(other.activationNonce) &&
            acknowledged == other.acknowledged &&
            failureReason == other.failureReason
    }

    override fun hashCode(): Int {
        var result = protocolVersion
        result = 31 * result + logicalLinkId.hashCode()
        result = 31 * result + upgradeAttemptId.hashCode()
        result = 31 * result + physicalLinkId.hashCode()
        result = 31 * result + transportEpoch.hashCode()
        result = 31 * result + senderNodeId.hashCode()
        result = 31 * result + activationNonce.contentHashCode()
        result = 31 * result + acknowledged.hashCode()
        result = 31 * result + (failureReason?.hashCode() ?: 0)
        return result
    }
}

