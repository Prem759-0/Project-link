package dev.projectlink.prototype.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.projectlink.prototype.permissions.NearbyPermissionHelper
import dev.projectlink.prototype.state.PermissionStatus
import dev.projectlink.prototype.state.PrototypeScreen
import dev.projectlink.prototype.state.PrototypeViewModel
import dev.projectlink.prototype.ui.screens.AuthenticationScreen
import dev.projectlink.prototype.ui.screens.ConnectedScreen
import dev.projectlink.prototype.ui.screens.DiscoveryScreen
import dev.projectlink.prototype.ui.screens.HomeScreen

private enum class PendingNearbyAction {
    ADVERTISE,
    DISCOVER,
    NONE,
}

@Composable
fun PrototypeApp(
    viewModel: PrototypeViewModel,
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var pendingAction by remember { mutableStateOf(PendingNearbyAction.NONE) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { granted -> !granted }.keys.toList()
        if (denied.isEmpty()) {
            viewModel.updatePermissionStatus(PermissionStatus.Granted)
            val action = pendingAction
            pendingAction = PendingNearbyAction.NONE
            when (action) {
                PendingNearbyAction.ADVERTISE -> viewModel.startAdvertising()
                PendingNearbyAction.DISCOVER -> viewModel.startDiscovery()
                PendingNearbyAction.NONE -> Unit
            }
        } else {
            pendingAction = PendingNearbyAction.NONE
            viewModel.updatePermissionStatus(
                PermissionStatus.Denied(
                    NearbyPermissionHelper.describeMissingCapability(denied)
                )
            )
        }
    }

    fun runWithPermissions(action: PendingNearbyAction) {
        val missing = NearbyPermissionHelper.missingPermissions(context)
        if (missing.isEmpty()) {
            viewModel.updatePermissionStatus(PermissionStatus.Granted)
            when (action) {
                PendingNearbyAction.ADVERTISE -> viewModel.startAdvertising()
                PendingNearbyAction.DISCOVER -> viewModel.startDiscovery()
                PendingNearbyAction.NONE -> Unit
            }
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        when (state.screen) {
            PrototypeScreen.HOME -> HomeScreen(
                state = state,
                onStartAdvertising = { runWithPermissions(PendingNearbyAction.ADVERTISE) },
                onStopAdvertising = { viewModel.stopAdvertising() },
                onStartDiscovery = { runWithPermissions(PendingNearbyAction.DISCOVER) },
                onRequestPermissions = { runWithPermissions(PendingNearbyAction.NONE) },
                onRefreshAvailability = { viewModel.refreshAvailability() },
                onDisconnectAmbiguousEndpoint = { peerId ->
                    viewModel.disconnectAmbiguousEndpoint(peerId)
                },
            )

            PrototypeScreen.DISCOVERY -> DiscoveryScreen(
                state = state,
                onConnectToPeer = { peer -> viewModel.connectToPeer(peer) },
                onStopDiscovery = { viewModel.stopDiscovery(returnHome = true) },
                onDisconnectAmbiguousEndpoint = { peerId ->
                    viewModel.disconnectAmbiguousEndpoint(peerId)
                },
            )

            PrototypeScreen.AUTHENTICATION -> AuthenticationScreen(
                state = state,
                onAccept = { peerId, attemptToken ->
                    viewModel.acceptPendingAuthentication(peerId, attemptToken)
                },
                onReject = { peerId, attemptToken ->
                    viewModel.rejectPendingAuthentication(peerId, attemptToken)
                },
            )

            PrototypeScreen.CONNECTED -> ConnectedScreen(
                state = state,
                onSendPing = { viewModel.sendPing() },
                onDisconnect = { viewModel.disconnect() },
                onDisconnectAmbiguousEndpoint = { peerId ->
                    viewModel.disconnectAmbiguousEndpoint(peerId)
                },
            )
        }
    }
}
