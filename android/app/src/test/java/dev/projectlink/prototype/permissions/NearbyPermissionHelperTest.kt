package dev.projectlink.prototype.permissions

import android.Manifest
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyPermissionHelperTest {

    @Test
    fun api33AndAbove_doesNotRequestLocationCameraOrMicrophone() {
        listOf(Build.VERSION_CODES.TIRAMISU, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 35).forEach { sdk ->
            val perms = NearbyPermissionHelper.requiredRuntimePermissions(sdk)
            assertEquals(
                listOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                ),
                perms,
            )
            assertFalse(perms.contains(Manifest.permission.ACCESS_FINE_LOCATION))
            assertFalse(perms.contains(Manifest.permission.ACCESS_COARSE_LOCATION))
            assertFalse(perms.contains(Manifest.permission.CAMERA))
            assertFalse(perms.contains(Manifest.permission.RECORD_AUDIO))
        }
    }

    @Test
    fun api31And32_includesModernBluetoothAndBothLocationPermissions() {
        listOf(Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2).forEach { sdk ->
            val perms = NearbyPermissionHelper.requiredRuntimePermissions(sdk)
            assertEquals(
                listOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
                perms,
            )
            assertFalse(perms.contains(Manifest.permission.NEARBY_WIFI_DEVICES))
        }
    }

    @Test
    fun api29To30_requestsCoarseAndFineLocationAtRuntime() {
        listOf(Build.VERSION_CODES.Q, Build.VERSION_CODES.R).forEach { sdk ->
            val perms = NearbyPermissionHelper.requiredRuntimePermissions(sdk)
            assertEquals(
                listOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
                perms,
            )
        }
    }

    @Test
    fun api26To28_requestsOnlyCoarseLocationAtRuntime() {
        listOf(Build.VERSION_CODES.O, Build.VERSION_CODES.O_MR1, Build.VERSION_CODES.P).forEach { sdk ->
            val perms = NearbyPermissionHelper.requiredRuntimePermissions(sdk)
            assertEquals(listOf(Manifest.permission.ACCESS_COARSE_LOCATION), perms)
            assertFalse(perms.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        }
    }

    @Test
    fun wifiStateNormalPermissions_areNeverRequestedAtRuntime() {
        (26..35).forEach { sdk ->
            val perms = NearbyPermissionHelper.requiredRuntimePermissions(sdk)
            assertFalse(perms.contains(Manifest.permission.ACCESS_WIFI_STATE))
            assertFalse(perms.contains(Manifest.permission.CHANGE_WIFI_STATE))
        }
    }

    @Test
    fun describeMissingCapability_explainsUnavailableFeature() {
        val message = NearbyPermissionHelper.describeMissingCapability(
            deniedPermissions = listOf(Manifest.permission.NEARBY_WIFI_DEVICES),
            sdkInt = 34,
        )
        assertTrue(message.contains("unavailable"))
        assertTrue(message.contains("Nearby Wi-Fi devices"))

        val legacyMessage = NearbyPermissionHelper.describeMissingCapability(
            deniedPermissions = listOf(Manifest.permission.ACCESS_COARSE_LOCATION),
            sdkInt = 28,
        )
        assertTrue(legacyMessage.contains("Approximate location"))
        assertTrue(legacyMessage.contains("Android 8-9"))
    }
}
