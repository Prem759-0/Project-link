package dev.projectlink.prototype.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.projectlink.prototype.identity.LocalIdentityBootstrap
import dev.projectlink.prototype.identity.LocalIdentityUiState
import dev.projectlink.prototype.transport.DiscoveredPeer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * UI-facing controller for the temporary Nearby Connectivity prototype.
 *
 * Observes a lifecycle-independent [SessionController] without owning or releasing transport
 * resources. Clearing this ViewModel closes only UI-scoped local identity resources and stops
 * state observation; it never terminates an active Nearby session.
 */
class PrototypeViewModel(
    private val sessionController: SessionController,
    private val identityBootstrap: LocalIdentityBootstrap? = null,
) : ViewModel() {

    private var localIdentityState: LocalIdentityUiState = LocalIdentityUiState.Loading
    private var permissionStatus: PermissionStatus = PermissionStatus.Unknown
    private var holdDiscoveryScreen: Boolean = false

    private val _uiState = MutableStateFlow(
        projectUiState(
            session = sessionController.state.value,
            localIdentityState = localIdentityState,
            permissionStatus = permissionStatus,
            holdDiscoveryScreen = holdDiscoveryScreen,
        )
    )
    val uiState: StateFlow<PrototypeUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            sessionController.state.collect { session ->
                syncUiState(session)
            }
        }
        if (identityBootstrap != null) {
            initializeLocalIdentity()
        }
    }

    fun initializeLocalIdentity() {
        val bootstrap = identityBootstrap ?: return
        localIdentityState = LocalIdentityUiState.Loading
        syncUiState()
        viewModelScope.launch {
            val result = bootstrap.bootstrap()
            localIdentityState = result.toUiState()
            syncUiState()
        }
    }

    fun refreshAvailability() {
        sessionController.refreshAvailability()
        syncUiState()
    }

    fun updatePermissionStatus(status: PermissionStatus) {
        permissionStatus = status
        if (status is PermissionStatus.Denied) {
            sessionController.reportNonSessionError(status.message)
        } else {
            sessionController.clearError()
        }
        syncUiState()
    }

    fun startAdvertising() {
        sessionController.startAdvertising()
    }

    fun stopAdvertising() {
        sessionController.stopAdvertising()
    }

    fun startDiscovery() {
        holdDiscoveryScreen = false
        sessionController.startDiscovery()
    }

    fun stopDiscovery(returnHome: Boolean = true) {
        val currentScreen = _uiState.value.screen
        holdDiscoveryScreen = !returnHome && currentScreen == PrototypeScreen.DISCOVERY
        sessionController.stopDiscovery()
        syncUiState()
    }

    fun connectToPeer(peer: DiscoveredPeer) {
        sessionController.connectToPeer(peer)
    }

    fun acceptPendingAuthentication(expectedPeerId: String, expectedAttemptToken: Long?) {
        sessionController.acceptPendingAuthentication(expectedPeerId, expectedAttemptToken)
    }

    fun rejectPendingAuthentication(expectedPeerId: String, expectedAttemptToken: Long?) {
        sessionController.rejectPendingAuthentication(expectedPeerId, expectedAttemptToken)
    }

    fun sendPing() {
        sessionController.sendPing()
    }

    fun disconnect() {
        sessionController.disconnect()
    }

    fun disconnectAmbiguousEndpoint(peerId: String) {
        sessionController.disconnectAmbiguousEndpoint(peerId)
    }

    fun clearError() {
        sessionController.clearError()
        syncUiState()
    }

    override fun onCleared() {
        // Never close or release sessionController here; transport lifecycle belongs to its owner.
        runCatching { identityBootstrap?.close() }
        super.onCleared()
    }

    private fun syncUiState(session: SessionState = sessionController.state.value) {
        if (session.connectedPeer != null || session.pendingAuthentication != null) {
            holdDiscoveryScreen = false
        }
        val projected = projectUiState(
            session = session,
            localIdentityState = localIdentityState,
            permissionStatus = permissionStatus,
            holdDiscoveryScreen = holdDiscoveryScreen,
        )
        _uiState.update { projected }
    }

    private fun projectUiState(
        session: SessionState,
        localIdentityState: LocalIdentityUiState,
        permissionStatus: PermissionStatus,
        holdDiscoveryScreen: Boolean,
    ): PrototypeUiState {
        val screen = when {
            session.connectedPeer != null -> PrototypeScreen.CONNECTED
            session.pendingAuthentication != null -> PrototypeScreen.AUTHENTICATION
            session.isDiscovering || holdDiscoveryScreen -> PrototypeScreen.DISCOVERY
            else -> PrototypeScreen.HOME
        }
        return PrototypeUiState(
            screen = screen,
            localDisplayName = session.localDisplayName,
            localIdentityState = localIdentityState,
            transportLabel = session.transportLabel,
            availability = session.availability,
            permissionStatus = permissionStatus,
            isAdvertising = session.isAdvertising,
            isDiscovering = session.isDiscovering,
            discoveredPeers = session.discoveredPeers,
            requestingPeerId = session.requestingPeerId,
            pendingAuthentication = session.pendingAuthentication,
            localAcceptedAuth = session.localAcceptedAuth,
            connectedPeer = session.connectedPeer,
            lastPingSequence = session.lastPingSequence,
            lastPongSequence = session.lastPongSequence,
            lastPongRoundTripMs = session.lastPongRoundTripMs,
            statusMessage = session.statusMessage,
            errorMessage = session.errorMessage,
            sessionLog = session.sessionLog,
            ambiguousPeerIds = session.ambiguousPeerIds,
        )
    }
}
