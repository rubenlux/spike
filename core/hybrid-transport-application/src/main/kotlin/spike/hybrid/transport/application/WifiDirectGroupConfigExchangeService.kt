package spike.hybrid.transport.application

import spike.hybrid.transport.contracts.WifiDirectGroupConfigFrame
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.domain.SecureRecordType

/**
 * Service for securely exchanging Wi-Fi Direct group configuration and credentials
 * over an authenticated SPEC-005 Secure Session control channel (SPEC-006 §§33–34).
 *
 * Invariants:
 * - Credentials (SSID, passphrase, IP, port) MUST NEVER be transmitted in plaintext.
 * - Transmission MUST be authenticated and encrypted using [SecureRecordType.CONTROL].
 * - The received frame MUST be strictly bound to the active [UpgradeAttemptId].
 * - Passphrases MUST NEVER be logged or leaked into exception messages.
 * - Open groups (passphrase == null) are governed by the [allowOpenGroup] policy parameter.
 */
class WifiDirectGroupConfigExchangeService(
    private val secureSessionCore: SecureSessionCore
) {

    /**
     * Serializes and encrypts the Wi-Fi Direct group configuration frame
     * using the authenticated secure session.
     */
    suspend fun encryptConfigFrame(
        sessionId: String,
        frame: WifiDirectGroupConfigFrame
    ): ByteArray {
        val plaintext = frame.encode()
        return secureSessionCore.encrypt(sessionId, SecureRecordType.CONTROL, plaintext)
    }

    /**
     * Decrypts and deserializes a received control record, strictly validating
     * all fields and verifying that the upgradeAttemptId matches the expected attempt.
     *
     * @param sessionId Active secure session ID.
     * @param encryptedRecord Authenticated AEAD ciphertext record received from the control transport.
     * @param expectedUpgradeAttemptId The upgrade attempt identifier currently active locally.
     * @param allowOpenGroup Whether to permit Wi-Fi Direct groups without a WPA2 passphrase.
     */
    suspend fun decryptAndValidateConfigFrame(
        sessionId: String,
        encryptedRecord: ByteArray,
        expectedUpgradeAttemptId: UpgradeAttemptId,
        allowOpenGroup: Boolean = true
    ): WifiDirectGroupConfigFrame {
        val decryptedBytes = try {
            secureSessionCore.decrypt(sessionId, encryptedRecord, SecureRecordType.CONTROL)
        } catch (e: Exception) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to decrypt Wi-Fi Direct group config record: ${e.message}"
            )
        }

        val frame = try {
            WifiDirectGroupConfigFrame.decode(decryptedBytes)
        } catch (e: Exception) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to decode Wi-Fi Direct group config frame: ${e.message}"
            )
        }

        if (frame.upgradeAttemptId != expectedUpgradeAttemptId) {
            throw HybridTransportError.BindingError.BindingUpgradeAttemptMismatch(
                "UpgradeAttemptId mismatch in Wi-Fi Direct group config: expected '${expectedUpgradeAttemptId.value}', got '${frame.upgradeAttemptId.value}'"
            )
        }

        if (!allowOpenGroup && frame.passphrase == null) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Security policy violation: Wi-Fi Direct group requires WPA2 passphrase, but none was provided"
            )
        }

        return frame
    }
}
