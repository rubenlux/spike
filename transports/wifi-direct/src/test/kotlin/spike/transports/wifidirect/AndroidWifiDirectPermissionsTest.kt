package spike.transports.wifidirect

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import spike.hybrid.transport.domain.HybridTransportError

class AndroidWifiDirectPermissionsTest {

    @Test
    fun `API 34 requires NEARBY_WIFI_DEVICES, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE and INTERNET`() {
        val perms = AndroidWifiDirectPermissions.requiredPermissions(sdkInt = 34)
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_NEARBY_WIFI_DEVICES))
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_ACCESS_WIFI_STATE))
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_CHANGE_WIFI_STATE))
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_INTERNET))
        assertEquals(4, perms.size)
    }

    @Test
    fun `API 29 requires ACCESS_FINE_LOCATION instead of NEARBY_WIFI_DEVICES`() {
        val perms = AndroidWifiDirectPermissions.requiredPermissions(sdkInt = 29)
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_ACCESS_FINE_LOCATION))
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_ACCESS_WIFI_STATE))
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_CHANGE_WIFI_STATE))
        assertTrue(perms.contains(AndroidWifiDirectPermissions.PERM_INTERNET))
    }

    @Test
    fun `checkPermissions passes when all permissions are granted`() {
        assertDoesNotThrow {
            AndroidWifiDirectPermissions.checkPermissions(sdkInt = 34) { _ -> true }
        }
    }

    @Test
    fun `checkPermissions fails with PhysicalConnectionFailure when NEARBY_WIFI_DEVICES is missing on API 34`() {
        val granted = setOf(
            AndroidWifiDirectPermissions.PERM_ACCESS_WIFI_STATE,
            AndroidWifiDirectPermissions.PERM_CHANGE_WIFI_STATE,
            AndroidWifiDirectPermissions.PERM_INTERNET
        )

        val ex = assertThrows<HybridTransportError.EstablishmentError.PhysicalConnectionFailure> {
            AndroidWifiDirectPermissions.checkPermissions(sdkInt = 34) { perm -> granted.contains(perm) }
        }

        assertTrue(ex.message!!.contains("android.permission.NEARBY_WIFI_DEVICES"))
    }
}
