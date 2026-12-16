package spike.hybrid.transport.domain

/**
 * Value Objects for Hybrid Transport Orchestration Protocol (SPEC-006).
 */

data class LogicalLinkId(val value: String) {
    init {
        require(value.isNotBlank()) { "LogicalLinkId must not be blank" }
    }
}

data class PhysicalLinkId(val value: String) {
    init {
        require(value.isNotBlank()) { "PhysicalLinkId must not be blank" }
    }
}

data class UpgradeAttemptId(val value: String) {
    init {
        require(value.isNotBlank()) { "UpgradeAttemptId must not be blank" }
    }
}

data class TransportSwitchId(val value: String) {
    init {
        require(value.isNotBlank()) { "TransportSwitchId must not be blank" }
    }
}

data class TransportBindingId(val value: String) {
    init {
        require(value.isNotBlank()) { "TransportBindingId must not be blank" }
    }
}

data class TransportEpoch(val value: Long) : Comparable<TransportEpoch> {
    init {
        require(value >= 0L) { "TransportEpoch must be non-negative" }
    }

    fun next(): TransportEpoch {
        check(value < Long.MAX_VALUE) { "TransportEpoch overflow" }
        return TransportEpoch(value + 1L)
    }

    override fun compareTo(other: TransportEpoch): Int = value.compareTo(other.value)

    companion object {
        fun initial(): TransportEpoch = TransportEpoch(0L)
    }
}

enum class TransportType {
    BLE,
    WIFI_DIRECT,
    WIFI_AWARE,
    LAN,
    USB,
    NFC,
    WEBRTC,
    CUSTOM
}

enum class TransportRole {
    INITIATOR,
    ACCEPTOR,
    GROUP_OWNER,
    GROUP_CLIENT
}

enum class ThroughputClass {
    LOW,
    MEDIUM,
    HIGH,
    VERY_HIGH
}

enum class EnergyCostClass {
    LOW,
    MEDIUM,
    HIGH
}

enum class SetupLatencyClass {
    LOW,
    MEDIUM,
    HIGH
}

enum class HealthState {
    HEALTHY,
    DEGRADED,
    UNSTABLE,
    UNAVAILABLE
}

enum class BindingState {
    UNBOUND,
    BINDING_IN_PROGRESS,
    BOUND,
    BINDING_FAILED
}
