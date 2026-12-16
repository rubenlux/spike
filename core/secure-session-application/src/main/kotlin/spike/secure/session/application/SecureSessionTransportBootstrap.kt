package spike.secure.session.application

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import spike.identity.contracts.IdentityCommandDisposition
import spike.identity.contracts.IdentityCore
import spike.identity.contracts.VerificationResult
import spike.identity.domain.IdentityDocumentCodec
import spike.identity.domain.RemoteNodeIdentity
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.domain.SecureSessionError
import spike.secure.session.domain.SessionRole
import spike.secure.session.domain.SessionState

/**
 * Orchestrates the SPEC-005 mutual authentication handshake over a bidirectional [SecureSessionTransport]
 * (such as a connected BLE GATT / L2CAP channel).
 *
 * Implements the normative 6-step lock-step handshake defined in SPEC-005 §18:
 * - INITIATOR (Node with lower NodeId):
 *   1. Generates SESSION_HELLO -> sends to transport.
 *   2. Receives SESSION_HELLO_RESPONSE -> generates HANDSHAKE_AUTH (initiator) -> sends to transport.
 *   3. Receives HANDSHAKE_AUTH (responder) -> generates KEY_CONFIRMATION (initiator) -> sends to transport.
 *   4. Receives KEY_CONFIRMATION (responder) -> processes and establishes session.
 *
 * - RESPONDER (Node with higher NodeId):
 *   1. Receives SESSION_HELLO -> generates SESSION_HELLO_RESPONSE -> sends to transport.
 *   2. Receives HANDSHAKE_AUTH (initiator) -> generates HANDSHAKE_AUTH (responder) -> sends to transport.
 *   3. Receives KEY_CONFIRMATION (initiator) -> generates KEY_CONFIRMATION (responder) -> sends to transport.
 *   4. Establishes session.
 */
object SecureSessionTransportBootstrap {

    suspend fun executeHandshake(
        core: SecureSessionCore,
        transport: SecureSessionTransport,
        encounterId: String,
        remoteNodeId: String,
        isCallerInitiatingEncounter: Boolean,
        timeoutMs: Long = 30_000L,
        onLog: ((String) -> Unit)? = null
    ): String {
        val snapshot = if (isCallerInitiatingEncounter) {
            core.createSession(encounterId, remoteNodeId)
        } else {
            core.acceptSession(encounterId, remoteNodeId)
        }
        val sessionId = snapshot.sessionId
        val role = snapshot.role
            ?: throw SecureSessionError.RoleError.InvalidSessionRole("Session role must not be null")

        onLog?.invoke("Initialized SecureSession: $sessionId with cryptographic role $role")

        try {
            withTimeout(timeoutMs) {
                if (role == SessionRole.INITIATOR) {
                    executeInitiatorFlow(core, transport, sessionId, onLog)
                } else {
                    executeResponderFlow(core, transport, sessionId, onLog)
                }
            }

            val finalSnapshot = core.getSessionSnapshot(sessionId)
            if (finalSnapshot?.state != SessionState.ESTABLISHED) {
                throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition(
                    "Session failed to reach ESTABLISHED state (was: ${finalSnapshot?.state})"
                )
            }

            onLog?.invoke("SecureSession $sessionId successfully ESTABLISHED over transport")
            return sessionId

        } catch (t: Throwable) {
            onLog?.invoke("Handshake failed for session $sessionId: ${t.message}")
            withContext(NonCancellable) {
                try {
                    core.closeSession(sessionId, "Handshake failed: ${t.message}")
                } catch (_: Exception) {}
                try {
                    transport.close()
                } catch (_: Exception) {}
            }
            throw t
        }
    }

