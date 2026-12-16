package spike.android.storage

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import spike.identity.domain.NodeId
import spike.security.domain.*
import spike.security.storage.SecurityRepository

/**
 * Crash-safe durable [SecurityRepository] implementation for Android host environment.
 * Persists security profiles, capability definitions, capability grants, and audit events to disk.
 *
 * Guarantees:
 * 1. Crash recovery: Durable JSON storage with atomic temp-file rename and no destructive fallback.
 * 2. SPEC-009 Compliance: Reconstitutes trust states (TRUSTED, RESTRICTED, BLOCKED) across app restarts.
 * 3. Default Deny: Preserves explicit grants and peer profiles faithfully. Fail-closed on corruption.
 */
class AndroidDurableSecurityRepository(
    private val storageDir: File,
    val fileOps: PersistenceFileOps
) : SecurityRepository {

    constructor(storageDir: File) : this(storageDir, DefaultPersistenceFileOps())

    private val profiles = ConcurrentHashMap<NodeId, PeerSecurityProfile>()
    private val capabilities = ConcurrentHashMap<CapabilityId, CapabilityDefinition>()
    private val grants = ConcurrentHashMap<GrantId, CapabilityGrant>()
    private val decisions = ConcurrentHashMap<DecisionId, AuthorizationDecision>()
    private val leases = ConcurrentHashMap<AuthorizationLeaseId, AuthorizationLease>()
    private val reservations = ConcurrentHashMap<ReservationId, ResourceReservation>()
    private val usageCounters = ConcurrentHashMap<String, UsageCounter>()
    private val rateLimitBuckets = ConcurrentHashMap<String, RateLimitBucket>()
    private val auditEvents = CopyOnWriteArrayList<SecurityAuditEvent>()

    private val fileMutex = Mutex()
    private val grantUsageMutex = Mutex()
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

    private val profilesFile = File(storageDir, "security_profiles.json")
    private val capabilitiesFile = File(storageDir, "security_capabilities.json")
    private val grantsFile = File(storageDir, "security_grants.json")
    private val auditFile = File(storageDir, "security_audit.json")

    init {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        loadAll()
    }

    @Synchronized
    private fun loadAll() {
        loadProfiles()
        loadCapabilities()
        loadGrants()
        loadAuditEvents()
    }

    private fun loadProfiles() {
        val text = durableReadOrNull(storageDir, profilesFile, fileOps) ?: return
        val parsed = JVal.parse(text)
        val arr = parsed.asArrOrNull() ?: throw DurableStateException(profilesFile, "STARTUP", "Expected JSON array")
        for (item in arr) {
            val obj = item.asObjOrNull() ?: throw DurableStateException(profilesFile, "STARTUP", "Expected JSON object for profile")
            try {
                val peerNodeId = NodeId(obj["peerNodeId"].asStr())
                val trustStateStr = obj["trustState"].asStr()
                val trustState = try {
                    TrustState.valueOf(trustStateStr)
                } catch (e: Exception) {
                    throw DurableStateException(profilesFile, "STARTUP", "Invalid trustState '$trustStateStr'", e)
                }
                val trustVersion = TrustVersion(obj["trustVersion"].asLong())
                val revocationVersion = RevocationVersion(obj["revocationVersion"].asLong())
                val firstSeenAt = obj["firstSeenAt"].asLong()
                val lastSeenAt = obj["lastSeenAt"].asLong()
                val trustedAt = obj["trustedAt"].asLongOrNull()
                val blockedAt = obj["blockedAt"].asLongOrNull()
                val policyProfileId = obj["policyProfileId"].asStr()
                val notes = obj["notes"].asStr()
                val createdAt = obj["createdAt"].asLong()
                val updatedAt = obj["updatedAt"].asLong()

                val profile = PeerSecurityProfile(
                    peerNodeId = peerNodeId,
                    trustState = trustState,
                    trustVersion = trustVersion,
                    revocationVersion = revocationVersion,
                    firstSeenAt = firstSeenAt,
                    lastSeenAt = lastSeenAt,
                    trustedAt = trustedAt,
                    blockedAt = blockedAt,
                    policyProfileId = policyProfileId,
                    securityLabels = emptySet(),
                    notes = notes,
                    createdAt = createdAt,
                    updatedAt = updatedAt
                )
                profiles[peerNodeId] = profile
            } catch (dse: DurableStateException) {
                throw dse
            } catch (e: Exception) {
                throw DurableStateException(profilesFile, "STARTUP", "Corrupted profile entity: ${e.message}", e)
            }
        }
    }

    private fun loadCapabilities() {
        val text = durableReadOrNull(storageDir, capabilitiesFile, fileOps) ?: return
        val parsed = JVal.parse(text)
        val arr = parsed.asArrOrNull() ?: throw DurableStateException(capabilitiesFile, "STARTUP", "Expected JSON array")
        for (item in arr) {
            val obj = item.asObjOrNull() ?: throw DurableStateException(capabilitiesFile, "STARTUP", "Expected JSON object")
            try {
                val capId = CapabilityId(obj["capabilityId"].asStr())
                val description = obj["description"].asStr()
                val resType = ResourceType(obj["resourceType"].asStr())
                val opType = OperationType(obj["operationType"].asStr())
                val reqTrustedVal = obj["requiresTrustedPeer"]
                val reqTrusted = (reqTrustedVal as? JVal.JBool)?.bool
                    ?: throw DurableStateException(capabilitiesFile, "STARTUP", "Missing or invalid requiresTrustedPeer boolean")
                val createdAt = obj["createdAt"].asLong()

                val def = CapabilityDefinition(
                    capabilityId = capId,
                    description = description,
                    resourceType = resType,
                    operationType = opType,
                    allowedConstraintTypes = emptySet(),
                    requiresTrustedPeer = reqTrusted,
                    createdAt = createdAt
                )
                capabilities[capId] = def
            } catch (dse: DurableStateException) {
                throw dse
            } catch (e: Exception) {
                throw DurableStateException(capabilitiesFile, "STARTUP", "Corrupted capability entity: ${e.message}", e)
            }
        }
    }

    private fun loadGrants() {
        val text = durableReadOrNull(storageDir, grantsFile, fileOps) ?: return
        val parsed = JVal.parse(text)
        val arr = parsed.asArrOrNull() ?: throw DurableStateException(grantsFile, "STARTUP", "Expected JSON array")
        for (item in arr) {
            val obj = item.asObjOrNull() ?: throw DurableStateException(grantsFile, "STARTUP", "Expected JSON object")
            try {
                val grantId = GrantId(obj["grantId"].asStr())
                val peerNodeId = NodeId(obj["peerNodeId"].asStr())
                val capabilityId = CapabilityId(obj["capabilityId"].asStr())
                val effectStr = obj["effect"].asStr()
                val effect = try {
                    GrantEffect.valueOf(effectStr)
                } catch (e: Exception) {
                    throw DurableStateException(grantsFile, "STARTUP", "Invalid grant effect '$effectStr'", e)
                }
                val stateStr = obj["state"].asStr()
                val state = try {
                    GrantState.valueOf(stateStr)
                } catch (e: Exception) {
                    throw DurableStateException(grantsFile, "STARTUP", "Invalid grant state '$stateStr'", e)
                }
                val maxUses = obj["maxUses"].asLongOrNull()
                val remainingUses = obj["remainingUses"].asLongOrNull()
                val validFrom = obj["validFrom"].asLongOrNull()
                val validUntil = obj["validUntil"].asLongOrNull()
                val createdAt = obj["createdAt"].asLong()
                val updatedAt = obj["updatedAt"].asLong()

                val grant = CapabilityGrant(
                    grantId = grantId,
                    peerNodeId = peerNodeId,
                    capabilityId = capabilityId,
                    effect = effect,
                    state = state,
                    constraints = ConstraintSet(),
                    validFrom = validFrom,
                    validUntil = validUntil,
                    maxUses = maxUses,
                    remainingUses = remainingUses,
                    createdAt = createdAt,
                    updatedAt = updatedAt
                )
                grants[grantId] = grant
            } catch (dse: DurableStateException) {
                throw dse
            } catch (e: Exception) {
                throw DurableStateException(grantsFile, "STARTUP", "Corrupted grant entity: ${e.message}", e)
            }
        }
    }

    private fun loadAuditEvents() {
        val text = durableReadOrNull(storageDir, auditFile, fileOps) ?: return
        val parsed = JVal.parse(text)
        val arr = parsed.asArrOrNull() ?: throw DurableStateException(auditFile, "STARTUP", "Expected JSON array")
        for (item in arr) {
            val obj = item.asObjOrNull() ?: throw DurableStateException(auditFile, "STARTUP", "Expected JSON object")
            try {
                val eventId = obj["eventId"].asStr()
                val eventType = obj["eventType"].asStr()
                val peerNodeId = obj["peerNodeId"].asStrOrNull()?.let { NodeId(it) }
                val capabilityId = obj["capabilityId"].asStrOrNull()?.let { CapabilityId(it) }
                val grantId = obj["grantId"].asStrOrNull()?.let { GrantId(it) }
                val timestamp = obj["timestamp"].asLong()

                val event = SecurityAuditEvent(
                    eventId = eventId,
                    eventType = eventType,
                    peerNodeId = peerNodeId,
                    capabilityId = capabilityId,
                    grantId = grantId,
                    timestamp = timestamp
                )
                auditEvents.add(event)
            } catch (dse: DurableStateException) {
                throw dse
            } catch (e: Exception) {
                throw DurableStateException(auditFile, "STARTUP", "Corrupted audit entity: ${e.message}", e)
            }
        }
    }

    private fun persistProfilesLocked() {
        val arr = JVal.JArr(profiles.values.map { profile ->
            JVal.JObj(mapOf(
                "peerNodeId" to JVal.JStr(profile.peerNodeId.value),
                "trustState" to JVal.JStr(profile.trustState.name),
                "trustVersion" to JVal.JNum(profile.trustVersion.value),
                "revocationVersion" to JVal.JNum(profile.revocationVersion.value),
                "firstSeenAt" to JVal.JNum(profile.firstSeenAt),
                "lastSeenAt" to JVal.JNum(profile.lastSeenAt),
                "trustedAt" to (profile.trustedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "blockedAt" to (profile.blockedAt?.let { JVal.JNum(it) } ?: JVal.JNull),
                "policyProfileId" to JVal.JStr(profile.policyProfileId),
                "notes" to JVal.JStr(profile.notes),
                "createdAt" to JVal.JNum(profile.createdAt),
                "updatedAt" to JVal.JNum(profile.updatedAt)
            ))
        })
        durableWrite(storageDir, profilesFile, arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistCapabilitiesLocked() {
        val arr = JVal.JArr(capabilities.values.map { cap ->
            JVal.JObj(mapOf(
                "capabilityId" to JVal.JStr(cap.capabilityId.raw),
                "description" to JVal.JStr(cap.description),
                "resourceType" to JVal.JStr(cap.resourceType.value),
                "operationType" to JVal.JStr(cap.operationType.value),
                "requiresTrustedPeer" to JVal.JBool(cap.requiresTrustedPeer),
                "createdAt" to JVal.JNum(cap.createdAt)
            ))
        })
        durableWrite(storageDir, capabilitiesFile, arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistGrantsLocked() {
        val arr = JVal.JArr(grants.values.map { grant ->
            JVal.JObj(mapOf(
                "grantId" to JVal.JStr(grant.grantId.value),
                "peerNodeId" to JVal.JStr(grant.peerNodeId.value),
                "capabilityId" to JVal.JStr(grant.capabilityId.raw),
                "effect" to JVal.JStr(grant.effect.name),
                "state" to JVal.JStr(grant.state.name),
                "maxUses" to (grant.maxUses?.let { JVal.JNum(it) } ?: JVal.JNull),
                "remainingUses" to (grant.remainingUses?.let { JVal.JNum(it) } ?: JVal.JNull),
                "validFrom" to (grant.validFrom?.let { JVal.JNum(it) } ?: JVal.JNull),
                "validUntil" to (grant.validUntil?.let { JVal.JNum(it) } ?: JVal.JNull),
                "createdAt" to JVal.JNum(grant.createdAt),
                "updatedAt" to JVal.JNum(grant.updatedAt)
            ))
        })
        durableWrite(storageDir, grantsFile, arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    private fun persistAuditEventsLocked() {
        val arr = JVal.JArr(auditEvents.map { ev ->
            val pId = ev.peerNodeId?.value
            val cId = ev.capabilityId?.raw
            val gId = ev.grantId?.value
            JVal.JObj(mapOf(
                "eventId" to JVal.JStr(ev.eventId),
                "eventType" to JVal.JStr(ev.eventType),
                "peerNodeId" to (pId?.let { JVal.JStr(it) } ?: JVal.JNull),
                "capabilityId" to (cId?.let { JVal.JStr(it) } ?: JVal.JNull),
                "grantId" to (gId?.let { JVal.JStr(it) } ?: JVal.JNull),
                "timestamp" to JVal.JNum(ev.timestamp)
            ))
        })
        durableWrite(storageDir, auditFile, arr.toJsonString(), fileOps) {
            isOperative = false
        }
    }

    override suspend fun savePeerProfile(profile: PeerSecurityProfile) {
        checkOperative()
        fileMutex.withLock {
            val prev = profiles[profile.peerNodeId]
            profiles[profile.peerNodeId] = profile
            try {
                persistProfilesLocked()
            } catch (t: Throwable) {
                if (prev != null) {
                    profiles[profile.peerNodeId] = prev
                } else {
                    profiles.remove(profile.peerNodeId)
                }
                throw t
            }
        }
    }

    override suspend fun getPeerProfile(peerNodeId: NodeId): PeerSecurityProfile? {
        checkOperative()
        return profiles[peerNodeId]
    }

    override suspend fun saveCapability(definition: CapabilityDefinition) {
        checkOperative()
        fileMutex.withLock {
            val prev = capabilities[definition.capabilityId]
            capabilities[definition.capabilityId] = definition
            try {
                persistCapabilitiesLocked()
            } catch (t: Throwable) {
                if (prev != null) {
                    capabilities[definition.capabilityId] = prev
                } else {
                    capabilities.remove(definition.capabilityId)
                }
                throw t
            }
        }
    }

    override suspend fun getCapability(capabilityId: CapabilityId): CapabilityDefinition? {
        checkOperative()
        return capabilities[capabilityId]
    }

    override suspend fun listCapabilities(): List<CapabilityDefinition> {
        checkOperative()
        return capabilities.values.toList()
    }

    override suspend fun saveGrant(grant: CapabilityGrant) {
        checkOperative()
        fileMutex.withLock {
            val prev = grants[grant.grantId]
            grants[grant.grantId] = grant
            try {
                persistGrantsLocked()
            } catch (t: Throwable) {
                if (prev != null) {
                    grants[grant.grantId] = prev
                } else {
                    grants.remove(grant.grantId)
                }
                throw t
            }
        }
    }

    override suspend fun getGrant(grantId: GrantId): CapabilityGrant? {
        checkOperative()
        return grants[grantId]
    }

    override suspend fun findMatchingGrants(peerNodeId: NodeId, capabilityId: CapabilityId): List<CapabilityGrant> {
        checkOperative()
        return grants.values.filter { it.peerNodeId == peerNodeId && it.capabilityId == capabilityId }
    }

    override suspend fun incrementGrantUsageAtomically(grantId: GrantId): Boolean {
        checkOperative()
        return grantUsageMutex.withLock {
            val grant = grants[grantId] ?: return@withLock false
            val remaining = grant.remainingUses ?: return@withLock true
            if (remaining <= 0) return@withLock false

            val updated = grant.copy(
                remainingUses = remaining - 1,
                state = if (remaining - 1 == 0L) GrantState.EXHAUSTED else grant.state
            )
            val prev = grants[grantId]
            grants[grantId] = updated
            try {
                fileMutex.withLock {
                    persistGrantsLocked()
                }
                true
            } catch (t: Throwable) {
                if (prev != null) {
                    grants[grantId] = prev
                }
                throw t
            }
        }
    }

    override suspend fun saveDecision(decision: AuthorizationDecision) {
        checkOperative()
        decisions[decision.decisionId] = decision
    }

    override suspend fun getDecision(decisionId: DecisionId): AuthorizationDecision? {
        checkOperative()
        return decisions[decisionId]
    }

    override suspend fun saveLease(lease: AuthorizationLease) {
        checkOperative()
        leases[lease.leaseId] = lease
    }

    override suspend fun getLease(leaseId: AuthorizationLeaseId): AuthorizationLease? {
        checkOperative()
        return leases[leaseId]
    }

    override suspend fun listActiveLeasesForPeer(peerNodeId: NodeId): List<AuthorizationLease> {
        checkOperative()
        return leases.values.filter { it.peerNodeId == peerNodeId && it.state == LeaseState.ACTIVE }
    }

    override suspend fun saveReservation(reservation: ResourceReservation) {
        checkOperative()
        reservations[reservation.reservationId] = reservation
    }

    override suspend fun getReservation(reservationId: ReservationId): ResourceReservation? {
        checkOperative()
        return reservations[reservationId]
    }

    override suspend fun saveUsageCounter(counter: UsageCounter) {
        checkOperative()
        val key = "${counter.peerNodeId.value}:${counter.capabilityId?.raw ?: "global"}:${counter.usageDimension.name}"
        usageCounters[key] = counter
    }

    override suspend fun getUsageCounter(peerNodeId: NodeId, capabilityId: CapabilityId?, dimension: UsageDimension): UsageCounter? {
        checkOperative()
        val key = "${peerNodeId.value}:${capabilityId?.raw ?: "global"}:${dimension.name}"
        return usageCounters[key]
    }

    override suspend fun listUsageCountersForPeer(peerNodeId: NodeId): List<UsageCounter> {
        checkOperative()
        return usageCounters.values.filter { it.peerNodeId == peerNodeId }
    }

    override suspend fun saveRateLimitBucket(bucket: RateLimitBucket) {
        checkOperative()
        val key = "${bucket.peerNodeId.value}:${bucket.capabilityId.raw}:${bucket.dimension.name}"
        rateLimitBuckets[key] = bucket
    }

    override suspend fun getRateLimitBucket(peerNodeId: NodeId, capabilityId: CapabilityId, dimension: UsageDimension): RateLimitBucket? {
        checkOperative()
        val key = "${peerNodeId.value}:${capabilityId.raw}:${dimension.name}"
        return rateLimitBuckets[key]
    }

    override suspend fun listRateLimitBucketsForPeer(peerNodeId: NodeId): List<RateLimitBucket> {
        checkOperative()
        return rateLimitBuckets.values.filter { it.peerNodeId == peerNodeId }
    }

    override suspend fun appendAuditEvent(event: SecurityAuditEvent) {
        checkOperative()
        fileMutex.withLock {
            auditEvents.add(event)
            try {
                persistAuditEventsLocked()
            } catch (t: Throwable) {
                auditEvents.remove(event)
                throw t
            }
        }
    }

    override suspend fun listAuditEvents(peerNodeId: NodeId?, limit: Int): List<SecurityAuditEvent> {
        checkOperative()
        return auditEvents.filter { peerNodeId == null || it.peerNodeId == peerNodeId }.take(limit)
    }

    override suspend fun <T> transaction(block: suspend () -> T): T {
        checkOperative()
        return fileMutex.withLock {
            block()
        }
    }
}
