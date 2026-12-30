package dev.projectlink.prototype.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.projectlink.prototype.identity.LocalIdentityBootstrap
import dev.projectlink.prototype.identity.LocalIdentityUiState
import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.protocol.TemporaryDeviceName
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.LocalTransport
import dev.projectlink.prototype.transport.TransferStatus
import dev.projectlink.prototype.transport.TransportAvailability
import dev.projectlink.prototype.transport.TransportEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates the temporary Nearby Connectivity prototype state machine.
 *
 * All trust is strictly session-scoped in memory. Nothing is saved to disk.
 */
class PrototypeViewModel(
    private val transport: LocalTransport,
    private val serviceId: String = DEFAULT_SERVICE_ID,
    private val localDisplayName: String = TemporaryDeviceName.generate(),
    private val connectionTimeoutMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val identityBootstrap: LocalIdentityBootstrap? = null,
    private val sessionIdGenerator: () -> String = { PingPongProtocol.generateSessionId() },
) : ViewModel() {

    private data class PendingPing(
        val sessionId: String,
        val sentAtEpochMs: Long,
    )

    private val _uiState = MutableStateFlow(
        PrototypeUiState(
            localDisplayName = localDisplayName,
            transportLabel = transport.transportLabel,
            availability = safeCheckAvailability(),
        )
    )
    val uiState: StateFlow<PrototypeUiState> = _uiState.asStateFlow()

    private var connectionTimeoutJob: Job? = null
    private val pingLock = Any()
    private var activeSessionId: String? = null
    private var nextPingSequence: Long = 1L
    private val pendingPings = mutableMapOf<Long, PendingPing>()
    private var activeSessionErrorMessage: String? = null

    init {
        viewModelScope.launch {
            transport.events.collect { event ->
                handleTransportEvent(event)
            }
        }
        if (identityBootstrap != null) {
            initializeLocalIdentity()
        }
    }

    fun initializeLocalIdentity() {
        val bootstrap = identityBootstrap ?: return
        _uiState.update { it.copy(localIdentityState = LocalIdentityUiState.Loading) }
        viewModelScope.launch {
            val result = bootstrap.bootstrap()
            _uiState.update { state ->
                state.copy(localIdentityState = result.toUiState())
            }
        }
    }

    fun refreshAvailability() {
        val availability = safeCheckAvailability()
        _uiState.update { state ->
            if (availability is TransportAvailability.Unavailable) {
                activeSessionErrorMessage = null
            }
            state.copy(
                availability = availability,
                errorMessage = if (availability is TransportAvailability.Unavailable) {
                    availability.reason
                } else {
                    state.errorMessage
                },
            )
        }
    }

    fun updatePermissionStatus(status: PermissionStatus) {
        _uiState.update { state ->
            activeSessionErrorMessage = null
            state.copy(
                permissionStatus = status,
                errorMessage = if (status is PermissionStatus.Denied) status.message else null,
            )
        }
    }

    fun startAdvertising() {
        val availability = safeCheckAvailability()
        if (availability is TransportAvailability.Unavailable) {
            _uiState.update {
                activeSessionErrorMessage = null
                it.copy(
                    availability = availability,
                    errorMessage = "${availability.reason} ${availability.resolutionHint}",
                    statusMessage = "Advertising unavailable.",
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                activeSessionErrorMessage = null
                it.copy(errorMessage = null, statusMessage = "Starting advertising...")
            }
            val result = safeTransportResult { transport.startAdvertising(localDisplayName, serviceId) }
            result.fold(
                onSuccess = {
                    _uiState.update { state ->
                        activeSessionErrorMessage = null
                        appendLog(
                            state.copy(
                                isAdvertising = true,
                                statusMessage = "Advertising as $localDisplayName. Waiting for a nearby phone...",
                                errorMessage = null,
                            ),
                            "Started advertising as $localDisplayName.",
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update { state ->
                        activeSessionErrorMessage = null
                        appendLog(
                            state.copy(
                                isAdvertising = false,
                                statusMessage = "Advertising failed.",
                                errorMessage = error.message ?: "Could not start advertising.",
                            ),
                            "Advertising failed: ${error.message ?: "unknown"}",
                            isError = true,
                        )
                    }
                }
            )
        }
    }

    fun stopAdvertising() {
        viewModelScope.launch {
            safeTransportUnit { transport.stopAdvertising() }
            _uiState.update { state ->
                appendLog(
                    state.copy(
                        isAdvertising = false,
                        statusMessage = "Advertising stopped.",
                    ),
                    "Stopped advertising.",
                )
            }
        }
    }

    fun startDiscovery() {
        val availability = safeCheckAvailability()
        if (availability is TransportAvailability.Unavailable) {
            _uiState.update {
                activeSessionErrorMessage = null
                it.copy(
                    availability = availability,
                    errorMessage = "${availability.reason} ${availability.resolutionHint}",
                    statusMessage = "Discovery unavailable.",
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                activeSessionErrorMessage = null
                it.copy(
                    errorMessage = null,
                    statusMessage = "Starting nearby discovery...",
                )
            }
            val result = safeTransportResult { transport.startDiscovery(serviceId) }
            result.fold(
                onSuccess = {
                    _uiState.update { state ->
                        activeSessionErrorMessage = null
                        appendLog(
                            state.copy(
                                screen = PrototypeScreen.DISCOVERY,
                                isDiscovering = true,
                                discoveredPeers = emptyList(),
                                statusMessage = "Scanning for nearby Project LINK prototypes...",
                                errorMessage = null,
                            ),
                            "Started discovery.",
                        )
                    }
                },
                onFailure = { error ->
                    _uiState.update { state ->
                        activeSessionErrorMessage = null
                        appendLog(
                            state.copy(
                                isDiscovering = false,
                                statusMessage = "Discovery failed.",
                                errorMessage = error.message ?: "Could not start discovery.",
                            ),
                            "Discovery failed: ${error.message ?: "unknown"}",
                            isError = true,
                        )
                    }
                }
            )
        }
    }

    fun stopDiscovery(returnHome: Boolean = true) {
        viewModelScope.launch {
            safeTransportUnit { transport.stopDiscovery() }
            cancelConnectionTimeout()
            _uiState.update { state ->
                val nextScreen = if (returnHome && state.screen == PrototypeScreen.DISCOVERY) {
                    PrototypeScreen.HOME
                } else {
                    state.screen
                }
                appendLog(
                    state.copy(
                        screen = nextScreen,
                        isDiscovering = false,
                        requestingPeerId = null,
                        discoveredPeers = emptyList(),
                        statusMessage = "Discovery stopped.",
                    ),
                    "Stopped discovery.",
                )
            }
        }
    }

    fun connectToPeer(peer: DiscoveredPeer) {
        if (_uiState.value.requestingPeerId != null || _uiState.value.pendingAuthentication != null) {
            return
        }

        viewModelScope.launch {
            _uiState.update { state ->
                activeSessionErrorMessage = null
                appendLog(
                    state.copy(
                        requestingPeerId = peer.id,
                        statusMessage = "Requesting connection to ${peer.displayName}...",
                        errorMessage = null,
                    ),
                    "Requesting connection to ${peer.displayName}.",
                )
            }

            startConnectionTimeout(peer.id, "Connection request timed out.")

            val result = safeTransportResult { transport.requestConnection(localDisplayName, peer.id) }
            result.onFailure { error ->
                cancelConnectionTimeout()
                _uiState.update { state ->
                    if (state.requestingPeerId != peer.id) return@update state
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            requestingPeerId = null,
                            statusMessage = "Connection request failed.",
                            errorMessage = error.message ?: "Could not request connection.",
                        ),
                        "Connection request failed: ${error.message ?: "unknown"}",
                        isError = true,
                    )
                }
            }
        }
    }

    fun acceptPendingAuthentication() {
        val pending = _uiState.value.pendingAuthentication ?: return
        if (_uiState.value.localAcceptedAuth) return

        viewModelScope.launch {
            _uiState.update { state ->
                activeSessionErrorMessage = null
                appendLog(
                    state.copy(
                        localAcceptedAuth = true,
                        statusMessage = "You accepted. Waiting for the other device to accept...",
                        errorMessage = null,
                    ),
                    "Accepted digits ${pending.authToken}. Waiting for peer.",
                )
            }

            // Refresh timeout while waiting for the second phone's explicit user action.
            startConnectionTimeout(
                pending.peerId,
                "Timed out waiting for the other device to confirm."
            )

            val result = safeTransportResult { transport.acceptConnection(pending.peerId) }
            result.onFailure { error ->
                cancelConnectionTimeout()
                _uiState.update { state ->
                    if (state.pendingAuthentication?.peerId != pending.peerId) return@update state
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            screen = if (state.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            requestingPeerId = null,
                            statusMessage = "Failed to accept connection.",
                            errorMessage = error.message ?: "Accept failed.",
                        ),
                        "Accept failed: ${error.message ?: "unknown"}",
                        isError = true,
                    )
                }
            }
        }
    }

    fun rejectPendingAuthentication() {
        val pending = _uiState.value.pendingAuthentication ?: return
        cancelConnectionTimeout()

        viewModelScope.launch {
            safeTransportResult { transport.rejectConnection(pending.peerId) }
            _uiState.update { state ->
                activeSessionErrorMessage = null
                appendLog(
                    state.copy(
                        screen = if (state.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                        pendingAuthentication = null,
                        localAcceptedAuth = false,
                        requestingPeerId = null,
                        statusMessage = "Connection rejected locally.",
                        errorMessage = null,
                    ),
                    "Rejected pending connection from ${pending.unverifiedDisplayName}.",
                )
            }
        }
    }

    fun sendPing() {
        val peer = _uiState.value.connectedPeer ?: return
        val sentAt = clockMs()
        val (sessionId, sequence, pending) = synchronized(pingLock) {
            val currentSession = activeSessionId ?: return
            val reservedSeq = nextPingSequence++
            val entry = PendingPing(sessionId = currentSession, sentAtEpochMs = sentAt)
            pendingPings[reservedSeq] = entry
            Triple(currentSession, reservedSeq, entry)
        }

        val payload = try {
            PingPongProtocol.encode(
                PrototypeMessage.Ping(
                    sessionId = sessionId,
                    sequence = sequence,
                    sentAtEpochMs = sentAt,
                )
            )
        } catch (ex: IllegalArgumentException) {
            synchronized(pingLock) {
                if (activeSessionId == sessionId && pendingPings[sequence] == pending) {
                    pendingPings.remove(sequence)
                }
            }
            _uiState.update {
                val message = ex.message ?: "Failed to encode PING."
                activeSessionErrorMessage = message
                it.copy(errorMessage = message)
            }
            return
        }

        viewModelScope.launch {
            val result = safeTransportResult { transport.sendBytes(peer.peerId, payload) }
            result.fold(
                onSuccess = {
                    _uiState.update { state ->
                        if (state.connectedPeer?.peerId != peer.peerId || !isActiveSession(sessionId)) {
                            return@update state
                        }
                        activeSessionErrorMessage = null
                        appendLog(
                            state.copy(
                                lastPingSequence = maxOf(state.lastPingSequence, sequence),
                                statusMessage = "Sent PING #$sequence. Waiting for PONG...",
                                errorMessage = null,
                            ),
                            "Sent PING #$sequence (${payload.size} bytes).",
                        )
                    }
                },
                onFailure = { error ->
                    synchronized(pingLock) {
                        if (activeSessionId == sessionId && pendingPings[sequence] == pending) {
                            pendingPings.remove(sequence)
                        }
                    }
                    _uiState.update { state ->
                        if (state.connectedPeer?.peerId != peer.peerId || !isActiveSession(sessionId)) {
                            return@update state
                        }
                        val message = error.message ?: "Failed to send PING."
                        activeSessionErrorMessage = message
                        appendLog(
                            state.copy(
                                errorMessage = message,
                                statusMessage = "PING failed.",
                            ),
                            "Failed to send PING #$sequence: ${error.message ?: "unknown"}",
                            isError = true,
                        )
                    }
                }
            )
        }
    }

    fun disconnect() {
        val peerId = _uiState.value.connectedPeer?.peerId
            ?: _uiState.value.pendingAuthentication?.peerId
            ?: _uiState.value.requestingPeerId
        cancelConnectionTimeout()
        clearPingSession()

        viewModelScope.launch {
            if (peerId != null) {
                safeTransportUnit { transport.disconnectFromPeer(peerId) }
            }
            _uiState.update { state ->
                activeSessionErrorMessage = null
                appendLog(
                    state.copy(
                        screen = if (state.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                        connectedPeer = null,
                        pendingAuthentication = null,
                        localAcceptedAuth = false,
                        requestingPeerId = null,
                        lastPingSequence = 0L,
                        lastPongSequence = null,
                        lastPongRoundTripMs = null,
                        statusMessage = "Disconnected. Temporary session cleared.",
                        errorMessage = null,
                    ),
                    "Disconnected from temporary session.",
                )
            }
        }
    }

    fun clearError() {
        _uiState.update {
            activeSessionErrorMessage = null
            it.copy(errorMessage = null)
        }
    }

    override fun onCleared() {
        cancelConnectionTimeout()
        clearPingSession()
        runCatching { identityBootstrap?.close() }
        runCatching { transport.release() }
        super.onCleared()
    }

    private fun handleTransportEvent(event: TransportEvent) {
        when (event) {
            is TransportEvent.PeerFound -> {
                _uiState.update { state ->
                    val updated = state.discoveredPeers
                        .filterNot { it.id == event.peer.id } + event.peer
                    appendLog(
                        state.copy(
                            discoveredPeers = updated,
                            statusMessage = "Found ${updated.size} nearby device(s).",
                        ),
                        "Found peer: ${event.peer.displayName}",
                    )
                }
            }

            is TransportEvent.PeerLost -> {
                val lostActiveRequest = _uiState.value.requestingPeerId == event.peerId
                if (lostActiveRequest) {
                    cancelConnectionTimeout()
                }
                _uiState.update { state ->
                    val updated = state.discoveredPeers.filterNot { it.id == event.peerId }
                    appendLog(
                        state.copy(
                            discoveredPeers = updated,
                            requestingPeerId = if (state.requestingPeerId == event.peerId) null else state.requestingPeerId,
                            statusMessage = if (lostActiveRequest) {
                                "Nearby device disappeared before connecting."
                            } else {
                                state.statusMessage
                            },
                        ),
                        if (lostActiveRequest) {
                            "Requested peer disappeared before connecting."
                        } else {
                            "Peer left range."
                        },
                    )
                }
            }

            is TransportEvent.ConnectionInitiated -> {
                val current = _uiState.value
                // Never clobber an active session or an existing pending confirmation.
                if (current.connectedPeer != null) {
                    viewModelScope.launch {
                        safeTransportResult { transport.rejectConnection(event.authentication.peerId) }
                    }
                    _uiState.update { state ->
                        appendLog(
                            state,
                            "Ignored connection request while already connected.",
                        )
                    }
                    return
                }
                val existingPending = current.pendingAuthentication
                if (existingPending != null) {
                    if (existingPending.peerId == event.authentication.peerId) {
                        _uiState.update { state ->
                            appendLog(
                                state,
                                "Ignored duplicate connection initiation callback.",
                            )
                        }
                        return
                    }
                    viewModelScope.launch {
                        safeTransportResult { transport.rejectConnection(event.authentication.peerId) }
                    }
                    _uiState.update { state ->
                        appendLog(
                            state,
                            "Rejected competing connection request while authenticating another peer.",
                        )
                    }
                    return
                }
                val activeRequestPeerId = current.requestingPeerId
                if (activeRequestPeerId != null && activeRequestPeerId != event.authentication.peerId) {
                    viewModelScope.launch {
                        safeTransportResult { transport.rejectConnection(event.authentication.peerId) }
                    }
                    _uiState.update { state ->
                        appendLog(
                            state,
                            "Rejected competing connection request while connecting to another peer.",
                        )
                    }
                    return
                }

                // Always move to Authentication screen for explicit human confirmation on BOTH devices.
                startConnectionTimeout(
                    event.authentication.peerId,
                    "Authentication timed out before both devices accepted."
                )
                _uiState.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            screen = PrototypeScreen.AUTHENTICATION,
                            requestingPeerId = null,
                            pendingAuthentication = event.authentication,
                            localAcceptedAuth = false,
                            statusMessage = "Compare the digits on both phones, then Accept or Reject.",
                            errorMessage = null,
                        ),
                        "Connection initiated (${event.authentication.unverifiedDisplayName}, unverified). Digits: ${event.authentication.authToken}.",
                    )
                }
            }

            is TransportEvent.ConnectionEstablished -> {
                val current = _uiState.value
                // Guard against delayed/stale callbacks after timeout, reject, disconnect, or without local consent.
                val matchesAcceptedPending =
                    current.connectedPeer == null &&
                        current.pendingAuthentication?.peerId == event.peer.peerId &&
                        current.localAcceptedAuth
                if (!matchesAcceptedPending) {
                    if (current.connectedPeer?.peerId != event.peer.peerId) {
                        viewModelScope.launch {
                            safeTransportUnit { transport.disconnectFromPeer(event.peer.peerId) }
                        }
                    }
                    _uiState.update { state ->
                        appendLog(
                            state,
                            "Ignored stale or unconfirmed connection-established callback.",
                        )
                    }
                    return
                }

                cancelConnectionTimeout()
                startNewPingSession()
                // Stop advertising/discovery during the active one-to-one test session.
                viewModelScope.launch {
                    safeTransportUnit { transport.stopAdvertising() }
                    safeTransportUnit { transport.stopDiscovery() }
                }
                _uiState.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            screen = PrototypeScreen.CONNECTED,
                            isAdvertising = false,
                            isDiscovering = false,
                            requestingPeerId = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            connectedPeer = event.peer,
                            discoveredPeers = emptyList(),
                            lastPingSequence = 0L,
                            lastPongSequence = null,
                            lastPongRoundTripMs = null,
                            statusMessage = "Connected (temporary session). Not saved as a trusted device.",
                            errorMessage = null,
                        ),
                        "Connected to ${event.peer.unverifiedDisplayName} (temporary session).",
                    )
                }
            }

            is TransportEvent.ConnectionRejected -> {
                val current = _uiState.value
                val matchesActiveAttempt =
                    current.pendingAuthentication?.peerId == event.peerId ||
                        current.requestingPeerId == event.peerId
                if (!matchesActiveAttempt) {
                    _uiState.update { state ->
                        appendLog(state, "Ignored stale rejection callback.")
                    }
                    return
                }
                cancelConnectionTimeout()
                _uiState.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            screen = if (state.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                            requestingPeerId = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            statusMessage = event.detail,
                            errorMessage = event.detail,
                        ),
                        event.detail,
                        isError = true,
                    )
                }
            }

            is TransportEvent.ConnectionFailed -> {
                val current = _uiState.value
                val matchesActiveAttempt =
                    current.pendingAuthentication?.peerId == event.peerId ||
                        current.requestingPeerId == event.peerId
                if (!matchesActiveAttempt) {
                    _uiState.update { state ->
                        appendLog(state, "Ignored stale connection-failure callback.")
                    }
                    return
                }
                cancelConnectionTimeout()
                _uiState.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            screen = if (state.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                            requestingPeerId = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            statusMessage = "Connection failed.",
                            errorMessage = event.detail,
                        ),
                        event.detail,
                        isError = true,
                    )
                }
            }

            is TransportEvent.Disconnected -> {
                val current = _uiState.value
                val matchesCurrent =
                    current.connectedPeer?.peerId == event.peerId ||
                        current.pendingAuthentication?.peerId == event.peerId ||
                        current.requestingPeerId == event.peerId
                if (!matchesCurrent) {
                    _uiState.update { state ->
                        appendLog(state, "Ignored stale disconnect callback.")
                    }
                    return
                }
                cancelConnectionTimeout()
                clearPingSession()
                _uiState.update { state ->
                    val clearStaleSessionError =
                        activeSessionErrorMessage != null && state.errorMessage == activeSessionErrorMessage
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            screen = if (state.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                            connectedPeer = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            requestingPeerId = null,
                            lastPingSequence = 0L,
                            lastPongSequence = null,
                            lastPongRoundTripMs = null,
                            statusMessage = event.reason,
                            errorMessage = if (clearStaleSessionError) null else state.errorMessage,
                        ),
                        event.reason,
                    )
                }
            }

            is TransportEvent.BytesReceived -> {
                handleIncomingBytes(event.peerId, event.bytes)
            }

            is TransportEvent.PayloadTransferProgress -> {
                if (
                    event.peerId == _uiState.value.connectedPeer?.peerId &&
                    (event.status == TransferStatus.FAILURE || event.status == TransferStatus.CANCELED)
                ) {
                    val message = "Payload transfer ${event.status.name.lowercase()}."
                    _uiState.update { state ->
                        activeSessionErrorMessage = message
                        appendLog(
                            state.copy(errorMessage = message),
                            "Payload #${event.payloadId} ${event.status.name.lowercase()}.",
                            isError = true,
                        )
                    }
                }
            }

            is TransportEvent.ErrorOccurred -> {
                _uiState.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(errorMessage = event.message),
                        event.message,
                        isError = true,
                    )
                }
            }
        }
    }

    private fun handleIncomingBytes(peerId: String, bytes: ByteArray) {
        val activePeer = _uiState.value.connectedPeer
        if (activePeer == null || activePeer.peerId != peerId) {
            _uiState.update { state ->
                val message = "Ignored payload from non-active peer."
                activeSessionErrorMessage = message
                appendLog(
                    state.copy(errorMessage = message),
                    "Rejected payload from non-active peer.",
                    isError = true,
                )
            }
            return
        }

        val decoded = PingPongProtocol.decode(bytes)
        decoded.fold(
            onSuccess = { message ->
                when (message) {
                    is PrototypeMessage.Ping -> {
                        val sessionAtReceive = currentSessionId()
                        val pong = PrototypeMessage.Pong(
                            sessionId = message.sessionId,
                            sequence = message.sequence,
                            echoedSentAtEpochMs = message.sentAtEpochMs,
                            respondedAtEpochMs = clockMs(),
                        )
                        val pongBytes = PingPongProtocol.encode(pong)
                        viewModelScope.launch {
                            safeTransportResult { transport.sendBytes(peerId, pongBytes) }
                                .onSuccess {
                                    _uiState.update { state ->
                                        if (state.connectedPeer?.peerId != peerId ||
                                            sessionAtReceive == null ||
                                            !isActiveSession(sessionAtReceive)
                                        ) {
                                            return@update state
                                        }
                                        appendLog(
                                            state.copy(
                                                statusMessage = "Received PING #${message.sequence} and replied with PONG.",
                                            ),
                                            "Received PING #${message.sequence} -> sent PONG.",
                                        )
                                    }
                                }
                                .onFailure { error ->
                                    _uiState.update { state ->
                                        if (state.connectedPeer?.peerId != peerId ||
                                            sessionAtReceive == null ||
                                            !isActiveSession(sessionAtReceive)
                                        ) {
                                            return@update state
                                        }
                                        val message = error.message ?: "Failed to reply with PONG."
                                        activeSessionErrorMessage = message
                                        appendLog(
                                            state.copy(
                                                errorMessage = message,
                                            ),
                                            "Failed to send PONG #${message.sequence}.",
                                            isError = true,
                                        )
                                    }
                                }
                        }
                    }

                    is PrototypeMessage.Pong -> {
                        val matchedSentAt = synchronized(pingLock) {
                            val currentSession = activeSessionId
                            if (currentSession == null || message.sessionId != currentSession) {
                                null
                            } else {
                                val pending = pendingPings[message.sequence]
                                if (pending != null &&
                                    pending.sessionId == currentSession &&
                                    pending.sentAtEpochMs == message.echoedSentAtEpochMs
                                ) {
                                    pendingPings.remove(message.sequence)
                                    pending.sentAtEpochMs
                                } else {
                                    null
                                }
                            }
                        }

                        if (matchedSentAt == null) {
                            _uiState.update { state ->
                                appendLog(
                                    state,
                                    "Ignored unmatched or stale PONG #${message.sequence}.",
                                )
                            }
                            return
                        }

                        val rtt = (clockMs() - matchedSentAt).coerceAtLeast(0L)
                        _uiState.update { state ->
                            activeSessionErrorMessage = null
                            appendLog(
                                state.copy(
                                    lastPongSequence = message.sequence,
                                    lastPongRoundTripMs = rtt,
                                    statusMessage = "Received PONG #${message.sequence} ($rtt ms).",
                                    errorMessage = null,
                                ),
                                "Received PONG #${message.sequence} ($rtt ms).",
                            )
                        }
                    }
                }
            },
            onFailure = { error ->
                _uiState.update { state ->
                    val errMsg = "Rejected invalid message: ${error.message}"
                    activeSessionErrorMessage = errMsg
                    appendLog(
                        state.copy(errorMessage = errMsg),
                        errMsg,
                        isError = true,
                    )
                }
            }
        )
    }

    private fun startConnectionTimeout(peerId: String, message: String) {
        cancelConnectionTimeout()
        connectionTimeoutJob = viewModelScope.launch {
            delay(connectionTimeoutMs)
            val state = _uiState.value
            val matchesPending = state.pendingAuthentication?.peerId == peerId
            val matchesRequest = state.requestingPeerId == peerId
            if (matchesPending || matchesRequest) {
                if (matchesPending) {
                    safeTransportResult { transport.rejectConnection(peerId) }
                } else {
                    safeTransportUnit { transport.disconnectFromPeer(peerId) }
                }
                _uiState.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
                            screen = if (current.isDiscovering) PrototypeScreen.DISCOVERY else PrototypeScreen.HOME,
                            requestingPeerId = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            statusMessage = message,
                            errorMessage = message,
                        ),
                        message,
                        isError = true,
                    )
                }
            }
        }
    }

    private fun cancelConnectionTimeout() {
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = null
    }

    private fun startNewPingSession() {
        synchronized(pingLock) {
            activeSessionId = sessionIdGenerator()
            nextPingSequence = 1L
            pendingPings.clear()
        }
    }

    private fun clearPingSession() {
        synchronized(pingLock) {
            activeSessionId = null
            nextPingSequence = 1L
            pendingPings.clear()
        }
    }

    private fun currentSessionId(): String? = synchronized(pingLock) { activeSessionId }

    private fun isActiveSession(sessionId: String): Boolean =
        synchronized(pingLock) { activeSessionId == sessionId }

    private fun safeCheckAvailability(): TransportAvailability {
        return try {
            transport.checkAvailability()
        } catch (ex: Exception) {
            TransportAvailability.Unavailable(
                reason = "Transport availability check failed (${ex.message ?: "unknown error"}).",
                resolutionHint = "Please try again or restart the app.",
            )
        }
    }

    private suspend fun <T> safeTransportResult(block: suspend () -> Result<T>): Result<T> {
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            Result.failure(ex)
        }
    }

    private suspend fun safeTransportUnit(block: suspend () -> Unit) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Transport cleanup/stop errors must not crash the ViewModel lifecycle.
        }
    }

    private fun appendLog(
        state: PrototypeUiState,
        message: String,
        isError: Boolean = false,
    ): PrototypeUiState {
        val next = (state.sessionLog + PrototypeLogEntry(clockMs(), message, isError))
            .takeLast(MAX_LOG_ENTRIES)
        return state.copy(sessionLog = next)
    }

    companion object {
        const val DEFAULT_SERVICE_ID: String = "dev.projectlink.prototype.nearby"
        const val DEFAULT_CONNECTION_TIMEOUT_MS: Long = 30_000L
        private const val MAX_LOG_ENTRIES: Int = 25
    }
}