    /**
     * Executes the normative SPEC-004 §14 Identity Document exchange over [SecureSessionTransport]
     * before running the SPEC-005 secure session handshake.
     *
     * Protocol flow:
     * - Client sends its authentic [IdentityDocument] frame first, then receives Server's [IdentityDocument].
     * - Server receives Client's [IdentityDocument] frame first, then sends its authentic [IdentityDocument].
     * - Both nodes strictly validate the received document (size, version, algorithms, NodeId binding, self-signature).
     * - Both nodes register the validated document as OBSERVED (SPEC-010 Scenario A).
     */
    suspend fun exchangeIdentityDocuments(
        transport: SecureSessionTransport,
        identityCore: IdentityCore,
        isClient: Boolean,
        timeoutMs: Long = 15_000L,
        onLog: ((String) -> Unit)? = null
    ): RemoteNodeIdentity {
        return withTimeout(timeoutMs) {
            val localDoc = identityCore.getIdentityDocument()
                ?: throw SecureSessionError.HandshakeAuthenticationError.InvalidHandshakeIdentity(
                    "Local identity document not available"
                )
            val localFrame = IdentityDocumentCodec.encode(localDoc)

            val remoteFrame = if (isClient) {
                onLog?.invoke("Client sending IdentityDocument (${localFrame.size} bytes)...")
                transport.sendOpaqueFrame(localFrame)
                onLog?.invoke("Client waiting for Server IdentityDocument...")
                transport.receiveOpaqueFrame()
            } else {
                onLog?.invoke("Server waiting for Client IdentityDocument...")
                val frame = transport.receiveOpaqueFrame()
                onLog?.invoke("Server sending IdentityDocument (${localFrame.size} bytes)...")
                transport.sendOpaqueFrame(localFrame)
                frame
            }

            if (remoteFrame.size > IdentityDocumentCodec.MAX_FRAME_SIZE) {
                throw SecureSessionError.HandshakeAuthenticationError.InvalidHandshakeIdentity(
                    "Remote IdentityDocument frame exceeds maximum size (${remoteFrame.size} > ${IdentityDocumentCodec.MAX_FRAME_SIZE})"
                )
            }

            onLog?.invoke("Decoding remote IdentityDocument (${remoteFrame.size} bytes)...")
            val remoteDoc = try {
                IdentityDocumentCodec.decode(remoteFrame)
            } catch (e: Exception) {
                throw SecureSessionError.HandshakeAuthenticationError.InvalidHandshakeIdentity(
                    "Malformed remote IdentityDocument: ${e.message}"
                )
            }

            onLog?.invoke("Validating remote IdentityDocument for NodeId: ${remoteDoc.nodeId.value}...")
            val validation = identityCore.validateIdentityDocument(remoteDoc)
            if (validation != VerificationResult.VALID) {
                throw SecureSessionError.HandshakeAuthenticationError.InvalidHandshakeIdentity(
                    "Remote IdentityDocument validation failed: $validation"
                )
            }

            val storeResult = identityCore.storeRemoteIdentity(remoteDoc)
            if (storeResult.disposition != IdentityCommandDisposition.APPLIED || storeResult.value == null) {
                throw SecureSessionError.HandshakeAuthenticationError.InvalidHandshakeIdentity(
                    "Failed to register remote identity: ${storeResult.errorCode}"
                )
            }

            val registeredRemote = storeResult.value!!
            onLog?.invoke("Remote identity successfully registered as OBSERVED: ${registeredRemote.nodeId.value}")
            registeredRemote
        }
    }

    /**
     * Optional pre-handshake helper: exchanges public NodeIds over the raw transport before initiating SPEC-005.
     * Guaranteed lock-step: client sends first, server receives and responds.
     */
    suspend fun exchangeNodeIds(
        transport: SecureSessionTransport,
        localNodeId: String,
        isClient: Boolean,
        timeoutMs: Long = 10_000L
    ): String {
        return withTimeout(timeoutMs) {
            val prefix = "SPIKER_NODE_ID:"
            val localPayload = (prefix + localNodeId).encodeToByteArray()
            if (isClient) {
                transport.sendOpaqueFrame(localPayload)
                val response = transport.receiveOpaqueFrame().decodeToString()
                if (!response.startsWith(prefix)) {
                    throw IllegalArgumentException("Invalid NodeId handshake prefix: $response")
                }
                response.removePrefix(prefix)
            } else {
                val request = transport.receiveOpaqueFrame().decodeToString()
                if (!request.startsWith(prefix)) {
                    throw IllegalArgumentException("Invalid NodeId handshake prefix: $request")
                }
                transport.sendOpaqueFrame(localPayload)
                request.removePrefix(prefix)
            }
        }
    }

