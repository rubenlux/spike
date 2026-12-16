package spike.transports.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import spike.hybrid.transport.domain.HybridTransportError

/**
 * Native Android BLE Platform Driver using BluetoothGatt & BluetoothLeAdvertiser (SPEC-006 §75).
 *
 * Architectural Decision: GATT vs. L2CAP Connection-Oriented Channels (CoC):
 * ----------------------------------------------------------------------------
 * In Spiker's hybrid transport architecture (SPEC-006 §§9.3, 24, 75), BLE serves strictly
 * as the offline Control Plane (neighbor discovery, capability exchange, mutual binding handshake,
 * and fallback signaling for small payloads < 4 KB). Bulk data transfer is offloaded to Wi-Fi Direct.
 *
 * While Android 10+ (API 29+) introduced L2CAP CoC sockets (via BluetoothDevice.createInsecureL2capChannel),
 * GATT is chosen as the primary normative BLE transport implementation for the following reasons:
 * 1. Universality: GATT is supported uniformly across 100% of target Android devices (API 21+).
 * 2. Discovery Coupling: BLE discovery operates via GATT Service UUIDs advertised in LE Advertising frames.
 *    L2CAP CoC does not eliminate GATT because PSM (Protocol Service Multiplexer) discovery still requires
 *    either a GATT characteristic read or custom manufacturer service data.
 * 3. MTU-Framing Adequacy: With negotiated ATT MTU of up to 517 bytes and [GattFrameCodec] fragmentation,
 *    GATT handles Spiker's 4096-byte control frame requirements with minimal latency (< 50ms).
 * 4. Stability: Vendor Bluetooth firmware stacks frequently exhibit kernel panics or connection drops with
 *    L2CAP CoC before Android 12, whereas GATT connection pools are battle-tested across manufacturers.
 */
