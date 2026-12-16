package spike.hybrid.transport.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import spike.encounter.domain.EncounterId
import spike.hybrid.transport.contracts.TransportOperationContext
import spike.hybrid.transport.domain.LogicalLink
import spike.hybrid.transport.domain.LogicalLinkId
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.TransportType
import spike.identity.domain.NodeId
import spike.secure.session.domain.SecureSessionId

class TransportPolicyEngineTest {

    private val engine = TransportPolicyEngine(wifiDirectUpgradeThresholdBytes = 100_000L) // 100 KB threshold

    private val link = LogicalLink(
        logicalLinkId = LogicalLinkId("ll-1"),
        localNodeId = NodeId("node:v1:sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
        remoteNodeId = NodeId("node:v1:sha256:fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"),
        encounterId = EncounterId("enc-1"),
        secureSessionId = SecureSessionId("sess-1"),
        state = LogicalLinkState.CONTROL_ONLY
    )

    private val bleCap = FakeTransportAdapter.defaultCapability(TransportType.BLE)
    private val wifiCap = FakeTransportAdapter.defaultCapability(TransportType.WIFI_DIRECT)

    @Test
    fun `recommends upgrade when both support wifi and payload exceeds threshold`() {
        val decision = engine.evaluate(
            link = link,
            localCapabilities = listOf(bleCap, wifiCap),
            remoteCapabilities = listOf(bleCap, wifiCap),
            context = TransportOperationContext(expectedPayloadSize = 200_000L)
        )

        assertTrue(decision.upgradeRecommended)
        assertEquals(TransportType.WIFI_DIRECT, decision.preferredDataTransport)
        assertEquals(TransportType.BLE, decision.preferredControlTransport)
        assertTrue(decision.reasonCodes.contains("WIFI_DIRECT_UPGRADE_RECOMMENDED"))
    }

    @Test
    fun `does not recommend upgrade when payload below threshold`() {
        val decision = engine.evaluate(
            link = link,
            localCapabilities = listOf(bleCap, wifiCap),
            remoteCapabilities = listOf(bleCap, wifiCap),
            context = TransportOperationContext(expectedPayloadSize = 50_000L)
        )

        assertFalse(decision.upgradeRecommended)
        assertEquals(TransportType.BLE, decision.preferredDataTransport)
        assertTrue(decision.reasonCodes.contains("PAYLOAD_BELOW_UPGRADE_THRESHOLD"))
    }

    @Test
    fun `does not recommend upgrade when remote does not support wifi`() {
        val decision = engine.evaluate(
            link = link,
            localCapabilities = listOf(bleCap, wifiCap),
            remoteCapabilities = listOf(bleCap),
            context = TransportOperationContext(expectedPayloadSize = 200_000L)
        )

        assertFalse(decision.upgradeRecommended)
        assertTrue(decision.reasonCodes.contains("WIFI_DIRECT_NOT_MUTUALLY_SUPPORTED"))
    }

    @Test
    fun `does not recommend upgrade when active failure backoff is present`() {
        val decision = engine.evaluate(
            link = link,
            localCapabilities = listOf(bleCap, wifiCap),
            remoteCapabilities = listOf(bleCap, wifiCap),
            context = TransportOperationContext(expectedPayloadSize = 200_000L),
            hasActiveWifiDirectFailureBackoff = true
        )

        assertFalse(decision.upgradeRecommended)
        assertTrue(decision.reasonCodes.contains("WIFI_DIRECT_FAILURE_BACKOFF_ACTIVE"))
    }
}