    private suspend fun executeInitiatorFlow(
        core: SecureSessionCore,
        transport: SecureSessionTransport,
        sessionId: String,
        onLog: ((String) -> Unit)?
    ) {
        // Step 1: Initiator emits SESSION_HELLO
        onLog?.invoke("Initiator generating SESSION_HELLO...")
        val frame1 = core.processHandshakeFrame(sessionId, ByteArray(0))
            ?: throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition("Expected SESSION_HELLO frame")
        transport.sendOpaqueFrame(frame1)

        // Step 2: Receive SESSION_HELLO_RESPONSE -> emit HANDSHAKE_AUTH (initiator)
        onLog?.invoke("Initiator waiting for SESSION_HELLO_RESPONSE...")
        val frame2 = transport.receiveOpaqueFrame()
        val frame3 = core.processHandshakeFrame(sessionId, frame2)
            ?: throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition("Expected HANDSHAKE_AUTH from Initiator")
        transport.sendOpaqueFrame(frame3)

        // Step 3: Receive HANDSHAKE_AUTH (responder) -> emit KEY_CONFIRMATION (initiator)
        onLog?.invoke("Initiator waiting for HANDSHAKE_AUTH from Responder...")
        val frame4 = transport.receiveOpaqueFrame()
        val frame5 = core.processHandshakeFrame(sessionId, frame4)
            ?: throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition("Expected KEY_CONFIRMATION from Initiator")
        transport.sendOpaqueFrame(frame5)

        // Step 4: Receive KEY_CONFIRMATION (responder) -> completes handshake (returns null)
        onLog?.invoke("Initiator waiting for KEY_CONFIRMATION from Responder...")
        val frame6 = transport.receiveOpaqueFrame()
        val frame7 = core.processHandshakeFrame(sessionId, frame6)
        if (frame7 != null) {
            throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition(
                "Expected null final result from processHandshakeFrame, got ${frame7.size} bytes"
            )
        }
    }

    private suspend fun executeResponderFlow(
        core: SecureSessionCore,
        transport: SecureSessionTransport,
        sessionId: String,
        onLog: ((String) -> Unit)?
    ) {
        // Step 1: Receive SESSION_HELLO -> emit SESSION_HELLO_RESPONSE
        onLog?.invoke("Responder waiting for SESSION_HELLO...")
        val frame1 = transport.receiveOpaqueFrame()
        val frame2 = core.processHandshakeFrame(sessionId, frame1)
            ?: throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition("Expected SESSION_HELLO_RESPONSE frame")
        transport.sendOpaqueFrame(frame2)

        // Step 2: Receive HANDSHAKE_AUTH (initiator) -> emit HANDSHAKE_AUTH (responder)
        onLog?.invoke("Responder waiting for HANDSHAKE_AUTH from Initiator...")
        val frame3 = transport.receiveOpaqueFrame()
        val frame4 = core.processHandshakeFrame(sessionId, frame3)
            ?: throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition("Expected HANDSHAKE_AUTH from Responder")
        transport.sendOpaqueFrame(frame4)

        // Step 3: Receive KEY_CONFIRMATION (initiator) -> emit KEY_CONFIRMATION (responder)
        onLog?.invoke("Responder waiting for KEY_CONFIRMATION from Initiator...")
        val frame5 = transport.receiveOpaqueFrame()
        val frame6 = core.processHandshakeFrame(sessionId, frame5)
            ?: throw SecureSessionError.SessionStateError.InvalidSecureSessionStateTransition("Expected KEY_CONFIRMATION from Responder")
        transport.sendOpaqueFrame(frame6)
    }
}