@Suppress("DEPRECATION", "OPT_IN_USAGE")
class AndroidBlePlatformDriver(
    private val context: Context,
    private val bluetoothAdapterProvider: () -> BluetoothAdapter? = {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val permissionChecker: (String) -> Boolean = { perm ->
        context.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
) : BlePlatformDriver {

    companion object {
        val DEFAULT_SERVICE_UUID: UUID = UUID.fromString("0000fee0-0000-1000-8000-00805f9b34fb")
        val WRITE_CHAR_UUID: UUID = UUID.fromString("0000fee1-0000-1000-8000-00805f9b34fb")
        val NOTIFY_CHAR_UUID: UUID = UUID.fromString("0000fee2-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        val CCCD_ENABLE_NOTIFICATION: ByteArray = byteArrayOf(0x01, 0x00)
        val CCCD_DISABLE: ByteArray = byteArrayOf(0x00, 0x00)

        internal fun validateAdapterAvailability(
            adapter: BluetoothAdapter?,
            isEnabled: Boolean = adapter?.isEnabled == true,
            hasAdvertiser: Boolean = adapter?.bluetoothLeAdvertiser != null
        ) {
            if (adapter == null) {
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Bluetooth is not supported on this device")
            }
            if (!isEnabled) {
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Bluetooth adapter is disabled")
            }
            if (!hasAdvertiser) {
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "Bluetooth LE advertising is not supported on this device"
                )
            }
        }

        internal fun validateScannerAvailability(
            adapter: BluetoothAdapter?,
            isEnabled: Boolean = adapter?.isEnabled == true,
            hasScanner: Boolean = adapter?.bluetoothLeScanner != null
        ) {
            if (adapter == null) {
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Bluetooth is not supported on this device")
            }
            if (!isEnabled) {
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Bluetooth adapter is disabled")
            }
            if (!hasScanner) {
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                    "Bluetooth LE scanning is not supported or scanner unavailable on this device"
                )
            }
        }

        internal fun formatScanFailureReason(errorCode: Int): String = when (errorCode) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "Scan already started (SCAN_FAILED_ALREADY_STARTED: 1)"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "App registration failed (SCAN_FAILED_APPLICATION_REGISTRATION_FAILED: 2)"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "Internal Bluetooth stack error (SCAN_FAILED_INTERNAL_ERROR: 3)"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "BLE scanning feature unsupported (SCAN_FAILED_FEATURE_UNSUPPORTED: 4)"
            else -> "BLE scan failed with error code $errorCode"
        }

        internal fun handleScanResultInternal(
            deviceAddress: String,
            deviceName: String?,
            rssi: Int,
            serviceUuid: String?,
            timestampMs: Long = System.currentTimeMillis()
        ): BleDiscoveredPeer {
            return BleDiscoveredPeer(
                address = deviceAddress,
                name = deviceName,
                rssi = rssi,
                serviceUuid = serviceUuid,
                timestampMs = timestampMs
            )
        }
    }

    private val driverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeServers = ConcurrentHashMap<String, AndroidGattServerChannel>()
    private val isScanning = AtomicBoolean(false)
    private var activeScanCallback: ScanCallback? = null
    private var scanTimeoutJob: Job? = null
    private val scanMutex = Mutex()

    override suspend fun connectChannel(targetAddress: String, timeoutMs: Long): BleChannel = withTimeout(timeoutMs) {
        val sdkInt = sdkIntProvider()
        AndroidBluetoothPermissions.checkPermissions(sdkInt, isServer = false, permissionChecker)

        val adapter = bluetoothAdapterProvider()
            ?: throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Bluetooth is not supported on this device")

        if (!adapter.isEnabled) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Bluetooth adapter is disabled")
        }

        val device: BluetoothDevice = try {
            adapter.getRemoteDevice(targetAddress)
        } catch (e: Exception) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Invalid BLE address: $targetAddress")
        }

        val channel = AndroidGattClientChannel(context, device, DEFAULT_SERVICE_UUID, sdkIntProvider)
        channel.connect(timeoutMs)
        channel
    }

    override suspend fun startServer(serviceUuid: String): BleServerChannel {
        val sdkInt = sdkIntProvider()
        AndroidBluetoothPermissions.checkPermissions(sdkInt, isServer = true, permissionChecker)

        val adapter = bluetoothAdapterProvider()
        validateAdapterAvailability(adapter)

        val uuid = try {
            UUID.fromString(serviceUuid)
        } catch (e: Exception) {
            DEFAULT_SERVICE_UUID
        }

        // Close and remove any existing active server for this UUID before opening a new one
        activeServers.remove(serviceUuid)?.close()

        val server = AndroidGattServerChannel(context, adapter!!, uuid, sdkIntProvider)
        try {
            server.start()
        } catch (e: Exception) {
            server.close()
            throw e
        }
        activeServers[serviceUuid] = server
        return server
    }

    override fun stopServer(serviceUuid: String) {
        activeServers.remove(serviceUuid)?.close()
    }

    override suspend fun startScan(
        serviceUuid: String,
        timeoutMs: Long,
        onPeerDiscovered: (BleDiscoveredPeer) -> Unit,
        onError: ((String) -> Unit)?,
        onTimeout: (() -> Unit)?
    ) {
        val sdkInt = sdkIntProvider()
        try {
            AndroidBluetoothPermissions.checkPermissions(sdkInt, isServer = false, permissionChecker)
        } catch (e: Exception) {
            val msg = e.message ?: "Bluetooth permission check failed"
            onError?.invoke(msg)
            throw e
        }

        val adapter = bluetoothAdapterProvider()
        try {
            validateScannerAvailability(adapter)
        } catch (e: Exception) {
            val msg = e.message ?: "Bluetooth scanner check failed"
            onError?.invoke(msg)
            throw e
        }

        scanMutex.withLock {
            if (isScanning.get()) {
                // Prevent duplicate scan initiation
                return
            }

            val scanner = adapter?.bluetoothLeScanner
            if (scanner == null) {
                val err = "BluetoothLeScanner is null"
                onError?.invoke(err)
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(err)
            }

            val filterUuid = try {
                UUID.fromString(serviceUuid)
            } catch (_: Exception) {
                DEFAULT_SERVICE_UUID
            }

            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(filterUuid))
                .build()

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    result?.let { r ->
                        val device = r.device ?: return
                        val address = device.address ?: return
                        val name = device.name ?: r.scanRecord?.deviceName
                        val peer = handleScanResultInternal(
                            deviceAddress = address,
                            deviceName = name,
                            rssi = r.rssi,
                            serviceUuid = serviceUuid,
                            timestampMs = System.currentTimeMillis()
                        )
                        onPeerDiscovered(peer)
                    }
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                    results?.forEach { r ->
                        val device = r.device ?: return@forEach
                        val address = device.address ?: return@forEach
                        val name = device.name ?: r.scanRecord?.deviceName
                        val peer = handleScanResultInternal(
                            deviceAddress = address,
                            deviceName = name,
                            rssi = r.rssi,
                            serviceUuid = serviceUuid,
                            timestampMs = System.currentTimeMillis()
                        )
                        onPeerDiscovered(peer)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    val reason = formatScanFailureReason(errorCode)
                    stopScan()
                    onError?.invoke(reason)
                }
            }

            try {
                scanner.startScan(listOf(filter), settings, callback)
                activeScanCallback = callback
                isScanning.set(true)
            } catch (e: Exception) {
                val msg = "Failed to start BLE scanner: ${e.message}"
                onError?.invoke(msg)
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(msg)
            }

            if (timeoutMs > 0) {
                scanTimeoutJob?.cancel()
                scanTimeoutJob = driverScope.launch {
                    delay(timeoutMs)
                    if (isScanning.get()) {
                        stopScan()
                        onTimeout?.invoke()
                    }
                }
            }
        }
    }

    override fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        if (isScanning.compareAndSet(true, false)) {
            val callback = activeScanCallback
            activeScanCallback = null
            if (callback != null) {
                try {
                    val adapter = bluetoothAdapterProvider()
                    adapter?.bluetoothLeScanner?.stopScan(callback)
                } catch (_: Exception) {
                    // Safe cleanup: ignore scanner stop exceptions during shutdown
                }
            }
        }
    }
}

