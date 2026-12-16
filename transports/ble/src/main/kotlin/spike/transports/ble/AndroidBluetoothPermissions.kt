package spike.transports.ble

import spike.hybrid.transport.domain.HybridTransportError

/**
 * Android Bluetooth runtime permission manager for BLE operations.
 *
 * Enforces runtime permission requirements based on the active Android API level:
 * - Android 12+ (API 31+): Requires BLUETOOTH_SCAN, BLUETOOTH_CONNECT, and BLUETOOTH_ADVERTISE.
 * - Android 6.0 to 11 (API 23-30): Requires BLUETOOTH, BLUETOOTH_ADMIN, and ACCESS_FINE_LOCATION.
 */
object AndroidBluetoothPermissions {

    const val PERM_BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
    const val PERM_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
    const val PERM_BLUETOOTH_ADVERTISE = "android.permission.BLUETOOTH_ADVERTISE"

    const val PERM_BLUETOOTH = "android.permission.BLUETOOTH"
    const val PERM_BLUETOOTH_ADMIN = "android.permission.BLUETOOTH_ADMIN"
    const val PERM_ACCESS_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"

    /**
     * Determines the list of required permissions for the given API level and role.
     */
    fun requiredPermissions(sdkInt: Int, isServer: Boolean = false): List<String> {
        return if (sdkInt >= 31) {
            val perms = mutableListOf(PERM_BLUETOOTH_SCAN, PERM_BLUETOOTH_CONNECT)
            if (isServer) {
                perms.add(PERM_BLUETOOTH_ADVERTISE)
            }
            perms
        } else {
            listOf(PERM_BLUETOOTH, PERM_BLUETOOTH_ADMIN, PERM_ACCESS_FINE_LOCATION)
        }
    }

    /**
     * Validates that all required permissions are granted using a permission query function.
     * Throws [HybridTransportError.EstablishmentError.PhysicalConnectionFailure] if any permission is missing.
     */
    fun checkPermissions(
        sdkInt: Int,
        isServer: Boolean = false,
        isPermissionGranted: (String) -> Boolean
    ) {
        val required = requiredPermissions(sdkInt, isServer)
        val missing = required.filterNot { isPermissionGranted(it) }

        if (missing.isNotEmpty()) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Missing required Android Bluetooth permissions for API $sdkInt: ${missing.joinToString(", ")}"
            )
        }
    }
}
