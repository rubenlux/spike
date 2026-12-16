package spike.hybrid.transport.contracts

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.domain.EnergyCostClass
import spike.hybrid.transport.domain.HealthState
import spike.hybrid.transport.domain.LogicalLink
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.PhysicalLink
import spike.hybrid.transport.domain.PhysicalLinkId
import spike.hybrid.transport.domain.SetupLatencyClass
import spike.hybrid.transport.domain.ThroughputClass
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportEpoch
import spike.hybrid.transport.domain.TransportHealthSnapshot
import spike.hybrid.transport.domain.TransportRole
import spike.hybrid.transport.domain.TransportSwitch
import spike.hybrid.transport.domain.TransportType
import spike.hybrid.transport.domain.TransportUpgradeAttempt
import spike.hybrid.transport.domain.UpgradeAttemptId
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

class HybridTransportContractsTest {

    private val localNodeId = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
    private val remoteNodeId = NodeId("node:v1:sha256:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
    private val logicalLinkId = LogicalLinkId("ll-contracts-1")
    private val physicalLinkId = PhysicalLinkId("phy-contracts-1")
    private val upgradeAttemptId = UpgradeAttemptId("up-contracts-1")
    private val encounterId = EncounterId("enc-contracts-1")
    private val sessionId = SecureSessionId("sess-contracts-1")

    @Test
    fun `TransportCapabilitiesFrame equality and content hashing`() {
        val nonce1 = byteArrayOf(1, 2, 3, 4)
        val nonce2 = byteArrayOf(1, 2, 3, 4)
        val nonce3 = byteArrayOf(9, 9, 9, 9)

        val frame1 = TransportCapabilitiesFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            nodeId = localNodeId,
            supportedTransports = listOf(TransportType.BLE, TransportType.WIFI_DIRECT),
            transportCapabilities = emptyList(),
            policyHints = mapOf("preferWifi" to "true"),
            capabilityNonce = nonce1
        )

        val frame2 = TransportCapabilitiesFrame(
            protocolVersion = 1,
            logicalLinkId = logicalLinkId,
            nodeId = localNodeId,
            supportedTransports = listOf(TransportType.BLE, TransportType.WIFI_DIRECT),
            transportCapabilities = emptyList(),
            policyHints = mapOf("preferWifi" to "true"),
            capabilityNonce = nonce2
        )

        val frame3 = frame1.copy(capabilityNonce = nonce3)

        assertEquals(frame1, frame2)
        assertEquals(frame1.hashCode(), frame2.hashCode())
        assertNotEquals(frame1, frame3)
        assertArrayEquals(nonce1, frame1.capabilityNonce)
    }

    @Test
    fun `WifiDirectRoleProposal equality and fields`() {
        val nonce1 = byteArrayOf(10, 20, 30)
        val nonce2 = byteArrayOf(10, 20, 30)

        val proposal1 = WifiDirectRoleProposal(
            upgradeAttemptId = upgradeAttemptId,
            logicalLinkId = logicalLinkId,
            proposerNodeId = localNodeId,
            proposedLocalRole = TransportRole.GROUP_OWNER,
            proposedRemoteRole = TransportRole.GROUP_CLIENT,
            roleScoreSummary = mapOf("battery" to "high"),
            proposalNonce = nonce1
        )

        val proposal2 = proposal1.copy(proposalNonce = nonce2)

        assertEquals(proposal1, proposal2)
        assertEquals(proposal1.hashCode(), proposal2.hashCode())
        assertEquals(TransportRole.GROUP_OWNER, proposal1.proposedLocalRole)
        assertEquals(TransportRole.GROUP_CLIENT, proposal1.proposedRemoteRole)
    }

    @Test
    fun `WifiDirectRoleAgreement with dispositions`() {
        val accept = WifiDirectRoleAgreement(
            upgradeAttemptId = upgradeAttemptId,
            disposition = RoleAgreementDisposition.ACCEPT,
            agreedLocalRole = TransportRole.GROUP_OWNER,
            agreedRemoteRole = TransportRole.GROUP_CLIENT
        )
        assertEquals(RoleAgreementDisposition.ACCEPT, accept.disposition)
        assertNull(accept.reason)

        val reject = WifiDirectRoleAgreement(
            upgradeAttemptId = upgradeAttemptId,
            disposition = RoleAgreementDisposition.REJECT,
            reason = "Role conflict"
        )
        assertEquals(RoleAgreementDisposition.REJECT, reject.disposition)
        assertEquals("Role conflict", reject.reason)
    }

    @Test
    fun `TransportPolicyDecision and TransportOperationContext`() {
        val context = TransportOperationContext(
            expectedPayloadSize = 10_000_000L,
            operationPriority = 1,
            energyPolicy = "BALANCED",
            userPolicyOverrides = emptyMap()
        )
        assertEquals(10_000_000L, context.expectedPayloadSize)

        val decision = TransportPolicyDecision(
            preferredControlTransport = TransportType.BLE,
            preferredDataTransport = TransportType.WIFI_DIRECT,
            upgradeRecommended = true,
            fallbackOrder = listOf(TransportType.BLE),
            reasonCodes = listOf("PAYLOAD_EXCEEDS_THRESHOLD")
        )
        assertTrue(decision.upgradeRecommended)
        assertEquals(TransportType.WIFI_DIRECT, decision.preferredDataTransport)
        assertEquals(TransportType.BLE, decision.preferredControlTransport)
    }

