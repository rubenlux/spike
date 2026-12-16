package spike.android.storage

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import spike.identity.domain.NodeId
import spike.peerdirectory.domain.*
import spike.peerdirectory.storage.PeerIdentityRepository

/**
 * Typed exception indicating corruption or unrecoverable error in durable state persistence.
 */
class DurableStateException(
    val file: File,
    val phase: String,
    message: String,
    cause: Throwable? = null
) : IllegalStateException("[$phase] ${file.name}: $message", cause)

/**
 * Seam for file system operations enabling deterministic fault-injection testing.
 */
interface PersistenceFileOps {
    fun writeAndSync(file: File, bytes: ByteArray)
    fun readBytes(file: File): ByteArray
    fun atomicMove(source: File, target: File)
    fun copyAndSync(source: File, target: File)
    fun delete(file: File): Boolean
    fun exists(file: File): Boolean
    fun length(file: File): Long
}

open class DefaultPersistenceFileOps : PersistenceFileOps {
    override fun writeAndSync(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { fos ->
            fos.write(bytes)
            fos.flush()
            try {
                fos.fd.sync()
            } catch (_: java.io.SyncFailedException) {}
        }
    }

    override fun readBytes(file: File): ByteArray = file.readBytes()

    override fun atomicMove(source: File, target: File) {
        Files.move(
            source.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    }

    override fun copyAndSync(source: File, target: File) {
        FileInputStream(source).use { fis ->
            FileOutputStream(target).use { fos ->
                fis.copyTo(fos)
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: java.io.SyncFailedException) {}
            }
        }
    }

    override fun delete(file: File): Boolean = file.delete()

    override fun exists(file: File): Boolean = file.exists()

    override fun length(file: File): Long = file.length()
}

/**
 * Validates that text represents a balanced, single JSON container ({ or [)
 * without unescaped garbage or trailing non-whitespace characters.
 */
internal fun validateJsonContainer(text: String): JVal {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) {
        throw IllegalArgumentException("JSON text is empty")
    }
    val firstChar = trimmed[0]
    if (firstChar != '{' && firstChar != '[') {
        throw IllegalArgumentException("JSON must start with '{' or '[' but was '$firstChar'")
    }

    var inString = false
    var escape = false
    var depth = 0
    var closedAt = -1

    for (i in trimmed.indices) {
        val c = trimmed[i]
        if (inString) {
            if (escape) {
                escape = false
            } else if (c == '\\') {
                escape = true
            } else if (c == '"') {
                inString = false
            }
        } else {
            if (c == '"') {
                inString = true
            } else if (c == '{' || c == '[') {
                depth++
            } else if (c == '}' || c == ']') {
                depth--
                if (depth == 0) {
                    closedAt = i
                    break
                } else if (depth < 0) {
                    throw IllegalArgumentException("Unbalanced closing bracket '$c' at position $i")
                }
            }
        }
    }

    if (inString || depth != 0 || closedAt == -1) {
        throw IllegalArgumentException("Unterminated or unbalanced JSON container")
    }

    for (i in (closedAt + 1) until trimmed.length) {
        if (!trimmed[i].isWhitespace()) {
            throw IllegalArgumentException("Trailing non-whitespace character '${trimmed[i]}' at position $i after root container")
        }
    }

    return JVal.parse(trimmed)
}

/**
 * Protocol for deterministic atomic persistence without destructive fallbacks.
 */
internal fun durableWrite(
    storageDir: File,
    targetFile: File,
    content: String,
    fileOps: PersistenceFileOps,
    onRollbackFailed: () -> Unit
) {
    // W1: Validate content before touching disk
    try {
        validateJsonContainer(content)
    } catch (e: Exception) {
        throw DurableStateException(targetFile, "WRITE_REJECTED", "Content failed pre-write validation: ${e.message}", e)
    }

    val bytes = content.toByteArray(Charsets.UTF_8)
    val tmpFile = File(storageDir, "${targetFile.name}.tmp")
    val bakFile = File(storageDir, "${targetFile.name}.bak")
    val bakTmpFile = File(storageDir, "${targetFile.name}.bak.tmp")

    // W2: Write & sync temp file
    try {
        fileOps.writeAndSync(tmpFile, bytes)
    } catch (e: Exception) {
        try { fileOps.delete(tmpFile) } catch (_: Exception) {}
        throw DurableStateException(targetFile, "TMP_WRITE", "Failed to write temp file: ${e.message}", e)
    }

    // W3: Verify temp file content
    try {
        val tmpBytes = fileOps.readBytes(tmpFile)
        if (!tmpBytes.contentEquals(bytes)) {
            try { fileOps.delete(tmpFile) } catch (_: Exception) {}
            throw DurableStateException(targetFile, "TMP_VERIFY", "Temp file verification failed: content mismatch")
        }
    } catch (e: DurableStateException) {
        throw e
    } catch (e: Exception) {
        try { fileOps.delete(tmpFile) } catch (_: Exception) {}
        throw DurableStateException(targetFile, "TMP_VERIFY", "Failed to read temp file for verification: ${e.message}", e)
    }

    // W4: Backup existing main file (if it exists)
    if (fileOps.exists(targetFile)) {
        try {
            fileOps.copyAndSync(targetFile, bakTmpFile)
            fileOps.atomicMove(bakTmpFile, bakFile)
        } catch (e: Exception) {
            try { fileOps.delete(bakTmpFile) } catch (_: Exception) {}
            try { fileOps.delete(tmpFile) } catch (_: Exception) {}
            throw DurableStateException(targetFile, "BACKUP", "Failed to backup main file: ${e.message}", e)
        }
    }

    // W5: Atomic replace of main file
    try {
        fileOps.atomicMove(tmpFile, targetFile)
    } catch (e: AtomicMoveNotSupportedException) {
        throw DurableStateException(targetFile, "ATOMIC_UNSUPPORTED", "Atomic move not supported: ${e.message}", e)
    } catch (e: Exception) {
        throw DurableStateException(targetFile, "REPLACE_FAILED", "Atomic replace failed: ${e.message}", e)
    }

    // W6: Post-install verification and in-flight rollback
    var installVerifyFailed = false
    try {
        val installedBytes = fileOps.readBytes(targetFile)
        if (!installedBytes.contentEquals(bytes)) {
            installVerifyFailed = true
        }
    } catch (_: Exception) {
        installVerifyFailed = true
    }

    if (installVerifyFailed) {
        var rollbackSucceeded = false
        if (fileOps.exists(bakFile)) {
            try {
                val bakBytes = fileOps.readBytes(bakFile)
                fileOps.copyAndSync(bakFile, targetFile)
                val restoredBytes = fileOps.readBytes(targetFile)
                if (restoredBytes.contentEquals(bakBytes)) {
                    rollbackSucceeded = true
                }
            } catch (_: Exception) {
                rollbackSucceeded = false
            }
        }

        if (rollbackSucceeded) {
            throw DurableStateException(
                targetFile,
                "INSTALL_VERIFY",
                "Installed file corrupted on write; restored from backup"
            )
        } else {
            onRollbackFailed()
            throw DurableStateException(
                targetFile,
                "ROLLBACK_FAILED",
                "Installed file corrupted on write and rollback failed; repository latched"
            )
        }
    }

    // W7: Cleanup residual artifacts
    if (fileOps.exists(bakTmpFile)) {
        try { fileOps.delete(bakTmpFile) } catch (_: Exception) {}
    }
}

