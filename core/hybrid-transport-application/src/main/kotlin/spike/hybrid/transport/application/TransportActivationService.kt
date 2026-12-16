package spike.hybrid.transport.application

import java.util.concurrent.ConcurrentHashMap
import spike.crypto.SessionCryptoProvider
import spike.hybrid.transport.contracts.TransportActivateAckFrame
import spike.hybrid.transport.contracts.TransportActivateFrame
import spike.hybrid.transport.contracts.TransportActivationCodec
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.domain.SecureRecordType

/**
 * Service orchestrating the cryptographic transport activation control exchange (SPEC-006 §44).
 *
 * Responsibilities:
 * - Frames and serializes [TransportActivateFrame] and [TransportActivateAckFrame].
 * - Authenticates and encrypts activation messages using SPEC-005 AEAD [SecureRecordType.TRANSPORT_UPGRADE]
 *   and requires that exact record type on reception (DEF-SEC-03).
 * - Decrypts and authenticates incoming records from the BLE secure session.
 * - Enforces strict validation of [LogicalLinkId], [UpgradeAttemptId], [PhysicalLinkId], [TransportEpoch], and [NodeId].
 * - Enforces replay protection: prevents replaying activation nonces across or within upgrade attempts.
 * - Handles negative acknowledgement validation and error reporting.
 */