    @Test
    fun `EstablishmentRequest and EstablishmentResult`() {
        val request = EstablishmentRequest(
            upgradeAttemptId = upgradeAttemptId,
            logicalLinkId = logicalLinkId,
            targetNodeId = remoteNodeId,
            transportType = TransportType.WIFI_DIRECT,
            assignedRole = TransportRole.GROUP_CLIENT
        )
        assertEquals(TransportRole.GROUP_CLIENT, request.assignedRole)

        val resultSuccess = EstablishmentResult(
            isSuccess = true,
            transportReference = "192.168.49.1:8888",
            assignedRole = TransportRole.GROUP_CLIENT
        )
        assertTrue(resultSuccess.isSuccess)
        assertNull(resultSuccess.failureReason)

        val resultFailure = EstablishmentResult(
            isSuccess = false,
            failureReason = "Group creation timed out"
        )
        assertFalse(resultFailure.isSuccess)
        assertEquals("Group creation timed out", resultFailure.failureReason)
    }

    @Test
    fun `TransportBindHello and TransportBindProof byte array handling`() {
        val nonce = byteArrayOf(1, 1, 1, 1)
        val hello1 = TransportBindHello(
            bindingProtocolVersion = 1,
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportType = TransportType.WIFI_DIRECT,
            transportEpoch = TransportEpoch.initial(),
            senderNodeId = localNodeId,
            receiverNodeId = remoteNodeId,
            bindingNonce = nonce
        )
        val hello2 = hello1.copy(bindingNonce = byteArrayOf(1, 1, 1, 1))
        assertEquals(hello1, hello2)
        assertEquals(hello1.hashCode(), hello2.hashCode())

        val token = byteArrayOf(42, 43, 44, 45)
        val proof1 = TransportBindProof(
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = TransportEpoch.initial(),
            senderNodeId = localNodeId,
            bindingNonce = nonce,
            bindingToken = token
        )
        val proof2 = proof1.copy(bindingNonce = byteArrayOf(1, 1, 1, 1), bindingToken = byteArrayOf(42, 43, 44, 45))
        assertEquals(proof1, proof2)
        assertEquals(proof1.hashCode(), proof2.hashCode())

        val confirm = TransportBindConfirm(
            logicalLinkId = logicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            physicalLinkId = physicalLinkId,
            transportEpoch = TransportEpoch.initial(),
            senderNodeId = localNodeId,
            confirmed = true
        )
        assertTrue(confirm.confirmed)
        assertNull(confirm.failureReason)
    }

    @Test
    fun `DataPlaneRecord equality and field validation`() {
        val cipher = byteArrayOf(10, 11, 12)
        val tag = byteArrayOf(99, 100)

        val record1 = DataPlaneRecord(
            recordVersion = 1,
            logicalLinkId = logicalLinkId,
            physicalLinkId = physicalLinkId,
            transportEpoch = TransportEpoch(3L),
            keyEpoch = 0,
            sequenceNumber = 42L,
            streamType = 1,
            ciphertextLength = cipher.size,
            ciphertext = cipher,
            authenticationTag = tag
        )

        val record2 = record1.copy(
            ciphertext = byteArrayOf(10, 11, 12),
            authenticationTag = byteArrayOf(99, 100)
        )

        assertEquals(record1, record2)
        assertEquals(record1.hashCode(), record2.hashCode())
        assertEquals(42L, record1.sequenceNumber)
        assertEquals(TransportEpoch(3L), record1.transportEpoch)
    }

    @Test
    fun `TransportEventType contains all 37 normative events from SPEC-006`() {
        assertEquals(37, TransportEventType.values().size)
        assertTrue(TransportEventType.values().contains(TransportEventType.LOGICAL_LINK_CREATED))
        assertTrue(TransportEventType.values().contains(TransportEventType.TRANSPORT_CAPABILITIES_SENT))
        assertTrue(TransportEventType.values().contains(TransportEventType.TRANSPORT_BINDING_SUCCEEDED))
        assertTrue(TransportEventType.values().contains(TransportEventType.TRANSPORT_ACTIVATED))
        assertTrue(TransportEventType.values().contains(TransportEventType.LOGICAL_LINK_HYBRID_ACTIVE))
        assertTrue(TransportEventType.values().contains(TransportEventType.TRANSPORT_FALLBACK_COMPLETED))
        assertTrue(TransportEventType.values().contains(TransportEventType.TRANSPORT_SWITCH_COMPLETED))
    }

