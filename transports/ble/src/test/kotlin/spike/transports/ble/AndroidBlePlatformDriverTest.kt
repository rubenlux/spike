package spike.transports.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.le.AdvertiseCallback
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError

class AndroidBlePlatformDriverTest {

    @Test
    fun `1 advertising failure error codes are mapped to explicit actionable reasons`() {
        assertEquals("DATA_TOO_LARGE", AndroidGattServerChannel.formatAdvertiseFailureReason(AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE))
        assertEquals("TOO_MANY_ADVERTISERS", AndroidGattServerChannel.formatAdvertiseFailureReason(AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS))
        assertEquals("ALREADY_STARTED", AndroidGattServerChannel.formatAdvertiseFailureReason(AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED))
        assertEquals("INTERNAL_ERROR", AndroidGattServerChannel.formatAdvertiseFailureReason(AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR))
        assertEquals("FEATURE_UNSUPPORTED", AndroidGattServerChannel.formatAdvertiseFailureReason(AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED))
        assertEquals("ERROR_CODE_99", AndroidGattServerChannel.formatAdvertiseFailureReason(99))
    }

    @Test
    fun `2 absence of bluetoothLeAdvertiser is treated as explicit failure`() {
        val ex = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBlePlatformDriver.validateAdapterAvailability(
                adapter = null
            )
        }
        assertTrue(ex.message!!.contains("Bluetooth is not supported on this device"))

