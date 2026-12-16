package spike.transports.ble

/**
 * Discovered peer metadata detected during offline BLE scanning (SPEC-006 §75).
 * The Bluetooth MAC address is treated as an ephemeral transport locator (RPA), not a permanent identity.
 */
data class BleDiscoveredPeer(
    val address: String,
    val name: String? = null,
    val rssi: Int = 0,
    val serviceUuid: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Low-level platform driver interface for Bluetooth Low Energy (SPEC-006 §75).
 * Decouples the pure transport adapter from Android Bluetooth APIs (BluetoothGatt, L2CAP, BluetoothLeScanner).
 */
interface BlePlatformDriver {
    suspend fun connectChannel(targetAddress: String, timeoutMs: Long): BleChannel
    suspend fun startServer(serviceUuid: String): BleServerChannel
    fun stopServer(serviceUuid: String)

    /**
     * Initiates filtered BLE scanning for peers advertising the specified service UUID.
     *
     * @param serviceUuid 128-bit Service UUID to filter for (mandatory to comply with neverForLocation).
     * @param timeoutMs Duration after which scanning stops automatically (0 for no auto-timeout).
     * @param onPeerDiscovered Callback invoked whenever a matching advertisement is received.
     * @param onError Optional callback invoked if the scanner fails to start or encounters an error.
     * @param onTimeout Optional callback invoked when the scan completes via timeout without explicit cancellation.
     */
    suspend fun startScan(
        serviceUuid: String,
        timeoutMs: Long = 15_000L,
        onPeerDiscovered: (BleDiscoveredPeer) -> Unit,
        onError: ((String) -> Unit)? = null,
        onTimeout: (() -> Unit)? = null
    )

    /**
     * Stops any currently active BLE scan and cancels any pending timeout job.
     */
    fun stopScan()
}

/**
 * Bidirectional byte stream abstraction over a connected BLE channel (L2CAP CoC or GATT characteristic).
 */
interface BleChannel {
    val channelId: String
    val remoteAddress: String
    val mtuBytes: Int
    val isOpen: Boolean

    suspend fun write(bytes: ByteArray)
    suspend fun read(): ByteArray
    fun getRssi(): Int?
    fun close()
}

/**
 * Server endpoint for accepting inbound BLE connections.
 */
interface BleServerChannel {
    val serviceUuid: String
    val isOpen: Boolean

    suspend fun accept(timeoutMs: Long): BleChannel

    /**
     * Stops active BLE advertising beacons while keeping the GATT server and connected client channels open.
     */
    fun stopAdvertising() {}

    fun close()
}