/**
 * Protocol for reading and recovering state at startup without automatic promotion of older generations.
 */
internal fun durableReadOrNull(
    storageDir: File,
    targetFile: File,
    fileOps: PersistenceFileOps
): String? {
    val tmpFile = File(storageDir, "${targetFile.name}.tmp")
    val bakFile = File(storageDir, "${targetFile.name}.bak")
    val bakTmpFile = File(storageDir, "${targetFile.name}.bak.tmp")

    if (fileOps.exists(targetFile)) {
        val bytes = try {
            fileOps.readBytes(targetFile)
        } catch (e: Exception) {
            throw DurableStateException(targetFile, "STARTUP", "Failed to read primary file: ${e.message}", e)
        }
        if (bytes.isEmpty()) {
            throw DurableStateException(targetFile, "STARTUP", "Primary file is empty (0 bytes)")
        }
        val text = String(bytes, Charsets.UTF_8)
        try {
            validateJsonContainer(text)
        } catch (e: Exception) {
            throw DurableStateException(targetFile, "STARTUP", "Primary file is corrupt: ${e.message}", e)
        }

        // Clean up uncommitted residual temp artifacts from aborted writes
        if (fileOps.exists(tmpFile)) {
            try { fileOps.delete(tmpFile) } catch (_: Exception) {}
        }
        if (fileOps.exists(bakTmpFile)) {
            try { fileOps.delete(bakTmpFile) } catch (_: Exception) {}
        }

        return text
    } else {
        // Target file does not exist: verify whether residual files exist
        if (fileOps.exists(bakFile)) {
            throw DurableStateException(
                targetFile,
                "STARTUP",
                "Primary file is missing but backup file exists (unsupported state)"
            )
        }
        if (fileOps.exists(tmpFile)) {
            throw DurableStateException(
                targetFile,
                "STARTUP",
                "Primary file is missing but uncommitted temp file exists"
            )
        }
        if (fileOps.exists(bakTmpFile)) {
            throw DurableStateException(
                targetFile,
                "STARTUP",
                "Primary file is missing but temp backup file exists"
            )
        }

        // Legitimate empty state
        return null
    }
}

/**
 * Production durable implementation of PeerIdentityRepository conforming to SPEC-010 §99.
 */
