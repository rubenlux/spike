package spike.transports.wifidirect

import spike.hybrid.transport.domain.HybridTransportError

/**
 * Android Wi-Fi Direct runtime permission manager (SPEC-006 §76).
 *
 * Enforces runtime permission requirements based on the active Android API level:
 * - Android 13+ (API 33+): Requires NEARBY_WIFI_DEVICES, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE, and INTERNET.
 * - Android 10 to 12 (API 29-32): Requires ACCESS_FINE_LOCATION, ACCESS_WIFI_STATE, CHANGE_WIFI_STATE, and INTERNET.
 */
object AndroidWifiDirectPermissions {

    const val PERM_NEARBY_WIFI_DEVICES = "android.permission.NEARBY_WIFI_DEVICES"
    const val PERM_ACCESS_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
    const val PERM_ACCESS_WIFI_STATE = "android.permission.ACCESS_WIFI_STATE"
    const val PERM_CHANGE_WIFI_STATE = "android.permission.CHANGE_WIFI_STATE"
    const val PERM_INTERNET = "android.permission.INTERNET"

    /**
     * Determines the list of required permissions for Wi-Fi Direct based on Android API level.
     */
    fun requiredPermissions(sdkInt: Int): List<String> {
        val base = mutableListOf(PERM_ACCESS_WIFI_STATE, PERM_CHANGE_WIFI_STATE, PERM_INTERNET)
        if (sdkInt >= 33) {
            base.add(PERM_NEARBY_WIFI_DEVICES)
        } else {
            base.add(PERM_ACCESS_FINE_LOCATION)
        }
        return base
    }

    /**
     * Validates that all required Wi-Fi Direct permissions are granted.
     * Throws [HybridTransportError.EstablishmentError.PhysicalConnectionFailure] if any permission is missing.
     */
    fun checkPermissions(sdkInt: Int, isPermissionGranted: (String) -> Boolean) {
        val required = requiredPermissions(sdkInt)
        val missing = required.filterNot { isPermissionGranted(it) }

        if (missing.isNotEmpty()) {
            throw HybridTransportError.EstablishmentError.PhysicalConnectionFailure(
                "Missing required Android Wi-Fi Direct permissions for API $sdkInt: ${missing.joinToString(", ")}"
            )
        }
    }
}
