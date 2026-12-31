package dev.projectlink.prototype.state

import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.protocol.TemporaryDeviceName
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.LocalTransport
import dev.projectlink.prototype.transport.PendingAuthentication
import dev.projectlink.prototype.transport.TransferStatus
import dev.projectlink.prototype.transport.TransportAvailability
import dev.projectlink.prototype.transport.TransportEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure Kotlin, lifecycle-independent temporary Nearby session state snapshot.
 *
 * Intentionally excludes Compose navigation, permission dialogs, and local identity UI state
 * so a future ForegroundService can own [SessionController] independently of any Activity.
 */
data class SessionState(
    val localDisplayName: String = "",
    val transportLabel: String = "",
    val availability: TransportAvailability = TransportAvailability.Available,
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
    val isClosed: Boolean = false,
)

/**
 * Service-ready owner of a single temporary [LocalTransport] session.
 *
 * Ownership & lifecycle guarantees:
 * - Owns exactly one [LocalTransport] instance and starts exactly one `transport.events` collector.
 * - Owns connection timeout handling, pending mutual auth, active session ID, PING/PONG correlation,
 *   temporary session error tracking, and the bounded session log.
 * - Contains zero Android UI / navigation dependencies.
 * - All trust remains strictly ephemeral in memory; nothing is persisted.
 * - Never auto-accepts connections and never automatically reconnects.
 * - [close] is idempotent and intended to be called only by the future service owner (or process
 *   shutdown), never by Activity/ViewModel teardown.
 */