/**
 * Client-side GATT channel connecting to a remote BLE peripheral.
 */
@Suppress("DEPRECATION", "OPT_IN_USAGE")
class AndroidGattClientChannel(
    private val context: Context,
    private val device: BluetoothDevice,
    private val serviceUuid: UUID,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }
) : BleChannel {

    override val channelId: String = "ble-gatt-client-${device.address}"
    override val remoteAddress: String = device.address

    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isClosed = AtomicBoolean(false)
    private val currentMtu = AtomicInteger(23)
    private var lastRssi: Int? = null
    private var lastFailureReason: String? = null

    override val mtuBytes: Int get() = currentMtu.get()
    override val isOpen: Boolean get() = !isClosed.get()

    private val writeMutex = Mutex()
    private val incomingFrames = Channel<ByteArray>(Channel.UNLIMITED)
    private val reassembler = GattFrameReassembler()

    private var writeCompletionDeferred: CompletableDeferred<Unit>? = null
    private val connectDeferred = CompletableDeferred<Boolean>()

    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    companion object {
        internal fun determineMtuFallback(status: Int, negotiatedMtu: Int): Int {
            return if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu
            } else {
                23 // Default ATT MTU fallback
            }
        }
    }

    internal fun handleServicesDiscoveredInternal(
        status: Int,
        serviceFound: Boolean,
        charsFound: Boolean,
        requestMtuFn: () -> Boolean,
        initiateCccdFn: () -> Unit
    ): Boolean {
        if (status != BluetoothGatt.GATT_SUCCESS || !serviceFound || !charsFound) {
            failConnection("Service discovery failed: status=$status, serviceFound=$serviceFound, charsFound=$charsFound")
            return false
        }
        val mtuInitiated = try {
            requestMtuFn()
        } catch (_: Exception) {
            false
        }
        if (!mtuInitiated) {
            currentMtu.set(23)
            initiateCccdFn()
        }
        return true
    }

    internal fun handleMtuChangedInternal(
        status: Int,
        mtu: Int,
        initiateCccdFn: () -> Unit
    ) {
        currentMtu.set(determineMtuFallback(status, mtu))
        initiateCccdFn()
    }

    internal fun handleDescriptorWriteInternal(
        descriptorUuid: UUID,
        status: Int
    ): Boolean {
        if (descriptorUuid == AndroidBlePlatformDriver.CCCD_UUID) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (!connectDeferred.isCompleted) {
                    connectDeferred.complete(true)
                }
                return true
            } else {
                failConnection("CCCD descriptor write rejected with status $status")
                return false
            }
        }
        return false
    }

    internal fun handleIncomingPacketInternal(packet: ByteArray): ByteArray? {
        if (isClosed.get()) return null
        synchronized(reassembler) {
            val frame = reassembler.feed(packet)
            if (frame != null) {
                incomingFrames.trySend(frame)
            }
            return frame
        }
    }

    internal val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (isClosed.get()) return

            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("GATT connection state change failed with status $status (newState=$newState)")
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val discoveryStarted = gatt.discoverServices()
                if (!discoveryStarted) {
                    failConnection("Failed to initiate GATT service discovery")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                failConnection("GATT disconnected")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (isClosed.get()) return

            val service = if (status == BluetoothGatt.GATT_SUCCESS) gatt.getService(serviceUuid) else null
            val writeChar = service?.getCharacteristic(AndroidBlePlatformDriver.WRITE_CHAR_UUID)
            val notifyChar = service?.getCharacteristic(AndroidBlePlatformDriver.NOTIFY_CHAR_UUID)

            if (writeChar != null && notifyChar != null) {
                writeCharacteristic = writeChar
                notifyCharacteristic = notifyChar
            }

            handleServicesDiscoveredInternal(
                status = status,
                serviceFound = service != null,
                charsFound = writeChar != null && notifyChar != null,
                requestMtuFn = { gatt.requestMtu(517) },
                initiateCccdFn = {
                    if (notifyChar != null) {
                        initiateCccdSubscription(gatt, notifyChar)
                    }
                }
            )
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (isClosed.get()) return
            val notifyChar = notifyCharacteristic
            if (notifyChar == null) {
                failConnection("Notify characteristic missing during onMtuChanged")
                return
            }
            handleMtuChangedInternal(status, mtu) {
                initiateCccdSubscription(gatt, notifyChar)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (isClosed.get()) return
            handleDescriptorWriteInternal(descriptor.uuid, status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (isClosed.get()) return
            val deferred = writeCompletionDeferred
            writeCompletionDeferred = null
            if (status == BluetoothGatt.GATT_SUCCESS) {
                deferred?.complete(Unit)
            } else {
                deferred?.completeExceptionally(
                    HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                        "GATT characteristic write failed with status $status"
                    )
                )
            }
        }

        @Deprecated("Overrides deprecated member in BluetoothGattCallback")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (isClosed.get()) return
            if (sdkIntProvider() < 33) {
                if (characteristic.uuid == AndroidBlePlatformDriver.NOTIFY_CHAR_UUID) {
                    val packet = characteristic.value ?: return
                    handleIncomingPacketInternal(packet)
                }
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (isClosed.get()) return
            if (sdkIntProvider() >= 33) {
                if (characteristic.uuid == AndroidBlePlatformDriver.NOTIFY_CHAR_UUID) {
                    handleIncomingPacketInternal(value)
                }
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                lastRssi = rssi
            }
        }
    }

    private fun initiateCccdSubscription(gatt: BluetoothGatt, notifyChar: BluetoothGattCharacteristic) {
        if (isClosed.get()) return

        val notifEnabled = gatt.setCharacteristicNotification(notifyChar, true)
        if (!notifEnabled) {
            failConnection("Failed to setCharacteristicNotification for ${notifyChar.uuid}")
            return
        }

        val descriptor = notifyChar.getDescriptor(AndroidBlePlatformDriver.CCCD_UUID)
        if (descriptor == null) {
            failConnection("CCCD descriptor ${AndroidBlePlatformDriver.CCCD_UUID} not found")
            return
        }

        descriptor.value = AndroidBlePlatformDriver.CCCD_ENABLE_NOTIFICATION
        val writeInitiated = try {
            gatt.writeDescriptor(descriptor)
        } catch (e: Exception) {
            false
        }

        if (!writeInitiated) {
            failConnection("Failed to initiate writeDescriptor for CCCD on $remoteAddress")
        }
    }

    private fun failConnection(reason: String) {
        lastFailureReason = reason
        if (!connectDeferred.isCompleted) {
            connectDeferred.complete(false)
        }
        close()
    }

    suspend fun connect(timeoutMs: Long) {
        val gatt = try {
            device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            close()
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to initiate connectGatt to $remoteAddress: ${e.message}"
            )
        }
        bluetoothGatt = gatt

        val success = try {
            withTimeout(timeoutMs) { connectDeferred.await() }
        } catch (e: Exception) {
            close()
            throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                "Timeout connecting to BLE GATT peripheral $remoteAddress after ${timeoutMs}ms"
            )
        }

        if (!success || writeCharacteristic == null) {
            val err = lastFailureReason ?: "Service or characteristic not ready"
            close()
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to establish BLE GATT channel with $remoteAddress ($err)"
            )
        }
    }

    override suspend fun write(bytes: ByteArray): Unit = writeMutex.withLock {
        if (!isOpen) throw IllegalStateException("BLE channel is closed")
        val gatt = bluetoothGatt ?: throw IllegalStateException("GATT not connected")
        val char = writeCharacteristic ?: throw IllegalStateException("Write characteristic not found")

        val maxPayloadPerPacket = maxOf(20, currentMtu.get() - 3)
        val packets = GattFrameCodec.fragment(bytes, maxPayloadPerPacket)

        for (packet in packets) {
            val deferred = CompletableDeferred<Unit>()
            writeCompletionDeferred = deferred

            char.value = packet
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            val initiated = gatt.writeCharacteristic(char)
            if (!initiated) {
                writeCompletionDeferred = null
                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Failed to initiate GATT characteristic write")
            }
            try {
                withTimeout(5000L) { deferred.await() }
            } catch (e: Exception) {
                writeCompletionDeferred = null
                throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                    "Timeout waiting for characteristic write completion"
                )
            }
        }
    }

    override suspend fun read(): ByteArray {
        if (!isOpen && incomingFrames.isEmpty) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("BLE channel closed by remote peer")
        }
        return try {
            incomingFrames.receive()
        } catch (e: Exception) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("BLE channel read failed: ${e.message}")
        }
    }

    override fun getRssi(): Int? {
        bluetoothGatt?.readRemoteRssi()
        return lastRssi
    }

    override fun close() {
        if (isClosed.compareAndSet(false, true)) {
            if (!connectDeferred.isCompleted) {
                connectDeferred.complete(false)
            }
            writeCompletionDeferred?.cancel()
            writeCompletionDeferred = null
            connectionScope.cancel()
            incomingFrames.close()
            try {
                bluetoothGatt?.disconnect()
                bluetoothGatt?.close()
            } catch (_: Exception) {}
            bluetoothGatt = null
        }
    }
}