class AndroidDurablePeerIdentityRepository(
    val storageDir: File,
    val fileOps: PersistenceFileOps
) : PeerIdentityRepository {

    constructor(storageDir: File) : this(storageDir, DefaultPersistenceFileOps())
    constructor(context: Context) : this(File(context.filesDir, "spiker_peer_directory"), DefaultPersistenceFileOps())

    private val mutex = Mutex()
    private val storageLock = Any()
    @Volatile
    private var isOperative = true

    internal fun checkOperative() {
        if (!isOperative) {
            throw DurableStateException(
                storageDir,
                "LATCHED",
                "Repository is inoperative due to a previous unrecoverable persistence failure"
            )
        }
    }

    // Primary In-Memory Collections
    private val directoryEntries = ConcurrentHashMap<String, PeerDirectoryEntry>()
    private val humanIdentities = ConcurrentHashMap<String, HumanIdentity>()
    private val bindings = ConcurrentHashMap<String, HumanNodeBinding>()
    private val verificationSessions = ConcurrentHashMap<String, VerificationSession>()
    private val verificationEvidences = ConcurrentHashMap<String, VerificationEvidence>()
    private val consumedNonces = ConcurrentHashMap.newKeySet<String>()
    private val identityHistory = CopyOnWriteArrayList<IdentityHistoryEntry>()
    private val replacementOperations = ConcurrentHashMap<String, DeviceReplacementOperation>()
    private val migrationPlans = ConcurrentHashMap<String, TrustMigrationPlan>()

    // Cryptographic Binding Registry: NodeId string -> Public Key hex
    private val trustedKeys = ConcurrentHashMap<String, String>()

    init {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        loadAllFromDisk()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Key Consistency & Binding Protection Invariants
    // ─────────────────────────────────────────────────────────────────────────

    fun checkKeyConsistency(nodeId: NodeId, publicKeyBytes: ByteArray) {
        val hex = publicKeyBytes.joinToString("") { "%02x".format(it) }
        checkKeyConsistency(nodeId, hex)
    }

    fun checkKeyConsistency(nodeId: NodeId, publicKeyHex: String) {
        checkOperative()
        val existing = trustedKeys[nodeId.value]
        if (existing != null && !existing.equals(publicKeyHex, ignoreCase = true)) {
            throw IllegalStateException(
                "Key inconsistency detected for NodeId ${nodeId.value}: " +
                "Declared key $publicKeyHex does not match previously trusted key $existing"
            )
        }
    }

    fun recordTrustedKey(nodeId: NodeId, publicKeyBytes: ByteArray) {
        val hex = publicKeyBytes.joinToString("") { "%02x".format(it) }
        recordTrustedKey(nodeId, hex)
    }

    @Synchronized
    fun recordTrustedKey(nodeId: NodeId, publicKeyHex: String) {
        checkOperative()
        checkKeyConsistency(nodeId, publicKeyHex)
        synchronized(storageLock) {
            val prev = trustedKeys[nodeId.value]
            trustedKeys[nodeId.value] = publicKeyHex
            try {
                persistTrustedKeys()
            } catch (t: Throwable) {
                if (prev != null) {
                    trustedKeys[nodeId.value] = prev
                } else {
                    trustedKeys.remove(nodeId.value)
                }
                throw t
            }
        }
    }

    fun getTrustedKey(nodeId: NodeId): String? {
        checkOperative()
        return trustedKeys[nodeId.value]
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PeerDirectoryEntry Operations
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun savePeerDirectoryEntry(entry: PeerDirectoryEntry) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val prev = directoryEntries[entry.peerNodeId.value]
                directoryEntries[entry.peerNodeId.value] = entry
                try {
                    persistDirectoryEntries()
                } catch (t: Throwable) {
                    if (prev != null) {
                        directoryEntries[entry.peerNodeId.value] = prev
                    } else {
                        directoryEntries.remove(entry.peerNodeId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getPeerDirectoryEntry(peerNodeId: NodeId): PeerDirectoryEntry? {
        checkOperative()
        return directoryEntries[peerNodeId.value]
    }

    override suspend fun findPeers(
        aliasFilter: LocalAlias?,
        humanIdentityId: HumanIdentityId?,
        nodeIdPrefix: String?,
        verificationStatus: VerificationResult?
    ): List<PeerDirectoryEntry> {
        checkOperative()
        return directoryEntries.values.filter { entry ->
            (aliasFilter == null || entry.localAlias == aliasFilter) &&
            (verificationStatus == null || entry.verificationStatus == verificationStatus) &&
            (nodeIdPrefix == null || entry.peerNodeId.value.startsWith(nodeIdPrefix)) &&
            (humanIdentityId == null || isPeerBoundToHuman(entry.peerNodeId, humanIdentityId))
        }
    }

    private fun isPeerBoundToHuman(peerNodeId: NodeId, humanIdentityId: HumanIdentityId): Boolean {
        val active = findActiveBindingByPeerSync(peerNodeId)
        return active?.humanIdentityId == humanIdentityId
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HumanIdentity Operations
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun saveHumanIdentity(identity: HumanIdentity) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val prev = humanIdentities[identity.humanIdentityId.value]
                humanIdentities[identity.humanIdentityId.value] = identity
                try {
                    persistHumanIdentities()
                } catch (t: Throwable) {
                    if (prev != null) {
                        humanIdentities[identity.humanIdentityId.value] = prev
                    } else {
                        humanIdentities.remove(identity.humanIdentityId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getHumanIdentity(humanIdentityId: HumanIdentityId): HumanIdentity? {
        checkOperative()
        return humanIdentities[humanIdentityId.value]
    }

    override suspend fun listHumanIdentities(): List<HumanIdentity> {
        checkOperative()
        return humanIdentities.values.toList()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HumanNodeBinding Operations (Strict Invariant Protection)
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun saveBinding(binding: HumanNodeBinding) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                if (binding.state == BindingState.VERIFIED || binding.state == BindingState.TRUSTED_UNVERIFIED) {
                    val existingActive = findActiveBindingByPeerSync(binding.peerNodeId)
                    if (existingActive != null &&
                        existingActive.bindingId != binding.bindingId &&
                        existingActive.humanIdentityId != binding.humanIdentityId) {
                        throw LocalPeerIdentityError.BindingError.PeerAlreadyActivelyBound(
                            binding.peerNodeId,
                            existingActive.bindingId
                        )
                    }
                }

                val prev = bindings[binding.bindingId.value]
                bindings[binding.bindingId.value] = binding
                try {
                    persistBindings()
                } catch (t: Throwable) {
                    if (prev != null) {
                        bindings[binding.bindingId.value] = prev
                    } else {
                        bindings.remove(binding.bindingId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getBinding(bindingId: BindingId): HumanNodeBinding? {
        checkOperative()
        return bindings[bindingId.value]
    }

    override suspend fun findActiveBindingByPeer(peerNodeId: NodeId): HumanNodeBinding? {
        checkOperative()
        return findActiveBindingByPeerSync(peerNodeId)
    }

    private fun findActiveBindingByPeerSync(peerNodeId: NodeId): HumanNodeBinding? {
        return bindings.values.find {
            it.peerNodeId == peerNodeId &&
            (it.state == BindingState.VERIFIED || it.state == BindingState.TRUSTED_UNVERIFIED)
        }
    }

    override suspend fun findBindingsByHumanIdentity(humanIdentityId: HumanIdentityId): List<HumanNodeBinding> {
        checkOperative()
        return bindings.values.filter { it.humanIdentityId == humanIdentityId }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // VerificationSession Operations
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun saveVerificationSession(session: VerificationSession) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val prev = verificationSessions[session.verificationSessionId.value]
                verificationSessions[session.verificationSessionId.value] = session
                try {
                    persistVerificationSessions()
                } catch (t: Throwable) {
                    if (prev != null) {
                        verificationSessions[session.verificationSessionId.value] = prev
                    } else {
                        verificationSessions.remove(session.verificationSessionId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getVerificationSession(sessionId: VerificationSessionId): VerificationSession? {
        checkOperative()
        return verificationSessions[sessionId.value]
    }

    override suspend fun findNonTerminalVerificationSessions(): List<VerificationSession> {
        checkOperative()
        return verificationSessions.values.filter {
            it.state != VerificationState.VERIFIED &&
            it.state != VerificationState.REJECTED &&
            it.state != VerificationState.FAILED &&
            it.state != VerificationState.EXPIRED &&
            it.state != VerificationState.CANCELLED
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // VerificationEvidence Operations
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun saveVerificationEvidence(evidence: VerificationEvidence) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val prev = verificationEvidences[evidence.verificationEvidenceId.value]
                verificationEvidences[evidence.verificationEvidenceId.value] = evidence
                try {
                    persistVerificationEvidences()
                } catch (t: Throwable) {
                    if (prev != null) {
                        verificationEvidences[evidence.verificationEvidenceId.value] = prev
                    } else {
                        verificationEvidences.remove(evidence.verificationEvidenceId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getVerificationEvidence(evidenceId: VerificationEvidenceId): VerificationEvidence? {
        checkOperative()
        return verificationEvidences[evidenceId.value]
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Nonce Replay Protection
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun markVerificationNonceConsumed(nonce: String) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val wasAdded = consumedNonces.add(nonce)
                try {
                    persistConsumedNonces()
                } catch (t: Throwable) {
                    if (wasAdded) {
                        consumedNonces.remove(nonce)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun isVerificationNonceConsumed(nonce: String): Boolean {
        checkOperative()
        return consumedNonces.contains(nonce)
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Identity History Audit Log
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun appendIdentityHistory(entry: IdentityHistoryEntry) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                identityHistory.add(entry)
                try {
                    persistIdentityHistory()
                } catch (t: Throwable) {
                    identityHistory.remove(entry)
                    throw t
                }
            }
        }
    }

    override suspend fun findIdentityHistory(humanIdentityId: HumanIdentityId): List<IdentityHistoryEntry> {
        checkOperative()
        return identityHistory.filter { it.humanIdentityId == humanIdentityId }
    }

    override suspend fun listIdentityHistoryForPeer(peerNodeId: NodeId): List<IdentityHistoryEntry> {
        checkOperative()
        return identityHistory.filter { it.peerNodeId == peerNodeId }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Device Replacement & Migration
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun saveReplacementOperation(operation: DeviceReplacementOperation) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val prev = replacementOperations[operation.replacementOperationId.value]
                replacementOperations[operation.replacementOperationId.value] = operation
                try {
                    persistReplacementOperations()
                } catch (t: Throwable) {
                    if (prev != null) {
                        replacementOperations[operation.replacementOperationId.value] = prev
                    } else {
                        replacementOperations.remove(operation.replacementOperationId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getReplacementOperation(operationId: ReplacementOperationId): DeviceReplacementOperation? {
        checkOperative()
        return replacementOperations[operationId.value]
    }

    override suspend fun saveTrustMigrationPlan(plan: TrustMigrationPlan) {
        checkOperative()
        mutex.withLock {
            synchronized(storageLock) {
                val prev = migrationPlans[plan.trustMigrationPlanId.value]
                migrationPlans[plan.trustMigrationPlanId.value] = plan
                try {
                    persistMigrationPlans()
                } catch (t: Throwable) {
                    if (prev != null) {
                        migrationPlans[plan.trustMigrationPlanId.value] = prev
                    } else {
                        migrationPlans.remove(plan.trustMigrationPlanId.value)
                    }
                    throw t
                }
            }
        }
    }

    override suspend fun getTrustMigrationPlan(planId: TrustMigrationPlanId): TrustMigrationPlan? {
        checkOperative()
        return migrationPlans[planId.value]
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Transaction Support
    // ─────────────────────────────────────────────────────────────────────────

    override suspend fun <T> transaction(block: suspend () -> T): T {
        checkOperative()
        return mutex.withLock {
            val snapEntries = HashMap(directoryEntries)
            val snapHumans = HashMap(humanIdentities)
            val snapBindings = HashMap(bindings)
            val snapSessions = HashMap(verificationSessions)
            val snapEvidences = HashMap(verificationEvidences)
            val snapNonces = HashSet(consumedNonces)
            val snapHistory = ArrayList(identityHistory)
            val snapReplacements = HashMap(replacementOperations)
            val snapPlans = HashMap(migrationPlans)
            val snapKeys = HashMap(trustedKeys)

            try {
                block()
            } catch (t: Throwable) {
                synchronized(storageLock) {
                    directoryEntries.clear(); directoryEntries.putAll(snapEntries)
                    humanIdentities.clear(); humanIdentities.putAll(snapHumans)
                    bindings.clear(); bindings.putAll(snapBindings)
                    verificationSessions.clear(); verificationSessions.putAll(snapSessions)
                    verificationEvidences.clear(); verificationEvidences.putAll(snapEvidences)
                    consumedNonces.clear(); consumedNonces.addAll(snapNonces)
                    identityHistory.clear(); identityHistory.addAll(snapHistory)
                    replacementOperations.clear(); replacementOperations.putAll(snapReplacements)
                    migrationPlans.clear(); migrationPlans.putAll(snapPlans)
                    trustedKeys.clear(); trustedKeys.putAll(snapKeys)
                }
                throw t
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Atomic Persistence Implementations
    // ─────────────────────────────────────────────────────────────────────────

    private fun persistDirectoryEntries() {
        val arr = JVal.JArr(directoryEntries.values.map { entry ->
            JVal.JObj(mapOf(
                "peerNodeId" to JVal.JStr(entry.peerNodeId.value),
                "localAlias" to (entry.localAlias?.value?.let { JVal.JStr(it) } ?: JVal.JNull),
                "advertisedDisplayName" to (entry.advertisedDisplayName?.let { JVal.JStr(it) } ?: JVal.JNull),
                "advertisedDeviceName" to (entry.advertisedDeviceName?.let { JVal.JStr(it) } ?: JVal.JNull),
                "advertisedApplicationMetadata" to JVal.JObj(entry.advertisedApplicationMetadata.mapValues { JVal.JStr(it.value) }),
                "firstSeenAt" to JVal.JNum(entry.firstSeenAt),
                "lastSeenAt" to JVal.JNum(entry.lastSeenAt),
                "lastAuthenticatedAt" to (entry.lastAuthenticatedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "encounterCount" to JVal.JNum(entry.encounterCount),
                "verificationStatus" to (entry.verificationStatus?.name?.let { JVal.JStr(it) } ?: JVal.JNull),
                "currentBindingId" to (entry.currentBindingId?.value?.let { JVal.JStr(it) } ?: JVal.JNull),
                "trustStateSnapshot" to JVal.JStr(entry.trustStateSnapshot),
                "identityVersion" to JVal.JNum(entry.identityVersion),
                "createdAt" to JVal.JNum(entry.createdAt),
                "updatedAt" to JVal.JNum(entry.updatedAt)
            ))
        })
        durableWrite(storageDir, File(storageDir, "directory_entries.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistHumanIdentities() {
        val arr = JVal.JArr(humanIdentities.values.map { h ->
            JVal.JObj(mapOf(
                "humanIdentityId" to JVal.JStr(h.humanIdentityId.value),
                "localDisplayName" to JVal.JStr(h.localDisplayName),
                "localNotes" to (h.localNotes?.let { JVal.JStr(it) } ?: JVal.JNull),
                "state" to JVal.JStr(h.state.name),
                "createdAt" to JVal.JNum(h.createdAt),
                "updatedAt" to JVal.JNum(h.updatedAt)
            ))
        })
        durableWrite(storageDir, File(storageDir, "human_identities.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistBindings() {
        val arr = JVal.JArr(bindings.values.map { b ->
            JVal.JObj(mapOf(
                "bindingId" to JVal.JStr(b.bindingId.value),
                "humanIdentityId" to JVal.JStr(b.humanIdentityId.value),
                "peerNodeId" to JVal.JStr(b.peerNodeId.value),
                "state" to JVal.JStr(b.state.name),
                "verificationEvidenceIds" to JVal.JArr(b.verificationEvidenceIds.map { JVal.JStr(it.value) }),
                "trustEstablishmentMode" to JVal.JStr(b.trustEstablishmentMode.name),
                "createdAt" to JVal.JNum(b.createdAt),
                "confirmedAt" to (b.confirmedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "revokedAt" to (b.revokedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "revocationReason" to (b.revocationReason?.let { JVal.JStr(it) } ?: JVal.JNull),
                "replacedByBindingId" to (b.replacedByBindingId?.value?.let { JVal.JStr(it) } ?: JVal.JNull),
                "bindingVersion" to JVal.JNum(b.bindingVersion)
            ))
        })
        durableWrite(storageDir, File(storageDir, "bindings.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistVerificationSessions() {
        val arr = JVal.JArr(verificationSessions.values.map { s ->
            JVal.JObj(mapOf(
                "verificationSessionId" to JVal.JStr(s.verificationSessionId.value),
                "localNodeId" to JVal.JStr(s.localNodeId.value),
                "remoteNodeId" to JVal.JStr(s.remoteNodeId.value),
                "method" to JVal.JStr(s.method.name),
                "state" to JVal.JStr(s.state.name),
                "localNonce" to JVal.JStr(s.localNonce),
                "remoteNonce" to (s.remoteNonce?.let { JVal.JStr(it) } ?: JVal.JNull),
                "sessionBindingHash" to (s.sessionBindingHash?.let { JVal.JStr(it) } ?: JVal.JNull),
                "startedAt" to JVal.JNum(s.startedAt),
                "expiresAt" to JVal.JNum(s.expiresAt),
                "completedAt" to (s.completedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "failedAt" to (s.failedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "failureReason" to (s.failureReason?.let { JVal.JStr(it) } ?: JVal.JNull),
                "encounterId" to (s.encounterId?.let { JVal.JStr(it) } ?: JVal.JNull),
                "secureSessionId" to (s.secureSessionId?.let { JVal.JStr(it) } ?: JVal.JNull)
            ))
        })
        durableWrite(storageDir, File(storageDir, "verification_sessions.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistVerificationEvidences() {
        val arr = JVal.JArr(verificationEvidences.values.map { ev ->
            JVal.JObj(mapOf(
                "verificationEvidenceId" to JVal.JStr(ev.verificationEvidenceId.value),
                "verificationSessionId" to JVal.JStr(ev.verificationSessionId.value),
                "localNodeId" to JVal.JStr(ev.localNodeId.value),
                "remoteNodeId" to JVal.JStr(ev.remoteNodeId.value),
                "method" to JVal.JStr(ev.method.name),
                "result" to JVal.JStr(ev.result.name),
                "sessionBindingHash" to JVal.JStr(ev.sessionBindingHash),
                "transcriptHash" to JVal.JStr(ev.transcriptHash.value),
                "identityFingerprintRaw" to JVal.JStr(ev.identityFingerprint.raw),
                "identityFingerprintFormatted" to JVal.JStr(ev.identityFingerprint.formatted),
                "verifiedAt" to JVal.JNum(ev.verifiedAt),
                "evidenceVersion" to JVal.JNum(ev.evidenceVersion)
            ))
        })
        durableWrite(storageDir, File(storageDir, "verification_evidences.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistConsumedNonces() {
        val arr = JVal.JArr(consumedNonces.map { JVal.JStr(it) })
        durableWrite(storageDir, File(storageDir, "consumed_nonces.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistIdentityHistory() {
        val arr = JVal.JArr(identityHistory.map { h ->
            JVal.JObj(mapOf(
                "historyEntryId" to JVal.JStr(h.historyEntryId.value),
                "humanIdentityId" to (h.humanIdentityId?.value?.let { JVal.JStr(it) } ?: JVal.JNull),
                "peerNodeId" to JVal.JStr(h.peerNodeId.value),
                "bindingId" to (h.bindingId?.value?.let { JVal.JStr(it) } ?: JVal.JNull),
                "eventType" to JVal.JStr(h.eventType),
                "previousState" to (h.previousState?.let { JVal.JStr(it) } ?: JVal.JNull),
                "newState" to JVal.JStr(h.newState),
                "reason" to (h.reason?.let { JVal.JStr(it) } ?: JVal.JNull),
                "timestamp" to JVal.JNum(h.timestamp),
                "relatedEvidenceId" to (h.relatedEvidenceId?.value?.let { JVal.JStr(it) } ?: JVal.JNull),
                "relatedReplacementOperationId" to (h.relatedReplacementOperationId?.value?.let { JVal.JStr(it) } ?: JVal.JNull)
            ))
        })
        durableWrite(storageDir, File(storageDir, "identity_history.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistReplacementOperations() {
        val arr = JVal.JArr(replacementOperations.values.map { op ->
            JVal.JObj(mapOf(
                "replacementOperationId" to JVal.JStr(op.replacementOperationId.value),
                "humanIdentityId" to JVal.JStr(op.humanIdentityId.value),
                "oldPeerNodeId" to JVal.JStr(op.oldPeerNodeId.value),
                "newPeerNodeId" to JVal.JStr(op.newPeerNodeId.value),
                "state" to JVal.JStr(op.state.name),
                "initiatedAt" to JVal.JNum(op.initiatedAt),
                "confirmedAt" to (op.confirmedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "completedAt" to (op.completedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "trustMigrationPlanId" to (op.trustMigrationPlanId?.value?.let { JVal.JStr(it) } ?: JVal.JNull)
            ))
        })
        durableWrite(storageDir, File(storageDir, "replacement_operations.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistMigrationPlans() {
        val arr = JVal.JArr(migrationPlans.values.map { p ->
            JVal.JObj(mapOf(
                "trustMigrationPlanId" to JVal.JStr(p.trustMigrationPlanId.value),
                "oldPeerNodeId" to JVal.JStr(p.oldPeerNodeId.value),
                "newPeerNodeId" to JVal.JStr(p.newPeerNodeId.value),
                "sourceTrustState" to JVal.JStr(p.sourceTrustState),
                "proposedTrustState" to JVal.JStr(p.proposedTrustState),
                "selectedGrantIds" to JVal.JArr(p.selectedGrantIds.map { JVal.JStr(it) }),
                "state" to JVal.JStr(p.state),
                "createdAt" to JVal.JNum(p.createdAt),
                "confirmedAt" to (p.confirmedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "appliedAt" to (p.appliedAt?.let { JVal.JNum(it) } ?: JVal.JNull)
            ))
        })
        durableWrite(storageDir, File(storageDir, "migration_plans.json"), arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistTrustedKeys() {
        val obj = JVal.JObj(trustedKeys.mapValues { JVal.JStr(it.value) })
        durableWrite(storageDir, File(storageDir, "trusted_keys.json"), obj.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Load From Disk (Strict & Safe)
    // ─────────────────────────────────────────────────────────────────────────

    private fun loadAllFromDisk() {
        // 1. Directory Entries
        val entriesFile = File(storageDir, "directory_entries.json")
        val entriesText = durableReadOrNull(storageDir, entriesFile, fileOps)
        if (entriesText != null) {
            val parsed = JVal.parse(entriesText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(entriesFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(entriesFile, "STARTUP", "Expected JSON object")
                try {
                    val metaObj = obj["advertisedApplicationMetadata"].asObjOrNull()?.fields ?: emptyMap()
                    val metadata = metaObj.mapValues { it.value.asStr() }
                    val vStatusStr = obj["verificationStatus"].asStrOrNull()
                    val vStatus = if (vStatusStr != null) {
                        try {
                            VerificationResult.valueOf(vStatusStr)
                        } catch (e: Exception) {
                            throw DurableStateException(entriesFile, "STARTUP", "Invalid verificationStatus '$vStatusStr'", e)
                        }
                    } else null

                    val entry = PeerDirectoryEntry(
                        peerNodeId = NodeId(obj["peerNodeId"].asStr()),
                        localAlias = obj["localAlias"].asStrOrNull()?.let { LocalAlias(it) },
                        advertisedDisplayName = obj["advertisedDisplayName"].asStrOrNull(),
                        advertisedDeviceName = obj["advertisedDeviceName"].asStrOrNull(),
                        advertisedApplicationMetadata = metadata,
                        firstSeenAt = obj["firstSeenAt"].asLong(),
                        lastSeenAt = obj["lastSeenAt"].asLong(),
                        lastAuthenticatedAt = obj["lastAuthenticatedAt"].asLongOrNull(),
                        encounterCount = obj["encounterCount"].asLong(),
                        verificationStatus = vStatus,
                        currentBindingId = obj["currentBindingId"].asStrOrNull()?.let { BindingId(it) },
                        trustStateSnapshot = obj["trustStateSnapshot"].asStr(),
                        identityVersion = obj["identityVersion"].asLong(),
                        createdAt = obj["createdAt"].asLong(),
                        updatedAt = obj["updatedAt"].asLong()
                    )
                    directoryEntries[entry.peerNodeId.value] = entry
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(entriesFile, "STARTUP", "Corrupt directory entry: ${e.message}", e)
                }
            }
        }

        // 2. Human Identities
        val humanFile = File(storageDir, "human_identities.json")
        val humanText = durableReadOrNull(storageDir, humanFile, fileOps)
        if (humanText != null) {
            val parsed = JVal.parse(humanText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(humanFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(humanFile, "STARTUP", "Expected JSON object")
                try {
                    val stateStr = obj["state"].asStr()
                    val state = try {
                        HumanIdentityState.valueOf(stateStr)
                    } catch (e: Exception) {
                        throw DurableStateException(humanFile, "STARTUP", "Invalid HumanIdentityState '$stateStr'", e)
                    }
                    val h = HumanIdentity(
                        humanIdentityId = HumanIdentityId(obj["humanIdentityId"].asStr()),
                        localDisplayName = obj["localDisplayName"].asStr(),
                        localNotes = obj["localNotes"].asStrOrNull(),
                        state = state,
                        createdAt = obj["createdAt"].asLong(),
                        updatedAt = obj["updatedAt"].asLong()
                    )
                    humanIdentities[h.humanIdentityId.value] = h
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(humanFile, "STARTUP", "Corrupt human identity: ${e.message}", e)
                }
            }
        }

        // 3. Bindings
        val bindingsFile = File(storageDir, "bindings.json")
        val bindingsText = durableReadOrNull(storageDir, bindingsFile, fileOps)
        if (bindingsText != null) {
            val parsed = JVal.parse(bindingsText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(bindingsFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(bindingsFile, "STARTUP", "Expected JSON object")
                try {
                    val evIds = obj["verificationEvidenceIds"].asArrOrNull()?.map { VerificationEvidenceId(it.asStr()) } ?: emptyList()
                    val stateStr = obj["state"].asStr()
                    val state = try {
                        BindingState.valueOf(stateStr)
                    } catch (e: Exception) {
                        throw DurableStateException(bindingsFile, "STARTUP", "Invalid BindingState '$stateStr'", e)
                    }
                    val modeStr = obj["trustEstablishmentMode"].asStr()
                    val mode = try {
                        TrustEstablishmentMode.valueOf(modeStr)
                    } catch (e: Exception) {
                        throw DurableStateException(bindingsFile, "STARTUP", "Invalid TrustEstablishmentMode '$modeStr'", e)
                    }
                    val b = HumanNodeBinding(
                        bindingId = BindingId(obj["bindingId"].asStr()),
                        humanIdentityId = HumanIdentityId(obj["humanIdentityId"].asStr()),
                        peerNodeId = NodeId(obj["peerNodeId"].asStr()),
                        state = state,
                        verificationEvidenceIds = evIds,
                        trustEstablishmentMode = mode,
                        createdAt = obj["createdAt"].asLong(),
                        confirmedAt = obj["confirmedAt"].asLongOrNull(),
                        revokedAt = obj["revokedAt"].asLongOrNull(),
                        revocationReason = obj["revocationReason"].asStrOrNull(),
                        replacedByBindingId = obj["replacedByBindingId"].asStrOrNull()?.let { BindingId(it) },
                        bindingVersion = obj["bindingVersion"].asLong()
                    )
                    bindings[b.bindingId.value] = b
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(bindingsFile, "STARTUP", "Corrupt binding: ${e.message}", e)
                }
            }
        }

        // 4. Verification Sessions
        val sessionsFile = File(storageDir, "verification_sessions.json")
        val sessionsText = durableReadOrNull(storageDir, sessionsFile, fileOps)
        if (sessionsText != null) {
            val parsed = JVal.parse(sessionsText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(sessionsFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(sessionsFile, "STARTUP", "Expected JSON object")
                try {
                    val methodStr = obj["method"].asStr()
                    val method = try {
                        VerificationMethod.valueOf(methodStr)
                    } catch (e: Exception) {
                        throw DurableStateException(sessionsFile, "STARTUP", "Invalid VerificationMethod '$methodStr'", e)
                    }
                    val stateStr = obj["state"].asStr()
                    val state = try {
                        VerificationState.valueOf(stateStr)
                    } catch (e: Exception) {
                        throw DurableStateException(sessionsFile, "STARTUP", "Invalid VerificationState '$stateStr'", e)
                    }
                    val s = VerificationSession(
                        verificationSessionId = VerificationSessionId(obj["verificationSessionId"].asStr()),
                        localNodeId = NodeId(obj["localNodeId"].asStr()),
                        remoteNodeId = NodeId(obj["remoteNodeId"].asStr()),
                        method = method,
                        state = state,
                        localNonce = obj["localNonce"].asStr(),
                        remoteNonce = obj["remoteNonce"].asStrOrNull(),
                        sessionBindingHash = obj["sessionBindingHash"].asStrOrNull(),
                        startedAt = obj["startedAt"].asLong(),
                        expiresAt = obj["expiresAt"].asLong(),
                        completedAt = obj["completedAt"].asLongOrNull(),
                        failedAt = obj["failedAt"].asLongOrNull(),
                        failureReason = obj["failureReason"].asStrOrNull(),
                        encounterId = obj["encounterId"].asStrOrNull(),
                        secureSessionId = obj["secureSessionId"].asStrOrNull()
                    )
                    verificationSessions[s.verificationSessionId.value] = s
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(sessionsFile, "STARTUP", "Corrupt verification session: ${e.message}", e)
                }
            }
        }

        // 5. Verification Evidences
        val evidencesFile = File(storageDir, "verification_evidences.json")
        val evidencesText = durableReadOrNull(storageDir, evidencesFile, fileOps)
        if (evidencesText != null) {
            val parsed = JVal.parse(evidencesText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(evidencesFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(evidencesFile, "STARTUP", "Expected JSON object")
                try {
                    val methodStr = obj["method"].asStr()
                    val method = try {
                        VerificationMethod.valueOf(methodStr)
                    } catch (e: Exception) {
                        throw DurableStateException(evidencesFile, "STARTUP", "Invalid VerificationMethod '$methodStr'", e)
                    }
                    val resultStr = obj["result"].asStr()
                    val result = try {
                        VerificationResult.valueOf(resultStr)
                    } catch (e: Exception) {
                        throw DurableStateException(evidencesFile, "STARTUP", "Invalid VerificationResult '$resultStr'", e)
                    }
                    val ev = VerificationEvidence(
                        verificationEvidenceId = VerificationEvidenceId(obj["verificationEvidenceId"].asStr()),
                        verificationSessionId = VerificationSessionId(obj["verificationSessionId"].asStr()),
                        localNodeId = NodeId(obj["localNodeId"].asStr()),
                        remoteNodeId = NodeId(obj["remoteNodeId"].asStr()),
                        method = method,
                        result = result,
                        sessionBindingHash = obj["sessionBindingHash"].asStr(),
                        transcriptHash = VerificationTranscriptHash(obj["transcriptHash"].asStr()),
                        identityFingerprint = ReadableFingerprint(
                            raw = obj["identityFingerprintRaw"].asStr(),
                            formatted = obj["identityFingerprintFormatted"].asStr()
                        ),
                        verifiedAt = obj["verifiedAt"].asLong(),
                        evidenceVersion = obj["evidenceVersion"].asLong()
                    )
                    verificationEvidences[ev.verificationEvidenceId.value] = ev
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(evidencesFile, "STARTUP", "Corrupt verification evidence: ${e.message}", e)
                }
            }
        }

        // 6. Consumed Nonces
        val noncesFile = File(storageDir, "consumed_nonces.json")
        val noncesText = durableReadOrNull(storageDir, noncesFile, fileOps)
        if (noncesText != null) {
            val parsed = JVal.parse(noncesText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(noncesFile, "STARTUP", "Expected JSON array")
            consumedNonces.addAll(arr.map { it.asStr() })
        }

        // 7. Identity History
        val historyFile = File(storageDir, "identity_history.json")
        val historyText = durableReadOrNull(storageDir, historyFile, fileOps)
        if (historyText != null) {
            val parsed = JVal.parse(historyText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(historyFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(historyFile, "STARTUP", "Expected JSON object")
                try {
                    val entry = IdentityHistoryEntry(
                        historyEntryId = HistoryEntryId(obj["historyEntryId"].asStr()),
                        humanIdentityId = obj["humanIdentityId"].asStrOrNull()?.let { HumanIdentityId(it) },
                        peerNodeId = NodeId(obj["peerNodeId"].asStr()),
                        bindingId = obj["bindingId"].asStrOrNull()?.let { BindingId(it) },
                        eventType = obj["eventType"].asStr(),
                        previousState = obj["previousState"].asStrOrNull(),
                        newState = obj["newState"].asStr(),
                        reason = obj["reason"].asStrOrNull(),
                        timestamp = obj["timestamp"].asLong(),
                        relatedEvidenceId = obj["relatedEvidenceId"].asStrOrNull()?.let { VerificationEvidenceId(it) },
                        relatedReplacementOperationId = obj["relatedReplacementOperationId"].asStrOrNull()?.let { ReplacementOperationId(it) }
                    )
                    identityHistory.add(entry)
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(historyFile, "STARTUP", "Corrupt identity history: ${e.message}", e)
                }
            }
        }

        // 8. Replacement Operations
        val replacementsFile = File(storageDir, "replacement_operations.json")
        val replacementsText = durableReadOrNull(storageDir, replacementsFile, fileOps)
        if (replacementsText != null) {
            val parsed = JVal.parse(replacementsText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(replacementsFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(replacementsFile, "STARTUP", "Expected JSON object")
                try {
                    val stateStr = obj["state"].asStr()
                    val state = try {
                        DeviceReplacementState.valueOf(stateStr)
                    } catch (e: Exception) {
                        throw DurableStateException(replacementsFile, "STARTUP", "Invalid DeviceReplacementState '$stateStr'", e)
                    }
                    val op = DeviceReplacementOperation(
                        replacementOperationId = ReplacementOperationId(obj["replacementOperationId"].asStr()),
                        humanIdentityId = HumanIdentityId(obj["humanIdentityId"].asStr()),
                        oldPeerNodeId = NodeId(obj["oldPeerNodeId"].asStr()),
                        newPeerNodeId = NodeId(obj["newPeerNodeId"].asStr()),
                        state = state,
                        initiatedAt = obj["initiatedAt"].asLong(),
                        confirmedAt = obj["confirmedAt"].asLongOrNull(),
                        completedAt = obj["completedAt"].asLongOrNull(),
                        trustMigrationPlanId = obj["trustMigrationPlanId"].asStrOrNull()?.let { TrustMigrationPlanId(it) }
                    )
                    replacementOperations[op.replacementOperationId.value] = op
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(replacementsFile, "STARTUP", "Corrupt replacement operation: ${e.message}", e)
                }
            }
        }

        // 9. Migration Plans
        val plansFile = File(storageDir, "migration_plans.json")
        val plansText = durableReadOrNull(storageDir, plansFile, fileOps)
        if (plansText != null) {
            val parsed = JVal.parse(plansText)
            val arr = parsed.asArrOrNull() ?: throw DurableStateException(plansFile, "STARTUP", "Expected JSON array")
            for (item in arr) {
                val obj = item.asObjOrNull() ?: throw DurableStateException(plansFile, "STARTUP", "Expected JSON object")
                try {
                    val grantIds = obj["selectedGrantIds"].asArrOrNull()?.map { it.asStr() } ?: emptyList()
                    val plan = TrustMigrationPlan(
                        trustMigrationPlanId = TrustMigrationPlanId(obj["trustMigrationPlanId"].asStr()),
                        oldPeerNodeId = NodeId(obj["oldPeerNodeId"].asStr()),
                        newPeerNodeId = NodeId(obj["newPeerNodeId"].asStr()),
                        sourceTrustState = obj["sourceTrustState"].asStrOrNull() ?: "TRUSTED",
                        proposedTrustState = obj["proposedTrustState"].asStrOrNull() ?: "TRUSTED",
                        selectedGrantIds = grantIds,
                        state = obj["state"].asStrOrNull() ?: "PROPOSED",
                        createdAt = obj["createdAt"].asLong(),
                        confirmedAt = obj["confirmedAt"].asLongOrNull(),
                        appliedAt = obj["appliedAt"].asLongOrNull()
                    )
                    migrationPlans[plan.trustMigrationPlanId.value] = plan
                } catch (dse: DurableStateException) {
                    throw dse
                } catch (e: Exception) {
                    throw DurableStateException(plansFile, "STARTUP", "Corrupt migration plan: ${e.message}", e)
                }
            }
        }

        // 10. Trusted Keys
        val keysFile = File(storageDir, "trusted_keys.json")
        val keysText = durableReadOrNull(storageDir, keysFile, fileOps)
        if (keysText != null) {
            val parsed = JVal.parse(keysText)
            val obj = parsed.asObjOrNull() ?: throw DurableStateException(keysFile, "STARTUP", "Expected JSON object")
            for ((k, v) in obj.fields) {
                try {
                    NodeId(k) // Validate nodeId format
                    trustedKeys[k] = v.asStr()
                } catch (e: Exception) {
                    throw DurableStateException(keysFile, "STARTUP", "Corrupt trusted key entry '$k': ${e.message}", e)
                }
            }
        }
    }
}