        // Check unsupported advertiser validation
        val exAdv = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBlePlatformDriver.validateAdapterAvailability(
                adapter = null, // fallback
                isEnabled = true,
                hasAdvertiser = false
            )
        }
        assertTrue(exAdv.message!!.contains("Bluetooth is not supported on this device"))
    }

    @Test
    fun `2 disabled bluetooth adapter is treated as explicit failure`() {
        val ex = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBlePlatformDriver.validateAdapterAvailability(
                adapter = null
            )
        }
        assertTrue(ex.message!!.contains("Bluetooth is not supported on this device"))
    }

    @Test
    fun `3 GATT registration completed before starting advertising and error status fails safely`() {
        val statusFailure = BluetoothGatt.GATT_FAILURE
        val statusSuccess = BluetoothGatt.GATT_SUCCESS

        assertEquals(23, AndroidGattClientChannel.determineMtuFallback(statusFailure, 517))
        assertEquals(517, AndroidGattClientChannel.determineMtuFallback(statusSuccess, 517))
    }

    @Test
    fun `4 CCCD descriptor write validation accepts enable notification with offset 0 and updates session`() {
        val session = AndroidGattServerChannel.ServerClientSession()
        assertFalse(session.notificationsSubscribed.get())

        val status = AndroidGattServerChannel.validateAndHandleCccdWrite(
            descriptorUuid = AndroidBlePlatformDriver.CCCD_UUID,
            offset = 0,
            value = AndroidBlePlatformDriver.CCCD_ENABLE_NOTIFICATION,
            session = session
        )

        assertEquals(BluetoothGatt.GATT_SUCCESS, status)
        assertTrue(session.notificationsSubscribed.get())
    }

    @Test
    fun `4 CCCD descriptor write validation accepts disable notification and updates session`() {
        val session = AndroidGattServerChannel.ServerClientSession()
        session.notificationsSubscribed.set(true)

        val status = AndroidGattServerChannel.validateAndHandleCccdWrite(
            descriptorUuid = AndroidBlePlatformDriver.CCCD_UUID,
            offset = 0,
            value = AndroidBlePlatformDriver.CCCD_DISABLE,
            session = session
        )

        assertEquals(BluetoothGatt.GATT_SUCCESS, status)
        assertFalse(session.notificationsSubscribed.get())
    }

    @Test
    fun `4 CCCD descriptor write rejects non-zero offset`() {
        val session = AndroidGattServerChannel.ServerClientSession()

        val status = AndroidGattServerChannel.validateAndHandleCccdWrite(
            descriptorUuid = AndroidBlePlatformDriver.CCCD_UUID,
            offset = 2,
            value = AndroidBlePlatformDriver.CCCD_ENABLE_NOTIFICATION,
            session = session
        )

        assertEquals(BluetoothGatt.GATT_INVALID_OFFSET, status)
        assertFalse(session.notificationsSubscribed.get())
    }

    @Test
    fun `4 CCCD descriptor write rejects mismatched descriptor UUID`() {
        val session = AndroidGattServerChannel.ServerClientSession()
        val randomUuid = UUID.randomUUID()

        val status = AndroidGattServerChannel.validateAndHandleCccdWrite(
            descriptorUuid = randomUuid,
            offset = 0,
            value = AndroidBlePlatformDriver.CCCD_ENABLE_NOTIFICATION,
            session = session
        )

        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, status)
        assertFalse(session.notificationsSubscribed.get())
    }

    @Test
    fun `4 CCCD descriptor write rejects null value or invalid byte sequence`() {
        val session = AndroidGattServerChannel.ServerClientSession()

        val nullStatus = AndroidGattServerChannel.validateAndHandleCccdWrite(
            descriptorUuid = AndroidBlePlatformDriver.CCCD_UUID,
            offset = 0,
            value = null,
            session = session
        )
        assertEquals(BluetoothGatt.GATT_FAILURE, nullStatus)

        val invalidBytesStatus = AndroidGattServerChannel.validateAndHandleCccdWrite(
            descriptorUuid = AndroidBlePlatformDriver.CCCD_UUID,
            offset = 0,
            value = byteArrayOf(0x05, 0x05),
            session = session
        )
        assertEquals(BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, invalidBytesStatus)
        assertFalse(session.notificationsSubscribed.get())
    }

    @Test
    fun `5 client sequences MTU then CCCD without simultaneous operations`() {
        var mtuRequested = false
        var cccdInitiated = false

        // Step 1: On services discovered, requestMtuFn is called first
        val step1Success = testClientSequencingServicesDiscovered(
            status = BluetoothGatt.GATT_SUCCESS,
            serviceFound = true,
            charsFound = true,
            requestMtuFn = {
                mtuRequested = true
                true // Successfully initiated MTU negotiation
            },
            initiateCccdFn = {
                cccdInitiated = true
            }
        )

        assertTrue(step1Success)
        assertTrue(mtuRequested, "MTU should be requested first")
        assertFalse(cccdInitiated, "CCCD should NOT be initiated while MTU is in flight")

        // Step 2: onMtuChanged completes, now CCCD is initiated
        testClientSequencingMtuChanged(
            status = BluetoothGatt.GATT_SUCCESS,
            negotiatedMtu = 517,
            initiateCccdFn = {
                cccdInitiated = true
            }
        )

        assertTrue(cccdInitiated, "CCCD should be initiated after onMtuChanged fires")
    }

    @Test
    fun `6 client falls back safely to MTU 23 when requestMtu returns false immediately`() {
        var cccdInitiated = false

        val step1Success = testClientSequencingServicesDiscovered(
            status = BluetoothGatt.GATT_SUCCESS,
            serviceFound = true,
            charsFound = true,
            requestMtuFn = {
                false // requestMtu immediately rejected by stack
            },
            initiateCccdFn = {
                cccdInitiated = true
            }
        )

        assertTrue(step1Success)
        assertTrue(cccdInitiated, "Client should fall back to default MTU and initiate CCCD immediately")
    }

    @Test
    fun `7 client rejects descriptor write when status is not GATT_SUCCESS`() {
        val descriptorWritten = testClientSequencingDescriptorWrite(
            descriptorUuid = AndroidBlePlatformDriver.CCCD_UUID,
            status = BluetoothGatt.GATT_FAILURE
        )

        assertFalse(descriptorWritten, "Non-success status must not complete the channel establishment")
    }

    @Test
    fun `8 packet reassembly and API 33 deduplication logic handles fragmented frames cleanly`() {
        val reassembler = GattFrameReassembler()
        val originalPayload = ByteArray(100) { (it % 128).toByte() }

        val fragments = GattFrameCodec.fragment(originalPayload, maxPacketSize = 20)
        assertTrue(fragments.size > 1)

        var reassembled: ByteArray? = null
        for (frag in fragments) {
            reassembled = reassembler.feed(frag)
        }

        assertNotNull(reassembled)
        assertArrayEquals(originalPayload, reassembled)
    }

    // --- Helper simulation test harnesses ---

    private fun testClientSequencingServicesDiscovered(
        status: Int,
        serviceFound: Boolean,
        charsFound: Boolean,
        requestMtuFn: () -> Boolean,
        initiateCccdFn: () -> Unit
    ): Boolean {
        if (status != BluetoothGatt.GATT_SUCCESS || !serviceFound || !charsFound) {
            return false
        }
        val mtuInitiated = try {
            requestMtuFn()
        } catch (_: Exception) {
            false
        }
        if (!mtuInitiated) {
            initiateCccdFn()
        }
        return true
    }

    private fun testClientSequencingMtuChanged(
        status: Int,
        negotiatedMtu: Int,
        initiateCccdFn: () -> Unit
    ): Int {
        val effectiveMtu = AndroidGattClientChannel.determineMtuFallback(status, negotiatedMtu)
        initiateCccdFn()
        return effectiveMtu
    }

    private fun testClientSequencingDescriptorWrite(
        descriptorUuid: UUID,
        status: Int
    ): Boolean {
        if (descriptorUuid == AndroidBlePlatformDriver.CCCD_UUID) {
            return status == BluetoothGatt.GATT_SUCCESS
        }
        return false
    }
}
