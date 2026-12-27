package dev.projectlink.prototype.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Version-aware runtime permission helper for Google Nearby Connections.
 *
 * Strictly requests only permissions needed by the current Android API level:
 * - API 33+ (Android 13-15+): BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT,
 *   and NEARBY_WIFI_DEVICES. Does NOT request location, camera, or microphone.
 * - API 31-32 (Android 12/12L): BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT,
 *   plus ACCESS_FINE_LOCATION (NEARBY_WIFI_DEVICES did not exist yet).
 * - API 26-30 (Android 8.0-11): ACCESS_FINE_LOCATION (legacy Bluetooth permissions are install-time).
 */
object NearbyPermissionHelper {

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
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
            else -> listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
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
                Manifest.permission.ACCESS_FINE_LOCATION ->
                    if (sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2) {
                        "Location (required by Android 12 for Nearby Wi-Fi/BLE discovery)"
                    } else {
                        "Location (required by Android 11 and lower for Nearby discovery)"
                    }
                else -> permission.substringAfterLast('.')
            }
        }

        return "Nearby advertising and discovery are unavailable until these permissions are granted: " +
            labels.joinToString("; ") + "."
    }
}