class SessionController(
    private val transport: LocalTransport,
    private val serviceId: String = DEFAULT_SERVICE_ID,
    private val localDisplayName: String = TemporaryDeviceName.generate(),
    private val connectionTimeoutMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sessionIdGenerator: () -> String = { PingPongProtocol.generateSessionId() },
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {

    private data class PendingPing(
        val sessionId: String,
        val sentAtEpochMs: Long,
    )

    private val closed = AtomicBoolean(false)
    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + dispatcher)

    private val _state = MutableStateFlow(
        SessionState(
            localDisplayName = localDisplayName,
            transportLabel = transport.transportLabel,
            availability = safeCheckAvailability(),
        )
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private var connectionTimeoutJob: Job? = null
    private val pingLock = Any()
    private var activeSessionId: String? = null
    private var nextPingSequence: Long = 1L
    private val pendingPings = mutableMapOf<Long, PendingPing>()
    private var activeSessionErrorMessage: String? = null

    init {
        scope.launch {
            transport.events.collect { event ->
                handleTransportEvent(event)
            }
        }
    }

    fun refreshAvailability() {
        if (closed.get()) return
        val availability = safeCheckAvailability()
        _state.update { current ->
            if (availability is TransportAvailability.Unavailable) {
                activeSessionErrorMessage = null
            }
            current.copy(
                availability = availability,
                errorMessage = if (availability is TransportAvailability.Unavailable) {
                    availability.reason
                } else {
                    current.errorMessage
                },
            )
        }
    }

    /**
     * Records an unrelated (non-session) error message so a subsequent session disconnect does not
     * silently clear it (e.g., missing runtime permissions or service availability issues).
     */
    fun reportNonSessionError(message: String) {
        if (closed.get()) return
        _state.update { current ->
            activeSessionErrorMessage = null
            current.copy(errorMessage = message)
        }
    }

    fun clearError() {
        if (closed.get()) return
        _state.update { current ->
            activeSessionErrorMessage = null
            current.copy(errorMessage = null)
        }
    }

    fun startAdvertising() {
        if (closed.get()) return
        val availability = safeCheckAvailability()
        if (availability is TransportAvailability.Unavailable) {
            _state.update { current ->
                activeSessionErrorMessage = null
                current.copy(
                    availability = availability,
                    errorMessage = "${availability.reason} ${availability.resolutionHint}",
                    statusMessage = "Advertising unavailable.",
                )
            }
            return
        }

        scope.launch {
            if (closed.get()) return@launch
            _state.update { current ->
                activeSessionErrorMessage = null
                current.copy(errorMessage = null, statusMessage = "Starting advertising...")
            }
            val result = safeTransportResult { transport.startAdvertising(localDisplayName, serviceId) }
            if (closed.get()) return@launch
            result.fold(
                onSuccess = {
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                isAdvertising = true,
                                statusMessage = "Advertising as $localDisplayName. Waiting for a nearby phone...",
                                errorMessage = null,
                            ),
                            "Started advertising as $localDisplayName.",
                        )
                    }
                },
                onFailure = { error ->
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                isAdvertising = false,
                                statusMessage = "Advertising failed.",
                                errorMessage = error.message ?: "Could not start advertising.",
                            ),
                            "Advertising failed: ${error.message ?: "unknown"}",
                            isError = true,
                        )
                    }
                },
            )
        }
    }

    fun stopAdvertising() {
        if (closed.get()) return
        scope.launch {
            if (closed.get()) return@launch
            safeTransportUnit { transport.stopAdvertising() }
            if (closed.get()) return@launch
            _state.update { current ->
                appendLog(
                    current.copy(
                        isAdvertising = false,
                        statusMessage = "Advertising stopped.",
                    ),
                    "Stopped advertising.",
                )
            }
        }
    }

    fun startDiscovery() {
        if (closed.get()) return
        val availability = safeCheckAvailability()
        if (availability is TransportAvailability.Unavailable) {
            _state.update { current ->
                activeSessionErrorMessage = null
                current.copy(
                    availability = availability,
                    errorMessage = "${availability.reason} ${availability.resolutionHint}",
                    statusMessage = "Discovery unavailable.",
                )
            }
            return
        }

        scope.launch {
            if (closed.get()) return@launch
            _state.update { current ->
                activeSessionErrorMessage = null
                current.copy(
                    errorMessage = null,
                    statusMessage = "Starting nearby discovery...",
                )
            }
            val result = safeTransportResult { transport.startDiscovery(serviceId) }
            if (closed.get()) return@launch
            result.fold(
                onSuccess = {
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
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
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                isDiscovering = false,
                                statusMessage = "Discovery failed.",
                                errorMessage = error.message ?: "Could not start discovery.",
                            ),
                            "Discovery failed: ${error.message ?: "unknown"}",
                            isError = true,
                        )
                    }
                },
            )
        }
    }

    fun stopDiscovery() {
        if (closed.get()) return
        scope.launch {
            if (closed.get()) return@launch
            safeTransportUnit { transport.stopDiscovery() }
            if (closed.get()) return@launch
            cancelConnectionTimeout()
            _state.update { current ->
                appendLog(
                    current.copy(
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
        if (closed.get()) return
        if (_state.value.requestingPeerId != null || _state.value.pendingAuthentication != null) {
            return
        }

        scope.launch {
            if (closed.get()) return@launch
            _state.update { current ->
                activeSessionErrorMessage = null
                appendLog(
                    current.copy(
                        requestingPeerId = peer.id,
                        statusMessage = "Requesting connection to ${peer.displayName}...",
                        errorMessage = null,
                    ),
                    "Requesting connection to ${peer.displayName}.",
                )
            }

            startConnectionTimeout(peer.id, "Connection request timed out.")

            val result = safeTransportResult { transport.requestConnection(localDisplayName, peer.id) }
            if (closed.get()) return@launch
            result.onFailure { error ->
                cancelConnectionTimeout()
                _state.update { current ->
                    if (current.requestingPeerId != peer.id) return@update current
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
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
        if (closed.get()) return
        val pending = _state.value.pendingAuthentication ?: return
        if (_state.value.localAcceptedAuth) return

        scope.launch {
            if (closed.get()) return@launch
            _state.update { current ->
                activeSessionErrorMessage = null
                appendLog(
                    current.copy(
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
                "Timed out waiting for the other device to confirm.",
            )

            val result = safeTransportResult { transport.acceptConnection(pending.peerId) }
            if (closed.get()) return@launch
            result.onFailure { error ->
                cancelConnectionTimeout()
                _state.update { current ->
                    if (current.pendingAuthentication?.peerId != pending.peerId) return@update current
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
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
        if (closed.get()) return
        val pending = _state.value.pendingAuthentication ?: return
        cancelConnectionTimeout()

        scope.launch {
            if (closed.get()) return@launch
            safeTransportResult { transport.rejectConnection(pending.peerId) }
            if (closed.get()) return@launch
            _state.update { current ->
                activeSessionErrorMessage = null
                appendLog(
                    current.copy(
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
        if (closed.get()) return
        val peer = _state.value.connectedPeer ?: return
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
            _state.update { current ->
                val message = ex.message ?: "Failed to encode PING."
                activeSessionErrorMessage = message
                current.copy(errorMessage = message)
            }
            return
        }

        scope.launch {
            if (closed.get()) return@launch
            val result = safeTransportResult { transport.sendBytes(peer.peerId, payload) }
            if (closed.get()) return@launch
            result.fold(
                onSuccess = {
                    _state.update { current ->
                        if (current.connectedPeer?.peerId != peer.peerId || !isActiveSession(sessionId)) {
                            return@update current
                        }
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                lastPingSequence = maxOf(current.lastPingSequence, sequence),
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
                    _state.update { current ->
                        if (current.connectedPeer?.peerId != peer.peerId || !isActiveSession(sessionId)) {
                            return@update current
                        }
                        val message = error.message ?: "Failed to send PING."
                        activeSessionErrorMessage = message
                        appendLog(
                            current.copy(
                                errorMessage = message,
                                statusMessage = "PING failed.",
                            ),
                            "Failed to send PING #$sequence: ${error.message ?: "unknown"}",
                            isError = true,
                        )
                    }
                },
            )
        }
    }

    /**
     * Explicitly terminates the active/pending temporary session while keeping the controller open
     * for future user-initiated actions. Never triggers automatic reconnection.
     */
    fun disconnect() {
        if (closed.get()) return
        val peerId = _state.value.connectedPeer?.peerId
            ?: _state.value.pendingAuthentication?.peerId
            ?: _state.value.requestingPeerId
        cancelConnectionTimeout()
        clearPingSession()

        scope.launch {
            if (closed.get()) return@launch
            if (peerId != null) {
                safeTransportUnit { transport.disconnectFromPeer(peerId) }
            }
            if (closed.get()) return@launch
            _state.update { current ->
                activeSessionErrorMessage = null
                appendLog(
                    current.copy(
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

    /**
     * Permanently shuts down this controller, cancels its event collector and timeout jobs, clears
     * session state, and releases the underlying [LocalTransport] exactly once.
     *
     * Idempotent and safe to call multiple times or concurrently. Once closed, the controller
     * ignores all subsequent commands and transport callbacks and cannot silently reconnect.
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancelConnectionTimeout()
        clearPingSession()
        activeSessionErrorMessage = null
        supervisorJob.cancel()
        runCatching { transport.release() }
        _state.update { current ->
            appendLog(
                current.copy(
                    isAdvertising = false,
                    isDiscovering = false,
                    discoveredPeers = emptyList(),
                    requestingPeerId = null,
                    pendingAuthentication = null,
                    localAcceptedAuth = false,
                    connectedPeer = null,
                    lastPingSequence = 0L,
                    lastPongSequence = null,
                    lastPongRoundTripMs = null,
                    statusMessage = "Session controller closed.",
                    errorMessage = null,
                    isClosed = true,
                ),
                "Session controller closed.",
            )
        }
    }

    private fun handleTransportEvent(event: TransportEvent) {
        if (closed.get()) return
        when (event) {
            is TransportEvent.PeerFound -> {
                _state.update { current ->
                    val updated = current.discoveredPeers
                        .filterNot { it.id == event.peer.id } + event.peer
                    appendLog(
                        current.copy(
                            discoveredPeers = updated,
                            statusMessage = "Found ${updated.size} nearby device(s).",
                        ),
                        "Found peer: ${event.peer.displayName}",
                    )
                }
            }

            is TransportEvent.PeerLost -> {
                val lostActiveRequest = _state.value.requestingPeerId == event.peerId
                if (lostActiveRequest) {
                    cancelConnectionTimeout()
                }
                _state.update { current ->
                    val updated = current.discoveredPeers.filterNot { it.id == event.peerId }
                    appendLog(
                        current.copy(
                            discoveredPeers = updated,
                            requestingPeerId = if (current.requestingPeerId == event.peerId) null else current.requestingPeerId,
                            statusMessage = if (lostActiveRequest) {
                                "Nearby device disappeared before connecting."
                            } else {
                                current.statusMessage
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
                val current = _state.value
                // Never clobber an active session or an existing pending confirmation.
                if (current.connectedPeer != null) {
                    scope.launch {
                        if (!closed.get()) {
                            safeTransportResult { transport.rejectConnection(event.authentication.peerId) }
                        }
                    }
                    _state.update { state ->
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
                        _state.update { state ->
                            appendLog(
                                state,
                                "Ignored duplicate connection initiation callback.",
                            )
                        }
                        return
                    }
                    scope.launch {
                        if (!closed.get()) {
                            safeTransportResult { transport.rejectConnection(event.authentication.peerId) }
                        }
                    }
                    _state.update { state ->
                        appendLog(
                            state,
                            "Rejected competing connection request while authenticating another peer.",
                        )
                    }
                    return
                }
                val activeRequestPeerId = current.requestingPeerId
                if (activeRequestPeerId != null && activeRequestPeerId != event.authentication.peerId) {
                    scope.launch {
                        if (!closed.get()) {
                            safeTransportResult { transport.rejectConnection(event.authentication.peerId) }
                        }
                    }
                    _state.update { state ->
                        appendLog(
                            state,
                            "Rejected competing connection request while connecting to another peer.",
                        )
                    }
                    return
                }

                // Always surface digits for explicit human confirmation on BOTH devices.
                startConnectionTimeout(
                    event.authentication.peerId,
                    "Authentication timed out before both devices accepted.",
                )
                _state.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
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
                val current = _state.value
                // Guard against delayed/stale callbacks after timeout, reject, disconnect, or without local consent.
                val matchesAcceptedPending =
                    current.connectedPeer == null &&
                        current.pendingAuthentication?.peerId == event.peer.peerId &&
                        current.localAcceptedAuth
                if (!matchesAcceptedPending) {
                    if (current.connectedPeer?.peerId != event.peer.peerId) {
                        scope.launch {
                            if (!closed.get()) {
                                safeTransportUnit { transport.disconnectFromPeer(event.peer.peerId) }
                            }
                        }
                    }
                    _state.update { state ->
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
                scope.launch {
                    if (closed.get()) return@launch
                    safeTransportUnit { transport.stopAdvertising() }
                    safeTransportUnit { transport.stopDiscovery() }
                }
                _state.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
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
                val current = _state.value
                val matchesActiveAttempt =
                    current.pendingAuthentication?.peerId == event.peerId ||
                        current.requestingPeerId == event.peerId
                if (!matchesActiveAttempt) {
                    _state.update { state ->
                        appendLog(state, "Ignored stale rejection callback.")
                    }
                    return
                }
                cancelConnectionTimeout()
                _state.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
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
                val current = _state.value
                val matchesActiveAttempt =
                    current.pendingAuthentication?.peerId == event.peerId ||
                        current.requestingPeerId == event.peerId
                if (!matchesActiveAttempt) {
                    _state.update { state ->
                        appendLog(state, "Ignored stale connection-failure callback.")
                    }
                    return
                }
                cancelConnectionTimeout()
                _state.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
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
                val current = _state.value
                val matchesCurrent =
                    current.connectedPeer?.peerId == event.peerId ||
                        current.pendingAuthentication?.peerId == event.peerId ||
                        current.requestingPeerId == event.peerId
                if (!matchesCurrent) {
                    _state.update { state ->
                        appendLog(state, "Ignored stale disconnect callback.")
                    }
                    return
                }
                cancelConnectionTimeout()
                clearPingSession()
                _state.update { state ->
                    val clearStaleSessionError =
                        activeSessionErrorMessage != null && state.errorMessage == activeSessionErrorMessage
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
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
                    event.peerId == _state.value.connectedPeer?.peerId &&
                    (event.status == TransferStatus.FAILURE || event.status == TransferStatus.CANCELED)
                ) {
                    val message = "Payload transfer ${event.status.name.lowercase()}."
                    _state.update { state ->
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
                _state.update { state ->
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
        val activePeer = _state.value.connectedPeer
        if (activePeer == null || activePeer.peerId != peerId) {
            _state.update { state ->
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
                        scope.launch {
                            if (closed.get()) return@launch
                            safeTransportResult { transport.sendBytes(peerId, pongBytes) }
                                .onSuccess {
                                    if (closed.get()) return@onSuccess
                                    _state.update { state ->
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
                                    if (closed.get()) return@onFailure
                                    _state.update { state ->
                                        if (state.connectedPeer?.peerId != peerId ||
                                            sessionAtReceive == null ||
                                            !isActiveSession(sessionAtReceive)
                                        ) {
                                            return@update state
                                        }
                                        val errMsg = error.message ?: "Failed to reply with PONG."
                                        activeSessionErrorMessage = errMsg
                                        appendLog(
                                            state.copy(
                                                errorMessage = errMsg,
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
                            _state.update { state ->
                                appendLog(
                                    state,
                                    "Ignored unmatched or stale PONG #${message.sequence}.",
                                )
                            }
                            return
                        }

                        val rtt = (clockMs() - matchedSentAt).coerceAtLeast(0L)
                        _state.update { state ->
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
                _state.update { state ->
                    val errMsg = "Rejected invalid message: ${error.message}"
                    activeSessionErrorMessage = errMsg
                    appendLog(
                        state.copy(errorMessage = errMsg),
                        errMsg,
                        isError = true,
                    )
                }
            },
        )
    }

    private fun startConnectionTimeout(peerId: String, message: String) {
        cancelConnectionTimeout()
        connectionTimeoutJob = scope.launch {
            delay(connectionTimeoutMs)
            if (closed.get()) return@launch
            val state = _state.value
            val matchesPending = state.pendingAuthentication?.peerId == peerId
            val matchesRequest = state.requestingPeerId == peerId
            if (matchesPending || matchesRequest) {
                if (matchesPending) {
                    safeTransportResult { transport.rejectConnection(peerId) }
                } else {
                    safeTransportUnit { transport.disconnectFromPeer(peerId) }
                }
                if (closed.get()) return@launch
                _state.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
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
            // Transport cleanup/stop errors must not crash the session controller lifecycle.
        }
    }

    private fun appendLog(
        state: SessionState,
        message: String,
        isError: Boolean = false,
    ): SessionState {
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
