package spike.secure.session.contracts

import spike.secure.session.domain.SecureRecordType
import spike.secure.session.domain.SecureSessionEvent
import spike.secure.session.domain.SecureSessionSnapshot

interface SecureSessionEventListener {
    fun onEvent(event: SecureSessionEvent)
}

interface SecureSessionExporter {
    companion object {
        const val MAX_LABEL_LENGTH = 255
        const val MAX_CONTEXT_LENGTH = 4096
        const val MAX_EXPORT_LENGTH = 8160
    }

    suspend fun exportKeyMaterial(
        sessionId: String,
        label: String,
        context: ByteArray = ByteArray(0),
        length: Int = 32
    ): ByteArray
}

interface SecureSessionCore : SecureSessionExporter {
    suspend fun createSession(encounterId: String, remoteNodeId: String): SecureSessionSnapshot

    suspend fun acceptSession(encounterId: String, remoteNodeId: String): SecureSessionSnapshot

    suspend fun processHandshakeFrame(sessionId: String, frame: ByteArray): ByteArray?

    suspend fun getSession(sessionId: String): SecureSessionSnapshot?

    suspend fun getSessionSnapshot(sessionId: String): SecureSessionSnapshot?

    suspend fun encrypt(sessionId: String, recordType: SecureRecordType, plaintext: ByteArray): ByteArray

    /**
     * Authenticates and decrypts a secure record, requiring that its (AAD-authenticated) record type
     * equals [expectedRecordType] (SPEC-005 §42-43).
     *
     * The contextual type check is performed before AEAD decryption and before ANY state mutation: a
     * mismatch fails with `SecureRecordError.RecordTypeMismatch` and never advances the receive sequence.
     * There is deliberately no overload that skips this validation; consumers that handle a record
     * type other than [SecureRecordType.CONTROL] MUST pass their normative type explicitly.
     */
    suspend fun decrypt(
        sessionId: String,
        secureRecordBytes: ByteArray,
        expectedRecordType: SecureRecordType = SecureRecordType.CONTROL
    ): ByteArray

    suspend fun requestRekey(sessionId: String)

    suspend fun closeSession(sessionId: String, reason: String)

    suspend fun handleTransportLoss(sessionId: String, reason: String)

    suspend fun recover()

    fun subscribeEvents(listener: SecureSessionEventListener)
}

interface SecureSessionTransport {
    suspend fun sendOpaqueFrame(frame: ByteArray)

    suspend fun receiveOpaqueFrame(): ByteArray

    fun close()

    fun getState(): String

    fun subscribeEvents(listener: TransportEventListener)
}

interface TransportEventListener {
    fun onEvent(eventType: String, metadata: Map<String, String>)
}