class TransportActivationService(
    val secureSessionCore: SecureSessionCore?,
    val cryptoProvider: SessionCryptoProvider
) {

    // Replay cache per UpgradeAttemptId: maps attempt value -> set of processed nonce hex strings
    private val processedNoncesByAttempt = ConcurrentHashMap<String, MutableSet<String>>()

    fun hasSecureSessionCore(): Boolean = secureSessionCore != null

    private fun getRequiredSecureSessionCore(): SecureSessionCore =
        secureSessionCore ?: throw IllegalStateException("SecureSessionCore is required for Transport Activation")

    /**
     * Generates a new 32-byte secure random nonce for activation.
     */
    fun generateActivationNonce(): ByteArray = cryptoProvider.secureRandomBytes(32)

    /**
     * Creates and encrypts a [TransportActivateFrame] using the authenticated BLE session.
     */
    suspend fun encryptActivateFrame(
        sessionId: String,
        frame: TransportActivateFrame
    ): ByteArray {
        val core = getRequiredSecureSessionCore()
        val plaintext = TransportActivationCodec.encodeActivate(frame)
        return core.encrypt(sessionId, SecureRecordType.TRANSPORT_UPGRADE, plaintext)
    }

    /**
     * Decrypts an incoming record from the BLE session and decodes it as a [TransportActivateFrame].
     */
    suspend fun decryptActivateFrame(
        sessionId: String,
        encryptedRecord: ByteArray
    ): TransportActivateFrame {
        val core = getRequiredSecureSessionCore()
        val plaintext = try {
            core.decrypt(sessionId, encryptedRecord, SecureRecordType.TRANSPORT_UPGRADE)
        } catch (e: Exception) {
            throw HybridTransportError.ActivationError.ActivationRejected(
                "Failed to decrypt activation frame: ${e.message}"
            )
        }
        return TransportActivationCodec.decodeActivate(plaintext)
    }

    /**
     * Validates that an incoming [TransportActivateFrame] matches all expected parameters
     * and has not been replayed.
     */
    fun validateActivateFrame(
        frame: TransportActivateFrame,
        expectedLogicalLinkId: LogicalLinkId,
        expectedUpgradeAttemptId: UpgradeAttemptId,
        expectedPhysicalLinkId: PhysicalLinkId,
        expectedTransportEpoch: TransportEpoch,
        expectedSenderNodeId: NodeId
    ) {
        if (frame.logicalLinkId != expectedLogicalLinkId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation frame logicalLinkId mismatch: expected '${expectedLogicalLinkId.value}', got '${frame.logicalLinkId.value}'"
            )
        }
        if (frame.upgradeAttemptId != expectedUpgradeAttemptId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation frame upgradeAttemptId mismatch: expected '${expectedUpgradeAttemptId.value}', got '${frame.upgradeAttemptId.value}'"
            )
        }
        if (frame.physicalLinkId != expectedPhysicalLinkId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation frame physicalLinkId mismatch: expected '${expectedPhysicalLinkId.value}', got '${frame.physicalLinkId.value}'"
            )
        }
        if (frame.transportEpoch != expectedTransportEpoch) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation frame transportEpoch mismatch: expected ${expectedTransportEpoch.value}, got ${frame.transportEpoch.value}"
            )
        }
        if (frame.senderNodeId != expectedSenderNodeId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation frame senderNodeId mismatch: expected '${expectedSenderNodeId.value}', got '${frame.senderNodeId.value}'"
            )
        }

        // Replay verification
        val attemptKey = frame.upgradeAttemptId.value
        val nonceSet = processedNoncesByAttempt.computeIfAbsent(attemptKey) { ConcurrentHashMap.newKeySet() }
        val nonceHex = frame.activationNonce.joinToString("") { "%02x".format(it) }
        if (!nonceSet.add(nonceHex)) {
            throw HybridTransportError.ActivationError.ActivationReplayDetected(
                "Replay detected: activation nonce has already been processed for attempt $attemptKey"
            )
        }
    }

    /**
     * Creates and encrypts a [TransportActivateAckFrame] using the authenticated BLE session.
     */
    suspend fun encryptActivateAckFrame(
        sessionId: String,
        ack: TransportActivateAckFrame
    ): ByteArray {
        val core = getRequiredSecureSessionCore()
        val plaintext = TransportActivationCodec.encodeActivateAck(ack)
        return core.encrypt(sessionId, SecureRecordType.TRANSPORT_UPGRADE, plaintext)
    }

    /**
     * Decrypts an incoming record from the BLE session and decodes it as a [TransportActivateAckFrame].
     */
    suspend fun decryptActivateAckFrame(
        sessionId: String,
        encryptedRecord: ByteArray
    ): TransportActivateAckFrame {
        val core = getRequiredSecureSessionCore()
        val plaintext = try {
            core.decrypt(sessionId, encryptedRecord, SecureRecordType.TRANSPORT_UPGRADE)
        } catch (e: Exception) {
            throw HybridTransportError.ActivationError.ActivationRejected(
                "Failed to decrypt activation ACK frame: ${e.message}"
            )
        }
        return TransportActivationCodec.decodeActivateAck(plaintext)
    }

    /**
     * Validates that an incoming [TransportActivateAckFrame] matches all expected parameters,
     * echoes the request nonce, and confirms activation.
     */
    fun validateActivateAck(
        ack: TransportActivateAckFrame,
        expectedLogicalLinkId: LogicalLinkId,
        expectedUpgradeAttemptId: UpgradeAttemptId,
        expectedPhysicalLinkId: PhysicalLinkId,
        expectedTransportEpoch: TransportEpoch,
        expectedSenderNodeId: NodeId,
        expectedNonce: ByteArray
    ) {
        if (ack.logicalLinkId != expectedLogicalLinkId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation ACK logicalLinkId mismatch: expected '${expectedLogicalLinkId.value}', got '${ack.logicalLinkId.value}'"
            )
        }
        if (ack.upgradeAttemptId != expectedUpgradeAttemptId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation ACK upgradeAttemptId mismatch: expected '${expectedUpgradeAttemptId.value}', got '${ack.upgradeAttemptId.value}'"
            )
        }
        if (ack.physicalLinkId != expectedPhysicalLinkId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation ACK physicalLinkId mismatch: expected '${expectedPhysicalLinkId.value}', got '${ack.physicalLinkId.value}'"
            )
        }
        if (ack.transportEpoch != expectedTransportEpoch) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation ACK transportEpoch mismatch: expected ${expectedTransportEpoch.value}, got ${ack.transportEpoch.value}"
            )
        }
        if (ack.senderNodeId != expectedSenderNodeId) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation ACK senderNodeId mismatch: expected '${expectedSenderNodeId.value}', got '${ack.senderNodeId.value}'"
            )
        }
        if (!ack.activationNonce.contentEquals(expectedNonce)) {
            throw HybridTransportError.ActivationError.ActivationParameterMismatch(
                "Activation ACK echoed nonce does not match request activation nonce"
            )
        }
        if (!ack.acknowledged) {
            throw HybridTransportError.ActivationError.ActivationRejected(
                "Remote peer rejected transport activation: ${ack.failureReason ?: "Unknown reason"}"
            )
        }
    }

    /**
     * Clears tracked replay nonces for an attempt upon completion or teardown.
     */
    fun clearAttemptState(upgradeAttemptId: UpgradeAttemptId) {
        processedNoncesByAttempt.remove(upgradeAttemptId.value)
    }
}
