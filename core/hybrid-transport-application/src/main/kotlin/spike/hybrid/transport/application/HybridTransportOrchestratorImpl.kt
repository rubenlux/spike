package spike.hybrid.transport.application

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import spike.crypto.SessionCryptoProvider
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.contracts.EstablishmentRequest
import spike.hybrid.transport.contracts.HybridTransportCore
import spike.hybrid.transport.contracts.HybridTransportEventListener
import spike.hybrid.transport.contracts.LogicalLinkHandle
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.RoleAgreementDisposition
import spike.hybrid.transport.contracts.TransportActivateAckFrame
import spike.hybrid.transport.contracts.TransportActivateFrame
import spike.hybrid.transport.contracts.TransportAdapter
import spike.hybrid.transport.contracts.TransportBindConfirm
import spike.hybrid.transport.contracts.TransportCapabilitiesFrame
import spike.hybrid.transport.contracts.TransportEvent
import spike.hybrid.transport.contracts.TransportEventType
import spike.hybrid.transport.contracts.TransportHealthListener
import spike.hybrid.transport.contracts.TransportOperationContext
import spike.hybrid.transport.contracts.TransportPolicyDecision
import spike.hybrid.transport.contracts.WifiDirectRoleAgreement
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.HybridTransportError
import spike.hybrid.transport.domain.LogicalLink
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkLifecycleService
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLink
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkLifecycleService
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportSwitch
import spike.hybrid.transport.domain.TransportSwitchId
import spike.hybrid.transport.domain.TransportSwitchLifecycleService
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.TransportUpgradeAttempt
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.hybrid.transport.domain.UpgradeAttemptLifecycleService
import spike.hybrid.transport.domain.UpgradeAttemptState
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.domain.SecureSessionId

/**
 * Implementation of HybridTransportOrchestrator and HybridTransportCore (SPEC-006 §§72–74).
 */
