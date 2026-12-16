package spike.transports.ble

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError

class AndroidBluetoothPermissionsTest {

    @Test
    fun `API 34 client requires BLUETOOTH_SCAN and BLUETOOTH_CONNECT`() {
        val perms = AndroidBluetoothPermissions.requiredPermissions(sdkInt = 34, isServer = false)
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH_SCAN))
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH_CONNECT))
        assertEquals(2, perms.size)
    }

    @Test
    fun `API 34 server also requires BLUETOOTH_ADVERTISE`() {
        val perms = AndroidBluetoothPermissions.requiredPermissions(sdkInt = 34, isServer = true)
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH_SCAN))
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH_CONNECT))
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH_ADVERTISE))
        assertEquals(3, perms.size)
    }

    @Test
    fun `API 29 requires legacy Bluetooth and Location permissions`() {
        val perms = AndroidBluetoothPermissions.requiredPermissions(sdkInt = 29, isServer = false)
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH))
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_BLUETOOTH_ADMIN))
        assertTrue(perms.contains(AndroidBluetoothPermissions.PERM_ACCESS_FINE_LOCATION))
    }

    @Test
    fun `checkPermissions succeeds when all permissions are granted`() {
        assertDoesNotThrow {
            AndroidBluetoothPermissions.checkPermissions(sdkInt = 34, isServer = true) { _ -> true }
        }
    }

    @Test
    fun `checkPermissions throws PhysicalConnectionFailure with missing permission details when denied`() {
        val granted = setOf(AndroidBluetoothPermissions.PERM_BLUETOOTH_SCAN)

        val ex = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidBluetoothPermissions.checkPermissions(sdkInt = 34, isServer = true) { perm ->
                granted.contains(perm)
            }
        }

        assertTrue(ex.message!!.contains("android.permission.BLUETOOTH_CONNECT"))
        assertTrue(ex.message!!.contains("android.permission.BLUETOOTH_ADVERTISE"))
    }
}
