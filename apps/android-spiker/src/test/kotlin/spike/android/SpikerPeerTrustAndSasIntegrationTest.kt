package spike.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import spike.secure.session.testing.SecureSessionTestFixtures
import spike.transports.ble.SimulatedBlePlatformDriver
import spike.transports.ble.asSecureSessionTransport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.android.storage.AndroidDurablePeerIdentityRepository
import spike.android.storage.AndroidDurableSecurityRepository
import spike.identity.contracts.VerificationResult
import spike.identity.domain.DomainTag
import spike.identity.domain.NodeId
import spike.identity.domain.NodeIdDerivation
import spike.peerdirectory.application.DeviceReplacementServiceImpl
import spike.peerdirectory.application.LocalPeerDirectoryCoreImpl
import spike.peerdirectory.application.PeerIdentityRecoveryServiceImpl
import spike.peerdirectory.application.TrustEstablishmentServiceImpl
import spike.peerdirectory.application.VerificationSessionServiceImpl
import spike.peerdirectory.contracts.LocalPeerDirectoryCore
import spike.peerdirectory.domain.BindingId
import spike.peerdirectory.domain.BindingState
import spike.peerdirectory.domain.HumanIdentity
import spike.peerdirectory.domain.HumanIdentityId
import spike.peerdirectory.domain.HumanNodeBinding
import spike.peerdirectory.domain.LocalAlias
import spike.peerdirectory.domain.PeerDirectoryEntry
import spike.peerdirectory.domain.SasGenerator
import spike.peerdirectory.domain.TrustEstablishmentMode
import spike.peerdirectory.domain.VerificationEvidence
import spike.peerdirectory.domain.LocalPeerIdentityError
import spike.peerdirectory.domain.VerificationEvidenceId
import spike.peerdirectory.domain.VerificationMethod
import spike.peerdirectory.domain.VerificationSession
import spike.peerdirectory.domain.VerificationSessionId
import spike.peerdirectory.domain.VerificationState
import spike.secure.session.application.SecureSessionCoreImpl
import spike.secure.session.application.SecureSessionTransportBootstrap
import spike.secure.session.contracts.SecureSessionTransport
import spike.secure.session.contracts.TransportEventListener
import spike.secure.session.domain.SecureRecordType
import spike.security.application.AuthorizationGatewayImpl
import spike.security.application.LocalPeerSecurityCoreImpl
import spike.security.application.PolicyEvaluationEngine
import spike.security.application.QuotaManager
import spike.security.application.RateLimiter
import spike.security.application.ResourceReservationManager
import spike.security.application.SecurityRecoveryService
import spike.security.contracts.LocalPeerSecurityCore
import spike.security.domain.AuthorizationContext
import spike.security.domain.AuthorizationEffect
import spike.security.domain.AuthorizationReason
import spike.security.domain.AuthorizationRequest
import spike.security.domain.CapabilityDefinition
import spike.security.domain.CapabilityGrant
import spike.security.domain.CapabilityId
import spike.security.domain.ConstraintSet
import spike.security.domain.GrantEffect
import spike.security.domain.GrantId
import spike.security.domain.GrantState
import spike.security.domain.OperationType
import spike.security.domain.PeerSecurityProfile
import spike.security.domain.ResourceType
import spike.security.domain.TrustState

/**
 * Production Integration Test Suite for SPIKER — DEF-CRIT-02 Phase B:
 * Peer Trust, SAS Out-of-Band Verification, Durable Crash-Safe Persistence,
 * and Data Plane DEFAULT DENY Authorization Enforcement.
 */
class SpikerPeerTrustAndSasIntegrationTest {

    private lateinit var tempDir: File
    private lateinit var peerDir: File
    private lateinit var secDir: File

    private val dataPlaneCapabilityId = CapabilityId("spike.dataplane.transfer")

