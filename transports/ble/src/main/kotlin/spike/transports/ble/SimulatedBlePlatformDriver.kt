package spike.transports.ble

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay

/**
 * In-memory simulated implementation of BlePlatformDriver for testing and local multi-node execution (SPEC-006 §75).
 * Explicitly distinguished from hardware platform drivers: simulates BLE channels over coroutine channels.
 */
class SimulatedBlePlatformDriver(
    var simulatedRssi: Int = -60,
    var simulatedDelayMs: Long = 0L,
    var shouldFailConnection: Boolean = false,
    var connectionFailureReason: String = "Simulated BLE hardware radio failure"
) : BlePlatformDriver {

    private val registeredServers = ConcurrentHashMap<String, SimulatedBleServerChannel>()
    private val channelPairs = ConcurrentHashMap<String, Pair<SimulatedBleChannel, SimulatedBleChannel>>()

    override suspend fun connectChannel(targetAddress: String, timeoutMs: Long): BleChannel {
        if (shouldFailConnection) {
            throw IllegalStateException(connectionFailureReason)
        }
        if (simulatedDelayMs > 0) {
            delay(simulatedDelayMs)
        }

        val server = registeredServers.values.find { it.isOpen }
            ?: throw IllegalStateException("No BLE server listening at target address $targetAddress")

        val clientToRemote = Channel<ByteArray>(Channel.UNLIMITED)
        val remoteToClient = Channel<ByteArray>(Channel.UNLIMITED)

        val clientChannel = SimulatedBleChannel(
            channelId = "ble-ch-cli-${System.currentTimeMillis()}",
            remoteAddress = targetAddress,
            incoming = remoteToClient,
            outgoing = clientToRemote,
            rssiProvider = { simulatedRssi }
        )

        val serverChannel = SimulatedBleChannel(
            channelId = "ble-ch-srv-${System.currentTimeMillis()}",
            remoteAddress = "local-initiator",
            incoming = clientToRemote,
            outgoing = remoteToClient,
            rssiProvider = { simulatedRssi }
        )

        server.enqueueChannel(serverChannel)
        return clientChannel
    }

    override suspend fun startServer(serviceUuid: String): BleServerChannel {
        registeredServers.remove(serviceUuid)?.close()
        val server = SimulatedBleServerChannel(serviceUuid)
        registeredServers[serviceUuid] = server
        return server
    }

    override fun stopServer(serviceUuid: String) {
        registeredServers.remove(serviceUuid)?.close()
    }

    private val isScanning = AtomicBoolean(false)
    private val simulatedPeers = java.util.concurrent.CopyOnWriteArrayList<BleDiscoveredPeer>()

    fun addSimulatedPeer(peer: BleDiscoveredPeer) {
        simulatedPeers.add(peer)
    }

    fun clearSimulatedPeers() {
        simulatedPeers.clear()
    }

    override suspend fun startScan(
        serviceUuid: String,
        timeoutMs: Long,
        onPeerDiscovered: (BleDiscoveredPeer) -> Unit,
        onError: ((String) -> Unit)?,
        onTimeout: (() -> Unit)?
    ) {
        if (shouldFailConnection) {
            onError?.invoke(connectionFailureReason)
            return
        }
        isScanning.set(true)
        var peerFound = false
        for (server in registeredServers.values) {
            if (server.serviceUuid == serviceUuid && server.isOpen) {
                peerFound = true
                onPeerDiscovered(
                    BleDiscoveredPeer(
                        address = "AA:BB:CC:DD:EE:01",
                        name = "Simulated Node A",
                        rssi = simulatedRssi,
                        serviceUuid = serviceUuid
                    )
                )
            }
        }
        for (peer in simulatedPeers) {
            if (peer.serviceUuid == null || peer.serviceUuid == serviceUuid) {
                peerFound = true
                onPeerDiscovered(peer)
            }
        }
        if (!peerFound && timeoutMs > 0) {
            delay(minOf(timeoutMs, 50L))
            if (isScanning.get()) {
                onTimeout?.invoke()
            }
        }
    }

    override fun stopScan() {
        isScanning.set(false)
    }

    /**
     * Creates a directly connected in-memory pair of BLE channels without requiring a server lookup.
     */
    fun createPairedChannels(addressA: String = "AA:BB:CC:DD:EE:01", addressB: String = "AA:BB:CC:DD:EE:02"): Pair<BleChannel, BleChannel> {
        val aToB = Channel<ByteArray>(Channel.UNLIMITED)
        val bToA = Channel<ByteArray>(Channel.UNLIMITED)

        val chA = SimulatedBleChannel(
            channelId = "ble-pair-a",
            remoteAddress = addressB,
            incoming = bToA,
            outgoing = aToB,
            rssiProvider = { simulatedRssi }
        )
        val chB = SimulatedBleChannel(
            channelId = "ble-pair-b",
            remoteAddress = addressA,
            incoming = aToB,
            outgoing = bToA,
            rssiProvider = { simulatedRssi }
        )
        return chA to chB
    }
}

class SimulatedBleChannel(
    override val channelId: String,
    override val remoteAddress: String,
    override val mtuBytes: Int = 185,
    private val incoming: Channel<ByteArray>,
    private val outgoing: Channel<ByteArray>,
    private val rssiProvider: () -> Int = { -60 }
) : BleChannel {

    private val closed = AtomicBoolean(false)
    override val isOpen: Boolean
        get() = !closed.get()

    override suspend fun write(bytes: ByteArray) {
        if (!isOpen) throw IllegalStateException("Channel $channelId is closed")
        outgoing.send(bytes.copyOf())
    }

    override suspend fun read(): ByteArray {
        if (!isOpen) throw IllegalStateException("Channel $channelId is closed")
        val received = incoming.receiveCatching().getOrNull()
        if (received == null) {
            closed.set(true)
            return byteArrayOf()
        }
        return received
    }

    override fun getRssi(): Int? = if (isOpen) rssiProvider() else null

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            incoming.close()
            outgoing.close()
        }
    }
}

class SimulatedBleServerChannel(
    override val serviceUuid: String
) : BleServerChannel {

    private val pendingChannels = Channel<BleChannel>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private val advertisingStopped = AtomicBoolean(false)

    override val isOpen: Boolean
        get() = !closed.get()

    val isAdvertising: Boolean
        get() = isOpen && !advertisingStopped.get()

    override fun stopAdvertising() {
        advertisingStopped.set(true)
    }

    fun enqueueChannel(channel: BleChannel) {
        if (isOpen) {
            pendingChannels.trySend(channel)
        }
    }

    override suspend fun accept(timeoutMs: Long): BleChannel {
        if (!isOpen) throw IllegalStateException("Server for $serviceUuid is closed")
        return pendingChannels.receiveCatching().getOrNull()
            ?: throw IllegalStateException("BLE server closed while waiting for connection")
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            stopAdvertising()
            pendingChannels.close()
        }
    }
}
