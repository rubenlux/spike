package spike.hybrid.transport.application

import spike.hybrid.transport.contracts.TransportOperationContext
import spike.hybrid.transport.contracts.TransportPolicyDecision
import spike.hybrid.transport.domain.LogicalLink
import spike.hybrid.transport.domain.LogicalLinkState
import spike.hybrid.transport.domain.TransportCapability
import spike.hybrid.transport.domain.TransportType

/**
 * Transport Policy Engine evaluating transport selection and upgrade recommendations (SPEC-006 §§28–29).
 */
class TransportPolicyEngine(
    val wifiDirectUpgradeThresholdBytes: Long = DEFAULT_WIFI_DIRECT_UPGRADE_THRESHOLD
) {

    companion object {
        const val DEFAULT_WIFI_DIRECT_UPGRADE_THRESHOLD: Long = 512 * 1024L // 512 KB (§69)
    }

    /**
     * Evaluates policy for transport selection and upgrade (§28, §29).
     */
    fun evaluate(
        link: LogicalLink,
        localCapabilities: List<TransportCapability>,
        remoteCapabilities: List<TransportCapability>,
        context: TransportOperationContext = TransportOperationContext(),
        hasActiveWifiDirectFailureBackoff: Boolean = false
    ): TransportPolicyDecision {
        val reasons = mutableListOf<String>()

        val localSupportsWifi = localCapabilities.any { it.transportType == TransportType.WIFI_DIRECT }
        val remoteSupportsWifi = remoteCapabilities.any { it.transportType == TransportType.WIFI_DIRECT }
        val bothSupportWifiDirect = localSupportsWifi && remoteSupportsWifi

        val payloadSize = context.expectedPayloadSize ?: 0L
        val payloadExceedsThreshold = payloadSize >= wifiDirectUpgradeThresholdBytes

        val canUpgradeState = link.state == LogicalLinkState.CONTROL_ONLY || link.state == LogicalLinkState.UPGRADING

        val upgradeRecommended = bothSupportWifiDirect &&
            payloadExceedsThreshold &&
            !hasActiveWifiDirectFailureBackoff &&
            canUpgradeState

        if (!bothSupportWifiDirect) {
            reasons.add("WIFI_DIRECT_NOT_MUTUALLY_SUPPORTED")
        }
        if (!payloadExceedsThreshold) {
            reasons.add("PAYLOAD_BELOW_UPGRADE_THRESHOLD")
        }
        if (hasActiveWifiDirectFailureBackoff) {
            reasons.add("WIFI_DIRECT_FAILURE_BACKOFF_ACTIVE")
        }
        if (upgradeRecommended) {
            reasons.add("WIFI_DIRECT_UPGRADE_RECOMMENDED")
        }

        val preferredDataTransport = if (upgradeRecommended || link.state == LogicalLinkState.HYBRID_ACTIVE) {
            TransportType.WIFI_DIRECT
        } else {
            TransportType.BLE
        }

        return TransportPolicyDecision(
            preferredControlTransport = TransportType.BLE,
            preferredDataTransport = preferredDataTransport,
            upgradeRecommended = upgradeRecommended,
            fallbackOrder = listOf(TransportType.BLE),
            reasonCodes = reasons,
            policyVersion = 1
        )
    }
}