class HybridTransportOrchestratorImpl(
    val localNodeId: NodeId,
    val secureSessionExporter: SecureSessionExporter,
    val cryptoProvider: SessionCryptoProvider,
    val roleResolutionService: WifiDirectRoleResolutionService = WifiDirectRoleResolutionService(cryptoProvider),
    val policyEngine: TransportPolicyEngine = TransportPolicyEngine(),
    val bindingService: TransportBindingService = TransportBindingService(secureSessionExporter, cryptoProvider),
    val dataPlaneSecurityService: DataPlaneSecurityService = DataPlaneSecurityService(cryptoProvider),
    val remoteNodeResolver: (suspend (SecureSessionId) -> NodeId?)? = null,
    val bindingTimeoutMs: Long = 5000L,
    val activationTimeoutMs: Long = 5000L,
    val secureSessionCore: SecureSessionCore? = secureSessionExporter as? SecureSessionCore,
    val activationService: TransportActivationService = TransportActivationService(
        secureSessionCore = secureSessionCore ?: (secureSessionExporter as? SecureSessionCore),
        cryptoProvider = cryptoProvider
    )
) : HybridTransportCore {

    // Domain state machine services (pure and deterministic)
    private val logicalLinkLifecycle = LogicalLinkLifecycleService()
    private val physicalLinkLifecycle = PhysicalLinkLifecycleService()
    private val upgradeAttemptLifecycle = UpgradeAttemptLifecycleService()
    private val switchLifecycle = TransportSwitchLifecycleService()

    // Concurrency control per logical link (SEC-07)
    private val linkMutexes = ConcurrentHashMap<LogicalLinkId, Mutex>()

    // Registries
    private val logicalLinks = ConcurrentHashMap<LogicalLinkId, LogicalLink>()
    private val physicalLinks = ConcurrentHashMap<PhysicalLinkId, PhysicalLink>()
    private val upgradeAttempts = ConcurrentHashMap<UpgradeAttemptId, TransportUpgradeAttempt>()
    private val transportSwitches = ConcurrentHashMap<TransportSwitchId, TransportSwitch>()
    private val adapters = ConcurrentHashMap<TransportType, TransportAdapter>()
    private val connections = ConcurrentHashMap<PhysicalLinkId, PhysicalTransportConnection>()
    private val dataPlaneKeys = ConcurrentHashMap<PhysicalLinkId, DataPlaneKeyMaterial>()
    private val remoteCapabilitiesRegistry = ConcurrentHashMap<LogicalLinkId, List<TransportCapability>>()

    // Listeners
    private val eventListeners = CopyOnWriteArrayList<HybridTransportEventListener>()
    private val healthListeners = CopyOnWriteArrayList<TransportHealthListener>()

    private val eventSequence = AtomicLong(0L)

    private fun getLinkMutex(linkId: LogicalLinkId): Mutex =
        linkMutexes.computeIfAbsent(linkId) { Mutex() }

    fun registerAdapter(adapter: TransportAdapter) {
        adapters[adapter.transportType] = adapter
    }

    fun getAdapter(type: TransportType): TransportAdapter? = adapters[type]

    fun getConnection(id: PhysicalLinkId): PhysicalTransportConnection? = connections[id]

    fun registerConnection(id: PhysicalLinkId, conn: PhysicalTransportConnection) {
        connections[id] = conn
    }

    fun getDataPlaneKeyMaterial(id: PhysicalLinkId): DataPlaneKeyMaterial? = dataPlaneKeys[id]

    override suspend fun createLogicalLink(
        encounterId: EncounterId,
        secureSessionId: SecureSessionId
    ): LogicalLink {
        val resolvedRemoteNodeId = remoteNodeResolver?.invoke(secureSessionId)
            ?: (secureSessionExporter as? SecureSessionCore)?.getSessionSnapshot(secureSessionId.value)?.remoteNodeId?.let { NodeId(it) }
            ?: throw HybridTransportError.EstablishmentError.UnexpectedPhysicalPeer(
                "Cannot resolve authentic remote NodeId for session ${secureSessionId.value}"
            )

        val linkId = LogicalLinkId("ll-${System.currentTimeMillis()}-${(1000..9999).random()}")

        return getLinkMutex(linkId).withLock {
            val link = logicalLinkLifecycle.create(
                logicalLinkId = linkId,
                localNodeId = localNodeId,
                remoteNodeId = resolvedRemoteNodeId,
                encounterId = encounterId,
                secureSessionId = secureSessionId
            )

            emitEvent(TransportEventType.LOGICAL_LINK_CREATION_STARTED, linkId = linkId)

            // Bootstrap control transport (BLE)
            val bleAdapter = adapters[TransportType.BLE]
            if (bleAdapter != null) {
                val controlPhysicalId = PhysicalLinkId("phy-ble-${linkId.value}")
                val phyLink = physicalLinkLifecycle.create(
                    physicalLinkId = controlPhysicalId,
                    logicalLinkId = linkId,
                    transportType = TransportType.BLE
                )
                physicalLinks[controlPhysicalId] = phyLink
                logicalLinkLifecycle.establishControl(link, controlPhysicalId)
            }

            logicalLinks[linkId] = link
            emitEvent(TransportEventType.LOGICAL_LINK_CREATED, linkId = linkId)
            link
        }
    }

    fun createLogicalLinkWithPeers(
        linkId: LogicalLinkId,
        remoteNodeId: NodeId,
        encounterId: EncounterId,
        secureSessionId: SecureSessionId,
        controlPhysicalLinkId: PhysicalLinkId? = null
    ): LogicalLink {
        val link = logicalLinkLifecycle.create(
            logicalLinkId = linkId,
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            encounterId = encounterId,
            secureSessionId = secureSessionId
        )

        emitEvent(TransportEventType.LOGICAL_LINK_CREATION_STARTED, linkId = linkId)

        if (controlPhysicalLinkId != null) {
            val phyLink = physicalLinkLifecycle.create(
                physicalLinkId = controlPhysicalLinkId,
                logicalLinkId = linkId,
                transportType = TransportType.BLE
            )
            physicalLinks[controlPhysicalLinkId] = phyLink
            logicalLinkLifecycle.establishControl(link, controlPhysicalLinkId)
        }

        logicalLinks[linkId] = link
        emitEvent(TransportEventType.LOGICAL_LINK_CREATED, linkId = linkId)
        return link
    }

    override suspend fun exchangeCapabilities(logicalLinkId: LogicalLinkId): TransportCapabilitiesFrame {
        val link = getRequiredLogicalLink(logicalLinkId)
        val localCaps = adapters.values.map { it.capabilities }
        val supported = adapters.keys.toList()
        val nonce = cryptoProvider.secureRandomBytes(16)

        val frame = TransportCapabilitiesFrame(
            protocolVersion = 1,
            logicalLinkId = link.logicalLinkId,
            nodeId = localNodeId,
            supportedTransports = supported,
            transportCapabilities = localCaps,
            policyHints = mapOf("preferWifiDirect" to "true"),
            capabilityNonce = nonce
        )

        emitEvent(TransportEventType.TRANSPORT_CAPABILITIES_SENT, linkId = logicalLinkId)
        return frame
    }

    fun registerRemoteCapabilities(logicalLinkId: LogicalLinkId, frame: TransportCapabilitiesFrame) {
        if (frame.logicalLinkId != logicalLinkId) {
            throw HybridTransportError.CapabilityError.CapabilityNodeMismatch(
                "Capabilities frame link ${frame.logicalLinkId.value} != $logicalLinkId"
            )
        }
        remoteCapabilitiesRegistry[logicalLinkId] = frame.transportCapabilities
        emitEvent(TransportEventType.TRANSPORT_CAPABILITIES_RECEIVED, linkId = logicalLinkId)
        emitEvent(TransportEventType.TRANSPORT_CAPABILITIES_VALIDATED, linkId = logicalLinkId)
    }

    override suspend fun evaluateTransportPolicy(
        logicalLinkId: LogicalLinkId,
        operationContext: TransportOperationContext
    ): TransportPolicyDecision {
        val link = getRequiredLogicalLink(logicalLinkId)
        val localCaps = adapters.values.map { it.capabilities }
        val remoteCaps = remoteCapabilitiesRegistry[logicalLinkId] ?: emptyList()

        val decision = policyEngine.evaluate(
            link = link,
            localCapabilities = localCaps,
            remoteCapabilities = remoteCaps,
            context = operationContext
        )

        emitEvent(TransportEventType.TRANSPORT_POLICY_EVALUATED, linkId = logicalLinkId)
        if (decision.upgradeRecommended) {
            emitEvent(TransportEventType.TRANSPORT_UPGRADE_RECOMMENDED, linkId = logicalLinkId)
        }
        return decision
    }

    override suspend fun requestUpgrade(
        logicalLinkId: LogicalLinkId,
        transportType: TransportType
    ): TransportUpgradeAttempt = getLinkMutex(logicalLinkId).withLock {
        val link = getRequiredLogicalLink(logicalLinkId)
        if (link.state == LogicalLinkState.UPGRADING) {
            throw HybridTransportError.UpgradeError.UpgradeAlreadyInProgress(
                "Cannot request upgrade: LogicalLink ${logicalLinkId.value} already has an upgrade in progress"
            )
        }
        logicalLinkLifecycle.requestUpgrade(link)

        val attemptId = UpgradeAttemptId("up-${System.currentTimeMillis()}-${(1000..9999).random()}")
        val attempt = upgradeAttemptLifecycle.propose(
            upgradeAttemptId = attemptId,
            logicalLinkId = logicalLinkId,
            requestedTransportType = transportType,
            initiatorNodeId = localNodeId
        )

        upgradeAttempts[attemptId] = attempt
        emitEvent(TransportEventType.TRANSPORT_UPGRADE_PROPOSED, linkId = logicalLinkId, attemptId = attemptId)
        attempt
    }

    suspend fun recordIncomingUpgradeProposal(
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        transportType: TransportType,
        initiatorNodeId: NodeId
    ): TransportUpgradeAttempt = getLinkMutex(logicalLinkId).withLock {
        val link = getRequiredLogicalLink(logicalLinkId)
        if (link.state == LogicalLinkState.UPGRADING) {
            throw HybridTransportError.UpgradeError.UpgradeAlreadyInProgress(
                "Cannot record upgrade: LogicalLink ${logicalLinkId.value} already has an upgrade in progress"
            )
        }
        logicalLinkLifecycle.requestUpgrade(link)
        val attempt = upgradeAttemptLifecycle.propose(
            upgradeAttemptId = upgradeAttemptId,
            logicalLinkId = logicalLinkId,
            requestedTransportType = transportType,
            initiatorNodeId = initiatorNodeId
        )
        upgradeAttempts[upgradeAttemptId] = attempt
        emitEvent(TransportEventType.TRANSPORT_UPGRADE_PROPOSED, linkId = logicalLinkId, attemptId = upgradeAttemptId)
        attempt
    }

    override suspend fun acceptUpgrade(upgradeAttemptId: UpgradeAttemptId): TransportUpgradeAttempt {
        val attempt = getRequiredUpgradeAttempt(upgradeAttemptId)
        return getLinkMutex(attempt.logicalLinkId).withLock {
            upgradeAttemptLifecycle.startNegotiating(attempt)
            emitEvent(TransportEventType.TRANSPORT_UPGRADE_ACCEPTED, linkId = attempt.logicalLinkId, attemptId = upgradeAttemptId)
            attempt
        }
    }

    override suspend fun rejectUpgrade(upgradeAttemptId: UpgradeAttemptId, reason: String): TransportUpgradeAttempt {
        val attempt = getRequiredUpgradeAttempt(upgradeAttemptId)
        return getLinkMutex(attempt.logicalLinkId).withLock {
            upgradeAttemptLifecycle.reject(attempt, reason)

            val link = logicalLinks[attempt.logicalLinkId]
            if (link != null && link.state == LogicalLinkState.UPGRADING) {
                logicalLinkLifecycle.cancelOrFailUpgrade(link)
            }

            emitEvent(TransportEventType.TRANSPORT_UPGRADE_REJECTED, linkId = attempt.logicalLinkId, attemptId = upgradeAttemptId, metadata = mapOf("reason" to reason))
            attempt
        }
    }

    override suspend fun resolveTransportRoles(upgradeAttemptId: UpgradeAttemptId): WifiDirectRoleAgreement {
        val attempt = getRequiredUpgradeAttempt(upgradeAttemptId)
        return getLinkMutex(attempt.logicalLinkId).withLock {
            upgradeAttemptLifecycle.startRoleResolving(attempt)
            emitEvent(TransportEventType.TRANSPORT_ROLE_RESOLUTION_STARTED, linkId = attempt.logicalLinkId, attemptId = upgradeAttemptId)

            val link = getRequiredLogicalLink(attempt.logicalLinkId)
            val localScore = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = localNodeId)
            val remoteScore = WifiDirectRoleResolutionService.NodeRoleScore(nodeId = link.remoteNodeId)

            val (localRole, remoteRole) = roleResolutionService.resolveRoles(localScore, remoteScore)
            upgradeAttemptLifecycle.rolesResolved(attempt, localRole, remoteRole)

            emitEvent(TransportEventType.TRANSPORT_ROLE_RESOLVED, linkId = attempt.logicalLinkId, attemptId = upgradeAttemptId, metadata = mapOf("localRole" to localRole.name, "remoteRole" to remoteRole.name))

            WifiDirectRoleAgreement(
                upgradeAttemptId = upgradeAttemptId,
                disposition = RoleAgreementDisposition.ACCEPT,
                agreedLocalRole = localRole,
                agreedRemoteRole = remoteRole
            )
        }
    }

    override suspend fun establishTransport(upgradeAttemptId: UpgradeAttemptId): PhysicalLink {
        val attempt = getRequiredUpgradeAttempt(upgradeAttemptId)
        return getLinkMutex(attempt.logicalLinkId).withLock {
            val link = getRequiredLogicalLink(attempt.logicalLinkId)

            val adapter = adapters[attempt.requestedTransportType]
                ?: throw HybridTransportError.EstablishmentError.TransportAdapterUnavailable(
                    "Adapter for ${attempt.requestedTransportType} is not registered"
                )

            val physicalId = PhysicalLinkId("phy-${attempt.requestedTransportType.name.lowercase()}-${attempt.upgradeAttemptId.value}")
            val phyLink = physicalLinkLifecycle.create(
                physicalLinkId = physicalId,
                logicalLinkId = attempt.logicalLinkId,
                transportType = attempt.requestedTransportType,
                epoch = link.transportEpoch
            )
            physicalLinks[physicalId] = phyLink

            physicalLinkLifecycle.startEstablishing(phyLink)
            emitEvent(TransportEventType.TRANSPORT_ESTABLISHMENT_STARTED, linkId = attempt.logicalLinkId, phyId = physicalId, attemptId = upgradeAttemptId)

            val role = attempt.localRole ?: TransportRole.GROUP_CLIENT
            val request = EstablishmentRequest(
                upgradeAttemptId = upgradeAttemptId,
                logicalLinkId = attempt.logicalLinkId,
                targetNodeId = link.remoteNodeId,
                transportType = attempt.requestedTransportType,
                assignedRole = role
            )

            val conn = try {
                adapter.establish(request)
            } catch (e: Exception) {
                physicalLinkLifecycle.fail(phyLink, "Connection failed: ${e.message}")
                upgradeAttemptLifecycle.fail(attempt, "Connection failed: ${e.message}")
                if (link.state == LogicalLinkState.UPGRADING) {
                    logicalLinkLifecycle.cancelOrFailUpgrade(link)
                }
                emitEvent(TransportEventType.TRANSPORT_CONNECTION_LOST, linkId = attempt.logicalLinkId, phyId = physicalId, attemptId = upgradeAttemptId)
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Failed to establish transport: ${e.message}")
            }
            connections[physicalId] = conn

            physicalLinkLifecycle.physicalConnect(
                link = phyLink,
                transportReference = conn.transportReference ?: "opaque://endpoint",
                localRole = role,
                remoteRole = attempt.remoteRole ?: TransportRole.GROUP_OWNER
            )
            upgradeAttemptLifecycle.physicalConnected(attempt)

            emitEvent(TransportEventType.TRANSPORT_PHYSICALLY_CONNECTED, linkId = attempt.logicalLinkId, phyId = physicalId, attemptId = upgradeAttemptId)
            phyLink
        }
    }

    /**
     * Attaches an already connected PhysicalTransportConnection (e.g. established by platform driver)
     * into orchestrator registries and marks it PHYSICALLY_CONNECTED.
     */
    fun attachPhysicalConnection(
        logicalLinkId: LogicalLinkId,
        upgradeAttemptId: UpgradeAttemptId,
        connection: PhysicalTransportConnection,
        localRole: TransportRole = TransportRole.GROUP_CLIENT,
        remoteRole: TransportRole = TransportRole.GROUP_OWNER
    ): PhysicalLink {
        val link = getRequiredLogicalLink(logicalLinkId)
        val physicalId = connection.physicalLinkId
        val phyLink = physicalLinkLifecycle.create(
            physicalLinkId = physicalId,
            logicalLinkId = logicalLinkId,
            transportType = connection.transportType,
            epoch = link.transportEpoch
        )
        physicalLinks[physicalId] = phyLink
        connections[physicalId] = connection

        physicalLinkLifecycle.startEstablishing(phyLink)
        physicalLinkLifecycle.physicalConnect(
            link = phyLink,
            transportReference = connection.transportReference ?: "opaque://endpoint",
            localRole = localRole,
            remoteRole = remoteRole
        )
        val attempt = upgradeAttempts[upgradeAttemptId]
        if (attempt != null) {
            upgradeAttemptLifecycle.physicalConnected(attempt)
        }
        emitEvent(TransportEventType.TRANSPORT_PHYSICALLY_CONNECTED, linkId = logicalLinkId, phyId = physicalId, attemptId = upgradeAttemptId)
        return phyLink
    }

    override suspend fun bindPhysicalLink(physicalLinkId: PhysicalLinkId): PhysicalLink {
        val phyLink = getRequiredPhysicalLink(physicalLinkId)
        val link = getRequiredLogicalLink(phyLink.logicalLinkId)

        val attempt = upgradeAttempts.values.find {
            it.logicalLinkId == phyLink.logicalLinkId && it.requestedTransportType == phyLink.transportType
        } ?: throw HybridTransportError.BindingError.BindingUpgradeAttemptMismatch(
            "No active upgrade attempt found for physical link ${physicalLinkId.value}"
        )

        val conn = connections[physicalLinkId]
            ?: throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "No physical connection registered for physical link ${physicalLinkId.value}"
            )

        if (!conn.isOpen) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Physical connection ${conn.connectionId} is closed"
            )
        }

        return getLinkMutex(link.logicalLinkId).withLock {
            physicalLinkLifecycle.startBinding(phyLink)
            upgradeAttemptLifecycle.startBinding(attempt)
            emitEvent(TransportEventType.TRANSPORT_BINDING_STARTED, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)

            var secret: ByteArray? = null
            try {
                secret = bindingService.exportBindingSecret(
                    sessionId = link.secureSessionId,
                    localNodeId = localNodeId,
                    remoteNodeId = link.remoteNodeId,
                    logicalLinkId = link.logicalLinkId,
                    upgradeAttemptId = attempt.upgradeAttemptId,
                    transportType = phyLink.transportType,
                    transportEpoch = link.transportEpoch
                )

                // 1. Send local TRANSPORT_BIND_HELLO (§40)
                val (localHello, localNonce) = bindingService.createHello(
                    logicalLinkId = link.logicalLinkId,
                    upgradeAttemptId = attempt.upgradeAttemptId,
                    physicalLinkId = physicalLinkId,
                    transportType = phyLink.transportType,
                    transportEpoch = link.transportEpoch,
                    localNodeId = localNodeId,
                    remoteNodeId = link.remoteNodeId
                )
                conn.send(TransportBindingCodec.encodeHello(localHello))
                emitEvent(TransportEventType.TRANSPORT_BIND_HELLO_SENT, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)

                // 2. Receive remote TRANSPORT_BIND_HELLO with timeout (§40, §42)
                val remoteHelloBytes = withTimeout(bindingTimeoutMs) { conn.receive() }
                if (remoteHelloBytes.isEmpty()) {
                    throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout("Did not receive remote Hello frame (empty / closed)")
                }
                val remoteHello = TransportBindingCodec.decodeHello(remoteHelloBytes)

                if (remoteHello.logicalLinkId != link.logicalLinkId) {
                    throw HybridTransportError.BindingError.BindingLogicalLinkMismatch("Remote Hello logicalLinkId mismatch: ${remoteHello.logicalLinkId} != ${link.logicalLinkId}")
                }
                if (remoteHello.upgradeAttemptId != attempt.upgradeAttemptId) {
                    throw HybridTransportError.BindingError.BindingUpgradeAttemptMismatch("Remote Hello upgradeAttemptId mismatch: ${remoteHello.upgradeAttemptId} != ${attempt.upgradeAttemptId}")
                }
                if (remoteHello.physicalLinkId != physicalLinkId) {
                    throw HybridTransportError.BindingError.BindingPhysicalLinkMismatch("Remote Hello physicalLinkId mismatch: ${remoteHello.physicalLinkId} != $physicalLinkId")
                }
                if (remoteHello.transportType != phyLink.transportType) {
                    throw HybridTransportError.BindingError.BindingTransportMismatch("Remote Hello transportType mismatch: ${remoteHello.transportType} != ${phyLink.transportType}")
                }
                if (remoteHello.transportEpoch != link.transportEpoch) {
                    throw HybridTransportError.BindingError.BindingEpochMismatch("Remote Hello transportEpoch mismatch: ${remoteHello.transportEpoch} != ${link.transportEpoch}")
                }
                if (remoteHello.senderNodeId != link.remoteNodeId) {
                    throw HybridTransportError.BindingError.BindingNodeMismatch("Remote Hello senderNodeId mismatch: ${remoteHello.senderNodeId} != ${link.remoteNodeId}")
                }
                if (remoteHello.receiverNodeId != localNodeId) {
                    throw HybridTransportError.BindingError.BindingNodeMismatch("Remote Hello receiverNodeId mismatch: ${remoteHello.receiverNodeId} != $localNodeId")
                }

                // 3. Send local TRANSPORT_BIND_PROOF (§41)
                val localProof = bindingService.createProof(
                    transportBindingSecret = secret,
                    logicalLinkId = link.logicalLinkId,
                    upgradeAttemptId = attempt.upgradeAttemptId,
                    physicalLinkId = physicalLinkId,
                    transportType = phyLink.transportType,
                    transportEpoch = link.transportEpoch,
                    localNodeId = localNodeId,
                    remoteNodeId = link.remoteNodeId,
                    bindingNonce = localNonce
                )
                conn.send(TransportBindingCodec.encodeProof(localProof))
                emitEvent(TransportEventType.TRANSPORT_BIND_PROOF_SENT, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)

                // 4. Receive and verify remote TRANSPORT_BIND_PROOF (§41, §42, §43)
                val remoteProofBytes = withTimeout(bindingTimeoutMs) { conn.receive() }
                if (remoteProofBytes.isEmpty()) {
                    throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout("Did not receive remote Proof frame (empty / closed)")
                }
                val remoteProof = TransportBindingCodec.decodeProof(remoteProofBytes)

                val confirm = bindingService.verifyProof(
                    proof = remoteProof,
                    transportBindingSecret = secret,
                    expectedLogicalLinkId = link.logicalLinkId,
                    expectedUpgradeAttemptId = attempt.upgradeAttemptId,
                    expectedPhysicalLinkId = physicalLinkId,
                    expectedTransportType = phyLink.transportType,
                    expectedTransportEpoch = link.transportEpoch,
                    localNodeId = localNodeId,
                    remoteNodeId = link.remoteNodeId
                )

                // 5. Send local confirmation (§39)
                conn.send(TransportBindingCodec.encodeConfirm(confirm))

                // 6. Receive remote confirmation (§39)
                val remoteConfirmBytes = withTimeout(bindingTimeoutMs) { conn.receive() }
                if (remoteConfirmBytes.isEmpty()) {
                    throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout("Did not receive remote Confirm frame (empty / closed)")
                }
                val remoteConfirm = TransportBindingCodec.decodeConfirm(remoteConfirmBytes)
                if (!remoteConfirm.confirmed) {
                    throw HybridTransportError.BindingError.BindingConfirmationFailure("Remote peer rejected binding: ${remoteConfirm.failureReason}")
                }
                if (remoteConfirm.logicalLinkId != link.logicalLinkId ||
                    remoteConfirm.upgradeAttemptId != attempt.upgradeAttemptId ||
                    remoteConfirm.physicalLinkId != physicalLinkId ||
                    remoteConfirm.transportEpoch != link.transportEpoch ||
                    remoteConfirm.senderNodeId != link.remoteNodeId
                ) {
                    throw HybridTransportError.BindingError.BindingConfirmationFailure("Remote confirm parameters mismatch")
                }

                // Mutual binding verified! PhysicalLink -> BOUND
                physicalLinkLifecycle.bound(phyLink)
                upgradeAttemptLifecycle.bound(attempt)

                // Derive Data Plane traffic keys (§49)
                val role = phyLink.localRole ?: TransportRole.GROUP_CLIENT
                val keyMaterial = dataPlaneSecurityService.deriveDataPlaneKeys(secret, role)
                dataPlaneKeys[physicalLinkId] = keyMaterial

                emitEvent(TransportEventType.TRANSPORT_BINDING_SUCCEEDED, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)
                phyLink
            } catch (e: Exception) {
                try {
                    conn.close()
                } catch (_: Exception) {}
                physicalLinkLifecycle.fail(phyLink, "Binding failed: ${e.message}")
                upgradeAttemptLifecycle.fail(attempt, "Binding failed: ${e.message}")
                if (link.state == LogicalLinkState.UPGRADING) {
                    logicalLinkLifecycle.cancelOrFailUpgrade(link)
                }
                emitEvent(TransportEventType.TRANSPORT_BINDING_FAILED, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)
                throw e
            } finally {
                secret?.fill(0)
                bindingService.clearAttemptState(attempt.upgradeAttemptId)
            }
        }
    }

    override suspend fun activateTransport(physicalLinkId: PhysicalLinkId): LogicalLink {
        val phyLink = getRequiredPhysicalLink(physicalLinkId)
        val link = getRequiredLogicalLink(phyLink.logicalLinkId)

        val attempt = upgradeAttempts.values.find {
            it.logicalLinkId == phyLink.logicalLinkId && it.requestedTransportType == phyLink.transportType
        } ?: throw HybridTransportError.ActivationError.TransportNotBound(
            "No active upgrade attempt found for physical link ${physicalLinkId.value}"
        )

        // Strict preconditions
        if (link.state == LogicalLinkState.HYBRID_ACTIVE && link.dataTransportId == physicalLinkId) {
            throw HybridTransportError.ActivationError.ActivationStateConflict(
                "LogicalLink ${link.logicalLinkId.value} is already in HYBRID_ACTIVE state"
            )
        }
        if (phyLink.state == PhysicalLinkState.ACTIVE) {
            throw HybridTransportError.ActivationError.ActivationStateConflict(
                "PhysicalLink ${physicalLinkId.value} is already ACTIVE"
            )
        }
        if (phyLink.bindingState != BindingState.BOUND) {
            throw HybridTransportError.ActivationError.TransportNotBound(
                "PhysicalLink ${physicalLinkId.value} cannot activate without being BOUND (current bindingState=${phyLink.bindingState})"
            )
        }
        if (phyLink.state != PhysicalLinkState.BOUND) {
            throw HybridTransportError.ActivationError.ActivationStateConflict(
                "PhysicalLink ${physicalLinkId.value} is not in BOUND state (current state=${phyLink.state})"
            )
        }
        if (attempt.state != UpgradeAttemptState.BOUND) {
            throw HybridTransportError.ActivationError.ActivationStateConflict(
                "UpgradeAttempt ${attempt.upgradeAttemptId.value} is not in BOUND state (current state=${attempt.state})"
            )
        }
        if (link.state != LogicalLinkState.UPGRADING) {
            throw HybridTransportError.ActivationError.ActivationStateConflict(
                "LogicalLink ${link.logicalLinkId.value} is not in UPGRADING state (current state=${link.state})"
            )
        }

        return getLinkMutex(link.logicalLinkId).withLock {
            // Re-verify under lock
            if (phyLink.bindingState != BindingState.BOUND ||
                phyLink.state != PhysicalLinkState.BOUND ||
                attempt.state != UpgradeAttemptState.BOUND ||
                link.state != LogicalLinkState.UPGRADING
            ) {
                throw HybridTransportError.ActivationError.ActivationStateConflict(
                    "Link or attempt state conflict under lock"
                )
            }

            emitEvent(TransportEventType.TRANSPORT_ACTIVATION_STARTED, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)

            // Transitions enforcing Invariant §22: cannot activate without being BOUND
            physicalLinkLifecycle.startActivating(phyLink)
            upgradeAttemptLifecycle.startActivating(attempt)

            val controlId = link.controlTransportId
            val controlConn = if (controlId != null) connections[controlId] else null

            if (controlConn != null && activationService.hasSecureSessionCore()) {
                if (!controlConn.isOpen) {
                    val ex = HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                        "Control connection ${controlConn.connectionId} is closed"
                    )
                    cleanupActivationFailure(phyLink, attempt, link, physicalLinkId, ex.message ?: "")
                    throw ex
                }

                val isInitiator = (attempt.initiatorNodeId == localNodeId)
                try {
                    if (isInitiator) {
                        // 1. Send TRANSPORT_ACTIVATE over authenticated BLE control plane (§44)
                        val localNonce = activationService.generateActivationNonce()
                        val activateFrame = TransportActivateFrame(
                            protocolVersion = 1,
                            logicalLinkId = link.logicalLinkId,
                            upgradeAttemptId = attempt.upgradeAttemptId,
                            physicalLinkId = physicalLinkId,
                            transportEpoch = link.transportEpoch,
                            senderNodeId = localNodeId,
                            activationNonce = localNonce
                        )
                        val encryptedActivate = activationService.encryptActivateFrame(
                            sessionId = link.secureSessionId.value,
                            frame = activateFrame
                        )
                        controlConn.send(encryptedActivate)

                        // 2. Receive TRANSPORT_ACTIVATE_ACK with timeout (§44)
                        val encryptedAck = withTimeout(activationTimeoutMs) {
                            controlConn.receive()
                        }
                        if (encryptedAck.isEmpty()) {
                            throw HybridTransportError.ActivationError.ActivationTimeout(
                                "Control connection closed while awaiting TRANSPORT_ACTIVATE_ACK"
                            )
                        }

                        val ackFrame = activationService.decryptActivateAckFrame(
                            sessionId = link.secureSessionId.value,
                            encryptedRecord = encryptedAck
                        )

                        // 3. Strictly validate ACK
                        activationService.validateActivateAck(
                            ack = ackFrame,
                            expectedLogicalLinkId = link.logicalLinkId,
                            expectedUpgradeAttemptId = attempt.upgradeAttemptId,
                            expectedPhysicalLinkId = physicalLinkId,
                            expectedTransportEpoch = link.transportEpoch,
                            expectedSenderNodeId = link.remoteNodeId,
                            expectedNonce = localNonce
                        )
                    } else {
                        // Responder:
                        // 1. Await TRANSPORT_ACTIVATE over authenticated BLE control plane (§44)
                        val encryptedActivate = withTimeout(activationTimeoutMs) {
                            controlConn.receive()
                        }
                        if (encryptedActivate.isEmpty()) {
                            throw HybridTransportError.ActivationError.ActivationTimeout(
                                "Control connection closed while awaiting TRANSPORT_ACTIVATE"
                            )
                        }

                        val activateFrame = activationService.decryptActivateFrame(
                            sessionId = link.secureSessionId.value,
                            encryptedRecord = encryptedActivate
                        )

                        // 2. Strictly validate incoming activate frame
                        try {
                            activationService.validateActivateFrame(
                                frame = activateFrame,
                                expectedLogicalLinkId = link.logicalLinkId,
                                expectedUpgradeAttemptId = attempt.upgradeAttemptId,
                                expectedPhysicalLinkId = physicalLinkId,
                                expectedTransportEpoch = link.transportEpoch,
                                expectedSenderNodeId = link.remoteNodeId
                            )
                        } catch (e: Exception) {
                            // Try to notify remote initiator of rejection before failing locally
                            try {
                                val rejAck = TransportActivateAckFrame(
                                    protocolVersion = 1,
                                    logicalLinkId = link.logicalLinkId,
                                    upgradeAttemptId = attempt.upgradeAttemptId,
                                    physicalLinkId = physicalLinkId,
                                    transportEpoch = link.transportEpoch,
                                    senderNodeId = localNodeId,
                                    activationNonce = activateFrame.activationNonce,
                                    acknowledged = false,
                                    failureReason = e.message ?: "Validation failure"
                                )
                                val encRej = activationService.encryptActivateAckFrame(
                                    sessionId = link.secureSessionId.value,
                                    ack = rejAck
                                )
                                controlConn.send(encRej)
                            } catch (_: Exception) {}
                            throw e
                        }

                        // 3. Send TRANSPORT_ACTIVATE_ACK confirming activation (§44)
                        val ackFrame = TransportActivateAckFrame(
                            protocolVersion = 1,
                            logicalLinkId = link.logicalLinkId,
                            upgradeAttemptId = attempt.upgradeAttemptId,
                            physicalLinkId = physicalLinkId,
                            transportEpoch = link.transportEpoch,
                            senderNodeId = localNodeId,
                            activationNonce = activateFrame.activationNonce,
                            acknowledged = true,
                            failureReason = null
                        )
                        val encryptedAck = activationService.encryptActivateAckFrame(
                            sessionId = link.secureSessionId.value,
                            ack = ackFrame
                        )
                        controlConn.send(encryptedAck)
                    }
                } catch (e: Exception) {
                    cleanupActivationFailure(phyLink, attempt, link, physicalLinkId, e.message ?: "")
                    if (e is kotlinx.coroutines.TimeoutCancellationException) {
                        throw HybridTransportError.ActivationError.ActivationTimeout(
                            "Transport activation timed out after ${activationTimeoutMs}ms: ${e.message}"
                        )
                    }
                    throw e
                } finally {
                    activationService.clearAttemptState(attempt.upgradeAttemptId)
                }
            }

            // Successfully confirmed: activate physical link and complete upgrade to HYBRID_ACTIVE
            physicalLinkLifecycle.activate(phyLink)
            upgradeAttemptLifecycle.activate(attempt)

            logicalLinkLifecycle.completeUpgrade(link, physicalLinkId)

            emitEvent(TransportEventType.TRANSPORT_ACTIVATED, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)
            emitEvent(TransportEventType.LOGICAL_LINK_HYBRID_ACTIVE, linkId = link.logicalLinkId, phyId = physicalLinkId, attemptId = attempt.upgradeAttemptId)
            link
        }
    }

    private fun cleanupActivationFailure(
        phyLink: PhysicalLink,
        attempt: TransportUpgradeAttempt,
        link: LogicalLink,
        physicalLinkId: PhysicalLinkId,
        reason: String
    ) {
        try {
            connections[physicalLinkId]?.close()
        } catch (_: Exception) {}
        try {
            dataPlaneKeys.remove(physicalLinkId)?.destroy()
        } catch (_: Exception) {}

        physicalLinkLifecycle.fail(phyLink, "Activation failed: $reason")
        upgradeAttemptLifecycle.fail(attempt, "Activation failed: $reason")
        if (link.state == LogicalLinkState.UPGRADING) {
            logicalLinkLifecycle.cancelOrFailUpgrade(link)
        }
    }

    override suspend fun getLogicalLink(logicalLinkId: LogicalLinkId): LogicalLink? = logicalLinks[logicalLinkId]

    override suspend fun getPhysicalLink(physicalLinkId: PhysicalLinkId): PhysicalLink? = physicalLinks[physicalLinkId]

    override suspend fun getActiveTransports(logicalLinkId: LogicalLinkId): List<PhysicalLink> {
        val link = logicalLinks[logicalLinkId] ?: return emptyList()
        return link.availableTransportIds.mapNotNull { physicalLinks[it] }
    }

    override suspend fun getTransportHealth(physicalLinkId: PhysicalLinkId): TransportHealthSnapshot? {
        val conn = connections[physicalLinkId]
        return conn?.getHealth() ?: physicalLinks[physicalLinkId]?.healthSnapshot
    }

    override suspend fun requestFallback(logicalLinkId: LogicalLinkId, reason: String): LogicalLink =
        getLinkMutex(logicalLinkId).withLock {
            val link = getRequiredLogicalLink(logicalLinkId)
            emitEvent(TransportEventType.TRANSPORT_FALLBACK_STARTED, linkId = logicalLinkId, metadata = mapOf("reason" to reason))

            val oldDataId = link.dataTransportId
            logicalLinkLifecycle.startFallback(link, reason)

            if (oldDataId != null) {
                dataPlaneKeys.remove(oldDataId)?.destroy()
                connections.remove(oldDataId)?.close()
                val oldPhy = physicalLinks[oldDataId]
                if (oldPhy != null && (oldPhy.state == PhysicalLinkState.ACTIVE || oldPhy.state == PhysicalLinkState.DEGRADED)) {
                    physicalLinkLifecycle.startDisconnecting(oldPhy)
                    physicalLinkLifecycle.disconnect(oldPhy)
                }
            }

            logicalLinkLifecycle.completeFallback(link)
            emitEvent(TransportEventType.TRANSPORT_FALLBACK_COMPLETED, linkId = logicalLinkId)
            link
        }

    override suspend fun requestSwitch(
        logicalLinkId: LogicalLinkId,
        targetTransport: TransportType
    ): TransportSwitch = getLinkMutex(logicalLinkId).withLock {
        val link = getRequiredLogicalLink(logicalLinkId)
        val fromId = link.dataTransportId
            ?: error("LogicalLink ${logicalLinkId.value} has no active data transport to switch from")

        val toId = PhysicalLinkId("phy-${targetTransport.name.lowercase()}-sw-${System.currentTimeMillis()}")
        val switchId = TransportSwitchId("sw-${System.currentTimeMillis()}-${(1000..9999).random()}")

        val switchOp = switchLifecycle.request(
            switchId = switchId,
            logicalLinkId = logicalLinkId,
            fromPhysicalLinkId = fromId,
            toPhysicalLinkId = toId,
            reason = "Orchestrator transport switch requested"
        )
        transportSwitches[switchId] = switchOp

        logicalLinkLifecycle.requestSwitch(link)
        emitEvent(TransportEventType.TRANSPORT_SWITCH_STARTED, linkId = logicalLinkId, metadata = mapOf("switchId" to switchId.value))
        switchOp
    }

    override suspend fun closePhysicalLink(physicalLinkId: PhysicalLinkId, reason: String) {
        val phyLink = getRequiredPhysicalLink(physicalLinkId)
        getLinkMutex(phyLink.logicalLinkId).withLock {
            closePhysicalLinkInternal(phyLink, reason)
        }
    }

    private fun closePhysicalLinkInternal(phyLink: PhysicalLink, reason: String) {
        val physicalLinkId = phyLink.physicalLinkId
        dataPlaneKeys.remove(physicalLinkId)?.destroy()
        connections.remove(physicalLinkId)?.close()

        if (phyLink.state != PhysicalLinkState.DISCONNECTED && phyLink.state != PhysicalLinkState.FAILED) {
            physicalLinkLifecycle.fail(phyLink, reason)
        }
        emitEvent(TransportEventType.PHYSICAL_LINK_CLOSED, phyId = physicalLinkId, metadata = mapOf("reason" to reason))
    }

    override suspend fun closeLogicalLink(logicalLinkId: LogicalLinkId, reason: String) {
        val link = getRequiredLogicalLink(logicalLinkId)
        getLinkMutex(logicalLinkId).withLock {
            logicalLinkLifecycle.startClosing(link, reason)

            for (phyId in link.availableTransportIds.toList()) {
                val phyLink = physicalLinks[phyId]
                if (phyLink != null) {
                    closePhysicalLinkInternal(phyLink, reason)
                }
            }

            logicalLinkLifecycle.close(link)
            emitEvent(TransportEventType.LOGICAL_LINK_CLOSED, linkId = logicalLinkId, metadata = mapOf("reason" to reason))
        }
        linkMutexes.remove(logicalLinkId)
    }

    override suspend fun recover(): List<LogicalLink> {
        val recovered = mutableListOf<LogicalLink>()
        for (link in logicalLinks.values) {
            if (link.state != LogicalLinkState.CLOSED && link.state != LogicalLinkState.FAILED) {
                if (link.dataTransportId != null) {
                    requestFallback(link.logicalLinkId, "Recovery reset")
                }
                recovered.add(link)
            }
        }
        return recovered
    }

    fun getLogicalLinkDirect(logicalLinkId: LogicalLinkId): LogicalLink? = logicalLinks[logicalLinkId]

    fun getLogicalLinkHandle(logicalLinkId: LogicalLinkId): LogicalLinkHandle? {
        val link = logicalLinks[logicalLinkId] ?: return null
        return LogicalLinkHandleImpl(this, link)
    }

    override fun subscribeEvents(listener: HybridTransportEventListener) {
        eventListeners.add(listener)
    }

    override fun subscribeHealth(listener: TransportHealthListener) {
        healthListeners.add(listener)
    }

    private fun emitEvent(
        type: TransportEventType,
        linkId: LogicalLinkId? = null,
        phyId: PhysicalLinkId? = null,
        attemptId: UpgradeAttemptId? = null,
        metadata: Map<String, String> = emptyMap()
    ) {
        val event = TransportEvent(
            eventId = "evt-${eventSequence.incrementAndGet()}",
            eventType = type,
            logicalLinkId = linkId,
            physicalLinkId = phyId,
            upgradeAttemptId = attemptId,
            metadata = metadata
        )
        for (l in eventListeners) {
            try {
                l.onEvent(event)
            } catch (_: Exception) {}
        }
    }

    private fun getRequiredLogicalLink(id: LogicalLinkId): LogicalLink =
        logicalLinks[id] ?: error("LogicalLink ${id.value} not found")

    private fun getRequiredPhysicalLink(id: PhysicalLinkId): PhysicalLink =
        physicalLinks[id] ?: error("PhysicalLink ${id.value} not found")

    private fun getRequiredUpgradeAttempt(id: UpgradeAttemptId): TransportUpgradeAttempt =
        upgradeAttempts[id] ?: error("UpgradeAttempt ${id.value} not found")
}