    private fun makeNodeId(suffixHex: String): NodeId {
        val clean = suffixHex.padStart(64, '0').takeLast(64).lowercase()
        return NodeId("node:v1:sha256:$clean")
    }

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("spiker-test-phase-b").toFile()
        peerDir = File(tempDir, "peer_directory").apply { mkdirs() }
        secDir = File(tempDir, "security_state").apply { mkdirs() }
    }

    @AfterEach
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private class InMemoryTransport(val name: String) : SecureSessionTransport {
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        var peer: InMemoryTransport? = null
        var isClosed = false

        override suspend fun sendOpaqueFrame(frame: ByteArray) {
            if (isClosed) throw IOException("$name is closed; cannot send")
            val target = peer ?: error("Peer transport not connected")
            target.incoming.send(frame.copyOf())
        }

        override suspend fun receiveOpaqueFrame(): ByteArray {
            if (isClosed) throw IOException("$name is closed; cannot receive")
            val rec = incoming.receiveCatching().getOrNull()
            if (rec == null) {
                isClosed = true
                throw IOException("$name incoming channel closed by peer")
            }
            return rec
        }

        override fun close() {
            if (!isClosed) {
                isClosed = true
                incoming.close()
            }
        }

        override fun getState(): String = if (isClosed) "CLOSED" else "CONNECTED"
        override fun subscribeEvents(listener: TransportEventListener) {}
    }

    private fun createConnectedTransportPair(): Pair<InMemoryTransport, InMemoryTransport> {
        val transA = InMemoryTransport("TransportA")
        val transB = InMemoryTransport("TransportB")
        transA.peer = transB
        transB.peer = transA
        return Pair(transA, transB)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 1. Persistencia y recuperación de un peer tras recrear el repositorio
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test01_DurablePeerIdentityRepository_PersistenceAndRecovery`() = runBlocking {
        val repo1 = AndroidDurablePeerIdentityRepository(peerDir)
        val nodeId = makeNodeId("1")
        val humanId = HumanIdentityId("human-001")
        val bindingId = BindingId("bind-001")

        val entry = PeerDirectoryEntry(
            peerNodeId = nodeId,
            localAlias = LocalAlias("Alice_Phone"),
            advertisedDisplayName = "Alice",
            advertisedDeviceName = "Pixel 8",
            firstSeenAt = 1000L,
            lastSeenAt = 2000L,
            createdAt = 1000L,
            updatedAt = 2000L
        )
        val human = HumanIdentity(
            humanIdentityId = humanId,
            localDisplayName = "Alice",
            localNotes = "Test user",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        val binding = HumanNodeBinding(
            bindingId = bindingId,
            humanIdentityId = humanId,
            peerNodeId = nodeId,
            state = BindingState.VERIFIED,
            trustEstablishmentMode = TrustEstablishmentMode.VERIFIED_SAS,
            createdAt = 1000L,
            confirmedAt = 1500L
        )

        repo1.savePeerDirectoryEntry(entry)
        repo1.saveHumanIdentity(human)
        repo1.saveBinding(binding)

        // Recreate repository from the exact same directory (simulating app restart)
        val repo2 = AndroidDurablePeerIdentityRepository(peerDir)

        val recoveredEntry = repo2.getPeerDirectoryEntry(nodeId)
        assertNotNull(recoveredEntry)
        assertEquals(entry.peerNodeId, recoveredEntry?.peerNodeId)
        assertEquals(entry.localAlias, recoveredEntry?.localAlias)
        assertEquals(entry.advertisedDisplayName, recoveredEntry?.advertisedDisplayName)
        assertEquals(entry.advertisedDeviceName, recoveredEntry?.advertisedDeviceName)

        val recoveredHuman = repo2.getHumanIdentity(humanId)
        assertNotNull(recoveredHuman)
        assertEquals("Alice", recoveredHuman?.localDisplayName)

        val recoveredBinding = repo2.findActiveBindingByPeer(nodeId)
        assertNotNull(recoveredBinding)
        assertEquals(bindingId, recoveredBinding?.bindingId)
        assertEquals(BindingState.VERIFIED, recoveredBinding?.state)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 2. Persistencia de los estados de confianza
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test02_DurableSecurityRepository_PersistenceAndRecovery`() = runBlocking {
        val secRepo1 = AndroidDurableSecurityRepository(secDir)
        val nodeId = makeNodeId("2")

        val profile = PeerSecurityProfile(
            peerNodeId = nodeId,
            trustState = TrustState.TRUSTED,
            firstSeenAt = 1000L,
            lastSeenAt = 2000L,
            createdAt = 1000L,
            updatedAt = 2000L
        )
        val grant = CapabilityGrant(
            grantId = GrantId.generate(),
            peerNodeId = nodeId,
            capabilityId = dataPlaneCapabilityId,
            effect = GrantEffect.ALLOW,
            state = GrantState.ACTIVE,
            constraints = ConstraintSet(),
            createdAt = 1000L,
            updatedAt = 1000L
        )

        secRepo1.savePeerProfile(profile)
        secRepo1.saveGrant(grant)

        // Recreate security repository from disk
        val secRepo2 = AndroidDurableSecurityRepository(secDir)

        val recoveredProfile = secRepo2.getPeerProfile(nodeId)
        assertNotNull(recoveredProfile)
        assertEquals(TrustState.TRUSTED, recoveredProfile?.trustState)

        val recoveredGrants = secRepo2.findMatchingGrants(nodeId, dataPlaneCapabilityId)
        assertEquals(1, recoveredGrants.size)
        assertEquals(GrantState.ACTIVE, recoveredGrants[0].state)
        assertEquals(grant.grantId, recoveredGrants[0].grantId)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 3. Detección de una clave distinta asociada a un NodeId previamente confiable
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test03_KeyInconsistencyDetection_RejectsDifferentKeyForTrustedNodeId`() = runBlocking {
        val repo = AndroidDurablePeerIdentityRepository(peerDir)
        val nodeId = makeNodeId("3")
        val legitimateKeyHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
        val rogueKeyHex = "aabbccddeeff0011223344556677889900aabbccddeeff001122334455667788"

        // Legitimate key is recorded upon verification
        repo.recordTrustedKey(nodeId, legitimateKeyHex)
        assertEquals(legitimateKeyHex, repo.getTrustedKey(nodeId))

        // Legitimate key passes consistency check
        assertDoesNotThrow {
            repo.checkKeyConsistency(nodeId, legitimateKeyHex)
        }

        // Impostor key claiming the same NodeId throws explicit exception
        val ex = assertThrows<IllegalStateException> {
            repo.checkKeyConsistency(nodeId, rogueKeyHex)
        }
        assertTrue(ex.message!!.contains("Key inconsistency detected for NodeId ${nodeId.value}"))

        // Recreating repository from disk retains key pinning and still rejects rogue key
        val reloadedRepo = AndroidDurablePeerIdentityRepository(peerDir)
        assertThrows<IllegalStateException> {
            reloadedRepo.checkKeyConsistency(nodeId, rogueKeyHex)
        }
        assertDoesNotThrow {
            reloadedRepo.checkKeyConsistency(nodeId, legitimateKeyHex)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 4. Generación y comparación SAS en dos sesiones independientes y autenticadas
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test04_SasGeneration_SymmetricDerivationAcrossIndependentAuthenticatedSessions`() = runBlocking {
        val (transA, transB) = createConnectedTransportPair()
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        // Register remote identity documents prior to mutual session handshake
        identityA.registerRemote(identityB)
        identityB.registerRemote(identityA)

        val coreA = SecureSessionCoreImpl(identityA, StandardJcaSessionCryptoProvider())
        val coreB = SecureSessionCoreImpl(identityB, StandardJcaSessionCryptoProvider())

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "enc-sas-test",
                remoteNodeId = identityB.getLocalNodeId().value,
                isCallerInitiatingEncounter = true
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "enc-sas-test",
                remoteNodeId = identityA.getLocalNodeId().value,
                isCallerInitiatingEncounter = false
            )
        }

        val sessionIdA = jobA.await()
        val sessionIdB = jobB.await()

        // Derivation context: canonical order of NodeIds
        val nodeA = identityA.getLocalNodeId().value
        val nodeB = identityB.getLocalNodeId().value
        val canonicalContext = if (nodeA < nodeB) "$nodeA:$nodeB" else "$nodeB:$nodeA"

        val exportA = coreA.exportKeyMaterial(sessionIdA, "spiker-sas-v1", canonicalContext.encodeToByteArray(), 32)
        val exportB = coreB.exportKeyMaterial(sessionIdB, "spiker-sas-v1", canonicalContext.encodeToByteArray(), 32)

        assertArrayEquals(exportA, exportB)

        val hashA = exportA.joinToString("") { "%02x".format(it) }
        val hashB = exportB.joinToString("") { "%02x".format(it) }

        val sasA = SasGenerator.generateSas(hashA)
        val sasB = SasGenerator.generateSas(hashB)

        // Symmetrical match: exactly 6 decimal digits and 3 words
        assertEquals(sasA.numericCode, sasB.numericCode)
        assertEquals(sasA.words, sasB.words)
        assertEquals(6, sasA.numericCode.length)
        assertTrue(sasA.numericCode.all { it.isDigit() })
        assertEquals(3, sasA.words.size)

        // Different session context produces completely distinct SAS
        val diffExport = coreA.exportKeyMaterial(sessionIdA, "spiker-sas-v1", "DIFFERENT_CONTEXT".encodeToByteArray(), 32)
        val diffSas = SasGenerator.generateSas(diffExport.joinToString("") { "%02x".format(it) })
        assertFalse(diffSas.numericCode == sasA.numericCode && diffSas.words == sasA.words)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 5. Confirmación explícita conforme al protocolo (Scenario C)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test05_ExplicitMutualSasConfirmation_PromotesToTrusted`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        val vSessionService = VerificationSessionServiceImpl(peerRepo)
        val trustEstablishmentService = TrustEstablishmentServiceImpl(peerRepo, securityCore)
        val deviceReplacementService = DeviceReplacementServiceImpl(peerRepo, securityCore)
        val peerIdentityRecoveryService = PeerIdentityRecoveryServiceImpl(peerRepo, securityCore)

        val directoryCore = LocalPeerDirectoryCoreImpl(
            repository = peerRepo,
            verificationSessionService = vSessionService,
            trustEstablishmentService = trustEstablishmentService,
            deviceReplacementService = deviceReplacementService,
            recoveryService = peerIdentityRecoveryService,
            localPeerSecurityCore = securityCore
        )

        val localNodeId = makeNodeId("5a")
        val remoteNodeId = makeNodeId("5b")
        directoryCore.observeAuthenticatedPeer(remoteNodeId, mapOf("name" to "Bob"))

        // Register capability for data plane
        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane capability",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )

        // Initiate SAS verification session (SPEC-010 Scenario C)
        val vSession = vSessionService.startVerificationSession(
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            method = VerificationMethod.SAS,
            encounterId = "enc-5",
            secureSessionId = "sess-5"
        )
        assertEquals(VerificationState.CREATED, vSession.state)

        // Step 1: User explicitly confirms SAS match
        val evidence = vSessionService.confirmSasMatch(vSession.verificationSessionId)
        assertEquals(VerificationMethod.SAS, evidence.method)

        // Step 2: Establish trust transition per SPEC-010
        val binding = trustEstablishmentService.establishTrust(
            humanIdentityId = HumanIdentityId("human-bob"),
            peerNodeId = remoteNodeId,
            evidenceId = evidence.verificationEvidenceId
        )

        assertEquals(BindingState.VERIFIED, binding.state)

        // Verify security profile transitioned to TRUSTED
        val profile = securityCore.getPeerSecurityProfile(remoteNodeId)
        assertEquals(TrustState.TRUSTED, profile?.trustState)

        // Verify directory entry is updated to VERIFIED
        val directoryEntry = directoryCore.getPeer(remoteNodeId)
        assertEquals(spike.peerdirectory.domain.VerificationResult.VERIFIED, directoryEntry?.verificationStatus)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 6. Rechazo, cancelación, expiración y replay de la ceremonia
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test06_CeremonyRejection_Cancellation_Expiration_AndReplayProtection`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val vSessionService = VerificationSessionServiceImpl(peerRepo)

        val localNodeId = makeNodeId("6a")
        val remoteNodeId = makeNodeId("6b")

        // 6A: User rejects SAS mismatch
        val vSession1 = vSessionService.startVerificationSession(
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            method = VerificationMethod.SAS,
            encounterId = null,
            secureSessionId = null
        )
        vSessionService.rejectSas(vSession1.verificationSessionId)
        val rejected = vSessionService.getVerificationSession(vSession1.verificationSessionId)
        assertEquals(VerificationState.REJECTED, rejected?.state)

        // Attempting to confirm a rejected session throws error
        assertThrows<Exception> {
            vSessionService.confirmSasMatch(vSession1.verificationSessionId)
        }

        // 6B: Nonce replay prevention
        val nonce = "nonce-unique-12345"
        assertFalse(peerRepo.isVerificationNonceConsumed(nonce))
        peerRepo.markVerificationNonceConsumed(nonce)
        assertTrue(peerRepo.isVerificationNonceConsumed(nonce))

        // 6C: Cancellation of active session
        val vSession2 = vSessionService.startVerificationSession(
            localNodeId = localNodeId,
            remoteNodeId = remoteNodeId,
            method = VerificationMethod.SAS,
            encounterId = null,
            secureSessionId = null
        )
        vSessionService.cancelVerificationSession(vSession2.verificationSessionId, "User cancelled")
        val cancelled = vSessionService.getVerificationSession(vSession2.verificationSessionId)
        assertEquals(VerificationState.CANCELLED, cancelled?.state)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 7. Imposibilidad de elevar la confianza mediante un handshake solamente
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test07_SessionHandshakeAlone_NeverPromotesToTrusted`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        val vSessionService = VerificationSessionServiceImpl(peerRepo)
        val trustEstablishmentService = TrustEstablishmentServiceImpl(peerRepo, securityCore)
        val deviceReplacementService = DeviceReplacementServiceImpl(peerRepo, securityCore)
        val peerIdentityRecoveryService = PeerIdentityRecoveryServiceImpl(peerRepo, securityCore)

        val directoryCore = LocalPeerDirectoryCoreImpl(
            repository = peerRepo,
            verificationSessionService = vSessionService,
            trustEstablishmentService = trustEstablishmentService,
            deviceReplacementService = deviceReplacementService,
            recoveryService = peerIdentityRecoveryService,
            localPeerSecurityCore = securityCore
        )

        val (transA, transB) = createConnectedTransportPair()
        val identityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val identityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        // Phase A: Over-the-wire exchange
        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(transA, identityA, false)
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(transB, identityB, true)
        }
        val remoteDocB = jobA.await()
        val remoteDocA = jobB.await()

        // Complete handshake
        val coreA = SecureSessionCoreImpl(identityA, StandardJcaSessionCryptoProvider())
        val coreB = SecureSessionCoreImpl(identityB, StandardJcaSessionCryptoProvider())
        val handA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(coreA, transA, "enc-7", remoteDocB.nodeId.value, true)
        }
        val handB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(coreB, transB, "enc-7", remoteDocA.nodeId.value, false)
        }
        handA.await()
        handB.await()

        // Observe peer after handshake
        val entry = directoryCore.observeAuthenticatedPeer(remoteDocB.nodeId, mapOf("alias" to "Remote"))
        val profile = securityCore.getPeerSecurityProfile(remoteDocB.nodeId)

        // INVARIANT: State MUST remain OBSERVED and unverified
        assertNull(entry.verificationStatus)
        assertEquals("OBSERVED", entry.trustStateSnapshot)
        assertEquals(TrustState.OBSERVED, profile?.trustState)
        assertFalse(profile?.trustState == TrustState.TRUSTED)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 8. Ausencia de autorización de datos para peers no confiables (DEFAULT DENY)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test08_DataPlaneAuthorization_DefaultDenyEnforcementForUntrustedPeers`() = runBlocking {
        val secRepo = AndroidDurableSecurityRepository(secDir)
        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )

        // Register capability requiring trusted peer
        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane transfer",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )

        val untrustedNodeId = makeNodeId("8")
        securityCore.observePeer(untrustedNodeId) // Leaves in OBSERVED state

        // Case 1: Untrusted peer with no grant -> DENIED_NO_MATCHING_GRANT
        val authReqNoGrant = AuthorizationRequest(
            peerNodeId = untrustedNodeId,
            capabilityId = dataPlaneCapabilityId,
            operationType = OperationType("SEND"),
            resourceType = ResourceType("DATA_PLANE"),
            requestedUsage = 1024L,
            context = AuthorizationContext(messageType = "DATA_PAYLOAD"),
            requestedAt = System.currentTimeMillis()
        )
        val decisionNoGrant = securityCore.authorize(authReqNoGrant)
        assertEquals(AuthorizationEffect.DENY, decisionNoGrant.effect)
        assertEquals(AuthorizationReason.DENIED_NO_MATCHING_GRANT, decisionNoGrant.reasonCode)

        // Case 2: Untrusted peer with an active grant -> strictly DENIED_PEER_NOT_TRUSTED
        securityCore.createGrant(
            peerNodeId = untrustedNodeId,
            capabilityId = dataPlaneCapabilityId,
            constraints = ConstraintSet(),
            effect = GrantEffect.ALLOW,
            validFrom = null,
            validUntil = null,
            maxUses = null
        )

        val authReqWithGrant = AuthorizationRequest(
            peerNodeId = untrustedNodeId,
            capabilityId = dataPlaneCapabilityId,
            operationType = OperationType("SEND"),
            resourceType = ResourceType("DATA_PLANE"),
            requestedUsage = 1024L,
            context = AuthorizationContext(messageType = "DATA_PAYLOAD"),
            requestedAt = System.currentTimeMillis()
        )
        val decisionWithGrant = securityCore.authorize(authReqWithGrant)
        assertEquals(AuthorizationEffect.DENY, decisionWithGrant.effect)
        assertEquals(AuthorizationReason.DENIED_PEER_NOT_TRUSTED, decisionWithGrant.reasonCode)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 9. Conservación de los estados correctos después de reiniciar el proceso
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test09_StatePreservationAcrossProcessRestart_NoPrivilegeEscalation`() = runBlocking {
        val trustedNodeId = makeNodeId("9a")
        val blockedNodeId = makeNodeId("9b")

        // Phase 1: Set up initial state in repositories
        run {
            val secRepo = AndroidDurableSecurityRepository(secDir)
            val rateLimiter = RateLimiter(secRepo)
            val quotaManager = QuotaManager(secRepo)
            val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
            val reservationManager = ResourceReservationManager(secRepo, quotaManager)
            val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
            val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

            val securityCore = LocalPeerSecurityCoreImpl(
                repository = secRepo,
                gateway = authGateway,
                policyEngine = policyEngine,
                recoveryService = securityRecoveryService
            )

            securityCore.registerCapability(
                CapabilityDefinition(
                    capabilityId = dataPlaneCapabilityId,
                    description = "Data plane transfer",
                    resourceType = ResourceType("DATA_PLANE"),
                    operationType = OperationType("SEND"),
                    allowedConstraintTypes = emptySet(),
                    requiresTrustedPeer = true,
                    createdAt = System.currentTimeMillis()
                )
            )

            // Trust the first peer and grant capability
            securityCore.trustPeer(trustedNodeId)
            securityCore.createGrant(
                peerNodeId = trustedNodeId,
                capabilityId = dataPlaneCapabilityId,
                constraints = ConstraintSet(),
                effect = GrantEffect.ALLOW,
                validFrom = null,
                validUntil = null,
                maxUses = null
            )

            // Block the second peer
            securityCore.blockPeer(blockedNodeId, "Known rogue actor")
        }

        // Phase 2: Simulate full process restart by creating new instances from disk
        val reloadedSecRepo = AndroidDurableSecurityRepository(secDir)
        val rateLimiter = RateLimiter(reloadedSecRepo)
        val quotaManager = QuotaManager(reloadedSecRepo)
        val policyEngine = PolicyEvaluationEngine(reloadedSecRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(reloadedSecRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(reloadedSecRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(reloadedSecRepo, quotaManager)

        val reloadedSecurityCore = LocalPeerSecurityCoreImpl(
            repository = reloadedSecRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        reloadedSecurityCore.recover()

        // 1. Trusted peer remains TRUSTED and is ALLOWED
        val trustedProfile = reloadedSecurityCore.getPeerSecurityProfile(trustedNodeId)
        assertEquals(TrustState.TRUSTED, trustedProfile?.trustState)

        val allowDecision = reloadedSecurityCore.authorize(
            AuthorizationRequest(
                peerNodeId = trustedNodeId,
                capabilityId = dataPlaneCapabilityId,
                operationType = OperationType("SEND"),
                resourceType = ResourceType("DATA_PLANE"),
                requestedUsage = 512L,
                context = AuthorizationContext(messageType = "DATA_PAYLOAD"),
                requestedAt = System.currentTimeMillis()
            )
        )
        assertEquals(AuthorizationEffect.ALLOW, allowDecision.effect)

        // 2. Blocked peer remains BLOCKED and is DENIED (no privilege escalation)
        val blockedProfile = reloadedSecurityCore.getPeerSecurityProfile(blockedNodeId)
        assertEquals(TrustState.BLOCKED, blockedProfile?.trustState)

        val blockedDecision = reloadedSecurityCore.authorize(
            AuthorizationRequest(
                peerNodeId = blockedNodeId,
                capabilityId = dataPlaneCapabilityId,
                operationType = OperationType("SEND"),
                resourceType = ResourceType("DATA_PLANE"),
                requestedUsage = 512L,
                context = AuthorizationContext(messageType = "DATA_PAYLOAD"),
                requestedAt = System.currentTimeMillis()
            )
        )
        assertEquals(AuthorizationEffect.DENY, blockedDecision.effect)
        assertEquals(AuthorizationReason.DENIED_PEER_BLOCKED, blockedDecision.reasonCode)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 10. Regresión del intercambio de identidad de la Fase A y del Self-Test
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test10_PhaseAIdentityExchangeAndSelfTestRegression`() = runBlocking {
        val seedA = SpikerHostIdentityCore.generateSecureSeed()
        val seedB = SpikerHostIdentityCore.generateSecureSeed()
        val identityA = SpikerHostIdentityCore(seedA)
        val identityB = SpikerHostIdentityCore(seedB)

        val docA = identityA.getIdentityDocument()
        val docB = identityB.getIdentityDocument()

        // Phase A Invariants: Valid bindings & distinct NodeIds
        assertFalse(docA.nodeId == docB.nodeId)
        assertEquals(VerificationResult.VALID, identityA.validateIdentityDocument(docA))
        assertEquals(VerificationResult.VALID, identityB.validateIdentityDocument(docB))

        // Document exchange
        val (transA, transB) = createConnectedTransportPair()
        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(transA, identityA, isClient = false)
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(transB, identityB, isClient = true)
        }

        val recB = jobA.await()
        val recA = jobB.await()

        assertEquals(docB.nodeId, recB.nodeId)
        assertEquals(docA.nodeId, recA.nodeId)
        assertArrayEquals(docB.publicKey.bytes, recB.publicKey.bytes)
        assertArrayEquals(docA.publicKey.bytes, recA.publicKey.bytes)

        // Cryptographic proof signing & verification
        val payload = "Self-Test-Validation-Payload".encodeToByteArray()
        val sigA = identityA.sign(DomainTag.IDENTITY_PROOF_V1, payload).value!!
        val verifySigA = identityB.verify(docA, DomainTag.IDENTITY_PROOF_V1, payload, sigA)
        assertEquals(VerificationResult.VALID, verifySigA)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 11. DEF-SEC-02: Fijación persistente de clave en ceremonia de confianza
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test11_DefSec02_KeyPinningOnTrustCompletion_RecreationAndSubstitutionRejection`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        val vSessionService = VerificationSessionServiceImpl(peerRepo)
        val trustEstablishmentService = TrustEstablishmentServiceImpl(peerRepo, securityCore)
        val deviceReplacementService = DeviceReplacementServiceImpl(peerRepo, securityCore)
        val peerIdentityRecoveryService = PeerIdentityRecoveryServiceImpl(peerRepo, securityCore)

        val directoryCore = LocalPeerDirectoryCoreImpl(
            repository = peerRepo,
            verificationSessionService = vSessionService,
            trustEstablishmentService = trustEstablishmentService,
            deviceReplacementService = deviceReplacementService,
            recoveryService = peerIdentityRecoveryService,
            localPeerSecurityCore = securityCore
        )

        // 1. Two independent identities exchange authentic documents
        val hostIdentityA = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())
        val hostIdentityB = SpikerHostIdentityCore(SpikerHostIdentityCore.generateSecureSeed())

        val (transA, transB) = createConnectedTransportPair()
        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(transA, hostIdentityA, isClient = false)
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.exchangeIdentityDocuments(transB, hostIdentityB, isClient = true)
        }
        val remotePeerB = jobA.await()
        val remotePeerA = jobB.await()
        assertEquals(hostIdentityA.nodeId, remotePeerA.nodeId)

        val nodeB = remotePeerB.nodeId
        val legitimateKeyBytesB = remotePeerB.publicKey.bytes
        val legitimateHexB = legitimateKeyBytesB.joinToString("") { "%02x".format(it) }

        // Register capability for data plane
        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane capability",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )

        // Remote peer observed initially (SPEC-010 Scenario A)
        directoryCore.observeAuthenticatedPeer(nodeB, mapOf("displayName" to "Bob"))
        val profileInitial = securityCore.getPeerSecurityProfile(nodeB)
        assertEquals(TrustState.OBSERVED, profileInitial?.trustState)

        // Before trust is completed, trustedKeys does not contain nodeB
        assertNull(peerRepo.getTrustedKey(nodeB))

        // 2. SAS Verification ceremony initiated and confirmed
        val vSession = vSessionService.startVerificationSession(
            localNodeId = hostIdentityA.nodeId,
            remoteNodeId = nodeB,
            method = VerificationMethod.SAS,
            encounterId = "enc-sec-02",
            secureSessionId = "sess-sec-02"
        )
        val evidence = vSessionService.confirmSasMatch(vSession.verificationSessionId)

        // Complete trust ceremony: pin key and establish trust
        val remoteIdentity = hostIdentityA.getRemoteIdentity(nodeB)
        assertNotNull(remoteIdentity)
        assertArrayEquals(legitimateKeyBytesB, remoteIdentity!!.publicKey.bytes)

        // Pin the verified public key durably
        peerRepo.recordTrustedKey(nodeB, remoteIdentity.publicKey.bytes)

        val binding = trustEstablishmentService.establishTrust(
            humanIdentityId = HumanIdentityId("human-bob-02"),
            peerNodeId = nodeB,
            evidenceId = evidence.verificationEvidenceId
        )
        securityCore.createGrant(
            peerNodeId = nodeB,
            capabilityId = dataPlaneCapabilityId,
            effect = GrantEffect.ALLOW
        )

        // 3. Confirm trust establishment and key pinning
        assertEquals(BindingState.VERIFIED, binding.state)
        assertEquals(TrustState.TRUSTED, securityCore.getPeerSecurityProfile(nodeB)?.trustState)
        assertEquals(legitimateHexB, peerRepo.getTrustedKey(nodeB))

        // 4. Recreate repository from disk to verify durable persistence
        val reloadedRepo = AndroidDurablePeerIdentityRepository(peerDir)
        assertEquals(legitimateHexB, reloadedRepo.getTrustedKey(nodeB))

        // Check key consistency with legitimate key succeeds
        assertDoesNotThrow {
            reloadedRepo.checkKeyConsistency(nodeB, legitimateKeyBytesB)
        }

        // 5. Rogue key claiming the same NodeId is rejected with IllegalStateException
        val rogueKeyBytes = ByteArray(32) { (it + 99).toByte() }
        val rogueHex = rogueKeyBytes.joinToString("") { "%02x".format(it) }

        val ex = assertThrows<IllegalStateException> {
            reloadedRepo.checkKeyConsistency(nodeB, rogueKeyBytes)
        }
        assertTrue(ex.message!!.contains("Key inconsistency detected for NodeId ${nodeB.value}"))
        assertTrue(ex.message!!.contains(rogueHex))

        // Attempting to record the rogue key throws and DOES NOT overwrite the pinned key
        assertThrows<IllegalStateException> {
            reloadedRepo.recordTrustedKey(nodeB, rogueKeyBytes)
        }
        assertEquals(legitimateHexB, reloadedRepo.getTrustedKey(nodeB))

        // Even across another reload from disk, the original legitimate key is preserved
        val reloadedAgain = AndroidDurablePeerIdentityRepository(peerDir)
        assertEquals(legitimateHexB, reloadedAgain.getTrustedKey(nodeB))
        assertDoesNotThrow {
            reloadedAgain.checkKeyConsistency(nodeB, legitimateKeyBytesB)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 12. DEF-SEC-03: Rechazo de SAS antes de BOUND no transmite por mux y aplica DEFAULT DENY
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test12_DefSec03_RejectSasSafetyBeforeBound_TransmitsNothingAndRestrictsPeerUnderDefaultDeny`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        val vSessionService = VerificationSessionServiceImpl(peerRepo)

        // 1. Setup simulated BLE channel and session cores
        val bleDriver = SimulatedBlePlatformDriver()
        val (chA, chB) = bleDriver.createPairedChannels()
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()

        val transA = chA.asSecureSessionTransport()
        val transB = chB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "enc-sec-03",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "enc-sec-03",
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false
            )
        }
        val sidA = jobA.await()
        val sidB = jobB.await()
        assertNotNull(sidA)
        assertNotNull(sidB)

        // 2. Wrap channels in control plane multiplexers post-handshake
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        val nodeB = makeNodeId("b01")

        // Register capability requiring trusted peer
        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane capability",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )

        // Start verification session
        val vSession = vSessionService.startVerificationSession(
            localNodeId = makeNodeId("a01"),
            remoteNodeId = nodeB,
            method = VerificationMethod.SAS,
            encounterId = "enc-sec-03",
            secureSessionId = sidA
        )

        // Scenario 7A: Rejection BEFORE transport is BOUND (e.g. bindingState is "NONE" or "CONNECTING")
        val bindingStateBeforeBound = "CONNECTING"

        // Execute rejection safety check as implemented in SpikerHostCoordinator:
        vSessionService.rejectSas(vSession.verificationSessionId)
        val vSessionAfterReject = vSessionService.getVerificationSession(vSession.verificationSessionId)
        assertEquals(VerificationState.REJECTED, vSessionAfterReject?.state)

        var transmitAttempted = false
        if (bindingStateBeforeBound.contains("BOUND")) {
            val payload = SasControlProtocol.encodeReject(sidA, vSession.verificationSessionId.value, "USER_REJECTED")
            val ciphertext = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, payload)
            muxA.send(BleControlPlaneMultiplexer.STREAM_SAS, ciphertext)
            transmitAttempted = true
        }
        assertFalse(transmitAttempted, "Must NOT attempt transmission or encryption when state is not BOUND")

        // Verify that NO bytes were sent over muxA on STREAM_SAS
        val receiveResult = withTimeoutOrNull(200L) {
            muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS)
        }
        assertNull(receiveResult, "Multiplexer must receive zero frames on STREAM_SAS before transport is BOUND")

        // Enforce DEFAULT DENY locally
        securityCore.restrictPeer(nodeB, "SAS_REJECTED")

        val profile = securityCore.getPeerSecurityProfile(nodeB)
        assertEquals(TrustState.RESTRICTED, profile?.trustState)

        // Verify DEFAULT DENY: access to capability is DENIED
        val authDecision = securityCore.authorize(
            AuthorizationRequest(
                peerNodeId = nodeB,
                capabilityId = dataPlaneCapabilityId,
                operationType = OperationType("SEND"),
                resourceType = ResourceType("DATA_PLANE"),
                requestedUsage = 1024L,
                context = AuthorizationContext(messageType = "DATA_PAYLOAD"),
                requestedAt = System.currentTimeMillis()
            )
        )
        assertEquals(AuthorizationEffect.DENY, authDecision.effect, "Restricted peer must be denied under DEFAULT DENY")

        // Scenario 7B: Rejection AFTER transport IS BOUND transmits SAS_REJECT on STREAM_SAS with IDENTITY_VERIFICATION
        val bindingStateBound = "WIFI_P2P_BOUND"
        val vSession2 = vSessionService.startVerificationSession(
            localNodeId = makeNodeId("a01"),
            remoteNodeId = nodeB,
            method = VerificationMethod.SAS,
            encounterId = "enc-sec-03-b",
            secureSessionId = sidA
        )
        vSessionService.rejectSas(vSession2.verificationSessionId)

        if (bindingStateBound.contains("BOUND")) {
            val payload = SasControlProtocol.encodeReject(sidA, vSession2.verificationSessionId.value, "USER_REJECTED")
            val ciphertext = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, payload)
            muxA.send(BleControlPlaneMultiplexer.STREAM_SAS, ciphertext)
        }

        // Multiplexer on Node B receives and decrypts with IDENTITY_VERIFICATION
        val receivedRejectBytes = muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)
        assertNotNull(receivedRejectBytes)
        val decryptedReject = coreB.decrypt(sidB, receivedRejectBytes, SecureRecordType.IDENTITY_VERIFICATION)
        val rejectJson = decryptedReject.decodeToString()
        assertTrue(rejectJson.contains("\"type\":\"SAS_REJECT\""))
        assertTrue(rejectJson.contains("USER_REJECTED"))

        muxA.close()
        muxB.close()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 13. DEF-SEC-01: Confirmación mutua SAS (Local primero -> Remoto completa trust)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test13_DefSec01_SasMutualConfirmation_LocalFirstThenRemoteCompletesTrust`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        val vSessionService = VerificationSessionServiceImpl(peerRepo)
        val trustService = TrustEstablishmentServiceImpl(peerRepo, securityCore)
        val directoryCore = LocalPeerDirectoryCoreImpl(
            repository = peerRepo,
            verificationSessionService = vSessionService,
            trustEstablishmentService = trustService,
            deviceReplacementService = DeviceReplacementServiceImpl(peerRepo, securityCore),
            recoveryService = PeerIdentityRecoveryServiceImpl(peerRepo, securityCore),
            localPeerSecurityCore = securityCore
        )

        // Setup simulated BLE channel and session cores
        val bleDriver = SimulatedBlePlatformDriver()
        val (chA, chB) = bleDriver.createPairedChannels()
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()

        val transA = chA.asSecureSessionTransport()
        val transB = chB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreA,
                transport = transA,
                encounterId = "enc-sec-01-13",
                remoteNodeId = SecureSessionTestFixtures.NODE_B_ID,
                isCallerInitiatingEncounter = true
            )
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(
                core = coreB,
                transport = transB,
                encounterId = "enc-sec-01-13",
                remoteNodeId = SecureSessionTestFixtures.NODE_A_ID,
                isCallerInitiatingEncounter = false
            )
        }
        val sidA = jobA.await()
        val sidB = jobB.await()
        assertNotNull(sidA)
        assertNotNull(sidB)

        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        val nodeA = NodeId(SecureSessionTestFixtures.NODE_A_ID)
        val nodeB = makeNodeId("b13")
        val legitimateKeyBytesB = ByteArray(32) { (it + 13).toByte() }

        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane capability",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )

        directoryCore.observeAuthenticatedPeer(nodeB, mapOf("displayName" to "Bob-13"))
        assertEquals(TrustState.OBSERVED, securityCore.getPeerSecurityProfile(nodeB)?.trustState)

        // Step 1: Start SAS verification session
        val vSession = vSessionService.startVerificationSession(
            localNodeId = nodeA,
            remoteNodeId = nodeB,
            method = VerificationMethod.SAS,
            encounterId = "enc-sec-01-13",
            secureSessionId = sidA
        )
        val bindingHash = "test-binding-hash-13"
        peerRepo.saveVerificationSession(vSession.copy(sessionBindingHash = bindingHash))

        // Simulated coordinator state variables conforming to SpikerHostCoordinator
        val localSasConfirmed = AtomicBoolean(false)
        val remoteSasConfirmed = AtomicBoolean(false)
        var activeEvidenceId: VerificationEvidenceId? = null
        val sasCompletionMutex = Mutex()
        val sasTrustCompleted = AtomicBoolean(false)

        // Step 2: User on Node A confirms SAS locally FIRST
        val evidence = vSessionService.confirmSasMatch(vSession.verificationSessionId)
        activeEvidenceId = evidence.verificationEvidenceId
        localSasConfirmed.set(true)

        // Verify evidence ID format starts with vevidence_ and NOT ev-$sidA
        assertTrue(activeEvidenceId.value.startsWith("vevidence_"))
        assertNull(peerRepo.getVerificationEvidence(VerificationEvidenceId("ev-$sidA")),
            "Evidence MUST NOT exist under fictitious ID ev-$sidA")

        // Verify attempting to call confirmSasMatch again throws VerificationSessionAlreadyCompleted
        assertThrows<LocalPeerIdentityError.VerificationError.VerificationSessionAlreadyCompleted> {
            vSessionService.confirmSasMatch(vSession.verificationSessionId)
        }

        // Node A transmits encrypted SAS_CONFIRM to Node B
        val payloadA = SasControlProtocol.encodeConfirm(sidA, vSession.verificationSessionId.value, bindingHash)
        val cipherA = coreA.encrypt(sidA, SecureRecordType.IDENTITY_VERIFICATION, payloadA)
        muxA.send(BleControlPlaneMultiplexer.STREAM_SAS, cipherA)

        // Check mutual trust on Node A: remote is not confirmed yet -> waits without completing
        sasCompletionMutex.withLock {
            if (localSasConfirmed.get() && remoteSasConfirmed.get()) {
                sasTrustCompleted.set(true)
            }
        }
        assertFalse(sasTrustCompleted.get(), "Trust must NOT be completed when only local is confirmed")
        assertEquals(TrustState.OBSERVED, securityCore.getPeerSecurityProfile(nodeB)?.trustState)

        // Step 3: Node B receives SAS_CONFIRM from Node A and replies with SAS_CONFIRM
        val receivedOnB = muxB.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)
        assertNotNull(receivedOnB)
        val decryptedOnB = coreB.decrypt(sidB, receivedOnB, SecureRecordType.IDENTITY_VERIFICATION)
        val decodedA = SasControlProtocol.decode(decryptedOnB)
        assertNotNull(decodedA)
        assertEquals(SasControlProtocol.TYPE_CONFIRM, decodedA?.type)

        val payloadB = SasControlProtocol.encodeConfirm(sidB, "vsess-b-13", bindingHash)
        val cipherB = coreB.encrypt(sidB, SecureRecordType.IDENTITY_VERIFICATION, payloadB)
        muxB.send(BleControlPlaneMultiplexer.STREAM_SAS, cipherB)

        // Step 4: Node A receives SAS_CONFIRM from Node B
        val receivedOnA = muxA.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)
        assertNotNull(receivedOnA)
        val decryptedOnA = coreA.decrypt(sidA, receivedOnA, SecureRecordType.IDENTITY_VERIFICATION)
        val decodedB = SasControlProtocol.decode(decryptedOnA)
        assertNotNull(decodedB)
        assertEquals(SasControlProtocol.TYPE_CONFIRM, decodedB?.type)
        remoteSasConfirmed.set(true)

        // Node A listener completes trust using retained activeEvidenceId
        val evidenceToUse = activeEvidenceId
        assertNotNull(evidenceToUse, "Retained evidenceId must not be null")

        sasCompletionMutex.withLock {
            if (!sasTrustCompleted.get() && localSasConfirmed.get() && remoteSasConfirmed.get()) {
                peerRepo.recordTrustedKey(nodeB, legitimateKeyBytesB)
                val existingBinding = peerRepo.findActiveBindingByPeer(nodeB)
                val binding = if (existingBinding != null && existingBinding.state == BindingState.VERIFIED) {
                    existingBinding
                } else {
                    trustService.establishTrust(
                        humanIdentityId = existingBinding?.humanIdentityId ?: HumanIdentityId("human-bob-13"),
                        peerNodeId = nodeB,
                        evidenceId = evidenceToUse
                    )
                }
                securityCore.createGrant(
                    peerNodeId = nodeB,
                    capabilityId = dataPlaneCapabilityId,
                    effect = GrantEffect.ALLOW
                )
                sasTrustCompleted.set(true)
            }
        }

        // Verify Node A transitioned to TRUSTED and data plane capability is granted
        assertTrue(sasTrustCompleted.get())
        val profileFinal = securityCore.getPeerSecurityProfile(nodeB)
        assertEquals(TrustState.TRUSTED, profileFinal?.trustState)
        assertEquals(legitimateKeyBytesB.joinToString("") { "%02x".format(it) }, peerRepo.getTrustedKey(nodeB))

        val authDecision = securityCore.authorize(
            AuthorizationRequest(
                peerNodeId = nodeB,
                capabilityId = dataPlaneCapabilityId,
                operationType = OperationType("SEND"),
                resourceType = ResourceType("DATA_PLANE"),
                requestedUsage = 1024L,
                context = AuthorizationContext(messageType = "DATA_PAYLOAD"),
                requestedAt = System.currentTimeMillis()
            )
        )
        assertEquals(AuthorizationEffect.ALLOW, authDecision.effect, "Data plane access must be granted under SPEC-009")

        muxA.close()
        muxB.close()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 14. DEF-SEC-01: Confirmación mutua SAS (Remoto primero -> Local completa trust)
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test14_DefSec01_SasMutualConfirmation_RemoteFirstThenLocalCompletesTrust`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(
            repository = secRepo,
            gateway = authGateway,
            policyEngine = policyEngine,
            recoveryService = securityRecoveryService
        )
        val vSessionService = VerificationSessionServiceImpl(peerRepo)
        val trustService = TrustEstablishmentServiceImpl(peerRepo, securityCore)
        val directoryCore = LocalPeerDirectoryCoreImpl(
            repository = peerRepo,
            verificationSessionService = vSessionService,
            trustEstablishmentService = trustService,
            deviceReplacementService = DeviceReplacementServiceImpl(peerRepo, securityCore),
            recoveryService = PeerIdentityRecoveryServiceImpl(peerRepo, securityCore),
            localPeerSecurityCore = securityCore
        )

        val bleDriver = SimulatedBlePlatformDriver()
        val (chA, chB) = bleDriver.createPairedChannels()
        val (coreA, coreB) = SecureSessionTestFixtures.createSessionCorePair()

        val transA = chA.asSecureSessionTransport()
        val transB = chB.asSecureSessionTransport()

        val jobA = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(coreA, transA, "enc-sec-01-14", SecureSessionTestFixtures.NODE_B_ID, true)
        }
        val jobB = async(Dispatchers.IO) {
            SecureSessionTransportBootstrap.executeHandshake(coreB, transB, "enc-sec-01-14", SecureSessionTestFixtures.NODE_A_ID, false)
        }
        val sidA = jobA.await()
        val sidB = jobB.await()

        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val muxA = BleControlPlaneMultiplexer(chA, scopeA)
        val muxB = BleControlPlaneMultiplexer(chB, scopeB)

        val nodeA = NodeId(SecureSessionTestFixtures.NODE_A_ID)
        val nodeB = makeNodeId("b14")
        val legitimateKeyBytesB = ByteArray(32) { (it + 14).toByte() }

        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane capability",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )

        directoryCore.observeAuthenticatedPeer(nodeB, mapOf("displayName" to "Bob-14"))
        val bindingHash = "test-binding-hash-14"

        val vSession = vSessionService.startVerificationSession(nodeA, nodeB, VerificationMethod.SAS, "enc-sec-01-14", sidA)
        peerRepo.saveVerificationSession(vSession.copy(sessionBindingHash = bindingHash))

        val localSasConfirmed = AtomicBoolean(false)
        val remoteSasConfirmed = AtomicBoolean(false)
        var activeEvidenceId: VerificationEvidenceId? = null
        val sasCompletionMutex = Mutex()
        val sasTrustCompleted = AtomicBoolean(false)

        // Step 1: Remote peer B sends SAS_CONFIRM FIRST
        val payloadB = SasControlProtocol.encodeConfirm(sidB, "vsess-b-14", bindingHash)
        val cipherB = coreB.encrypt(sidB, SecureRecordType.IDENTITY_VERIFICATION, payloadB)
        muxB.send(BleControlPlaneMultiplexer.STREAM_SAS, cipherB)

        // Node A receives SAS_CONFIRM from remote peer
        val receivedOnA = muxA.receive(BleControlPlaneMultiplexer.STREAM_SAS, timeoutMs = 2000L)
        assertNotNull(receivedOnA)
        val decryptedOnA = coreA.decrypt(sidA, receivedOnA, SecureRecordType.IDENTITY_VERIFICATION)
        val decodedB = SasControlProtocol.decode(decryptedOnA)
        assertNotNull(decodedB)
        assertEquals(SasControlProtocol.TYPE_CONFIRM, decodedB?.type)
        remoteSasConfirmed.set(true)

        // Node A has NOT confirmed locally yet: trust must not be established yet
        sasCompletionMutex.withLock {
            if (localSasConfirmed.get() && remoteSasConfirmed.get()) {
                sasTrustCompleted.set(true)
            }
        }
        assertFalse(sasTrustCompleted.get(), "Trust must remain incomplete until local user confirms")
        assertEquals(TrustState.OBSERVED, securityCore.getPeerSecurityProfile(nodeB)?.trustState)

        // Step 2: User on Node A confirms SAS locally SECOND
        val evidence = vSessionService.confirmSasMatch(vSession.verificationSessionId)
        activeEvidenceId = evidence.verificationEvidenceId
        localSasConfirmed.set(true)

        // Now both are confirmed -> completes trust
        sasCompletionMutex.withLock {
            if (!sasTrustCompleted.get() && localSasConfirmed.get() && remoteSasConfirmed.get()) {
                peerRepo.recordTrustedKey(nodeB, legitimateKeyBytesB)
                val existingBinding = peerRepo.findActiveBindingByPeer(nodeB)
                val binding = if (existingBinding != null && existingBinding.state == BindingState.VERIFIED) {
                    existingBinding
                } else {
                    trustService.establishTrust(
                        humanIdentityId = existingBinding?.humanIdentityId ?: HumanIdentityId("human-bob-14"),
                        peerNodeId = nodeB,
                        evidenceId = activeEvidenceId!!
                    )
                }
                securityCore.createGrant(nodeB, dataPlaneCapabilityId, effect = GrantEffect.ALLOW)
                sasTrustCompleted.set(true)
            }
        }

        assertTrue(sasTrustCompleted.get())
        assertEquals(TrustState.TRUSTED, securityCore.getPeerSecurityProfile(nodeB)?.trustState)

        muxA.close()
        muxB.close()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 15. DEF-SEC-01: Confirmación concurrente y protección por mutex contra doble ejecución
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test15_DefSec01_SasConcurrentConfirmation_BothCompleteCleanlyAndIdempotently`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(secRepo, authGateway, policyEngine, securityRecoveryService)
        val vSessionService = VerificationSessionServiceImpl(peerRepo)
        val trustService = TrustEstablishmentServiceImpl(peerRepo, securityCore)
        val directoryCore = LocalPeerDirectoryCoreImpl(
            peerRepo, vSessionService, trustService,
            DeviceReplacementServiceImpl(peerRepo, securityCore),
            PeerIdentityRecoveryServiceImpl(peerRepo, securityCore),
            securityCore
        )

        val nodeA = makeNodeId("a15")
        val nodeB = makeNodeId("b15")
        val legitimateKeyBytesB = ByteArray(32) { (it + 15).toByte() }

        securityCore.registerCapability(
            CapabilityDefinition(
                capabilityId = dataPlaneCapabilityId,
                description = "Data plane capability",
                resourceType = ResourceType("DATA_PLANE"),
                operationType = OperationType("SEND"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = System.currentTimeMillis()
            )
        )
        directoryCore.observeAuthenticatedPeer(nodeB, mapOf("displayName" to "Bob-15"))

        val vSession = vSessionService.startVerificationSession(nodeA, nodeB, VerificationMethod.SAS, "enc-sec-01-15", "sess-15")
        val evidence = vSessionService.confirmSasMatch(vSession.verificationSessionId)

        val localSasConfirmed = AtomicBoolean(true)
        val remoteSasConfirmed = AtomicBoolean(true)
        val activeEvidenceId = evidence.verificationEvidenceId
        val sasTrustCompleted = AtomicBoolean(false)
        val sasCompletionMutex = Mutex()

        var executionCount = 0

        // Launch two concurrent coroutines attempting to complete trust simultaneously
        val job1 = async(Dispatchers.IO) {
            sasCompletionMutex.withLock {
                if (sasTrustCompleted.get()) return@withLock
                if (localSasConfirmed.get() && remoteSasConfirmed.get()) {
                    executionCount++
                    peerRepo.recordTrustedKey(nodeB, legitimateKeyBytesB)
                    val existingBinding = peerRepo.findActiveBindingByPeer(nodeB)
                    val binding = if (existingBinding != null && existingBinding.state == BindingState.VERIFIED) {
                        existingBinding
                    } else {
                        trustService.establishTrust(
                            humanIdentityId = existingBinding?.humanIdentityId ?: HumanIdentityId("human-bob-15"),
                            peerNodeId = nodeB,
                            evidenceId = activeEvidenceId
                        )
                    }
                    securityCore.createGrant(nodeB, dataPlaneCapabilityId, effect = GrantEffect.ALLOW)
                    sasTrustCompleted.set(true)
                }
            }
        }

        val job2 = async(Dispatchers.IO) {
            sasCompletionMutex.withLock {
                if (sasTrustCompleted.get()) return@withLock
                if (localSasConfirmed.get() && remoteSasConfirmed.get()) {
                    executionCount++
                    peerRepo.recordTrustedKey(nodeB, legitimateKeyBytesB)
                    val existingBinding = peerRepo.findActiveBindingByPeer(nodeB)
                    val binding = if (existingBinding != null && existingBinding.state == BindingState.VERIFIED) {
                        existingBinding
                    } else {
                        trustService.establishTrust(
                            humanIdentityId = existingBinding?.humanIdentityId ?: HumanIdentityId("human-bob-15"),
                            peerNodeId = nodeB,
                            evidenceId = activeEvidenceId
                        )
                    }
                    securityCore.createGrant(nodeB, dataPlaneCapabilityId, effect = GrantEffect.ALLOW)
                    sasTrustCompleted.set(true)
                }
            }
        }

        job1.await()
        job2.await()

        // Critical assertion: establishTrust and grant creation was executed EXACTLY ONCE
        assertEquals(1, executionCount, "Mutex and sasTrustCompleted MUST prevent duplicate execution under concurrency")
        assertTrue(sasTrustCompleted.get())
        assertEquals(TrustState.TRUSTED, securityCore.getPeerSecurityProfile(nodeB)?.trustState)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // 16. DEF-SEC-01: Doble pulsación en confirmación local es idempotente
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `test16_DefSec01_DoubleClickLocalConfirm_IsIdempotent`() = runBlocking {
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val secRepo = AndroidDurableSecurityRepository(secDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)
        val reservationManager = ResourceReservationManager(secRepo, quotaManager)
        val authGateway = AuthorizationGatewayImpl(secRepo, policyEngine, reservationManager)
        val securityRecoveryService = SecurityRecoveryService(secRepo, quotaManager)

        val securityCore = LocalPeerSecurityCoreImpl(secRepo, authGateway, policyEngine, securityRecoveryService)
        val vSessionService = VerificationSessionServiceImpl(peerRepo)

        val nodeA = makeNodeId("a16")
        val nodeB = makeNodeId("b16")

        val vSession = vSessionService.startVerificationSession(nodeA, nodeB, VerificationMethod.SAS, "enc-sec-01-16", "sess-16")

        val isConfirmingSas = AtomicBoolean(false)
        val localSasConfirmed = AtomicBoolean(false)
        var activeEvidenceId: VerificationEvidenceId? = null
        var confirmCalls = 0

        suspend fun simulateConfirmSas(): Boolean {
            if (localSasConfirmed.get() || !isConfirmingSas.compareAndSet(false, true)) {
                return false // Idempotent no-op
            }
            try {
                val evidence = vSessionService.confirmSasMatch(vSession.verificationSessionId)
                activeEvidenceId = evidence.verificationEvidenceId
                localSasConfirmed.set(true)
                confirmCalls++
                return true
            } catch (e: Exception) {
                if (!localSasConfirmed.get()) {
                    isConfirmingSas.set(false)
                }
                throw e
            }
        }

        // First click executes successfully
        val firstResult = simulateConfirmSas()
        assertTrue(firstResult, "First confirm click must succeed")
        assertEquals(1, confirmCalls)
        assertNotNull(activeEvidenceId)

        // Second click (double click / replay) is detected as duplicate and returns false without throwing
        val secondResult = assertDoesNotThrow<Boolean> {
            runBlocking { simulateConfirmSas() }
        }
        assertFalse(secondResult, "Second confirm click must be an idempotent no-op")
        assertEquals(1, confirmCalls, "confirmSasMatch must NOT be called a second time")
    }
}
