package spike.android

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.application.DataPlaneKeyMaterial
import spike.hybrid.transport.application.DataPlaneRecordCodec
import spike.hybrid.transport.application.DataPlaneSecurityService
import spike.hybrid.transport.application.HybridTransportOrchestratorImpl
import spike.hybrid.transport.application.TransportBindingCodec
import spike.hybrid.transport.contracts.EstablishmentRequest
import spike.hybrid.transport.contracts.HybridTransportEventListener
import spike.hybrid.transport.contracts.PhysicalTransportConnection
import spike.hybrid.transport.contracts.TransportBindConfirm
import spike.hybrid.transport.contracts.TransportEvent
import spike.hybrid.transport.contracts.TransportEventType
import spike.hybrid.transport.domain.BindingState
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.PhysicalLinkState
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportType
import java.util.concurrent.ConcurrentHashMap
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.contracts.SecureSessionExporter
import spike.secure.session.domain.SecureSessionId
import spike.transports.ble.AndroidBlePlatformDriver
import spike.transports.ble.BleChannel
import spike.transports.ble.BleDiscoveredPeer
import spike.transports.ble.BlePlatformDriver
import spike.transports.ble.BleServerChannel
import spike.transports.ble.BleTransportAdapter
import spike.transports.ble.asSecureSessionTransport
import spike.transports.wifidirect.AndroidWifiDirectPlatformDriver
import spike.transports.wifidirect.SocketWifiDirectPlatformDriver
import spike.transports.wifidirect.WifiDirectTransportAdapter
import spike.hybrid.transport.application.WifiDirectGroupConfigExchangeService
import spike.hybrid.transport.contracts.WifiDirectGroupConfigFrame
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.android.storage.AndroidDurablePeerIdentityRepository
import spike.android.storage.AndroidDurableSecurityRepository
import spike.peerdirectory.contracts.LocalPeerDirectoryCore
import spike.peerdirectory.domain.*
import spike.peerdirectory.storage.PeerIdentityRepository
import spike.peerdirectory.application.*
import spike.security.contracts.LocalPeerSecurityCore
import spike.security.domain.*
import spike.security.storage.SecurityRepository
import spike.security.application.*
import spike.secure.session.contracts.SecureSessionCore
import spike.secure.session.domain.SecureRecordType
import java.io.File

/**
 * Physical transport connection wrapping a [BleChannel] for the BLE control plane (SPEC-006 §44).
 */
class BlePhysicalTransportConnection(
    private val channel: BleChannel,
    override val physicalLinkId: PhysicalLinkId,
    override val connectionId: String = channel.channelId,
    override val transportType: TransportType = TransportType.BLE,
    override val transportReference: String? = channel.remoteAddress
) : PhysicalTransportConnection {
    override val isOpen: Boolean get() = channel.isOpen

    override suspend fun send(data: ByteArray) {
        channel.write(data)
    }

    override suspend fun receive(): ByteArray {
        return channel.read()
    }

    override fun getHealth(): TransportHealthSnapshot? {
        val rssi = channel.getRssi() ?: return null
        return TransportHealthSnapshot(
            transportType = TransportType.BLE,
            physicalLinkId = physicalLinkId,
            adapterSignals = mapOf("rssi" to rssi.toString())
        )
    }

    override fun close() {
        channel.close()
    }
}

data class SpikerDashboardState(
    val permissionsGranted: Boolean = false,
    val bluetoothReady: Boolean = false,
    val wifiDirectReady: Boolean = false,
    val activeRole: String = "IDLE",
    val bleMtu: Int = 23,
    val bleState: String = "DISCONNECTED",
    val wifiDirectState: String = "IDLE",
    val bindingState: String = "NONE",
    val peerTrustState: String = "UNKNOWN",
    val dataPlaneActive: Boolean = false,
    val lastVerifiedHash: String = "NONE",
    val lastThroughputInfo: String = "",
    val currentSas: ShortAuthenticationString? = null,
    val currentVerificationSessionId: String? = null,
    val canConfirmSas: Boolean = false
)

sealed class PeerDiscoveryState {
    object Idle : PeerDiscoveryState()
    object Scanning : PeerDiscoveryState()
    data class PeersFound(val peers: List<BleDiscoveredPeer>) : PeerDiscoveryState()
    object NoPeersFound : PeerDiscoveryState()
    data class Timeout(val message: String = "No peers found within scan timeout") : PeerDiscoveryState()
    data class Error(val message: String) : PeerDiscoveryState()
}

/**
 * Coordinator orchestrating real Spiker offline transports and cryptographic binding on Android host.
 *
 * Guarantees:
 * 1. Zero Internet: Operates exclusively over local BLE GATT and Wi-Fi Direct P2P sockets.
 * 2. Real Core: Uses HybridTransportOrchestratorImpl, DataPlaneSecurityService, and StandardJcaSessionCryptoProvider.
 * 3. Verification: Computes and verifies SHA-256 hashes of test data records on arrival.
 */