/**
 * Server-side GATT channel accepting inbound client connections and publishing the Spiker service.
 */
@Suppress("DEPRECATION", "OPT_IN_USAGE")
class AndroidGattServerChannel(
    private val context: Context,
    private val adapter: BluetoothAdapter,
    val uuid: UUID,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }
) : BleServerChannel {

    override val serviceUuid: String = uuid.toString()

    private val isClosed = AtomicBoolean(false)
    private val acceptedChannels = Channel<BleChannel>(Channel.BUFFERED)

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    private val serviceAddedDeferred = CompletableDeferred<Int>()
    private val advertiseDeferred = CompletableDeferred<Boolean>()

    private val notifyCharacteristic = BluetoothGattCharacteristic(
        AndroidBlePlatformDriver.NOTIFY_CHAR_UUID,
        BluetoothGattCharacteristic.PROPERTY_NOTIFY,
        BluetoothGattCharacteristic.PERMISSION_READ
    ).apply {
        addDescriptor(
            BluetoothGattDescriptor(
                AndroidBlePlatformDriver.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_WRITE or BluetoothGattDescriptor.PERMISSION_READ
            )
        )
    }

    private val writeCharacteristic = BluetoothGattCharacteristic(
        AndroidBlePlatformDriver.WRITE_CHAR_UUID,
        BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
        BluetoothGattCharacteristic.PERMISSION_WRITE
    )

    private val activeClientChannels = ConcurrentHashMap<String, ServerClientSession>()

    internal class ServerClientSession(
        val device: BluetoothDevice? = null,
        val deviceAddress: String = device?.address ?: "AA:BB:CC:DD:EE:FF",
        val reassembler: GattFrameReassembler = GattFrameReassembler(),
        val incomingFrames: Channel<ByteArray> = Channel(Channel.UNLIMITED),
        val effectiveMtu: AtomicInteger = AtomicInteger(23),
        val notificationsSubscribed: AtomicBoolean = AtomicBoolean(false)
    ) {
        @Volatile
        var notificationDeferred: CompletableDeferred<Int>? = null
    }

    companion object {
        internal fun formatAdvertiseFailureReason(errorCode: Int): String {
            return when (errorCode) {
                AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> "DATA_TOO_LARGE"
                AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "TOO_MANY_ADVERTISERS"
                AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> "ALREADY_STARTED"
                AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "INTERNAL_ERROR"
                AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "FEATURE_UNSUPPORTED"
                else -> "ERROR_CODE_$errorCode"
            }
        }

        internal fun validateAndHandleCccdWrite(
            descriptorUuid: UUID,
            offset: Int,
            value: ByteArray?,
            session: ServerClientSession?
        ): Int {
            if (descriptorUuid != AndroidBlePlatformDriver.CCCD_UUID) {
                return BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
            }
            if (offset != 0) {
                return BluetoothGatt.GATT_INVALID_OFFSET
            }
            if (value == null) {
                return BluetoothGatt.GATT_FAILURE
            }
            val isEnable = value.contentEquals(AndroidBlePlatformDriver.CCCD_ENABLE_NOTIFICATION)
            val isDisable = value.contentEquals(AndroidBlePlatformDriver.CCCD_DISABLE)
            if (!isEnable && !isDisable) {
                return BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
            }
            if (session == null) {
                return BluetoothGatt.GATT_FAILURE
            }
            session.notificationsSubscribed.set(isEnable)
            return BluetoothGatt.GATT_SUCCESS
        }
    }

    internal val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            if (!advertiseDeferred.isCompleted) {
                advertiseDeferred.complete(true)
            }
        }

        override fun onStartFailure(errorCode: Int) {
            val reason = formatAdvertiseFailureReason(errorCode)
            if (!advertiseDeferred.isCompleted) {
                advertiseDeferred.completeExceptionally(
                    HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                        "BLE advertising failed: $reason (code $errorCode)"
                    )
                )
            }
        }
    }

    internal val serverCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (service.uuid == uuid) {
                if (!serviceAddedDeferred.isCompleted) {
                    serviceAddedDeferred.complete(status)
                }
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (isClosed.get()) return

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val session = ServerClientSession(device = device, deviceAddress = device.address)
                activeClientChannels[device.address] = session

                val channel = object : BleChannel {
                    override val channelId: String = "ble-gatt-server-${device.address}"
                    override val remoteAddress: String = device.address
                    override val mtuBytes: Int get() = session.effectiveMtu.get()
                    override val isOpen: Boolean get() = !isClosed.get() && activeClientChannels.containsKey(device.address)

                    private val writeMutex = Mutex()

                    override suspend fun write(bytes: ByteArray): Unit = writeMutex.withLock {
                        if (!isOpen) throw IllegalStateException("Server channel closed")
                        if (!session.notificationsSubscribed.get()) {
                            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                                "Client ${device.address} has not enabled GATT notifications"
                            )
                        }
                        val maxPayload = maxOf(20, mtuBytes - 3)
                        val packets = GattFrameCodec.fragment(bytes, maxPayload)
                        val server = gattServer ?: throw IllegalStateException("GattServer not running")

                        for (packet in packets) {
                            val deferred = CompletableDeferred<Int>()
                            session.notificationDeferred = deferred

                            notifyCharacteristic.value = packet
                            val initiated = try {
                                server.notifyCharacteristicChanged(device, notifyCharacteristic, false)
                            } catch (e: Exception) {
                                session.notificationDeferred = null
                                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                                    "Exception sending notification to ${device.address}: ${e.message}"
                                )
                            }
                            if (!initiated) {
                                session.notificationDeferred = null
                                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                                    "Bluetooth stack rejected GATT notification to ${device.address}"
                                )
                            }
                            val notifStatus = try {
                                withTimeout(5000L) { deferred.await() }
                            } catch (e: Exception) {
                                throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                                    "Timeout awaiting onNotificationSent from ${device.address}"
                                )
                            } finally {
                                session.notificationDeferred = null
                            }
                            if (notifStatus != BluetoothGatt.GATT_SUCCESS) {
                                throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                                    "GATT notification to ${device.address} failed with status $notifStatus"
                                )
                            }
                        }
                    }

                    override suspend fun read(): ByteArray {
                        if (!isOpen && session.incomingFrames.isEmpty) {
                            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Client disconnected")
                        }
                        return session.incomingFrames.receive()
                    }

                    override fun getRssi(): Int? = null

                    override fun close() {
                        activeClientChannels.remove(device.address)
                        session.notificationsSubscribed.set(false)
                        session.incomingFrames.close()
                    }
                }

                acceptedChannels.trySend(channel)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val session = activeClientChannels.remove(device.address)
                session?.notificationsSubscribed?.set(false)
                session?.incomingFrames?.close()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val session = activeClientChannels[device.address]
            session?.effectiveMtu?.set(mtu)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val session = activeClientChannels[device.address]
            session?.notificationDeferred?.complete(status)
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val server = gattServer
            if (server == null || isClosed.get()) return

            if (characteristic.uuid != AndroidBlePlatformDriver.WRITE_CHAR_UUID) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                }
                return
            }

            if (offset != 0) {
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                }
                return
            }

            if (responseNeeded) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }

            if (value != null) {
                val session = activeClientChannels[device.address]
                if (session != null) {
                    synchronized(session.reassembler) {
                        val completeFrame = session.reassembler.feed(value)
                        if (completeFrame != null) {
                            session.incomingFrames.trySend(completeFrame)
                        }
                    }
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val server = gattServer
            if (server == null || isClosed.get()) return

            val session = activeClientChannels[device.address]
            val status = validateAndHandleCccdWrite(descriptor.uuid, offset, value, session)
            if (responseNeeded) {
                val respValue = if (status == BluetoothGatt.GATT_SUCCESS) value else null
                server.sendResponse(device, requestId, status, offset, respValue)
            }
        }
    }

    suspend fun start(registrationTimeoutMs: Long = 5000L, advertiseTimeoutMs: Long = 5000L) {
        val adv = adapter.bluetoothLeAdvertiser
            ?: throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Bluetooth LE advertising is not supported on this device"
            )
        advertiser = adv

        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("BluetoothManager is not available")
        val server = manager.openGattServer(context, serverCallback)
            ?: throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure("Failed to open BluetoothGattServer")
        gattServer = server

        val service = BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(writeCharacteristic)
        service.addCharacteristic(notifyCharacteristic)

        val serviceInitiated = server.addService(service)
        if (!serviceInitiated) {
            close()
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to initiate addService for GATT server"
            )
        }

        val serviceStatus = try {
            withTimeout(registrationTimeoutMs) { serviceAddedDeferred.await() }
        } catch (e: Exception) {
            close()
            throw HybridTransportError.EstablishmentError.PhysicalConnectionTimeout(
                "Timeout waiting for GATT service registration for UUID $uuid after ${registrationTimeoutMs}ms"
            )
        }

        if (serviceStatus != BluetoothGatt.GATT_SUCCESS) {
            close()
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "GATT service registration failed with status $serviceStatus"
            )
        }

        if (isClosed.get()) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "GATT server channel closed prior to advertising"
            )
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(uuid))
            .setIncludeDeviceName(false)
            .build()

        try {
            adv.startAdvertising(settings, data, advertiseCallback)
            withTimeout(advertiseTimeoutMs) { advertiseDeferred.await() }
        } catch (e: Exception) {
            close()
            if (e is HybridTransportError) throw e
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Failed to start BLE advertising: ${e.message}"
            )
        }
    }

    override val isOpen: Boolean get() = !isClosed.get()

    override suspend fun accept(timeoutMs: Long): BleChannel = withTimeout(timeoutMs) {
        acceptedChannels.receive()
    }

    override fun stopAdvertising() {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {}
        advertiser = null
    }

    override fun close() {
        if (isClosed.compareAndSet(false, true)) {
            if (!serviceAddedDeferred.isCompleted) {
                serviceAddedDeferred.complete(BluetoothGatt.GATT_FAILURE)
            }
            if (!advertiseDeferred.isCompleted) {
                advertiseDeferred.complete(false)
            }
            stopAdvertising()
            try {
                gattServer?.clearServices()
                gattServer?.close()
            } catch (_: Exception) {}
            gattServer = null
            acceptedChannels.close()
            activeClientChannels.values.forEach {
                it.notificationsSubscribed.set(false)
                it.incomingFrames.close()
            }
            activeClientChannels.clear()
        }
    }
}