    @Test
    fun `TransportAdapterEventType contains all 6 adapter events from SPEC-006`() {
        assertEquals(6, TransportAdapterEventType.values().size)
        assertTrue(TransportAdapterEventType.values().contains(TransportAdapterEventType.ESTABLISHMENT_STARTED))
        assertTrue(TransportAdapterEventType.values().contains(TransportAdapterEventType.PEER_DISCOVERED))
        assertTrue(TransportAdapterEventType.values().contains(TransportAdapterEventType.ROLE_ASSIGNED))
        assertTrue(TransportAdapterEventType.values().contains(TransportAdapterEventType.PHYSICAL_CONNECTED))
        assertTrue(TransportAdapterEventType.values().contains(TransportAdapterEventType.CONNECTION_FAILED))
        assertTrue(TransportAdapterEventType.values().contains(TransportAdapterEventType.CONNECTION_LOST))
    }

    @Test
    fun `TransportEvent and TransportAdapterEvent construction`() {
        val event = TransportEvent(
            eventId = "evt-1",
            eventType = TransportEventType.TRANSPORT_ACTIVATED,
            logicalLinkId = logicalLinkId,
            physicalLinkId = physicalLinkId,
            upgradeAttemptId = upgradeAttemptId,
            metadata = mapOf("key" to "value")
        )
        assertEquals("evt-1", event.eventId)
        assertEquals(TransportEventType.TRANSPORT_ACTIVATED, event.eventType)
        assertEquals("value", event.metadata["key"])

        val adapterEvent = TransportAdapterEvent(
            eventType = TransportAdapterEventType.PHYSICAL_CONNECTED,
            transportType = TransportType.WIFI_DIRECT,
            transportReference = "192.168.49.1:8888",
            assignedRole = TransportRole.GROUP_CLIENT
        )
        assertEquals(TransportAdapterEventType.PHYSICAL_CONNECTED, adapterEvent.eventType)
        assertEquals(TransportType.WIFI_DIRECT, adapterEvent.transportType)
    }

    @Test
    fun `mock fake implementation of contracts compiles and functions cleanly`() = runBlocking {
        var closedConnection = false
        var sentData: ByteArray? = null

        val fakeConnection = object : PhysicalTransportConnection {
            override val connectionId: String = "conn-fake-1"
            override val physicalLinkId: PhysicalLinkId = this@HybridTransportContractsTest.physicalLinkId
            override val transportType: TransportType = TransportType.WIFI_DIRECT
            override val transportReference: String = "fake://wifi-endpoint"
            override val isOpen: Boolean = true

            override suspend fun send(data: ByteArray) {
                sentData = data
            }

            override suspend fun receive(): ByteArray = byteArrayOf(1, 2, 3)

            override fun getHealth(): TransportHealthSnapshot = TransportHealthSnapshot(
                transportType = TransportType.WIFI_DIRECT,
                physicalLinkId = physicalLinkId,
                state = HealthState.HEALTHY
            )

            override fun close() {
                closedConnection = true
            }
        }

        fakeConnection.send(byteArrayOf(9, 8, 7))
        assertArrayEquals(byteArrayOf(9, 8, 7), sentData)
        assertArrayEquals(byteArrayOf(1, 2, 3), fakeConnection.receive())
        assertEquals(HealthState.HEALTHY, fakeConnection.getHealth().state)
        fakeConnection.close()
        assertTrue(closedConnection)

        // Validate TransportAdapter contract implementation
        val fakeCapability = TransportCapability(
            transportType = TransportType.WIFI_DIRECT,
            protocolVersion = 1,
            roleCapabilities = setOf(TransportRole.GROUP_OWNER, TransportRole.GROUP_CLIENT),
            maxFrameSize = 65535,
            estimatedThroughputClass = ThroughputClass.HIGH,
            energyCostClass = EnergyCostClass.HIGH,
            setupLatencyClass = SetupLatencyClass.MEDIUM,
            supportsControlPlane = false,
            supportsDataPlane = true,
            supportsBidirectionalTraffic = true,
            supportsPersistentConnection = true
        )

        val fakeAdapter = object : TransportAdapter {
            override val transportType: TransportType = TransportType.WIFI_DIRECT
            override val capabilities: TransportCapability = fakeCapability

            override suspend fun establish(request: EstablishmentRequest): PhysicalTransportConnection = fakeConnection
            override suspend fun accept(request: EstablishmentRequest): PhysicalTransportConnection = fakeConnection
            override suspend fun openChannel(reference: String): PhysicalTransportConnection = fakeConnection
            override suspend fun send(connection: PhysicalTransportConnection, data: ByteArray) = connection.send(data)
            override suspend fun receive(connection: PhysicalTransportConnection): ByteArray = connection.receive()
            override fun getHealth(connection: PhysicalTransportConnection): TransportHealthSnapshot? = connection.getHealth()
            override fun close(connection: PhysicalTransportConnection) = connection.close()
            override fun subscribeEvents(listener: TransportAdapterEventListener) {}
        }

        assertEquals(TransportType.WIFI_DIRECT, fakeAdapter.transportType)
        assertEquals(65535, fakeAdapter.capabilities.maxFrameSize)

        val conn = fakeAdapter.openChannel("fake://ref")
        assertEquals("conn-fake-1", conn.connectionId)
    }
}