class SpikerHostCoordinator(
    private val context: Context,
    private val bleDriverProvider: () -> BlePlatformDriver = { AndroidBlePlatformDriver(context) },
    private val storageBaseDir: File = context.filesDir,
    private val onLog: (String) -> Unit
) {
    constructor(context: Context, onLog: (String) -> Unit) : this(
        context = context,
        bleDriverProvider = { AndroidBlePlatformDriver(context) },
        storageBaseDir = context.filesDir,
        onLog = onLog
    )

    companion object {
        val DATA_PLANE_CAPABILITY_ID = CapabilityId("spike.dataplane.transfer")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cryptoProvider = StandardJcaSessionCryptoProvider()

    val peerDir = File(storageBaseDir, "peer_directory")
    val securityDir = File(storageBaseDir, "security_state")

    val peerIdentityRepository: AndroidDurablePeerIdentityRepository =
        AndroidDurablePeerIdentityRepository(peerDir)
    val securityRepository: AndroidDurableSecurityRepository =
        AndroidDurableSecurityRepository(securityDir)

    private val rateLimiter = RateLimiter(securityRepository)
    private val quotaManager = QuotaManager(securityRepository)
    private val policyEngine = PolicyEvaluationEngine(securityRepository, rateLimiter, quotaManager)
    private val reservationManager = ResourceReservationManager(securityRepository, quotaManager)
    private val authGateway = AuthorizationGatewayImpl(securityRepository, policyEngine, reservationManager)
    private val securityRecoveryService = SecurityRecoveryService(securityRepository, quotaManager)

    val localPeerSecurityCore: LocalPeerSecurityCore = LocalPeerSecurityCoreImpl(
        repository = securityRepository,
        gateway = authGateway,
        policyEngine = policyEngine,
        recoveryService = securityRecoveryService
    )

    val vSessionService: VerificationSessionServiceImpl =
        VerificationSessionServiceImpl(peerIdentityRepository)
    val trustEstablishmentService: TrustEstablishmentServiceImpl =
        TrustEstablishmentServiceImpl(peerIdentityRepository, localPeerSecurityCore)
    private val deviceReplacementService =
        DeviceReplacementServiceImpl(peerIdentityRepository, localPeerSecurityCore)
    private val peerIdentityRecoveryService =
        PeerIdentityRecoveryServiceImpl(peerIdentityRepository, localPeerSecurityCore)

    val localPeerDirectoryCore: LocalPeerDirectoryCore = LocalPeerDirectoryCoreImpl(
        repository = peerIdentityRepository,
        verificationSessionService = vSessionService,
        trustEstablishmentService = trustEstablishmentService,
        deviceReplacementService = deviceReplacementService,
        recoveryService = peerIdentityRecoveryService,
        localPeerSecurityCore = localPeerSecurityCore
    )

    init {
        scope.launch(Dispatchers.IO) {
            try {
                localPeerDirectoryCore.recover()
                localPeerSecurityCore.recover()
                if (localPeerSecurityCore.getCapability(DATA_PLANE_CAPABILITY_ID) == null) {
                    localPeerSecurityCore.registerCapability(
                        CapabilityDefinition(
                            capabilityId = DATA_PLANE_CAPABILITY_ID,
                            description = "Spiker Hybrid Data Plane payload transfer",
                            resourceType = ResourceType("DATA_PLANE"),
                            operationType = OperationType("SEND"),
                            allowedConstraintTypes = emptySet(),
                            requiresTrustedPeer = true,
                            createdAt = System.currentTimeMillis()
                        )
                    )
                }
            } catch (e: Exception) {
                log("Error during directory/security recovery: ${e.message}")
            }
        }
    }

    private val _dashboardState = MutableStateFlow(SpikerDashboardState())
    val dashboardState: StateFlow<SpikerDashboardState> = _dashboardState.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<BleDiscoveredPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<BleDiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _discoveryState = MutableStateFlow<PeerDiscoveryState>(PeerDiscoveryState.Idle)
    val discoveryState: StateFlow<PeerDiscoveryState> = _discoveryState.asStateFlow()

    private val discoveredPeersMap = ConcurrentHashMap<String, BleDiscoveredPeer>()
    private var activeScanDriver: BlePlatformDriver? = null
    private val isSelectingPeer = AtomicBoolean(false)

    private var activeConnection: PhysicalTransportConnection? = null
    private var activeKeyMaterial: DataPlaneKeyMaterial? = null
    private var activeLogicalLinkId: LogicalLinkId? = null
    private var activePhysicalLinkId: PhysicalLinkId? = null
    private var activeOrchestrator: HybridTransportOrchestratorImpl? = null
    private var activeReceiverJob: Job? = null
    private var selfTestClientSocket: Socket? = null

    // BLE Server & Session Lifecycle State
    private var activeServerChannel: BleServerChannel? = null
    private var activeBleDriver: BlePlatformDriver? = null
    private var activeSessionJob: Job? = null
    private val sessionLifecycleMutex = Mutex()

    // SAS Verification State
    private var activeSasSessionId: VerificationSessionId? = null
    private var activeSasBindingHash: String? = null
    private var activeRemoteNodeId: NodeId? = null
    private var activeSessionIdStr: String? = null
    private var activeBleChannel: BleChannel? = null
    private var activeMultiplexer: BleControlPlaneMultiplexer? = null
    private var activeSessionCore: SecureSessionCore? = null
    private var activeHostIdentity: SpikerHostIdentityCore? = null
    private val localSasConfirmed = AtomicBoolean(false)
    private val remoteSasConfirmed = AtomicBoolean(false)
    private var activeEvidenceId: VerificationEvidenceId? = null
    private val isConfirmingSas = AtomicBoolean(false)
    private val sasTrustCompleted = AtomicBoolean(false)
    private val sasCompletionMutex = Mutex()

    private val isRunning = AtomicBoolean(false)

    fun log(msg: String) {
        onLog(msg)
    }

    fun updatePermissionsState(granted: Boolean) {
        _dashboardState.value = _dashboardState.value.copy(permissionsGranted = granted)
        log(if (granted) "All Bluetooth & Wi-Fi Direct permissions granted." else "Waiting for required runtime permissions.")
    }

    /**
     * Starts BLE peer discovery by service UUID.
     * Updates discoveredPeers and discoveryState reactive flows as advertisements arrive.
     */
    fun startPeerDiscovery(timeoutMs: Long = 15_000L) {
        if (isRunning.get()) {
            log("Cannot start peer discovery: another operation is in progress.")
            return
        }

        discoveredPeersMap.clear()
        _discoveredPeers.value = emptyList()
        _discoveryState.value = PeerDiscoveryState.Scanning
        log("=== Starting BLE Peer Discovery (Timeout: ${timeoutMs}ms) ===")
        log("Scanning for Service UUID: ${AndroidBlePlatformDriver.DEFAULT_SERVICE_UUID}")

        scope.launch(Dispatchers.IO) {
            try {
                val driver = bleDriverProvider()
                activeScanDriver = driver
                driver.startScan(
                    serviceUuid = AndroidBlePlatformDriver.DEFAULT_SERVICE_UUID.toString(),
                    timeoutMs = timeoutMs,
                    onPeerDiscovered = { peer ->
                        discoveredPeersMap[peer.address] = peer
                        val currentList = discoveredPeersMap.values.sortedByDescending { it.rssi }
                        _discoveredPeers.value = currentList
                        _discoveryState.value = PeerDiscoveryState.PeersFound(currentList)
                        log("[Discovered Peer] ${peer.name ?: "Node A"} (${peer.address}) RSSI: ${peer.rssi} dBm")
                    },
                    onError = { error ->
                        log("[Discovery Failed] $error")
                        _discoveryState.value = PeerDiscoveryState.Error(error)
                    },
                    onTimeout = {
                        val count = discoveredPeersMap.size
                        log("[Discovery Completed] Timeout reached. Peers discovered: $count")
                        if (count == 0) {
                            _discoveryState.value = PeerDiscoveryState.NoPeersFound
                        } else {
                            _discoveryState.value = PeerDiscoveryState.Timeout("Discovery finished. Found $count peer(s).")
                        }
                    }
                )
            } catch (e: Exception) {
                log("[Discovery Error] ${e.message}")
                _discoveryState.value = PeerDiscoveryState.Error(e.message ?: "Unknown discovery error")
            }
        }
    }

    /**
     * Stops active BLE scanning and updates discovery state.
     */
    fun stopPeerDiscovery() {
        try {
            activeScanDriver?.stopScan()
        } catch (_: Exception) {}
        activeScanDriver = null

        if (_discoveryState.value is PeerDiscoveryState.Scanning) {
            val count = discoveredPeersMap.size
            _discoveryState.value = if (count == 0) {
                PeerDiscoveryState.Idle
            } else {
                PeerDiscoveryState.PeersFound(discoveredPeersMap.values.sortedByDescending { it.rssi })
            }
        }
        log("BLE Peer Discovery stopped.")
    }

    /**
     * Selects a discovered peer, ensures scanning is terminated, guards against double-selection,
     * and initiates the Node B connection flow.
     */
    fun selectPeerAndConnect(peer: BleDiscoveredPeer): Boolean {
        if (!isSelectingPeer.compareAndSet(false, true)) {
            log("Peer connection already in progress. Ignoring duplicate selection.")
            return false
        }
        stopPeerDiscovery()
        log("Selected peer: ${peer.name ?: "Node A"} (${peer.address}). Initiating Node B GATT connection...")
        startNodeB(peer.address)
        return true
    }

    /**
     * Executes real cryptographic binding and data plane verification over local loopback sockets.
     * Validates that the entire Spiker architecture, AEAD encryption, replay protection, and framing
     * run flawlessly on the real Android Dalvik/ART runtime.
     */
    fun startSelfTest() {
        if (isRunning.getAndSet(true)) {
            log("Operation already in progress.")
            return
        }

        activeSessionJob = scope.launch(Dispatchers.IO) {
            log("=== Starting Android Host Self-Test (Real Core + Real TCP Sockets) ===")
            _dashboardState.value = _dashboardState.value.copy(
                activeRole = "SELF_TEST",
                wifiDirectState = "INITIALIZING",
                bindingState = "INITIALIZING"
            )

            try {
                // Ensure Node A wins the tie breaker to become GROUP_OWNER (§24: localScore.nodeId.value > remoteScore.nodeId.value)
                val nodeAId = NodeId("node:v1:sha256:" + "b".repeat(64))
                val nodeBId = NodeId("node:v1:sha256:" + "a".repeat(64))
                val sessionId = SecureSessionId("session-self-test-01")
                val encounterId = EncounterId("encounter-self-test-01")
                val linkId = LogicalLinkId("ll-self-test-${System.currentTimeMillis()}")
                val controlPhyId = PhysicalLinkId("phy-ctrl-${linkId.value}")
                val masterSecret = ByteArray(32) { (it + 1).toByte() }

                val exporter = object : SecureSessionExporter {
                    override suspend fun exportKeyMaterial(
                        sessionId: String,
                        label: String,
                        context: ByteArray,
                        length: Int
                    ): ByteArray {
                        return cryptoProvider.hkdfExpand(masterSecret, label.encodeToByteArray(), length)
                    }
                }

                // Wi-Fi Direct platform driver configured with available port for GO
                val port = ServerSocket(0).use { it.localPort }
                val goDriver = SocketWifiDirectPlatformDriver(bindAddress = "127.0.0.1", defaultPort = port)
                val goAdapter = WifiDirectTransportAdapter(goDriver)

                val orchestratorA = HybridTransportOrchestratorImpl(
                    localNodeId = nodeAId,
                    secureSessionExporter = exporter,
                    cryptoProvider = cryptoProvider,
                    remoteNodeResolver = { nodeBId }
                )
                orchestratorA.registerAdapter(goAdapter)

                orchestratorA.subscribeEvents(object : HybridTransportEventListener {
                    override fun onEvent(event: TransportEvent) {
                        log("[Node A Event] ${event.eventType} (Attempt: ${event.upgradeAttemptId?.value ?: "N/A"})")
                        if (event.eventType == TransportEventType.TRANSPORT_BINDING_SUCCEEDED) {
                            _dashboardState.value = _dashboardState.value.copy(bindingState = "BOUND")
                        }
                    }
                })

                // 1. Establish logical link with control plane representation (CREATING -> CONTROL_ONLY)
                val linkA = orchestratorA.createLogicalLinkWithPeers(
                    linkId = linkId,
                    remoteNodeId = nodeBId,
                    encounterId = encounterId,
                    secureSessionId = sessionId,
                    controlPhysicalLinkId = controlPhyId
                )
                log("Created LogicalLink: ${linkA.logicalLinkId.value} (State: ${linkA.state})")

                // Register and trust peer for self-test (SPEC-009 & SPEC-010)
                localPeerSecurityCore.observePeer(nodeBId)
                localPeerSecurityCore.trustPeer(nodeBId)
                localPeerSecurityCore.createGrant(
                    peerNodeId = nodeBId,
                    capabilityId = DATA_PLANE_CAPABILITY_ID,
                    effect = GrantEffect.ALLOW
                )
                activeRemoteNodeId = nodeBId
                activeSessionIdStr = sessionId.value

                // 2. Propose, accept, and resolve upgrade to Wi-Fi Direct (CONTROL_ONLY -> UPGRADING)
                val attemptA = orchestratorA.requestUpgrade(linkA.logicalLinkId, TransportType.WIFI_DIRECT)
                orchestratorA.acceptUpgrade(attemptA.upgradeAttemptId)

                // Role agreement: Node A = Group Owner, Node B = Group Client
                val roleAgreement = orchestratorA.resolveTransportRoles(attemptA.upgradeAttemptId)
                log("Role Resolution: Node A is ${roleAgreement.agreedLocalRole}")

                // 3. Establish physical socket connection
                val establishJobA = async { orchestratorA.establishTransport(attemptA.upgradeAttemptId) }
                delay(100)

                val boundPort = goDriver.getServerSocket()?.localPort ?: port
                val socket = Socket("127.0.0.1", boundPort)
                socket.tcpNoDelay = true
                selfTestClientSocket = socket

                val clientIn = DataInputStream(socket.getInputStream())
                val clientOut = DataOutputStream(socket.getOutputStream())

                val phyA = establishJobA.await()
                log("Physical TCP Socket Established: phyA=${phyA.physicalLinkId.value} on port $boundPort")
                _dashboardState.value = _dashboardState.value.copy(wifiDirectState = "SOCKET_CONNECTED")

                // 4. Remote peer acts as responder to complete wire binding (SPEC-006 §§37-45)
                log("Executing Mutual Cryptographic Binding Handshake over TCP wire...")
                val responderJob = async(Dispatchers.IO) {
                    // Read Hello from Orch
                    val len1 = clientIn.readInt()
                    val helloBytes = ByteArray(len1).also { clientIn.readFully(it) }
                    val orchHello = TransportBindingCodec.decodeHello(helloBytes)
                    log("[Responder Wire] Decoded Hello from Node A (link=${orchHello.logicalLinkId.value})")

                    // Send Hello back
                    val (respHello, respNonce) = orchestratorA.bindingService.createHello(
                        logicalLinkId = linkId,
                        upgradeAttemptId = attemptA.upgradeAttemptId,
                        physicalLinkId = phyA.physicalLinkId,
                        transportType = TransportType.WIFI_DIRECT,
                        transportEpoch = linkA.transportEpoch,
                        localNodeId = nodeBId,
                        remoteNodeId = nodeAId
                    )
                    val encHello = TransportBindingCodec.encodeHello(respHello)
                    clientOut.writeInt(encHello.size)
                    clientOut.write(encHello, 0, encHello.size)
                    clientOut.flush()

                    // Read Proof from Orch
                    val len2 = clientIn.readInt()
                    val proofBytes = ByteArray(len2).also { clientIn.readFully(it) }
                    val orchProof = TransportBindingCodec.decodeProof(proofBytes)
                    check(orchProof.logicalLinkId == linkId) { "Proof logicalLinkId mismatch" }
                    log("[Responder Wire] Decoded Proof from Node A")

                    // Derive responder secret and send Proof
                    val respSecret = orchestratorA.bindingService.exportBindingSecret(
                        sessionId = sessionId,
                        localNodeId = nodeBId,
                        remoteNodeId = nodeAId,
                        logicalLinkId = linkId,
                        upgradeAttemptId = attemptA.upgradeAttemptId,
                        transportType = TransportType.WIFI_DIRECT,
                        transportEpoch = linkA.transportEpoch
                    )
                    val respProof = orchestratorA.bindingService.createProof(
                        transportBindingSecret = respSecret,
                        logicalLinkId = linkId,
                        upgradeAttemptId = attemptA.upgradeAttemptId,
                        physicalLinkId = phyA.physicalLinkId,
                        transportType = TransportType.WIFI_DIRECT,
                        transportEpoch = linkA.transportEpoch,
                        localNodeId = nodeBId,
                        remoteNodeId = nodeAId,
                        bindingNonce = respNonce
                    )
                    val encProof = TransportBindingCodec.encodeProof(respProof)
                    clientOut.writeInt(encProof.size)
                    clientOut.write(encProof, 0, encProof.size)
                    clientOut.flush()

                    // Read Confirm from Orch
                    val len3 = clientIn.readInt()
                    val confirmBytes = ByteArray(len3).also { clientIn.readFully(it) }
                    val orchConfirm = TransportBindingCodec.decodeConfirm(confirmBytes)
                    check(orchConfirm.confirmed) { "Orchestrator Confirm was not confirmed" }
                    log("[Responder Wire] Decoded Confirm from Node A (confirmed=true)")

                    // Send Confirm back
                    val respConfirm = TransportBindConfirm(
                        logicalLinkId = linkId,
                        upgradeAttemptId = attemptA.upgradeAttemptId,
                        physicalLinkId = phyA.physicalLinkId,
                        transportEpoch = linkA.transportEpoch,
                        senderNodeId = nodeBId,
                        confirmed = true
                    )
                    val encConfirm = TransportBindingCodec.encodeConfirm(respConfirm)
                    clientOut.writeInt(encConfirm.size)
                    clientOut.write(encConfirm, 0, encConfirm.size)
                    clientOut.flush()
                }

                // Orchestrator executes bindPhysicalLink over real socket
                val boundPhyA = orchestratorA.bindPhysicalLink(phyA.physicalLinkId)
                responderJob.await()

                if (boundPhyA.bindingState != BindingState.BOUND) {
                    throw IllegalStateException("Physical link phyA failed to reach BOUND state")
                }
                log("Mutual Cryptographic Binding: SUCCESS (State: BOUND)")

                // 5. Activate Transport -> HYBRID_ACTIVE
                val activeLink = orchestratorA.activateTransport(boundPhyA.physicalLinkId)
                log("Transport Activated: State=${activeLink.state}")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "BOUND (HYBRID_ACTIVE)",
                    peerTrustState = "TRUSTED (Self-Test)",
                    dataPlaneActive = true
                )

                // 6. Test Data Plane Transmission with Exactly 1024 Bytes and SHA-256 Verification
                val testPayload = ByteArray(1024) { (it % 256).toByte() }
                val mdSender = MessageDigest.getInstance("SHA-256")
                val expectedHash = mdSender.digest(testPayload).joinToString("") { "%02x".format(it) }
                log("[Node A Sending] 1024 bytes test payload | Expected SHA-256: $expectedHash")

                val handle = orchestratorA.getLogicalLinkHandle(linkId)
                    ?: throw IllegalStateException("Failed to obtain LogicalLinkHandle for $linkId")
                val streamId = handle.openDataStream()

                val sendJob = async(Dispatchers.IO) {
                    handle.sendData(streamId, testPayload)
                }

                // Remote responder receives framed DataPlaneRecord, decrypts, and verifies
                val recordLen = clientIn.readInt()
                val recordBytes = ByteArray(recordLen).also { clientIn.readFully(it) }
                val record = DataPlaneRecordCodec.decode(recordBytes)

                val respSecret = orchestratorA.bindingService.exportBindingSecret(
                    sessionId = sessionId,
                    localNodeId = nodeBId,
                    remoteNodeId = nodeAId,
                    logicalLinkId = linkId,
                    upgradeAttemptId = attemptA.upgradeAttemptId,
                    transportType = TransportType.WIFI_DIRECT,
                    transportEpoch = linkA.transportEpoch
                )
                val responderKeys = orchestratorA.dataPlaneSecurityService.deriveDataPlaneKeys(respSecret, TransportRole.GROUP_CLIENT)
                val decryptedBytes = orchestratorA.dataPlaneSecurityService.decryptPayload(responderKeys, record)
                sendJob.await()

                check(decryptedBytes.size == 1024) { "Decrypted payload size mismatch: expected 1024, got ${decryptedBytes.size}" }

                val mdReceiver = MessageDigest.getInstance("SHA-256")
                val receivedHash = mdReceiver.digest(decryptedBytes).joinToString("") { "%02x".format(it) }

                check(receivedHash == expectedHash) { "SHA-256 mismatch! expected $expectedHash, got $receivedHash" }

                log("[Node B Received] Exact 1024 bytes losslessly decrypted via AEAD!")
                log("[Node B Verified] SHA-256: $receivedHash (MATCH)")

                _dashboardState.value = _dashboardState.value.copy(
                    lastVerifiedHash = receivedHash,
                    lastThroughputInfo = "Received ${decryptedBytes.size} bytes losslessly via AEAD encryption."
                )

                log("=== Self-Test Completed with 100% Cryptographic Integrity! ===")

                activeOrchestrator = orchestratorA
                activeLogicalLinkId = linkA.logicalLinkId
                activePhysicalLinkId = phyA.physicalLinkId
                activeKeyMaterial = orchestratorA.getDataPlaneKeyMaterial(phyA.physicalLinkId)
                activeConnection = orchestratorA.getConnection(phyA.physicalLinkId)

            } catch (e: Exception) {
                log("Self-Test Failed: ${e.message}")
                e.printStackTrace()
                try {
                    selfTestClientSocket?.close()
                } catch (_: Exception) {}
                selfTestClientSocket = null
            } finally {
                isRunning.set(false)
            }
        }
    }

    /**
     * Starts Node A in physical mode (Group Owner / BLE Advertiser).
     */
    fun startNodeA() {
        if (isRunning.getAndSet(true)) {
            log("Operation already in progress.")
            return
        }

        activeSessionJob = scope.launch(Dispatchers.IO) {
            log("=== Starting Node A (Group Owner / BLE Advertiser) ===")
            _dashboardState.value = _dashboardState.value.copy(
                activeRole = "NODE_A (GROUP_OWNER)",
                bleState = "ADVERTISING",
                wifiDirectState = "CREATING_GROUP"
            )

            var currentServer: BleServerChannel? = null
            var connectionEstablished = false

            try {
                sessionLifecycleMutex.withLock {
                    // Defensively close any orphaned server from a previous run before creating a new one
                    val existing = activeServerChannel
                    if (existing != null) {
                        try { existing.close() } catch (_: Exception) {}
                        activeServerChannel = null
                    }
                }

                val bleDriver = bleDriverProvider()
                activeBleDriver = bleDriver

                log("Starting BLE Advertiser and GATT Server...")
                val serverChannel = bleDriver.startServer(AndroidBlePlatformDriver.DEFAULT_SERVICE_UUID.toString())
                currentServer = serverChannel
                sessionLifecycleMutex.withLock {
                    activeServerChannel = serverChannel
                }
                log("GATT Server started. Advertising Service UUID: ${serverChannel.serviceUuid}")

                // 1. Await incoming client connection on BLE
                log("Waiting for Node B to connect over BLE...")
                val clientChannel = serverChannel.accept(timeoutMs = 60_000L)
                connectionEstablished = true
                log("Node B connected on BLE: ${clientChannel.remoteAddress} (MTU: ${clientChannel.mtuBytes})")
                _dashboardState.value = _dashboardState.value.copy(
                    bleState = "CONNECTED (${clientChannel.remoteAddress})",
                    bleMtu = clientChannel.mtuBytes
                )

                // 2. Initialize SPEC-005 Identity and Session Core for local host (Real Persistent Ed25519)
                val hostIdentity = SpikerHostIdentityCore.getOrCreatePersistent(context, "spiker_host_identity")
                activeHostIdentity = hostIdentity
                val sessionCoreA = SecureSessionCoreImpl(hostIdentity, cryptoProvider)

                // 3. Exchange authentic IdentityDocuments over BLE (SPEC-004 §14 / DEF-CRIT-02 Fase A)
                log("Exchanging authentic IdentityDocuments over BLE channel...")
                val bleTransport = clientChannel.asSecureSessionTransport()
                val remotePeer = SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                    transport = bleTransport,
                    identityCore = hostIdentity,
                    isClient = false,
                    timeoutMs = 15_000L,
                    onLog = { log("[IdentityExchange] $it") }
                )
                activeRemoteNodeId = remotePeer.nodeId

                // Detect key inconsistencies against previously trusted NodeId (SPEC-010 §6)
                peerIdentityRepository.checkKeyConsistency(remotePeer.nodeId, remotePeer.publicKey.bytes)

                // Observe remote peer in directory (SPEC-010 Scenario A)
                localPeerDirectoryCore.observeAuthenticatedPeer(
                    remotePeer.nodeId,
                    mapOf("displayName" to "Spiker_${remotePeer.nodeId.value.take(8)}")
                )

                val existingProfile = localPeerSecurityCore.getPeerSecurityProfile(remotePeer.nodeId)
                val isAlreadyTrusted = existingProfile?.trustState == TrustState.TRUSTED
                if (isAlreadyTrusted) {
                    log("Remote peer ${remotePeer.nodeId.value.take(16)}... is already TRUSTED from durable storage.")
                    _dashboardState.value = _dashboardState.value.copy(
                        peerTrustState = "TRUSTED (${remotePeer.nodeId.value.take(16)}...)"
                    )
                } else {
                    log("Remote peer identity validated as OBSERVED (Subject to DEFAULT DENY): ${remotePeer.nodeId.value}")
                    _dashboardState.value = _dashboardState.value.copy(
                        peerTrustState = "OBSERVED (${remotePeer.nodeId.value.take(24)}...)"
                    )
                }

                // 4. Bootstrap SPEC-005 SecureSession over BleChannel
                log("Executing SPEC-005 mutual authentication handshake over BLE channel...")
                _dashboardState.value = _dashboardState.value.copy(bleState = "HANDSHAKING")
                val sessionId = SecureSessionTransportBootstrap.executeHandshake(
                    core = sessionCoreA,
                    transport = bleTransport,
                    encounterId = "encounter-spiker-ble",
                    remoteNodeId = remotePeer.nodeId.value,
                    isCallerInitiatingEncounter = false,
                    timeoutMs = 30_000L,
                    onLog = { log("[SecureSession] $it") }
                )
                log("SecureSession ESTABLISHED over BLE: $sessionId")
                _dashboardState.value = _dashboardState.value.copy(
                    bleState = "AUTHENTICATED ($sessionId)"
                )

                activeSessionIdStr = sessionId
                activeSessionCore = sessionCoreA
                activeBleChannel = clientChannel

                val multiplexer = BleControlPlaneMultiplexer(clientChannel, scope) { log(it) }
                activeMultiplexer = multiplexer

                // Start SAS Verification Ceremony if peer is not already trusted
                if (!isAlreadyTrusted) {
                    initiateSasVerification(
                        sessionCore = sessionCoreA,
                        sessionId = sessionId,
                        localNodeId = hostIdentity.nodeId,
                        remoteNodeId = remotePeer.nodeId,
                        multiplexer = multiplexer
                    )
                }

                // 4. Form Wi-Fi Direct Autonomous Group
                log("Forming Wi-Fi Direct Autonomous Group...")
                val wfdDriver = AndroidWifiDirectPlatformDriver(context)
                val groupConfig = spike.transports.wifidirect.WifiDirectGroupConfig(preferredPort = 8988)
                val groupInfo = wfdDriver.createGroup(groupConfig)
                log("Wi-Fi Direct Group Formed! GO IP: ${groupInfo.groupOwnerAddress}, Port: ${groupInfo.groupOwnerPort}")

                _dashboardState.value = _dashboardState.value.copy(
                    wifiDirectState = "GO_READY (${groupInfo.groupOwnerAddress}:${groupInfo.groupOwnerPort})"
                )

                // 5. Encrypt and transmit Wi-Fi Direct Group Config over Authenticated BLE Session (SPEC-006 §§33-34)
                val upgradeAttemptId = UpgradeAttemptId("up-$sessionId")
                val exchangeServiceA = WifiDirectGroupConfigExchangeService(sessionCoreA)
                val configFrame = WifiDirectGroupConfigFrame(
                    upgradeAttemptId = upgradeAttemptId,
                    networkName = groupInfo.networkName ?: "DIRECT-Spiker-GO",
                    passphrase = groupInfo.passphrase,
                    groupOwnerAddress = groupInfo.groupOwnerAddress,
                    groupOwnerPort = groupInfo.groupOwnerPort
                )
                val encryptedConfig = exchangeServiceA.encryptConfigFrame(sessionId, configFrame)
                multiplexer.send(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, encryptedConfig)
                log("Sent encrypted Wi-Fi Direct configuration frame to Node B over authenticated BLE session.")

                // 6. Accept TCP connection on Wi-Fi Direct ServerSocket
                val serverSocket = wfdDriver.getServerSocket()
                    ?: throw IllegalStateException("ServerSocket not initialized")
                log("Waiting for Node B TCP socket connection on port ${groupInfo.groupOwnerPort}...")
                val socket = withContext(Dispatchers.IO) { serverSocket.accept() }
                log("Node B TCP socket connected from: ${socket.inetAddress.hostAddress}")

                val connId = "wfd-conn-nodeA-${System.currentTimeMillis()}"
                val phyId = PhysicalLinkId("phy-wifidirect-${upgradeAttemptId.value}")
                val phyConn = spike.transports.wifidirect.WifiDirectPhysicalConnection(
                    connectionId = connId,
                    physicalLinkId = phyId,
                    localRole = TransportRole.GROUP_OWNER,
                    socket = socket
                )
                activeConnection = phyConn
                activePhysicalLinkId = phyId

                val logicalLinkId = LogicalLinkId("ll-$sessionId")
                activeLogicalLinkId = logicalLinkId

                val orchestratorA = HybridTransportOrchestratorImpl(
                    localNodeId = hostIdentity.nodeId,
                    secureSessionExporter = sessionCoreA,
                    cryptoProvider = cryptoProvider,
                    remoteNodeResolver = { remotePeer.nodeId },
                    bindingTimeoutMs = 15_000L
                )
                activeOrchestrator = orchestratorA

                val controlPhyId = PhysicalLinkId("phy-ble-ctrl-$sessionId")
                orchestratorA.createLogicalLinkWithPeers(
                    linkId = logicalLinkId,
                    remoteNodeId = remotePeer.nodeId,
                    encounterId = EncounterId("encounter-spiker-ble"),
                    secureSessionId = SecureSessionId(sessionId),
                    controlPhysicalLinkId = controlPhyId
                )
                val bleControlConnA = multiplexer.createPhysicalTransportConnection(controlPhyId)
                orchestratorA.registerConnection(controlPhyId, bleControlConnA)

                val attemptA = orchestratorA.requestUpgrade(logicalLinkId, TransportType.WIFI_DIRECT)
                orchestratorA.acceptUpgrade(attemptA.upgradeAttemptId)
                orchestratorA.resolveTransportRoles(attemptA.upgradeAttemptId)

                orchestratorA.attachPhysicalConnection(
                    logicalLinkId = logicalLinkId,
                    upgradeAttemptId = attemptA.upgradeAttemptId,
                    connection = phyConn,
                    localRole = TransportRole.GROUP_OWNER,
                    remoteRole = TransportRole.GROUP_CLIENT
                )

                log("Executing Mutual Cryptographic Binding Handshake over Wi-Fi Direct TCP wire (SPEC-006 §§37-43)...")
                _dashboardState.value = _dashboardState.value.copy(
                    wifiDirectState = "SOCKET_CONNECTED",
                    bindingState = "BINDING",
                    dataPlaneActive = false
                )

                val boundPhyA = orchestratorA.bindPhysicalLink(phyId)
                log("Cryptographic Transport Binding SUCCEEDED! State: ${boundPhyA.bindingState}")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "BOUND",
                    dataPlaneActive = false
                )

                log("Executing Formal Transport Activation via Authenticated BLE Control Channel (SPEC-006 §44)...")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "ACTIVATING",
                    dataPlaneActive = false
                )
                val activeLinkA = orchestratorA.activateTransport(phyId)
                log("Formal Transport Activation SUCCEEDED! LogicalLink: ${activeLinkA.state} (Data Transport: ${activeLinkA.dataTransportId?.value})")
                val isTrusted = localPeerSecurityCore.getPeerSecurityProfile(remotePeer.nodeId)?.trustState == TrustState.TRUSTED
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "BOUND (HYBRID_ACTIVE)",
                    dataPlaneActive = isTrusted,
                    canConfirmSas = !isTrusted && activeSasSessionId != null
                )
                if (isTrusted) {
                    log("Data Plane ACTIVATED: Encrypted Wi-Fi Direct data transport is operational (TRUSTED peer).")
                } else {
                    log("Data Plane LOCKED: Transport active, but peer is NOT trusted (DEFAULT DENY enforced). Complete SAS ceremony to authorize.")
                }

                // Start receiver loop
                startReceiverLoop(phyConn)

            } catch (e: Exception) {
                log("Node A execution error: ${e.message}")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "FAILED (${e.message})",
                    dataPlaneActive = false
                )
                e.printStackTrace()
            } finally {
                sessionLifecycleMutex.withLock {
                    // Clean up server channel if connection was not established (timeout or failure).
                    // Safeguard Rule 6: Only clean up activeServerChannel reference if it still points to currentServer.
                    if (!connectionEstablished) {
                        if (activeServerChannel === currentServer) {
                            activeServerChannel = null
                        }
                        try { currentServer?.close() } catch (_: Exception) {}
                    }
                }
                isRunning.set(false)
            }
        }
    }

    /**
     * Starts Node B in physical mode (Group Client / BLE Scanner).
     */
    fun startNodeB(targetBleAddress: String) {
        if (isRunning.getAndSet(true)) {
            log("Operation already in progress.")
            return
        }

        activeSessionJob = scope.launch(Dispatchers.IO) {
            log("=== Starting Node B (Group Client / Scanner) ===")
            _dashboardState.value = _dashboardState.value.copy(
                activeRole = "NODE_B (GROUP_CLIENT)",
                bleState = "CONNECTING"
            )

            try {
                val bleDriver = bleDriverProvider()

                // 1. Connect BLE Channel to Node A
                log("Connecting to Node A BLE peripheral at $targetBleAddress...")
                val bleChannel = bleDriver.connectChannel(targetBleAddress, timeoutMs = 30_000L)
                log("BLE connected to Node A! Negotiated MTU: ${bleChannel.mtuBytes}")
                _dashboardState.value = _dashboardState.value.copy(
                    bleState = "CONNECTED ($targetBleAddress)",
                    bleMtu = bleChannel.mtuBytes
                )

                // 2. Initialize SPEC-005 Identity and Session Core for local host (Real Persistent Ed25519)
                val hostIdentity = SpikerHostIdentityCore.getOrCreatePersistent(context, "spiker_host_identity")
                activeHostIdentity = hostIdentity
                val sessionCoreB = SecureSessionCoreImpl(hostIdentity, cryptoProvider)

                // 3. Exchange authentic IdentityDocuments over BLE (SPEC-004 §14 / DEF-CRIT-02 Fase A)
                log("Exchanging authentic IdentityDocuments over BLE channel...")
                val bleTransport = bleChannel.asSecureSessionTransport()
                val remotePeer = SecureSessionTransportBootstrap.exchangeIdentityDocuments(
                    transport = bleTransport,
                    identityCore = hostIdentity,
                    isClient = true,
                    timeoutMs = 15_000L,
                    onLog = { log("[IdentityExchange] $it") }
                )
                activeRemoteNodeId = remotePeer.nodeId

                // Detect key inconsistencies against previously trusted NodeId (SPEC-010 §6)
                peerIdentityRepository.checkKeyConsistency(remotePeer.nodeId, remotePeer.publicKey.bytes)

                // Observe remote peer in directory (SPEC-010 Scenario A)
                localPeerDirectoryCore.observeAuthenticatedPeer(
                    remotePeer.nodeId,
                    mapOf("displayName" to "Spiker_${remotePeer.nodeId.value.take(8)}")
                )

                val existingProfile = localPeerSecurityCore.getPeerSecurityProfile(remotePeer.nodeId)
                val isAlreadyTrusted = existingProfile?.trustState == TrustState.TRUSTED
                if (isAlreadyTrusted) {
                    log("Remote peer ${remotePeer.nodeId.value.take(16)}... is already TRUSTED from durable storage.")
                    _dashboardState.value = _dashboardState.value.copy(
                        peerTrustState = "TRUSTED (${remotePeer.nodeId.value.take(16)}...)"
                    )
                } else {
                    log("Remote peer identity validated as OBSERVED (Subject to DEFAULT DENY): ${remotePeer.nodeId.value}")
                    _dashboardState.value = _dashboardState.value.copy(
                        peerTrustState = "OBSERVED (${remotePeer.nodeId.value.take(24)}...)"
                    )
                }

                // 4. Bootstrap SPEC-005 SecureSession over BleChannel
                log("Executing SPEC-005 mutual authentication handshake over BLE channel...")
                _dashboardState.value = _dashboardState.value.copy(bleState = "HANDSHAKING")
                val sessionId = SecureSessionTransportBootstrap.executeHandshake(
                    core = sessionCoreB,
                    transport = bleTransport,
                    encounterId = "encounter-spiker-ble",
                    remoteNodeId = remotePeer.nodeId.value,
                    isCallerInitiatingEncounter = true,
                    timeoutMs = 30_000L,
                    onLog = { log("[SecureSession] $it") }
                )
                log("SecureSession ESTABLISHED over BLE: $sessionId")
                _dashboardState.value = _dashboardState.value.copy(
                    bleState = "AUTHENTICATED ($sessionId)"
                )

                activeSessionIdStr = sessionId
                activeSessionCore = sessionCoreB
                activeBleChannel = bleChannel

                val multiplexer = BleControlPlaneMultiplexer(bleChannel, scope) { log(it) }
                activeMultiplexer = multiplexer

                // Start SAS Verification Ceremony if peer is not already trusted
                if (!isAlreadyTrusted) {
                    initiateSasVerification(
                        sessionCore = sessionCoreB,
                        sessionId = sessionId,
                        localNodeId = hostIdentity.nodeId,
                        remoteNodeId = remotePeer.nodeId,
                        multiplexer = multiplexer
                    )
                }

                // 4. Read and decrypt Wi-Fi Direct config from authenticated BLE Control Plane
                log("Reading encrypted Wi-Fi Direct parameters from Node A...")
                val encryptedConfig = multiplexer.receive(BleControlPlaneMultiplexer.STREAM_WIFI_CONFIG, timeoutMs = 15_000L)
                val upgradeAttemptId = UpgradeAttemptId("up-$sessionId")
                val exchangeServiceB = WifiDirectGroupConfigExchangeService(sessionCoreB)
                val configFrame = exchangeServiceB.decryptAndValidateConfigFrame(
                    sessionId = sessionId,
                    encryptedRecord = encryptedConfig,
                    expectedUpgradeAttemptId = upgradeAttemptId,
                    allowOpenGroup = true
                )
                log("Decrypted & validated Wi-Fi Direct Config: SSID=${configFrame.networkName}, GO=${configFrame.groupOwnerAddress}:${configFrame.groupOwnerPort}")

                val goIp = configFrame.groupOwnerAddress
                val goPort = configFrame.groupOwnerPort

                log("Connecting to Group Owner TCP socket at $goIp:$goPort...")
                val socket = withContext(Dispatchers.IO) {
                    java.net.Socket(goIp, goPort)
                }
                log("Connected to Group Owner TCP socket!")

                val connId = "wfd-conn-nodeB-${System.currentTimeMillis()}"
                val phyId = PhysicalLinkId("phy-wifidirect-${upgradeAttemptId.value}")
                val phyConn = spike.transports.wifidirect.WifiDirectPhysicalConnection(
                    connectionId = connId,
                    physicalLinkId = phyId,
                    localRole = TransportRole.GROUP_CLIENT,
                    socket = socket
                )
                activeConnection = phyConn
                activePhysicalLinkId = phyId

                val logicalLinkId = LogicalLinkId("ll-$sessionId")
                activeLogicalLinkId = logicalLinkId

                val orchestratorB = HybridTransportOrchestratorImpl(
                    localNodeId = hostIdentity.nodeId,
                    secureSessionExporter = sessionCoreB,
                    cryptoProvider = cryptoProvider,
                    remoteNodeResolver = { remotePeer.nodeId },
                    bindingTimeoutMs = 15_000L
                )
                activeOrchestrator = orchestratorB

                val controlPhyId = PhysicalLinkId("phy-ble-ctrl-$sessionId")
                orchestratorB.createLogicalLinkWithPeers(
                    linkId = logicalLinkId,
                    remoteNodeId = remotePeer.nodeId,
                    encounterId = EncounterId("encounter-spiker-ble"),
                    secureSessionId = SecureSessionId(sessionId),
                    controlPhysicalLinkId = controlPhyId
                )
                val bleControlConnB = multiplexer.createPhysicalTransportConnection(controlPhyId)
                orchestratorB.registerConnection(controlPhyId, bleControlConnB)

                orchestratorB.recordIncomingUpgradeProposal(
                    logicalLinkId = logicalLinkId,
                    upgradeAttemptId = upgradeAttemptId,
                    transportType = TransportType.WIFI_DIRECT,
                    initiatorNodeId = remotePeer.nodeId
                )
                orchestratorB.acceptUpgrade(upgradeAttemptId)
                orchestratorB.resolveTransportRoles(upgradeAttemptId)

                orchestratorB.attachPhysicalConnection(
                    logicalLinkId = logicalLinkId,
                    upgradeAttemptId = upgradeAttemptId,
                    connection = phyConn,
                    localRole = TransportRole.GROUP_CLIENT,
                    remoteRole = TransportRole.GROUP_OWNER
                )

                log("Executing Mutual Cryptographic Binding Handshake over Wi-Fi Direct TCP wire (SPEC-006 §§37-43)...")
                _dashboardState.value = _dashboardState.value.copy(
                    wifiDirectState = "SOCKET_CONNECTED",
                    bindingState = "BINDING",
                    dataPlaneActive = false
                )

                val boundPhyB = orchestratorB.bindPhysicalLink(phyId)
                log("Cryptographic Transport Binding SUCCEEDED! State: ${boundPhyB.bindingState}")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "BOUND",
                    dataPlaneActive = false
                )

                log("Executing Formal Transport Activation via Authenticated BLE Control Channel (SPEC-006 §44)...")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "ACTIVATING",
                    dataPlaneActive = false
                )
                val activeLinkB = orchestratorB.activateTransport(phyId)
                log("Formal Transport Activation SUCCEEDED! LogicalLink: ${activeLinkB.state} (Data Transport: ${activeLinkB.dataTransportId?.value})")
                val isTrusted = localPeerSecurityCore.getPeerSecurityProfile(remotePeer.nodeId)?.trustState == TrustState.TRUSTED
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "BOUND (HYBRID_ACTIVE)",
                    dataPlaneActive = isTrusted,
                    canConfirmSas = !isTrusted && activeSasSessionId != null
                )
                if (isTrusted) {
                    log("Data Plane ACTIVATED: Encrypted Wi-Fi Direct data transport is operational (TRUSTED peer).")
                } else {
                    log("Data Plane LOCKED: Transport active, but peer is NOT trusted (DEFAULT DENY enforced). Complete SAS ceremony to authorize.")
                }

                // Start receiver loop
                startReceiverLoop(phyConn)

            } catch (e: Exception) {
                log("Node B execution error: ${e.message}")
                _dashboardState.value = _dashboardState.value.copy(
                    bindingState = "FAILED (${e.message})",
                    dataPlaneActive = false
                )
                e.printStackTrace()
            } finally {
                isRunning.set(false)
                isSelectingPeer.set(false)
            }
        }
    }

    private fun startReceiverLoop(connection: PhysicalTransportConnection) {
        activeReceiverJob?.cancel()
        activeReceiverJob = scope.launch(Dispatchers.IO) {
            while (connection.isOpen) {
                try {
                    val rawBytes = connection.receive()
                    val record = DataPlaneRecordCodec.decode(rawBytes)
                    val keyMaterial = activeKeyMaterial
                        ?: throw IllegalStateException("No key material available to decrypt data plane packet")
                    val orch = activeOrchestrator
                        ?: throw IllegalStateException("No active orchestrator")
                    val plaintext = orch.dataPlaneSecurityService.decryptPayload(keyMaterial, record)

                    val md = MessageDigest.getInstance("SHA-256")
                    val hash = md.digest(plaintext).joinToString("") { "%02x".format(it) }

                    log("[Received Decrypted Packet] Size: ${plaintext.size} bytes | SHA-256: $hash (seq=${record.sequenceNumber})")
                    _dashboardState.value = _dashboardState.value.copy(
                        lastVerifiedHash = hash,
                        lastThroughputInfo = "Received ${plaintext.size} bytes losslessly via AEAD encryption (seq=${record.sequenceNumber})."
                    )
                } catch (e: Exception) {
                    if (connection.isOpen) {
                        log("Connection receive error: ${e.message}")
                    }
                    break
                }
            }
        }
    }

    /**
     * Sends a test message through the real active connection.
     */
    fun sendTestMessage(sizeBytes: Int = 1024) {
        val conn = activeConnection
        val orch = activeOrchestrator
        val phyId = activePhysicalLinkId
        val linkId = activeLogicalLinkId

        if (conn == null || !conn.isOpen) {
            log("No active connection available to send test message.")
            return
        }

        scope.launch(Dispatchers.IO) {
            if (!_dashboardState.value.dataPlaneActive) {
                log("[Security Invariant INV-DATA-PLANE] Application data plane is locked. No application data can be transmitted.")
                return@launch
            }

            val remoteNode = activeRemoteNodeId
            if (remoteNode == null) {
                log("[Security Invariant INV-AUTH] No remote node identified. Transmission blocked.")
                return@launch
            }

            // SPEC-009 Mandatory Authorization Check (DEFAULT DENY)
            val authRequest = AuthorizationRequest(
                peerNodeId = remoteNode,
                capabilityId = DATA_PLANE_CAPABILITY_ID,
                operationType = OperationType("SEND"),
                resourceType = ResourceType("DATA_PLANE"),
                requestedUsage = sizeBytes.toLong(),
                context = AuthorizationContext(
                    messageType = "TEST_PAYLOAD",
                    payloadBytes = sizeBytes.toLong(),
                    secureSessionId = activeSessionIdStr
                ),
                requestedAt = System.currentTimeMillis()
            )
            val decision = localPeerSecurityCore.authorize(authRequest)
            if (decision.effect != AuthorizationEffect.ALLOW) {
                log("[Security Invariant INV-DEFAULT-DENY] Authorization DENIED (${decision.reasonCode}): Application data plane transmission refused.")
                return@launch
            }

            val phyLink = if (phyId != null) orch?.getPhysicalLink(phyId) else null
            if (phyLink != null && (phyLink.bindingState != BindingState.BOUND || phyLink.state != PhysicalLinkState.ACTIVE)) {
                log("[Security Invariant INV-01] Cannot send message: transport is not BOUND and ACTIVE (Current state: ${phyLink.state}, binding: ${phyLink.bindingState})")
                return@launch
            }

            try {
                val payload = ByteArray(sizeBytes) { (it % 256).toByte() }
                val md = MessageDigest.getInstance("SHA-256")
                val hash = md.digest(payload).joinToString("") { "%02x".format(it) }

                val startMs = System.currentTimeMillis()
                log("[Sending Encrypted Payload] ${payload.size} bytes | Expected SHA-256: $hash")

                val handle = if (linkId != null) orch?.getLogicalLinkHandle(linkId) else null
                if (handle != null) {
                    val streamId = handle.openDataStream()
                    handle.sendData(streamId, payload)
                } else {
                    val keyMaterial = activeKeyMaterial ?: error("No active key material")
                    val seq = keyMaterial.nextSendSequence()
                    val record = orch!!.dataPlaneSecurityService.encryptPayload(
                        keyMaterial = keyMaterial,
                        recordVersion = 1,
                        logicalLinkId = linkId ?: LogicalLinkId("ll-test"),
                        physicalLinkId = phyId ?: PhysicalLinkId("phy-test"),
                        transportEpoch = TransportEpoch(0L),
                        keyEpoch = 0,
                        sequenceNumber = seq,
                        streamType = 1,
                        plaintext = payload
                    )
                    conn.send(DataPlaneRecordCodec.encode(record))
                }

                val durationMs = System.currentTimeMillis() - startMs
                log("[Sent Encrypted Successfully] in ${durationMs}ms")
            } catch (e: Exception) {
                log("Send failed: ${e.message}")
            }
        }
    }

    /**
     * Confirms local SAS match as part of the out-of-band verification ceremony (SPEC-010 Scenario C).
     */
    fun confirmSas() {
        val vSessionId = activeSasSessionId ?: run {
            log("No active verification session to confirm.")
            return
        }
        val bindingHash = activeSasBindingHash ?: return
        val sessionId = activeSessionIdStr ?: return
        val multiplexer = activeMultiplexer ?: return
        val sessionCore = activeSessionCore ?: return
        val remoteNode = activeRemoteNodeId ?: return

        if (!_dashboardState.value.bindingState.contains("BOUND")) {
            log("Cannot confirm SAS: transport activation is not yet complete (current state: ${_dashboardState.value.bindingState}).")
            return
        }

        if (localSasConfirmed.get() || !isConfirmingSas.compareAndSet(false, true)) {
            log("SAS confirmation already initiated or completed locally (idempotent no-op).")
            return
        }

        // Disable UI confirmation immediately to prevent double clicks
        _dashboardState.value = _dashboardState.value.copy(canConfirmSas = false)

        scope.launch(Dispatchers.IO) {
            try {
                log("User explicitly confirmed SAS match for session ${vSessionId.value}")

                // Confirm local SAS match in SPEC-010 service
                val evidence = vSessionService.confirmSasMatch(vSessionId)
                activeEvidenceId = evidence.verificationEvidenceId
                localSasConfirmed.set(true)

                // Send encrypted SAS_CONFIRM frame to remote peer
                val payload = SasControlProtocol.encodeConfirm(sessionId, vSessionId.value, bindingHash)
                val ciphertext = sessionCore.encrypt(sessionId, SecureRecordType.IDENTITY_VERIFICATION, payload)
                multiplexer.send(BleControlPlaneMultiplexer.STREAM_SAS, ciphertext)
                log("Transmitted encrypted SAS_CONFIRM to remote peer.")

                checkAndCompleteSasTrust(remoteNode, evidence.verificationEvidenceId)
            } catch (e: Exception) {
                log("Failed to confirm SAS: ${e.message}")
                if (!localSasConfirmed.get()) {
                    isConfirmingSas.set(false)
                }
            }
        }
    }

    /**
     * Explicitly rejects SAS match, restricting the peer under DEFAULT DENY (SPEC-010 Scenario C).
     */
    fun rejectSas() {
        val vSessionId = activeSasSessionId ?: return
        val sessionId = activeSessionIdStr ?: return
        val multiplexer = activeMultiplexer ?: return
        val sessionCore = activeSessionCore ?: return
        val remoteNode = activeRemoteNodeId ?: return

        isConfirmingSas.set(true)
        scope.launch(Dispatchers.IO) {
            try {
                log("User explicitly REJECTED SAS match for session ${vSessionId.value}")
                vSessionService.rejectSas(vSessionId)

                // DEF-SEC-03: a SAS record may only be encrypted/transmitted once the transport is BOUND (same
                // phase gate as confirmSas). Before that, encrypting would consume a send sequence number out
                // of phase and could interleave with the Wi-Fi config / activation records on the shared session.
                // The local DEFAULT DENY policy below is applied in every case.
                val bindingStateAtReject = _dashboardState.value.bindingState
                if (bindingStateAtReject.contains("BOUND")) {
                    try {
                        val payload = SasControlProtocol.encodeReject(sessionId, vSessionId.value, "USER_REJECTED")
                        val ciphertext = sessionCore.encrypt(sessionId, SecureRecordType.IDENTITY_VERIFICATION, payload)
                        multiplexer.send(BleControlPlaneMultiplexer.STREAM_SAS, ciphertext)
                    } catch (e: Exception) {
                        log("Failed to transmit SAS_REJECT to remote peer: ${e.message}")
                    }
                } else {
                    log("SAS_REJECT not transmitted: transport not BOUND (state: $bindingStateAtReject). Applying local rejection only.")
                }

                localPeerSecurityCore.restrictPeer(remoteNode, "SAS_REJECTED")

                _dashboardState.value = _dashboardState.value.copy(
                    peerTrustState = "REJECTED (SAS mismatch)",
                    dataPlaneActive = false,
                    canConfirmSas = false
                )
                log("SAS Ceremony REJECTED: Peer ${remoteNode.value.take(16)}... restricted under DEFAULT DENY.")
            } catch (e: Exception) {
                log("Failed to reject SAS: ${e.message}")
            }
        }
    }

    private suspend fun initiateSasVerification(
        sessionCore: SecureSessionCore,
        sessionId: String,
        localNodeId: NodeId,
        remoteNodeId: NodeId,
        multiplexer: BleControlPlaneMultiplexer
    ) {
        localSasConfirmed.set(false)
        remoteSasConfirmed.set(false)
        activeEvidenceId = null
        isConfirmingSas.set(false)
        sasTrustCompleted.set(false)

        val canonicalNodes = if (localNodeId.value < remoteNodeId.value) {
            "${localNodeId.value}:${remoteNodeId.value}"
        } else {
            "${remoteNodeId.value}:${localNodeId.value}"
        }
        val bindingKey = sessionCore.exportKeyMaterial(
            sessionId = sessionId,
            label = "spiker-sas-v1",
            context = canonicalNodes.toByteArray(Charsets.UTF_8),
            length = 32
        )
        val bindingHash = bindingKey.joinToString("") { "%02x".format(it) }

        val vSession = vSessionService.startVerificationSession(
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            method = VerificationMethod.SAS,
            encounterId = "encounter-spiker-ble",
            secureSessionId = sessionId
        )
        peerIdentityRepository.saveVerificationSession(vSession.copy(sessionBindingHash = bindingHash))

        activeSasSessionId = vSession.verificationSessionId
        activeSasBindingHash = bindingHash

        val sas = vSessionService.getSas(vSession.verificationSessionId)
        log("[SAS Ceremony Started] Numeric Code: ${sas.numericCode} | Words: ${sas.words.joinToString(" ")}")

        val isBound = _dashboardState.value.bindingState.contains("BOUND")
        _dashboardState.value = _dashboardState.value.copy(
            peerTrustState = "PENDING_VERIFICATION (SAS: ${sas.numericCode} - ${sas.words.joinToString(" ")})",
            currentSas = sas,
            currentVerificationSessionId = vSession.verificationSessionId.value,
            canConfirmSas = isBound
        )

        scope.launch(Dispatchers.IO) {
            listenForSasControl(sessionCore, sessionId, multiplexer)
        }
    }

    private suspend fun checkAndCompleteSasTrust(remoteNodeId: NodeId, evidenceId: VerificationEvidenceId) {
        sasCompletionMutex.withLock {
            if (sasTrustCompleted.get()) {
                log("SAS trust already completed for peer ${remoteNodeId.value.take(16)}... (idempotent no-op)")
                return
            }

            if (!localSasConfirmed.get() || !remoteSasConfirmed.get()) {
                log("Waiting for mutual SAS confirmation (local=${localSasConfirmed.get()}, remote=${remoteSasConfirmed.get()})...")
                return
            }

            log("Mutual SAS Confirmation Complete! Establishing formal SPEC-010 & SPEC-009 trust...")

            // Pin remote authenticated public key durably (DEF-SEC-02 / SPEC-010 §6)
            val remoteIdentity = activeHostIdentity?.getRemoteIdentity(remoteNodeId)
            if (remoteIdentity == null) {
                log("SECURITY ERROR: Cannot pin key; authenticated remote identity not found for ${remoteNodeId.value}")
                return
            }
            try {
                peerIdentityRepository.recordTrustedKey(remoteNodeId, remoteIdentity.publicKey.bytes)
                log("Durable Key Pinning SUCCEEDED for peer ${remoteNodeId.value.take(16)}...")
            } catch (e: Exception) {
                log("CRITICAL SECURITY VIOLATION: Failed to record trusted key: ${e.message}")
                return
            }

            // Establish human-node identity binding (SPEC-010 §7)
            // Idempotent: reuse existing verified binding if present, else establish new trust binding
            val binding = try {
                val existingBinding = peerIdentityRepository.findActiveBindingByPeer(remoteNodeId)
                if (existingBinding != null && existingBinding.state == spike.peerdirectory.domain.BindingState.VERIFIED) {
                    existingBinding
                } else {
                    trustEstablishmentService.establishTrust(
                        humanIdentityId = existingBinding?.humanIdentityId ?: HumanIdentityId.generate(),
                        peerNodeId = remoteNodeId,
                        evidenceId = evidenceId
                    )
                }
            } catch (e: Exception) {
                log("SECURITY ERROR: Failed to establish trust binding: ${e.message}")
                return
            }

            // Grant data plane capability (SPEC-009 DEFAULT DENY override)
            try {
                localPeerSecurityCore.createGrant(
                    peerNodeId = remoteNodeId,
                    capabilityId = DATA_PLANE_CAPABILITY_ID,
                    effect = GrantEffect.ALLOW
                )
            } catch (e: Exception) {
                log("SECURITY ERROR: Failed to create data plane capability grant: ${e.message}")
                return
            }

            val isBound = _dashboardState.value.bindingState.contains("BOUND")
            _dashboardState.value = _dashboardState.value.copy(
                peerTrustState = "TRUSTED (${remoteNodeId.value.take(16)}...)",
                dataPlaneActive = isBound,
                canConfirmSas = false
            )
            sasTrustCompleted.set(true)
            log("Peer ${remoteNodeId.value.take(16)}... is now TRUSTED (Binding: ${binding.bindingId.value}). Key pinned & Data plane authorization granted.")
        }
    }

    private suspend fun listenForSasControl(
        sessionCore: SecureSessionCore,
        sessionId: String,
        multiplexer: BleControlPlaneMultiplexer
    ) {
        try {
            while (multiplexer.isOpen && (!localSasConfirmed.get() || !remoteSasConfirmed.get())) {
                val ciphertext = try {
                    multiplexer.receive(BleControlPlaneMultiplexer.STREAM_SAS)
                } catch (e: Exception) {
                    log("SAS listener channel receive ended: ${e.message}")
                    break
                }
                if (ciphertext.isEmpty()) continue
                val plaintext = try {
                    sessionCore.decrypt(sessionId, ciphertext, SecureRecordType.IDENTITY_VERIFICATION)
                } catch (e: Exception) {
                    log("SAS control record rejected: ${e.message}")
                    continue
                }
                val payload = SasControlProtocol.decode(plaintext)
                if (payload == null) {
                    log("Invalid or corrupt SAS control payload received")
                    continue
                }
                when (payload.type) {
                    SasControlProtocol.TYPE_CONFIRM -> {
                        log("Received SAS_CONFIRM from remote peer.")
                        if (payload.sessionBindingHash != activeSasBindingHash) {
                            log("SECURITY VIOLATION: Remote SAS binding hash mismatch! Rejecting.")
                            activeSasSessionId?.let { vSessionService.rejectSas(it) }
                            activeRemoteNodeId?.let { localPeerSecurityCore.restrictPeer(it, "SAS_HASH_MISMATCH") }
                            _dashboardState.value = _dashboardState.value.copy(
                                peerTrustState = "REJECTED (Hash mismatch)",
                                dataPlaneActive = false,
                                canConfirmSas = false
                            )
                            return
                        }
                        remoteSasConfirmed.set(true)
                        val remoteNode = activeRemoteNodeId
                        if (remoteNode != null && localSasConfirmed.get()) {
                            val evidenceId = activeEvidenceId
                            if (evidenceId != null) {
                                checkAndCompleteSasTrust(remoteNode, evidenceId)
                            } else {
                                log("SECURITY ERROR: Local SAS marked confirmed but activeEvidenceId is null.")
                            }
                        }
                    }
                    SasControlProtocol.TYPE_REJECT -> {
                        log("Remote peer REJECTED SAS verification (${payload.reason}).")
                        activeSasSessionId?.let { vSessionService.rejectSas(it) }
                        activeRemoteNodeId?.let { localPeerSecurityCore.restrictPeer(it, "REMOTE_REJECTED") }
                        _dashboardState.value = _dashboardState.value.copy(
                            peerTrustState = "REJECTED (Remote rejected)",
                            dataPlaneActive = false,
                            canConfirmSas = false
                        )
                        return
                    }
                }
            }
        } catch (e: Exception) {
            log("SAS control listener terminated unexpectedly: ${e.message}")
        }
    }

    /**
     * Closes connections and tears down radio groups.
     */
    fun teardown() {
        activeSessionJob?.cancel()
        activeSessionJob = null
        scope.launch(Dispatchers.IO) {
            sessionLifecycleMutex.withLock {
                log("=== Tearing Down Transports & Releasing Resources ===")
                stopPeerDiscovery()
                isSelectingPeer.set(false)
                discoveredPeersMap.clear()
                _discoveredPeers.value = emptyList()
                _discoveryState.value = PeerDiscoveryState.Idle

                localSasConfirmed.set(false)
                remoteSasConfirmed.set(false)
                activeEvidenceId = null
                isConfirmingSas.set(false)
                sasTrustCompleted.set(false)
                activeSasSessionId = null
                activeSasBindingHash = null
                activeRemoteNodeId = null
                activeSessionIdStr = null

                activeMultiplexer?.close()
                activeMultiplexer = null
                activeBleChannel?.close()
                activeBleChannel = null

                try {
                    activeServerChannel?.close()
                } catch (_: Exception) {}
                activeServerChannel = null

                try {
                    activeBleDriver?.stopServer(AndroidBlePlatformDriver.DEFAULT_SERVICE_UUID.toString())
                } catch (_: Exception) {}
                activeBleDriver = null

                activeSessionCore = null
                activeHostIdentity = null

                activeReceiverJob?.cancel()
                activeReceiverJob = null

                try {
                    selfTestClientSocket?.close()
                    selfTestClientSocket = null
                } catch (_: Exception) {}

                try {
                    activeConnection?.close()
                    activeConnection = null
                } catch (_: Exception) {}

                try {
                    activeKeyMaterial?.destroy()
                    activeKeyMaterial = null
                } catch (_: Exception) {}

                _dashboardState.value = SpikerDashboardState(
                    permissionsGranted = _dashboardState.value.permissionsGranted,
                    bluetoothReady = _dashboardState.value.bluetoothReady,
                    wifiDirectReady = _dashboardState.value.wifiDirectReady
                )
                isRunning.set(false)
                log("Teardown complete. All resources liberated.")
            }
        }
    }

    fun release() {
        teardown()
        scope.cancel()
    }
}
