package spike.android.storage

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import spike.identity.domain.NodeId
import spike.peerdirectory.domain.*
import spike.security.application.PolicyEvaluationEngine
import spike.security.application.QuotaManager
import spike.security.application.RateLimiter
import spike.security.domain.*

/**
 * Deterministic fault-injection and recovery test suite for DEF-SEC-06.
 * Validates atomic writes without destructive fallback, crash recovery without
 * automatic promotion of stale generations, strict format validation,
 * persistence-memory consistency, and fail-closed security.
 */
class DurablePersistenceRecoveryTest {

    private lateinit var tempDir: File

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("spiker-durable-test").toFile()
    }

    @AfterEach
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun newFolder(name: String): File = File(tempDir, name).apply { mkdirs() }

    private fun testNodeId(id: String): NodeId {
        val hex = id.toByteArray().joinToString("") { "%02x".format(it) }.padEnd(64, '0').take(64)
        return NodeId("node:v1:sha256:$hex")
    }

    private fun testCapId(name: String): CapabilityId = CapabilityId("spiker.test.$name")

    private open class DelegatingFileOps(
        val delegate: PersistenceFileOps = DefaultPersistenceFileOps()
    ) : PersistenceFileOps by delegate

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 1: Write Failures & Preservation of Main File
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test01_FailureWritingTempPreservesMainAndRollsBackMemory() = runBlocking {
        val storageDir = newFolder("p1_write_fail")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val peer = testNodeId("peer-1")
        val profile1 = PeerSecurityProfile(
            peerNodeId = peer,
            trustState = TrustState.RESTRICTED,
            trustVersion = TrustVersion(1),
            revocationVersion = RevocationVersion(1),
            firstSeenAt = 1000L,
            lastSeenAt = 1000L,
            trustedAt = null,
            blockedAt = null,
            policyProfileId = "DEFAULT_UNKNOWN_PEER",
            securityLabels = emptySet(),
            notes = "Initial",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        secRepo.savePeerProfile(profile1)

        val profilesFile = File(storageDir, "security_profiles.json")
        assertTrue(profilesFile.exists())
        val originalBytes = profilesFile.readBytes()

        // Inject failure on writing .tmp
        val faultOps = object : DelegatingFileOps() {
            override fun writeAndSync(file: File, bytes: ByteArray) {
                if (file.name.endsWith(".tmp")) {
                    throw IOException("Simulated disk full while writing tmp")
                }
                delegate.writeAndSync(file, bytes)
            }
        }
        val faultRepo = AndroidDurableSecurityRepository(storageDir, faultOps)

        val profile2 = profile1.copy(trustState = TrustState.TRUSTED, trustVersion = TrustVersion(2))
        try {
            faultRepo.savePeerProfile(profile2)
            fail("Expected DurableStateException on temp write failure")
        } catch (e: DurableStateException) {
            assertEquals("TMP_WRITE", e.phase)
        }

        // Verify main file bytes are completely unchanged
        assertArrayEquals(originalBytes, profilesFile.readBytes(), "Main file must remain byte-identical")

        // Verify temp file was cleaned up
        val tmpFile = File(storageDir, "security_profiles.json.tmp")
        assertFalse(tmpFile.exists(), "Temp file must not remain on disk")

        // Verify in-memory state was rolled back to previous value
        val currentProfile = faultRepo.getPeerProfile(peer)
        assertEquals(TrustState.RESTRICTED, currentProfile?.trustState, "In-memory trust state must be rolled back to RESTRICTED")
    }

    @Test
    fun test02_AtomicMoveNotSupportedFailsClosedWithoutDeletingMain() = runBlocking {
        val storageDir = newFolder("p1_atomic_unsupported")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val peer = testNodeId("peer-2")
        val profile1 = PeerSecurityProfile(
            peerNodeId = peer,
            trustState = TrustState.OBSERVED,
            trustVersion = TrustVersion(1),
            revocationVersion = RevocationVersion(1),
            firstSeenAt = 1000L,
            lastSeenAt = 1000L,
            trustedAt = null,
            blockedAt = null,
            policyProfileId = "DEFAULT_UNKNOWN_PEER",
            securityLabels = emptySet(),
            notes = "Observed",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        secRepo.savePeerProfile(profile1)

        val profilesFile = File(storageDir, "security_profiles.json")
        val originalBytes = profilesFile.readBytes()

        // Inject AtomicMoveNotSupportedException
        val faultOps = object : DelegatingFileOps() {
            override fun atomicMove(source: File, target: File) {
                if (target.name == "security_profiles.json") {
                    throw AtomicMoveNotSupportedException(source.path, target.path, "Simulated EXDEV / no ATOMIC_MOVE")
                }
                delegate.atomicMove(source, target)
            }
        }
        val faultRepo = AndroidDurableSecurityRepository(storageDir, faultOps)

        val profile2 = profile1.copy(trustState = TrustState.TRUSTED)
        try {
            faultRepo.savePeerProfile(profile2)
            fail("Expected DurableStateException for ATOMIC_UNSUPPORTED")
        } catch (e: DurableStateException) {
            assertEquals("ATOMIC_UNSUPPORTED", e.phase)
        }

        // CRITICAL: verify main file was NOT deleted by destructive fallback
        assertTrue(profilesFile.exists(), "Main file must not be deleted")
        assertArrayEquals(originalBytes, profilesFile.readBytes(), "Main file bytes must be preserved")

        // In-memory state rolled back
        assertEquals(TrustState.OBSERVED, faultRepo.getPeerProfile(peer)?.trustState)
    }

    @Test
    fun test03_AtomicMoveIOExceptionFailsClosedWithoutDeletingMain() = runBlocking {
        val storageDir = newFolder("p1_replace_failed")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val peer = testNodeId("peer-3")
        val profile1 = PeerSecurityProfile(
            peerNodeId = peer,
            trustState = TrustState.OBSERVED,
            trustVersion = TrustVersion(1),
            revocationVersion = RevocationVersion(1),
            firstSeenAt = 1000L,
            lastSeenAt = 1000L,
            trustedAt = null,
            blockedAt = null,
            policyProfileId = "DEFAULT_UNKNOWN_PEER",
            securityLabels = emptySet(),
            notes = "Observed",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        secRepo.savePeerProfile(profile1)

        val profilesFile = File(storageDir, "security_profiles.json")
        val originalBytes = profilesFile.readBytes()

        // Inject generic IOException on atomicMove
        val faultOps = object : DelegatingFileOps() {
            override fun atomicMove(source: File, target: File) {
                if (target.name == "security_profiles.json") {
                    throw IOException("Simulated filesystem I/O error during rename")
                }
                delegate.atomicMove(source, target)
            }
        }
        val faultRepo = AndroidDurableSecurityRepository(storageDir, faultOps)

        try {
            faultRepo.savePeerProfile(profile1.copy(trustState = TrustState.BLOCKED))
            fail("Expected DurableStateException for REPLACE_FAILED")
        } catch (e: DurableStateException) {
            assertEquals("REPLACE_FAILED", e.phase)
        }

        // Main file preserved intact
        assertTrue(profilesFile.exists())
        assertArrayEquals(originalBytes, profilesFile.readBytes())
        assertEquals(TrustState.OBSERVED, faultRepo.getPeerProfile(peer)?.trustState)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 2: Interruption & Recovery
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test04_InterruptionAfterBackupPreparedKeepsPriorMainAndCleansTemp() = runBlocking {
        val storageDir = newFolder("p2_interruption_backup")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val peer = testNodeId("peer-4")
        val profileV1 = PeerSecurityProfile(
            peerNodeId = peer,
            trustState = TrustState.RESTRICTED,
            trustVersion = TrustVersion(1),
            revocationVersion = RevocationVersion(1),
            firstSeenAt = 1000L,
            lastSeenAt = 1000L,
            trustedAt = null,
            blockedAt = null,
            policyProfileId = "DEFAULT_UNKNOWN_PEER",
            securityLabels = emptySet(),
            notes = "V1",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        secRepo.savePeerProfile(profileV1)

        // Simulate crash right after W4 (backup created, temp written, but before move to main)
        val mainFile = File(storageDir, "security_profiles.json")
        val bakFile = File(storageDir, "security_profiles.json.bak")
        val tmpFile = File(storageDir, "security_profiles.json.tmp")

        assertTrue(mainFile.exists())
        val v1Bytes = mainFile.readBytes()

        // Write a temp file representing an uncommitted V2 (e.g. attempting to elevate to TRUSTED)
        val profileV2 = profileV1.copy(trustState = TrustState.TRUSTED, trustVersion = TrustVersion(2))
        val v2Content = JVal.JArr(listOf(
            JVal.JObj(mapOf(
                "peerNodeId" to JVal.JStr(profileV2.peerNodeId.value),
                "trustState" to JVal.JStr(profileV2.trustState.name),
                "trustVersion" to JVal.JNum(profileV2.trustVersion.value),
                "revocationVersion" to JVal.JNum(profileV2.revocationVersion.value),
                "firstSeenAt" to JVal.JNum(profileV2.firstSeenAt),
                "lastSeenAt" to JVal.JNum(profileV2.lastSeenAt),
                "trustedAt" to JVal.JNull,
                "blockedAt" to JVal.JNull,
                "policyProfileId" to JVal.JStr(profileV2.policyProfileId),
                "notes" to JVal.JStr(profileV2.notes),
                "createdAt" to JVal.JNum(profileV2.createdAt),
                "updatedAt" to JVal.JNum(profileV2.updatedAt)
            ))
        )).toJsonString()
        tmpFile.writeText(v2Content)
        bakFile.writeBytes(v1Bytes)

        // Now restart: create a new repository instance
        val reloadedRepo = AndroidDurableSecurityRepository(storageDir)

        // Verify: V1 is restored (NOT uncommitted V2)
        val loadedProfile = reloadedRepo.getPeerProfile(peer)
        assertEquals(TrustState.RESTRICTED, loadedProfile?.trustState, "Must load confirmed V1, not uncommitted V2")
        assertEquals(1L, loadedProfile?.trustVersion?.value)

        // Verify: tmp file was cleaned
        assertFalse(tmpFile.exists(), "Uncommitted temp file must be cleaned")

        // Verify: backup is preserved as forensic evidence
        assertTrue(bakFile.exists(), "Backup file must be preserved")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 3: Corrupt Files & Stale Generation Promotion Rejection
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test05_CorruptMainFileFailsStartupWithoutPromotingBackupOrTemp() = runBlocking {
        val storageDir = newFolder("p3_corrupt_main")

        val mainFile = File(storageDir, "security_profiles.json")
        val bakFile = File(storageDir, "security_profiles.json.bak")
        val tmpFile = File(storageDir, "security_profiles.json.tmp")

        val node5 = testNodeId("peer-5").value

        // Write corrupt main file
        mainFile.writeText("[{\"peerNodeId\":\"$node5\", corrupt json content...")

        // Place a valid older backup (V1: BLOCKED) and a valid temp
        bakFile.writeText("[{\"peerNodeId\":\"$node5\",\"trustState\":\"BLOCKED\",\"trustVersion\":1,\"revocationVersion\":1,\"firstSeenAt\":0,\"lastSeenAt\":0,\"trustedAt\":null,\"blockedAt\":null,\"policyProfileId\":\"DEFAULT_UNKNOWN_PEER\",\"notes\":\"\",\"createdAt\":0,\"updatedAt\":0}]")
        tmpFile.writeText("[{\"peerNodeId\":\"$node5\",\"trustState\":\"TRUSTED\",\"trustVersion\":2,\"revocationVersion\":1,\"firstSeenAt\":0,\"lastSeenAt\":0,\"trustedAt\":null,\"blockedAt\":null,\"policyProfileId\":\"DEFAULT_UNKNOWN_PEER\",\"notes\":\"\",\"createdAt\":0,\"updatedAt\":0}]")

        val corruptBytes = mainFile.readBytes()
        val bakBytes = bakFile.readBytes()
        val tmpBytes = tmpFile.readBytes()

        // Attempt to start repository
        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException because primary file is corrupt")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
        }

        // CRITICAL: files on disk must NOT be altered or promoted!
        assertArrayEquals(corruptBytes, mainFile.readBytes(), "Corrupt main file must not be overwritten or deleted")
        assertArrayEquals(bakBytes, bakFile.readBytes(), "Backup must not be promoted or modified")
        assertArrayEquals(tmpBytes, tmpFile.readBytes(), "Temp must not be promoted or modified")
    }

    @Test
    fun test06_CorruptTempFileWithValidMainCleansTempAndLoadsMain() = runBlocking {
        val storageDir = newFolder("p3_corrupt_temp")

        val mainFile = File(storageDir, "security_profiles.json")
        val tmpFile = File(storageDir, "security_profiles.json.tmp")

        val node6 = testNodeId("peer-6")
        mainFile.writeText("[{\"peerNodeId\":\"${node6.value}\",\"trustState\":\"RESTRICTED\",\"trustVersion\":1,\"revocationVersion\":1,\"firstSeenAt\":0,\"lastSeenAt\":0,\"trustedAt\":null,\"blockedAt\":null,\"policyProfileId\":\"DEFAULT_UNKNOWN_PEER\",\"notes\":\"\",\"createdAt\":0,\"updatedAt\":0}]")
        tmpFile.writeText("corrupted partial temp file bytes %%%%")

        val repo = AndroidDurableSecurityRepository(storageDir)
        val profile = repo.getPeerProfile(node6)
        assertNotNull(profile)
        assertEquals(TrustState.RESTRICTED, profile?.trustState)

        // Temp file cleaned
        assertFalse(tmpFile.exists(), "Corrupt residual temp must be deleted")
    }

    @Test
    fun test07_ResidualBackupWithoutMainFileFailsStartup() {
        val storageDir = newFolder("p3_residual_bak")

        val mainFile = File(storageDir, "security_profiles.json")
        val bakFile = File(storageDir, "security_profiles.json.bak")

        val node7 = testNodeId("peer-7").value
        assertFalse(mainFile.exists())
        bakFile.writeText("[{\"peerNodeId\":\"$node7\",\"trustState\":\"TRUSTED\",\"trustVersion\":1,\"revocationVersion\":1,\"firstSeenAt\":0,\"lastSeenAt\":0,\"trustedAt\":null,\"blockedAt\":null,\"policyProfileId\":\"DEFAULT_UNKNOWN_PEER\",\"notes\":\"\",\"createdAt\":0,\"updatedAt\":0}]")

        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException when primary file missing but backup exists")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
        }
    }

    @Test
    fun test08_ResidualTempWithoutMainFileFailsStartup() {
        val storageDir = newFolder("p3_residual_tmp")

        val mainFile = File(storageDir, "security_profiles.json")
        val tmpFile = File(storageDir, "security_profiles.json.tmp")

        val node8 = testNodeId("peer-8").value
        assertFalse(mainFile.exists())
        tmpFile.writeText("[{\"peerNodeId\":\"$node8\",\"trustState\":\"TRUSTED\",\"trustVersion\":1,\"revocationVersion\":1,\"firstSeenAt\":0,\"lastSeenAt\":0,\"trustedAt\":null,\"blockedAt\":null,\"policyProfileId\":\"DEFAULT_UNKNOWN_PEER\",\"notes\":\"\",\"createdAt\":0,\"updatedAt\":0}]")

        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException when primary file missing but uncommitted temp exists")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
        }
    }

    @Test
    fun test09_CorruptAuditFileFailsStartupExplicitly() {
        val storageDir = newFolder("p3_corrupt_audit")

        val auditFile = File(storageDir, "security_audit.json")
        auditFile.writeText("[{\"eventId\":\"evt-1\", corrupt audit log content")

        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException on corrupt audit file")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
            assertEquals("security_audit.json", e.file.name)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 4: Strict Validation & Fail-Open Default Prevention
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test10_StrictValidationRejectsTrailingGarbageAfterJson() {
        val storageDir = newFolder("p4_trailing_garbage")

        val profilesFile = File(storageDir, "security_profiles.json")
        val node10 = testNodeId("peer-10").value
        profilesFile.writeText("[{\"peerNodeId\":\"$node10\",\"trustState\":\"OBSERVED\",\"trustVersion\":1,\"revocationVersion\":1,\"firstSeenAt\":0,\"lastSeenAt\":0,\"trustedAt\":null,\"blockedAt\":null,\"policyProfileId\":\"DEFAULT_UNKNOWN_PEER\",\"notes\":\"\",\"createdAt\":0,\"updatedAt\":0}] trailing_garbage_bytes")

        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException for trailing characters after root JSON container")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
        }
    }

    @Test
    fun test11_StrictValidationRejectsUnknownGrantEffectAndState() {
        val storageDir = newFolder("p4_unknown_grant_enum")

        val grantsFile = File(storageDir, "security_grants.json")
        val node11 = testNodeId("peer-11").value
        val cap11 = testCapId("audit").raw
        grantsFile.writeText("[{\"grantId\":\"g-1\",\"peerNodeId\":\"$node11\",\"capabilityId\":\"$cap11\",\"effect\":\"MALICIOUS_EFFECT\",\"state\":\"ACTIVE\",\"maxUses\":null,\"remainingUses\":null,\"validFrom\":null,\"validUntil\":null,\"createdAt\":0,\"updatedAt\":0}]")

        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException for unknown grant effect")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
        }
    }

    @Test
    fun test12_StrictValidationRejectsMissingRequiresTrustedPeer() {
        val storageDir = newFolder("p4_missing_requires_trusted")

        val capsFile = File(storageDir, "security_capabilities.json")
        val cap12 = testCapId("file_transfer").raw
        capsFile.writeText("[{\"capabilityId\":\"$cap12\",\"description\":\"File Transfer\",\"resourceType\":\"FILE\",\"operationType\":\"SEND\",\"createdAt\":0}]")

        try {
            AndroidDurableSecurityRepository(storageDir)
            fail("Expected DurableStateException for missing requiresTrustedPeer")
        } catch (e: DurableStateException) {
            assertEquals("STARTUP", e.phase)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 5: Post-Install Verification & Repository Latching
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test13_PostInstallVerificationFailureWithRollbackRestoresPrevious() = runBlocking {
        val storageDir = newFolder("p5_install_verify_rollback")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val peer = testNodeId("peer-13")
        val profile1 = PeerSecurityProfile(
            peerNodeId = peer,
            trustState = TrustState.RESTRICTED,
            trustVersion = TrustVersion(1),
            revocationVersion = RevocationVersion(1),
            firstSeenAt = 1000L,
            lastSeenAt = 1000L,
            trustedAt = null,
            blockedAt = null,
            policyProfileId = "DEFAULT_UNKNOWN_PEER",
            securityLabels = emptySet(),
            notes = "Initial",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        secRepo.savePeerProfile(profile1)

        val profilesFile = File(storageDir, "security_profiles.json")
        val originalBytes = profilesFile.readBytes()

        // Inject fault: atomicMove installs a corrupt file on disk
        val faultOps = object : DelegatingFileOps() {
            override fun atomicMove(source: File, target: File) {
                delegate.atomicMove(source, target)
                if (target.name == "security_profiles.json") {
                    target.writeText("TAMPERED_CONTENT_CORRUPT")
                }
            }
        }
        val faultRepo = AndroidDurableSecurityRepository(storageDir, faultOps)

        try {
            faultRepo.savePeerProfile(profile1.copy(trustState = TrustState.TRUSTED))
            fail("Expected DurableStateException with phase INSTALL_VERIFY")
        } catch (e: DurableStateException) {
            assertEquals("INSTALL_VERIFY", e.phase)
        }

        // Verify: rollback restored the backup
        assertArrayEquals(originalBytes, profilesFile.readBytes(), "Disk must be restored to original backup")
    }

    @Test
    fun test14_PostInstallVerificationAndRollbackFailureLatchesRepository() = runBlocking {
        val storageDir = newFolder("p5_latched_repo")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val peer = testNodeId("peer-14")
        val profile1 = PeerSecurityProfile(
            peerNodeId = peer,
            trustState = TrustState.RESTRICTED,
            trustVersion = TrustVersion(1),
            revocationVersion = RevocationVersion(1),
            firstSeenAt = 1000L,
            lastSeenAt = 1000L,
            trustedAt = null,
            blockedAt = null,
            policyProfileId = "DEFAULT_UNKNOWN_PEER",
            securityLabels = emptySet(),
            notes = "Initial",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        secRepo.savePeerProfile(profile1)

        // Inject fault: atomicMove corrupts target, and rollback copy also fails
        val faultOps = object : DelegatingFileOps() {
            override fun atomicMove(source: File, target: File) {
                delegate.atomicMove(source, target)
                if (target.name == "security_profiles.json") {
                    target.writeText("TAMPERED")
                }
            }

            override fun copyAndSync(source: File, target: File) {
                if (source.name.endsWith(".bak")) {
                    throw IOException("Rollback copy failed")
                }
                delegate.copyAndSync(source, target)
            }
        }
        val faultRepo = AndroidDurableSecurityRepository(storageDir, faultOps)

        try {
            faultRepo.savePeerProfile(profile1.copy(trustState = TrustState.TRUSTED))
            fail("Expected DurableStateException with phase ROLLBACK_FAILED")
        } catch (e: DurableStateException) {
            assertEquals("ROLLBACK_FAILED", e.phase)
        }

        // CRITICAL: Repository must be LATCHED (non-operative)
        try {
            faultRepo.getPeerProfile(peer)
            fail("Expected DurableStateException(LATCHED) on subsequent operation")
        } catch (e: DurableStateException) {
            assertEquals("LATCHED", e.phase)
        }

        try {
            faultRepo.savePeerProfile(profile1)
            fail("Expected DurableStateException(LATCHED) on subsequent save")
        } catch (e: DurableStateException) {
            assertEquals("LATCHED", e.phase)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 6: Fail-Closed Security & Concurrency
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test15_InconsistentSecurityStateFailsClosedUnderPolicyEngine() = runBlocking {
        val storageDir = newFolder("p6_fail_closed_policy")
        val secRepo = AndroidDurableSecurityRepository(storageDir)

        val rateLimiter = RateLimiter(secRepo)
        val quotaManager = QuotaManager(secRepo)
        val policyEngine = PolicyEvaluationEngine(secRepo, rateLimiter, quotaManager)

        val peerA = testNodeId("peer-alice")
        val cap = CapabilityDefinition(
            capabilityId = testCapId("msg_send"),
            description = "Send Message",
            resourceType = ResourceType("MESSAGING"),
            operationType = OperationType("SEND"),
            allowedConstraintTypes = emptySet(),
            requiresTrustedPeer = true,
            createdAt = 1000L
        )
        secRepo.saveCapability(cap)

        val req = AuthorizationRequest(
            peerNodeId = peerA,
            capabilityId = cap.capabilityId,
            operationType = cap.operationType,
            resourceType = cap.resourceType,
            requestedAt = 1000L
        )

        // Case A: Missing profile entirely (UNKNOWN) -> must be DENY
        val decision1 = policyEngine.evaluate(req, 1000L)
        assertEquals(AuthorizationEffect.DENY, decision1.effect, "Missing profile must DENY access")

        // Case B: Profile is OBSERVED, but capability requires TRUSTED -> must be DENY
        secRepo.savePeerProfile(
            PeerSecurityProfile(
                peerNodeId = peerA,
                trustState = TrustState.OBSERVED,
                trustVersion = TrustVersion(1),
                revocationVersion = RevocationVersion(1),
                firstSeenAt = 1000L,
                lastSeenAt = 1000L,
                trustedAt = null,
                blockedAt = null,
                policyProfileId = "DEFAULT_UNKNOWN_PEER",
                securityLabels = emptySet(),
                notes = "",
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )
        // Add active ALLOW grant
        secRepo.saveGrant(
            CapabilityGrant(
                grantId = GrantId("grant-1"),
                peerNodeId = peerA,
                capabilityId = cap.capabilityId,
                effect = GrantEffect.ALLOW,
                state = GrantState.ACTIVE,
                constraints = ConstraintSet(),
                validFrom = null,
                validUntil = null,
                maxUses = null,
                remainingUses = null,
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )

        val decision2 = policyEngine.evaluate(req, 1000L)
        assertEquals(AuthorizationEffect.DENY, decision2.effect, "OBSERVED peer cannot get TRUSTED capability even with ALLOW grant")

        // Case C: Profile is BLOCKED, even with ALLOW grant -> must be DENY
        secRepo.savePeerProfile(
            PeerSecurityProfile(
                peerNodeId = peerA,
                trustState = TrustState.BLOCKED,
                trustVersion = TrustVersion(2),
                revocationVersion = RevocationVersion(1),
                firstSeenAt = 1000L,
                lastSeenAt = 1000L,
                trustedAt = null,
                blockedAt = 1500L,
                policyProfileId = "BLOCKED_PEER",
                securityLabels = emptySet(),
                notes = "",
                createdAt = 1000L,
                updatedAt = 1500L
            )
        )
        val decision3 = policyEngine.evaluate(req, 1000L)
        assertEquals(AuthorizationEffect.DENY, decision3.effect, "BLOCKED peer must unconditionally DENY")
    }

    @Test
    fun test16_ConcurrencyRecordTrustedKeyThreadSafety() {
        val storageDir = newFolder("p6_record_trusted_key_concurrency")
        val peerRepo = AndroidDurablePeerIdentityRepository(storageDir)

        val node = testNodeId("concurrent-node")
        val validKeyHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
        val rogueKeyHex = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

        val threadCount = 20
        val executor = Executors.newFixedThreadPool(threadCount)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)
        val successCount = AtomicInteger(0)

        for (i in 0 until threadCount) {
            executor.submit {
                try {
                    startLatch.await()
                    peerRepo.recordTrustedKey(node, validKeyHex)
                    successCount.incrementAndGet()
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        startLatch.countDown()
        assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
        executor.shutdown()

        assertEquals(threadCount, successCount.get(), "All concurrent records of the same key must succeed")
        assertEquals(validKeyHex, peerRepo.getTrustedKey(node))

        // Verify that a conflicting key is rejected without overwriting (DEF-SEC-02 invariant)
        try {
            peerRepo.recordTrustedKey(node, rogueKeyHex)
            fail("Expected IllegalStateException for conflicting key")
        } catch (e: IllegalStateException) {}

        assertEquals(validKeyHex, peerRepo.getTrustedKey(node), "Trusted key must remain the original pinned key")

        // Verify disk content after restart
        val reloaded = AndroidDurablePeerIdentityRepository(storageDir)
        assertEquals(validKeyHex, reloaded.getTrustedKey(node))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Phase 7: Round-Trip Compatibility of All Valid Formats
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    fun test17_RoundTripCompatibilityAllPersistedEntities() = runBlocking {
        val secDir = newFolder("p7_sec")
        val peerDir = newFolder("p7_peer")

        val secRepo = AndroidDurableSecurityRepository(secDir)
        val peerRepo = AndroidDurablePeerIdentityRepository(peerDir)

        val node1 = testNodeId("peer-roundtrip-1")
        val localNode = testNodeId("local-node")
        val oldNode = testNodeId("old-node")
        val human1 = HumanIdentityId("human-1")
        val bind1 = BindingId("bind-1")
        val session1 = VerificationSessionId("sess-1")
        val ev1 = VerificationEvidenceId("ev-1")
        val cap1 = testCapId("transfer")
        val grant1 = GrantId("grant-1")

        // 1. Peer Identity Repository Entities
        peerRepo.saveHumanIdentity(
            HumanIdentity(
                humanIdentityId = human1,
                localDisplayName = "Alice",
                localNotes = "Test notes",
                state = HumanIdentityState.ACTIVE,
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )

        peerRepo.savePeerDirectoryEntry(
            PeerDirectoryEntry(
                peerNodeId = node1,
                localAlias = LocalAlias("AliceDevice"),
                advertisedDisplayName = "Alice's Phone",
                advertisedDeviceName = "Galaxy",
                advertisedApplicationMetadata = mapOf("app" to "spiker"),
                firstSeenAt = 1000L,
                lastSeenAt = 1200L,
                lastAuthenticatedAt = 1200L,
                encounterCount = 3L,
                verificationStatus = VerificationResult.VERIFIED,
                currentBindingId = bind1,
                trustStateSnapshot = "TRUSTED",
                identityVersion = 1L,
                createdAt = 1000L,
                updatedAt = 1200L
            )
        )

        peerRepo.saveBinding(
            HumanNodeBinding(
                bindingId = bind1,
                humanIdentityId = human1,
                peerNodeId = node1,
                state = BindingState.VERIFIED,
                verificationEvidenceIds = listOf(ev1),
                trustEstablishmentMode = TrustEstablishmentMode.VERIFIED_SAS,
                createdAt = 1000L,
                confirmedAt = 1100L,
                revokedAt = null,
                revocationReason = null,
                replacedByBindingId = null,
                bindingVersion = 1L
            )
        )

        peerRepo.saveVerificationSession(
            VerificationSession(
                verificationSessionId = session1,
                localNodeId = localNode,
                remoteNodeId = node1,
                method = VerificationMethod.SAS,
                state = VerificationState.VERIFIED,
                localNonce = "nonce-local",
                remoteNonce = "nonce-remote",
                sessionBindingHash = "sbh-hash",
                startedAt = 1000L,
                expiresAt = 2000L,
                completedAt = 1100L,
                failedAt = null,
                failureReason = null,
                encounterId = "enc-1",
                secureSessionId = "sec-sess-1"
            )
        )

        peerRepo.saveVerificationEvidence(
            VerificationEvidence(
                verificationEvidenceId = ev1,
                verificationSessionId = session1,
                localNodeId = localNode,
                remoteNodeId = node1,
                method = VerificationMethod.SAS,
                result = VerificationResult.VERIFIED,
                sessionBindingHash = "sbh-hash",
                transcriptHash = VerificationTranscriptHash("th-hash"),
                identityFingerprint = ReadableFingerprint("raw-fp", "formatted-fp"),
                verifiedAt = 1100L,
                evidenceVersion = 1L
            )
        )

        peerRepo.markVerificationNonceConsumed("nonce-consumed-1")

        peerRepo.appendIdentityHistory(
            IdentityHistoryEntry(
                historyEntryId = HistoryEntryId("hist-1"),
                humanIdentityId = human1,
                peerNodeId = node1,
                bindingId = bind1,
                eventType = "VERIFIED",
                previousState = "PENDING",
                newState = "VERIFIED",
                reason = "SAS Match",
                timestamp = 1100L,
                relatedEvidenceId = ev1,
                relatedReplacementOperationId = null
            )
        )

        peerRepo.saveReplacementOperation(
            DeviceReplacementOperation(
                replacementOperationId = ReplacementOperationId("rep-1"),
                humanIdentityId = human1,
                oldPeerNodeId = oldNode,
                newPeerNodeId = node1,
                state = DeviceReplacementState.CONFIRMED,
                initiatedAt = 1000L,
                confirmedAt = 1100L,
                completedAt = null,
                trustMigrationPlanId = TrustMigrationPlanId("plan-1")
            )
        )

        peerRepo.saveTrustMigrationPlan(
            TrustMigrationPlan(
                trustMigrationPlanId = TrustMigrationPlanId("plan-1"),
                oldPeerNodeId = oldNode,
                newPeerNodeId = node1,
                sourceTrustState = "TRUSTED",
                proposedTrustState = "TRUSTED",
                selectedGrantIds = listOf("g-1"),
                state = "CONFIRMED",
                createdAt = 1000L,
                confirmedAt = 1100L,
                appliedAt = null
            )
        )

        peerRepo.recordTrustedKey(node1, "aabbccddeeff")

        // 2. Security Repository Entities
        secRepo.savePeerProfile(
            PeerSecurityProfile(
                peerNodeId = node1,
                trustState = TrustState.TRUSTED,
                trustVersion = TrustVersion(1),
                revocationVersion = RevocationVersion(1),
                firstSeenAt = 1000L,
                lastSeenAt = 1200L,
                trustedAt = 1100L,
                blockedAt = null,
                policyProfileId = "DEFAULT_TRUSTED",
                securityLabels = emptySet(),
                notes = "Trusted Alice",
                createdAt = 1000L,
                updatedAt = 1200L
            )
        )

        secRepo.saveCapability(
            CapabilityDefinition(
                capabilityId = cap1,
                description = "File Transfer",
                resourceType = ResourceType("FILE"),
                operationType = OperationType("RECEIVE"),
                allowedConstraintTypes = emptySet(),
                requiresTrustedPeer = true,
                createdAt = 1000L
            )
        )

        secRepo.saveGrant(
            CapabilityGrant(
                grantId = grant1,
                peerNodeId = node1,
                capabilityId = cap1,
                effect = GrantEffect.ALLOW,
                state = GrantState.ACTIVE,
                constraints = ConstraintSet(),
                validFrom = 1000L,
                validUntil = 5000L,
                maxUses = 10L,
                remainingUses = 9L,
                createdAt = 1000L,
                updatedAt = 1000L
            )
        )

        secRepo.appendAuditEvent(
            SecurityAuditEvent(
                eventId = "audit-1",
                eventType = "GRANT_ISSUED",
                peerNodeId = node1,
                capabilityId = cap1,
                grantId = grant1,
                timestamp = 1000L
            )
        )

        // 3. Restart and reload both repositories
        val reloadedPeerRepo = AndroidDurablePeerIdentityRepository(peerDir)
        val reloadedSecRepo = AndroidDurableSecurityRepository(secDir)

        // Verify Peer Identity Entities
        val reloadedHuman = reloadedPeerRepo.getHumanIdentity(human1)
        assertNotNull(reloadedHuman)
        assertEquals("Alice", reloadedHuman?.localDisplayName)

        val reloadedEntry = reloadedPeerRepo.getPeerDirectoryEntry(node1)
        assertNotNull(reloadedEntry)
        assertEquals("AliceDevice", reloadedEntry?.localAlias?.value)
        assertEquals(VerificationResult.VERIFIED, reloadedEntry?.verificationStatus)

        val reloadedBinding = reloadedPeerRepo.getBinding(bind1)
        assertNotNull(reloadedBinding)
        assertEquals(BindingState.VERIFIED, reloadedBinding?.state)

        val reloadedSession = reloadedPeerRepo.getVerificationSession(session1)
        assertNotNull(reloadedSession)
        assertEquals(VerificationState.VERIFIED, reloadedSession?.state)

        val reloadedEv = reloadedPeerRepo.getVerificationEvidence(ev1)
        assertNotNull(reloadedEv)
        assertEquals("raw-fp", reloadedEv?.identityFingerprint?.raw)

        assertTrue(reloadedPeerRepo.isVerificationNonceConsumed("nonce-consumed-1"))
        assertFalse(reloadedPeerRepo.isVerificationNonceConsumed("nonce-unconsumed"))

        val historyList = reloadedPeerRepo.listIdentityHistoryForPeer(node1)
        assertEquals(1, historyList.size)
        assertEquals("SAS Match", historyList[0].reason)

        val reloadedOp = reloadedPeerRepo.getReplacementOperation(ReplacementOperationId("rep-1"))
        assertNotNull(reloadedOp)
        assertEquals(DeviceReplacementState.CONFIRMED, reloadedOp?.state)

        val reloadedPlan = reloadedPeerRepo.getTrustMigrationPlan(TrustMigrationPlanId("plan-1"))
        assertNotNull(reloadedPlan)
        assertEquals("CONFIRMED", reloadedPlan?.state)

        assertEquals("aabbccddeeff", reloadedPeerRepo.getTrustedKey(node1))

        // Verify Security Entities
        val reloadedProfile = reloadedSecRepo.getPeerProfile(node1)
        assertNotNull(reloadedProfile)
        assertEquals(TrustState.TRUSTED, reloadedProfile?.trustState)
        assertEquals("Trusted Alice", reloadedProfile?.notes)

        val reloadedCap = reloadedSecRepo.getCapability(cap1)
        assertNotNull(reloadedCap)
        assertEquals("File Transfer", reloadedCap?.description)
        assertTrue(reloadedCap?.requiresTrustedPeer == true)

        val reloadedGrant = reloadedSecRepo.getGrant(grant1)
        assertNotNull(reloadedGrant)
        assertEquals(GrantEffect.ALLOW, reloadedGrant?.effect)
        assertEquals(9L, reloadedGrant?.remainingUses)

        val auditList = reloadedSecRepo.listAuditEvents(node1, 10)
        assertEquals(1, auditList.size)
        assertEquals("GRANT_ISSUED", auditList[0].eventType)
    }
}
