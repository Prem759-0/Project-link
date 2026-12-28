package dev.projectlink.prototype.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Version-aware runtime permission helper for Google Nearby Connections.
 *
 * Strictly aligned with Google's official Nearby Connections setup documentation:
 * https://developers.google.com/nearby/connections/android/get-started
 *
 * - API 33+ (Android 13-15+): BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT,
 *   and NEARBY_WIFI_DEVICES. Does NOT request location, camera, or microphone.
 * - API 31-32 (Android 12/12L): BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT,
 *   ACCESS_COARSE_LOCATION, and ACCESS_FINE_LOCATION.
 * - API 29-30 (Android 10-11): ACCESS_COARSE_LOCATION and ACCESS_FINE_LOCATION
 *   (legacy BLUETOOTH / BLUETOOTH_ADMIN are install-time).
 * - API 26-28 (Android 8.0-9): ACCESS_COARSE_LOCATION only
 *   (legacy BLUETOOTH / BLUETOOTH_ADMIN are install-time).
 */
object NearbyPermissionHelper {

    // These permission names are compile-time String constants. Every API-specific name
    // is returned only by the matching SDK-version branch, and the permission matrix is
    // covered by NearbyPermissionHelperTest for API 26 through 35.
    @SuppressLint("InlinedApi")
    fun requiredRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> {
        return when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES,
            )
            sdkInt >= Build.VERSION_CODES.S -> listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
            sdkInt >= Build.VERSION_CODES.Q -> listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
            else -> listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        }
    }

    fun missingPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<String> {
        return requiredRuntimePermissions(sdkInt).filter { permission ->
            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAllRequiredPermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        return missingPermissions(context, sdkInt).isEmpty()
    }

    fun describeMissingCapability(
        deniedPermissions: List<String>,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): String {
        if (deniedPermissions.isEmpty()) {
            return "All required nearby permissions are granted."
        }

        val labels = deniedPermissions.map { permission ->
            when (permission) {
                Manifest.permission.BLUETOOTH_SCAN -> "Bluetooth scanning (discover nearby phones)"
                Manifest.permission.BLUETOOTH_ADVERTISE -> "Bluetooth advertising (be visible to nearby phones)"
                Manifest.permission.BLUETOOTH_CONNECT -> "Bluetooth connect (open peer link)"
                Manifest.permission.NEARBY_WIFI_DEVICES -> "Nearby Wi-Fi devices (local offline link)"
                Manifest.permission.ACCESS_COARSE_LOCATION ->
                    if (sdkInt <= Build.VERSION_CODES.P) {
                        "Approximate location (required by Android 8-9 for Nearby discovery)"
                    } else {
                        "Approximate location (required by Android 10-12 for Nearby discovery)"
                    }
                Manifest.permission.ACCESS_FINE_LOCATION ->
                    if (sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2) {
                        "Precise location (required by Android 12 for Nearby Wi-Fi/BLE discovery)"
                    } else {
                        "Precise location (required by Android 10-11 for Nearby discovery)"
                    }
                else -> permission.substringAfterLast('.')
            }
        }

        return "Nearby advertising and discovery are unavailable until these permissions are granted: " +
            labels.joinToString("; ") + "."
    }
}
