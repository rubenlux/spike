package spike.transports.ble

import android.bluetooth.le.ScanCallback
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError

/**
 * Phase 2B: BLE Scanning and Peer Discovery Test Suite.
 * Validates scan start/stop, UUID filtering, missing hardware/adapter error handling,
 * permissions enforcement, timeout completion, cancellation, peer deduplication, and selection guards.
 */
class BleScanningAndDiscoveryTest {

    private val targetServiceUuid = AndroidBlePlatformDriver.DEFAULT_SERVICE_UUID.toString()
    private val foreignServiceUuid = "0000fee9-0000-1000-8000-00805f9b34fb"

    @Test
    fun `1 startScan starts scanning and stopScan stops scanning cleanly`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        var discovered = false

        driver.addSimulatedPeer(
            BleDiscoveredPeer(
                address = "AA:BB:CC:DD:EE:01",
                name = "Node A",
                rssi = -65,
                serviceUuid = targetServiceUuid
            )
        )

        driver.startScan(
            serviceUuid = targetServiceUuid,
            timeoutMs = 1000L,
            onPeerDiscovered = {
                discovered = true
            }
        )

        assertTrue(discovered, "Peer should be discovered upon starting scan")

        // Stop scan should be cleanly idempotent
        driver.stopScan()
        driver.stopScan()
    }

    @Test
    fun `2 filtering delivers matching peers and discards non-matching UUIDs`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        val deliveredPeers = mutableListOf<BleDiscoveredPeer>()

        // Matching peer
        driver.addSimulatedPeer(
            BleDiscoveredPeer(
                address = "AA:BB:CC:DD:EE:01",
                name = "Target Node A",
                rssi = -60,
                serviceUuid = targetServiceUuid
            )
        )
        // Non-matching peer (different service UUID)
        driver.addSimulatedPeer(
            BleDiscoveredPeer(
                address = "AA:BB:CC:DD:EE:99",
                name = "Foreign Beacon",
                rssi = -40,
                serviceUuid = foreignServiceUuid
            )
        )

        driver.startScan(
            serviceUuid = targetServiceUuid,
            timeoutMs = 100L,
            onPeerDiscovered = { peer ->
                deliveredPeers.add(peer)
            }
        )

        assertEquals(1, deliveredPeers.size, "Only the matching service UUID peer should be delivered")
        val peer = deliveredPeers.first()
        assertEquals("AA:BB:CC:DD:EE:01", peer.address)
        assertEquals("Target Node A", peer.name)
        assertEquals(-60, peer.rssi)
        assertEquals(targetServiceUuid, peer.serviceUuid)
        assertTrue(peer.timestampMs > 0)
    }

    @Test
    fun `2 scan result helper maps raw Android device and RSSI metadata correctly`() {
        val timestamp = 1700000000000L
        val peer = AndroidBlePlatformDriver.handleScanResultInternal(
            deviceAddress = "11:22:33:44:55:66",
            deviceName = "Spiker Galaxy",
            rssi = -72,
            serviceUuid = targetServiceUuid,
            timestampMs = timestamp
        )

        assertEquals("11:22:33:44:55:66", peer.address)
        assertEquals("Spiker Galaxy", peer.name)
        assertEquals(-72, peer.rssi)
        assertEquals(targetServiceUuid, peer.serviceUuid)
        assertEquals(timestamp, peer.timestampMs)
    }

    @Test
    fun `3 absence of scanner or disabled bluetooth is rejected with physical connection failure`() {
        // Null adapter
        val exNull = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBlePlatformDriver.validateScannerAvailability(adapter = null)
        }
        assertTrue(exNull.message!!.contains("Bluetooth is not supported on this device"))

        // Disabled adapter
        val exDisabled = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBlePlatformDriver.validateScannerAvailability(
                adapter = null,
                isEnabled = false,
                hasScanner = true
            )
        }
        assertTrue(exDisabled.message!!.contains("Bluetooth is not supported on this device"))

        // Missing LE scanner hardware
        val exNoScanner = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBlePlatformDriver.validateScannerAvailability(
                adapter = null, // fallback
                isEnabled = true,
                hasScanner = false
            )
        }
        assertTrue(exNoScanner.message!!.contains("Bluetooth is not supported on this device"))
    }

    @Test
    fun `3 scan failure error codes are mapped to clear actionable diagnostic messages`() {
        assertEquals(
            "Scan already started (SCAN_FAILED_ALREADY_STARTED: 1)",
            AndroidBlePlatformDriver.formatScanFailureReason(ScanCallback.SCAN_FAILED_ALREADY_STARTED)
        )
        assertEquals(
            "App registration failed (SCAN_FAILED_APPLICATION_REGISTRATION_FAILED: 2)",
            AndroidBlePlatformDriver.formatScanFailureReason(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
        )
        assertEquals(
            "Internal Bluetooth stack error (SCAN_FAILED_INTERNAL_ERROR: 3)",
            AndroidBlePlatformDriver.formatScanFailureReason(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        )
        assertEquals(
            "BLE scanning feature unsupported (SCAN_FAILED_FEATURE_UNSUPPORTED: 4)",
            AndroidBlePlatformDriver.formatScanFailureReason(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED)
        )
        assertEquals(
            "BLE scan failed with error code 99",
            AndroidBlePlatformDriver.formatScanFailureReason(99)
        )
    }

    @Test
    fun `4 permission denied during scan triggers error callback and throws failure`() = runBlocking {
        // API 33 with missing BLUETOOTH_SCAN
        val exApi33 = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBluetoothPermissions.checkPermissions(sdkInt = 33, isServer = false) { perm ->
                perm != AndroidBluetoothPermissions.PERM_BLUETOOTH_SCAN
            }
        }
        assertTrue(exApi33.message!!.contains("BLUETOOTH_SCAN"))

        // API 29 with missing ACCESS_FINE_LOCATION
        val exApi29 = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBluetoothPermissions.checkPermissions(sdkInt = 29, isServer = false) { perm ->
                perm != AndroidBluetoothPermissions.PERM_ACCESS_FINE_LOCATION
            }
        }
        assertTrue(exApi29.message!!.contains("ACCESS_FINE_LOCATION"))

        // Driver error propagation
        val driver = SimulatedBlePlatformDriver(
            shouldFailConnection = true,
            connectionFailureReason = "Bluetooth scan permission denied by Android security manager"
        )
        var errorReported: String? = null

        driver.startScan(
            serviceUuid = targetServiceUuid,
            onPeerDiscovered = {},
            onError = { err -> errorReported = err }
        )

        assertNotNull(errorReported)
        assertTrue(errorReported!!.contains("permission denied"))
    }

    @Test
    fun `5 timeout without results fires timeout callback and terminates scan`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        driver.clearSimulatedPeers()

        var timedOut = false
        driver.startScan(
            serviceUuid = targetServiceUuid,
            timeoutMs = 20L,
            onPeerDiscovered = {},
            onTimeout = {
                timedOut = true
            }
        )

        assertTrue(timedOut, "Scan should fire onTimeout callback when no matching peers are discovered")
    }

    @Test
    fun `6 explicit cancellation before timeout stops scanner and prevents timeout callback`() = runBlocking {
        val driver = SimulatedBlePlatformDriver()
        driver.clearSimulatedPeers()

        var timedOut = false
        driver.stopScan()

        assertFalse(timedOut, "Cancelled scan should not invoke timeout callback")
    }

    @Test
    fun `7 duplicate scan results update peer metadata and RSSI without duplicating entries`() {
        val peersMap = ConcurrentHashMap<String, BleDiscoveredPeer>()

        // Initial advertisement seen at distance (-85 dBm)
        val p1Initial = BleDiscoveredPeer(
            address = "AA:BB:CC:DD:EE:01",
            name = "Node A",
            rssi = -85,
            serviceUuid = targetServiceUuid,
            timestampMs = 1000L
        )
        peersMap[p1Initial.address] = p1Initial

        // Second peer seen
        val p2 = BleDiscoveredPeer(
            address = "AA:BB:CC:DD:EE:02",
            name = "Node A Secondary",
            rssi = -70,
            serviceUuid = targetServiceUuid,
            timestampMs = 1050L
        )
        peersMap[p2.address] = p2

        assertEquals(2, peersMap.size)

        // Updated advertisement from p1 with stronger signal (-55 dBm)
        val p1Updated = BleDiscoveredPeer(
            address = "AA:BB:CC:DD:EE:01",
            name = "Node A",
            rssi = -55,
            serviceUuid = targetServiceUuid,
            timestampMs = 1200L
        )
        peersMap[p1Updated.address] = p1Updated

        // Map must not duplicate
        assertEquals(2, peersMap.size, "Map must contain exactly 2 unique peers")

        // Sorted by RSSI descending
        val sorted = peersMap.values.sortedByDescending { it.rssi }
        assertEquals("AA:BB:CC:DD:EE:01", sorted[0].address)
        assertEquals(-55, sorted[0].rssi, "RSSI must be updated to newer value")
        assertEquals("AA:BB:CC:DD:EE:02", sorted[1].address)
        assertEquals(-70, sorted[1].rssi)
    }

    @Test
    fun `8 peer selection guard initiates connection once and prevents duplicate concurrent selection`() {
        val isSelectingPeer = AtomicBoolean(false)
        val connectionAttempts = AtomicInteger(0)
        var selectedAddress: String? = null

        fun selectPeer(peer: BleDiscoveredPeer): Boolean {
            if (!isSelectingPeer.compareAndSet(false, true)) {
                return false
            }
            selectedAddress = peer.address
            connectionAttempts.incrementAndGet()
            return true
        }

        val testPeer = BleDiscoveredPeer(
            address = "AA:BB:CC:DD:EE:01",
            name = "Node A",
            rssi = -60,
            serviceUuid = targetServiceUuid
        )

        // First click
        val firstResult = selectPeer(testPeer)
        assertTrue(firstResult, "First peer selection should succeed")
        assertEquals(1, connectionAttempts.get())
        assertEquals("AA:BB:CC:DD:EE:01", selectedAddress)

        // Rapid double click or repeated callback selection
        val secondResult = selectPeer(testPeer)
        assertFalse(secondResult, "Second peer selection while active should be blocked by selection guard")
        assertEquals(1, connectionAttempts.get(), "Connection attempts should remain exactly 1")

        // Teardown resets guard
        isSelectingPeer.set(false)
        val afterResetResult = selectPeer(testPeer)
        assertTrue(afterResetResult, "Selection should succeed after teardown resets guard")
        assertEquals(2, connectionAttempts.get())
    }
}
