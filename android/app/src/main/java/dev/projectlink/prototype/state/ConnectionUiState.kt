package dev.projectlink.prototype.state

import dev.projectlink.prototype.identity.LocalIdentityUiState
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.PendingAuthentication
import dev.projectlink.prototype.transport.TransportAvailability

enum class PrototypeScreen {
    HOME,
    DISCOVERY,
    AUTHENTICATION,
    CONNECTED,
}

sealed interface PermissionStatus {
    data object Unknown : PermissionStatus
    data object Granted : PermissionStatus
    data class Denied(val message: String) : PermissionStatus
}

data class PrototypeLogEntry(
    val timestampMs: Long,
    val message: String,
    val isError: Boolean = false,
)

data class PrototypeUiState(
    val screen: PrototypeScreen = PrototypeScreen.HOME,
    val localDisplayName: String = "",
    val localIdentityState: LocalIdentityUiState = LocalIdentityUiState.Loading,
    val transportLabel: String = "",
    val availability: TransportAvailability = TransportAvailability.Available,
    val permissionStatus: PermissionStatus = PermissionStatus.Unknown,
    val isAdvertising: Boolean = false,
    val isDiscovering: Boolean = false,
    val discoveredPeers: List<DiscoveredPeer> = emptyList(),
    val requestingPeerId: String? = null,
    val pendingAuthentication: PendingAuthentication? = null,
    val localAcceptedAuth: Boolean = false,
    val connectedPeer: ConnectedPeer? = null,
    val lastPingSequence: Long = 0L,
    val lastPongSequence: Long? = null,
    val lastPongRoundTripMs: Long? = null,
    val statusMessage: String = "Ready. No internet or backend is used.",
    val errorMessage: String? = null,
    val sessionLog: List<PrototypeLogEntry> = emptyList(),
    val ambiguousPeerIds: Set<String> = emptySet(),
)
