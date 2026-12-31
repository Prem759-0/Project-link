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
import dev.projectlink.prototype.transport.runTransportCatching
import dev.projectlink.prototype.transport.runTransportUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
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
 * Concurrency & ownership model:
 * - Single serialized FIFO command/event queue ([commandQueue]) processed by one owner coroutine.
 * - All session state, attempt generations, timeout ownership, PING/PONG correlation, session error
 *   tracking, and shutdown decisions are owned exclusively by that single owner coroutine — no
 *   scattered locks.
 * - Suspending transport calls run on child coroutines under [operationsJob] so they never block
 *   the command queue, always propagate [CancellationException], and post results back to the queue
 *   tagged with immutable attempt/session identity.
 * - Public methods are safe to call from any thread and enqueue work without blocking.
 * - [close] sets [closeRequested] immediately, cancels [operationsJob] (all in-flight calls and
 *   timeouts), and finalizes through the serialized queue so [LocalTransport.release] runs exactly
 *   once and no command, timeout, or late callback can mutate state afterwards.
 *
 * Security & protocol guarantees:
 * - Contains zero Android UI / navigation dependencies.
 * - All trust remains strictly ephemeral in memory; nothing is persisted.
 * - Never auto-accepts connections and never automatically reconnects.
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

    private enum class AttemptKind {
        OUTGOING_REQUEST,
        AUTHENTICATION,
    }

    private data class ConnectionAttempt(
        val id: Long,
        val kind: AttemptKind,
        val peerId: String,
        val localAccepted: Boolean = false,
    )

    private data class AttemptTimeout(
        val attemptId: Long,
        val kind: AttemptKind,
        val job: Job,
    )

    private data class PendingPing(
        val sessionId: String,
        val sentAtEpochMs: Long,
    )

    private sealed interface Command {
        data object RefreshAvailability : Command
        data class ReportNonSessionError(val message: String) : Command
        data object ClearError : Command

        data object StartAdvertising : Command
        data class StartAdvertisingFinished(val result: Result<Unit>) : Command
        data object StopAdvertising : Command
        data object StopAdvertisingFinished : Command

        data object StartDiscovery : Command
        data class StartDiscoveryFinished(val result: Result<Unit>) : Command
        data object StopDiscovery : Command
        data object StopDiscoveryFinished : Command

        data class ConnectToPeer(val peer: DiscoveredPeer) : Command
        data class RequestConnectionFinished(val attemptId: Long, val result: Result<Unit>) : Command

        data object AcceptPendingAuthentication : Command
        data class AcceptAuthenticationFinished(val attemptId: Long, val result: Result<Unit>) : Command
        data object RejectPendingAuthentication : Command

        data class SendPing(val requestedAtEpochMs: Long) : Command
        data class SendPingFinished(
            val sessionId: String,
            val peerId: String,
            val sequence: Long,
            val pending: PendingPing,
            val payloadSize: Int,
            val result: Result<Long>,
        ) : Command
        data class SendPongFinished(
            val sessionId: String,
            val peerId: String,
            val sequence: Long,
            val result: Result<Long>,
        ) : Command

        data object Disconnect : Command
        data object DisconnectFinished : Command

        data class TimeoutExpired(
            val attemptId: Long,
            val kind: AttemptKind,
            val peerId: String,
            val message: String,
        ) : Command

        data class TransportEventReceived(val event: TransportEvent) : Command
        data object Close : Command
    }

    private val closeRequested = AtomicBoolean(false)
    private val releasedOnce = AtomicBoolean(false)

    private val ownerJob = SupervisorJob()
    private val ownerScope = CoroutineScope(ownerJob + dispatcher)

    private val eventsJob = SupervisorJob()
    private val eventsScope = CoroutineScope(eventsJob + dispatcher)

    private val operationsJob = SupervisorJob()
    private val operationsScope = CoroutineScope(operationsJob + dispatcher)

    private val commandQueue = Channel<Command>(capacity = Channel.UNLIMITED)

    private val _state = MutableStateFlow(
        SessionState(
            localDisplayName = localDisplayName,
            transportLabel = transport.transportLabel,
            availability = safeCheckAvailability(),
        )
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /** True once [close] has been requested (even before queued finalization completes). */
    val isClosedOrClosing: Boolean
        get() = closeRequested.get()

    // Owner-coroutine-confined mutable state (no locks required).
    private var closed: Boolean = false
    private var nextAttemptId: Long = 1L
    private var activeAttempt: ConnectionAttempt? = null
    private var activeTimeout: AttemptTimeout? = null
    private var activeSessionId: String? = null
    private var nextPingSequence: Long = 1L
    private val pendingPings = mutableMapOf<Long, PendingPing>()
    private var activeSessionErrorMessage: String? = null

    init {
        ownerScope.launch {
            processCommands()
        }
        eventsScope.launch {
            transport.events.collect { event ->
                if (!closeRequested.get()) {
                    enqueue(Command.TransportEventReceived(event))
                }
            }
        }
    }

    fun refreshAvailability() {
        enqueue(Command.RefreshAvailability)
    }

    /**
     * Records an unrelated (non-session) error message so a subsequent session disconnect does not
     * silently clear it (e.g., missing runtime permissions or service availability issues).
     */
    fun reportNonSessionError(message: String) {
        enqueue(Command.ReportNonSessionError(message))
    }

    fun clearError() {
        enqueue(Command.ClearError)
    }

    fun startAdvertising() {
        enqueue(Command.StartAdvertising)
    }

    fun stopAdvertising() {
        enqueue(Command.StopAdvertising)
    }

    fun startDiscovery() {
        enqueue(Command.StartDiscovery)
    }

    fun stopDiscovery() {
        enqueue(Command.StopDiscovery)
    }

    fun connectToPeer(peer: DiscoveredPeer) {
        enqueue(Command.ConnectToPeer(peer))
    }

    fun acceptPendingAuthentication() {
        enqueue(Command.AcceptPendingAuthentication)
    }

    fun rejectPendingAuthentication() {
        enqueue(Command.RejectPendingAuthentication)
    }

    fun sendPing() {
        if (closeRequested.get()) return
        // Capture timestamp at request time so queued rapid PINGs keep distinct send timestamps.
        enqueue(Command.SendPing(requestedAtEpochMs = clockMs()))
    }

    /**
     * Explicitly terminates the active/pending temporary session while keeping the controller open
     * for future user-initiated actions. Never triggers automatic reconnection.
     */
    fun disconnect() {
        enqueue(Command.Disconnect)
    }

    /**
     * Permanently shuts down this controller, cancels all in-flight operations and timeouts, stops
     * transport event collection, and releases the underlying [LocalTransport] exactly once.
     *
     * Idempotent and safe to call from any thread. Once called, no new operation can begin and late
     * results cannot mutate state or silently reconnect.
     */
    fun close() {
        if (!closeRequested.compareAndSet(false, true)) return
        operationsJob.cancel()
        if (commandQueue.trySend(Command.Close).isFailure) {
            finalizeClose()
        }
    }

    private fun enqueue(command: Command) {
        if (closeRequested.get() && command !is Command.Close) return
        commandQueue.trySend(command)
    }

    private suspend fun processCommands() {
        try {
            for (command in commandQueue) {
                if (command is Command.Close) {
                    finalizeClose()
                    return
                }
                if (closed || closeRequested.get()) {
                    continue
                }
                handleCommand(command)
            }
        } finally {
            if (closeRequested.get() && !closed) {
                finalizeClose()
            }
        }
    }

    private fun handleCommand(command: Command) {
        when (command) {
            Command.RefreshAvailability -> {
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

            is Command.ReportNonSessionError -> {
                _state.update { current ->
                    activeSessionErrorMessage = null
                    current.copy(errorMessage = command.message)
                }
            }

            Command.ClearError -> {
                _state.update { current ->
                    activeSessionErrorMessage = null
                    current.copy(errorMessage = null)
                }
            }

            Command.StartAdvertising -> {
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
                _state.update { current ->
                    activeSessionErrorMessage = null
                    current.copy(errorMessage = null, statusMessage = "Starting advertising...")
                }
                launchTransportCall {
                    val result = runTransportCatching {
                        transport.startAdvertising(localDisplayName, serviceId)
                    }.fold(
                        onSuccess = { it },
                        onFailure = { Result.failure(it) },
                    )
                    if (!closeRequested.get()) {
                        enqueue(Command.StartAdvertisingFinished(result))
                    }
                }
            }

            is Command.StartAdvertisingFinished -> {
                command.result.fold(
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

            Command.StopAdvertising -> {
                launchTransportCall {
                    runTransportUnit { transport.stopAdvertising() }
                    if (!closeRequested.get()) {
                        enqueue(Command.StopAdvertisingFinished)
                    }
                }
            }

            Command.StopAdvertisingFinished -> {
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

            Command.StartDiscovery -> {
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
                _state.update { current ->
                    activeSessionErrorMessage = null
                    current.copy(
                        errorMessage = null,
                        statusMessage = "Starting nearby discovery...",
                    )
                }
                launchTransportCall {
                    val result = runTransportCatching {
                        transport.startDiscovery(serviceId)
                    }.fold(
                        onSuccess = { it },
                        onFailure = { Result.failure(it) },
                    )
                    if (!closeRequested.get()) {
                        enqueue(Command.StartDiscoveryFinished(result))
                    }
                }
            }

            is Command.StartDiscoveryFinished -> {
                command.result.fold(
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

            Command.StopDiscovery -> {
                // Cancel only an outgoing discovery-initiated request timeout; never cancel an
                // active authentication timeout.
                val outgoingAttempt = activeAttempt?.takeIf { it.kind == AttemptKind.OUTGOING_REQUEST }
                if (outgoingAttempt != null) {
                    cancelTimeoutForAttempt(outgoingAttempt.id)
                    activeAttempt = null
                }
                _state.update { current ->
                    appendLog(
                        current.copy(
                            isDiscovering = false,
                            requestingPeerId = if (outgoingAttempt != null) null else current.requestingPeerId,
                            discoveredPeers = emptyList(),
                            statusMessage = "Discovery stopped.",
                        ),
                        "Stopped discovery.",
                    )
                }
                launchTransportCall {
                    runTransportUnit { transport.stopDiscovery() }
                    if (!closeRequested.get()) {
                        enqueue(Command.StopDiscoveryFinished)
                    }
                }
            }

            Command.StopDiscoveryFinished -> {
                // State already updated on StopDiscovery to keep timeout ownership deterministic.
            }

            is Command.ConnectToPeer -> {
                if (activeAttempt != null || _state.value.connectedPeer != null) {
                    return
                }
                val attempt = ConnectionAttempt(
                    id = nextAttemptId++,
                    kind = AttemptKind.OUTGOING_REQUEST,
                    peerId = command.peer.id,
                )
                activeAttempt = attempt
                _state.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
                            requestingPeerId = command.peer.id,
                            statusMessage = "Requesting connection to ${command.peer.displayName}...",
                            errorMessage = null,
                        ),
                        "Requesting connection to ${command.peer.displayName}.",
                    )
                }
                startConnectionTimeout(attempt, "Connection request timed out.")

                launchTransportCall {
                    val result = runTransportCatching {
                        transport.requestConnection(localDisplayName, attempt.peerId)
                    }.fold(
                        onSuccess = { it },
                        onFailure = { Result.failure(it) },
                    )
                    if (!closeRequested.get()) {
                        enqueue(Command.RequestConnectionFinished(attempt.id, result))
                    }
                }
            }

            is Command.RequestConnectionFinished -> {
                val currentAttempt = activeAttempt ?: return
                if (currentAttempt.id != command.attemptId || currentAttempt.kind != AttemptKind.OUTGOING_REQUEST) {
                    return
                }
                command.result.onFailure { error ->
                    cancelTimeoutForAttempt(currentAttempt.id)
                    activeAttempt = null
                    _state.update { current ->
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

            Command.AcceptPendingAuthentication -> {
                val attempt = activeAttempt ?: return
                if (attempt.kind != AttemptKind.AUTHENTICATION || attempt.localAccepted) {
                    return
                }
                val pending = _state.value.pendingAuthentication ?: return
                if (pending.peerId != attempt.peerId) return

                val acceptedAttempt = attempt.copy(localAccepted = true)
                activeAttempt = acceptedAttempt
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
                    acceptedAttempt,
                    "Timed out waiting for the other device to confirm.",
                )

                launchTransportCall {
                    val result = runTransportCatching {
                        transport.acceptConnection(acceptedAttempt.peerId)
                    }.fold(
                        onSuccess = { it },
                        onFailure = { Result.failure(it) },
                    )
                    if (!closeRequested.get()) {
                        enqueue(Command.AcceptAuthenticationFinished(acceptedAttempt.id, result))
                    }
                }
            }

            is Command.AcceptAuthenticationFinished -> {
                val currentAttempt = activeAttempt ?: return
                if (currentAttempt.id != command.attemptId || currentAttempt.kind != AttemptKind.AUTHENTICATION) {
                    return
                }
                command.result.onFailure { error ->
                    cancelTimeoutForAttempt(currentAttempt.id)
                    activeAttempt = null
                    _state.update { current ->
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

            Command.RejectPendingAuthentication -> {
                val attempt = activeAttempt ?: return
                if (attempt.kind != AttemptKind.AUTHENTICATION) return
                val pending = _state.value.pendingAuthentication ?: return
                if (pending.peerId != attempt.peerId) return

                // Clear local attempt state immediately so a late rejectConnection result can never
                // cancel or clear a subsequent attempt reusing the same peer ID.
                cancelTimeoutForAttempt(attempt.id)
                activeAttempt = null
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

                launchTransportCall {
                    runTransportCatching { transport.rejectConnection(attempt.peerId) }
                }
            }

            is Command.SendPing -> {
                val peer = _state.value.connectedPeer ?: return
                val currentSession = activeSessionId ?: return
                val sequence = nextPingSequence++
                val pending = PendingPing(sessionId = currentSession, sentAtEpochMs = command.requestedAtEpochMs)
                pendingPings[sequence] = pending

                val payload = try {
                    PingPongProtocol.encode(
                        PrototypeMessage.Ping(
                            sessionId = currentSession,
                            sequence = sequence,
                            sentAtEpochMs = command.requestedAtEpochMs,
                        )
                    )
                } catch (ex: IllegalArgumentException) {
                    if (activeSessionId == currentSession && pendingPings[sequence] == pending) {
                        pendingPings.remove(sequence)
                    }
                    _state.update { current ->
                        val message = ex.message ?: "Failed to encode PING."
                        activeSessionErrorMessage = message
                        current.copy(errorMessage = message)
                    }
                    return
                }

                launchTransportCall {
                    val result = runTransportCatching {
                        transport.sendBytes(peer.peerId, payload)
                    }.fold(
                        onSuccess = { it },
                        onFailure = { Result.failure(it) },
                    )
                    if (!closeRequested.get()) {
                        enqueue(
                            Command.SendPingFinished(
                                sessionId = currentSession,
                                peerId = peer.peerId,
                                sequence = sequence,
                                pending = pending,
                                payloadSize = payload.size,
                                result = result,
                            )
                        )
                    }
                }
            }

            is Command.SendPingFinished -> {
                command.result.fold(
                    onSuccess = {
                        _state.update { current ->
                            if (current.connectedPeer?.peerId != command.peerId || activeSessionId != command.sessionId) {
                                return@update current
                            }
                            activeSessionErrorMessage = null
                            appendLog(
                                current.copy(
                                    lastPingSequence = maxOf(current.lastPingSequence, command.sequence),
                                    statusMessage = "Sent PING #${command.sequence}. Waiting for PONG...",
                                    errorMessage = null,
                                ),
                                "Sent PING #${command.sequence} (${command.payloadSize} bytes).",
                            )
                        }
                    },
                    onFailure = { error ->
                        if (activeSessionId == command.sessionId && pendingPings[command.sequence] == command.pending) {
                            pendingPings.remove(command.sequence)
                        }
                        _state.update { current ->
                            if (current.connectedPeer?.peerId != command.peerId || activeSessionId != command.sessionId) {
                                return@update current
                            }
                            val message = error.message ?: "Failed to send PING."
                            activeSessionErrorMessage = message
                            appendLog(
                                current.copy(
                                    errorMessage = message,
                                    statusMessage = "PING failed.",
                                ),
                                "Failed to send PING #${command.sequence}: ${error.message ?: "unknown"}",
                                isError = true,
                            )
                        }
                    },
                )
            }

            is Command.SendPongFinished -> {
                if (_state.value.connectedPeer?.peerId != command.peerId || activeSessionId != command.sessionId) {
                    return
                }
                command.result
                    .onSuccess {
                        _state.update { current ->
                            appendLog(
                                current.copy(
                                    statusMessage = "Received PING #${command.sequence} and replied with PONG.",
                                ),
                                "Received PING #${command.sequence} -> sent PONG.",
                            )
                        }
                    }
                    .onFailure { error ->
                        _state.update { current ->
                            val errMsg = error.message ?: "Failed to reply with PONG."
                            activeSessionErrorMessage = errMsg
                            appendLog(
                                current.copy(errorMessage = errMsg),
                                "Failed to send PONG #${command.sequence}.",
                                isError = true,
                            )
                        }
                    }
            }

            Command.Disconnect -> {
                val peerId = _state.value.connectedPeer?.peerId ?: activeAttempt?.peerId
                cancelAnyTimeout()
                activeAttempt = null
                clearPingSession()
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
                if (peerId != null) {
                    launchTransportCall {
                        runTransportUnit { transport.disconnectFromPeer(peerId) }
                        if (!closeRequested.get()) {
                            enqueue(Command.DisconnectFinished)
                        }
                    }
                }
            }

            Command.DisconnectFinished -> {
                // Local state already cleared synchronously inside owner processing.
            }

            is Command.TimeoutExpired -> {
                val currentAttempt = activeAttempt ?: return
                if (currentAttempt.id != command.attemptId || currentAttempt.kind != command.kind) {
                    return
                }
                if (activeTimeout?.attemptId != command.attemptId) {
                    return
                }
                // Clear attempt and write timeout state BEFORE suspending on transport cleanup so
                // a new connection event arriving while rejectConnection/disconnectFromPeer is
                // suspended can never be overwritten by this expired timeout.
                activeTimeout = null
                activeAttempt = null
                _state.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
                            requestingPeerId = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            statusMessage = command.message,
                            errorMessage = command.message,
                        ),
                        command.message,
                        isError = true,
                    )
                }

                launchTransportCall {
                    if (command.kind == AttemptKind.AUTHENTICATION) {
                        runTransportCatching { transport.rejectConnection(command.peerId) }
                    } else {
                        runTransportUnit { transport.disconnectFromPeer(command.peerId) }
                    }
                }
            }

            is Command.TransportEventReceived -> {
                handleTransportEvent(command.event)
            }

            Command.Close -> {
                finalizeClose()
            }
        }
    }

    private fun handleTransportEvent(event: TransportEvent) {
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
                val lostOutgoingAttempt = activeAttempt
                    ?.takeIf { it.kind == AttemptKind.OUTGOING_REQUEST && it.peerId == event.peerId }
                if (lostOutgoingAttempt != null) {
                    cancelTimeoutForAttempt(lostOutgoingAttempt.id)
                    activeAttempt = null
                }
                _state.update { current ->
                    val updated = current.discoveredPeers.filterNot { it.id == event.peerId }
                    appendLog(
                        current.copy(
                            discoveredPeers = updated,
                            requestingPeerId = if (lostOutgoingAttempt != null) null else current.requestingPeerId,
                            statusMessage = if (lostOutgoingAttempt != null) {
                                "Nearby device disappeared before connecting."
                            } else {
                                current.statusMessage
                            },
                        ),
                        if (lostOutgoingAttempt != null) {
                            "Requested peer disappeared before connecting."
                        } else {
                            "Peer left range."
                        },
                    )
                }
            }

            is TransportEvent.ConnectionInitiated -> {
                // Never clobber an active session or an existing pending confirmation.
                if (_state.value.connectedPeer != null) {
                    launchTransportCall {
                        runTransportCatching { transport.rejectConnection(event.authentication.peerId) }
                    }
                    _state.update { state ->
                        appendLog(state, "Ignored connection request while already connected.")
                    }
                    return
                }

                val existingAttempt = activeAttempt
                if (existingAttempt?.kind == AttemptKind.AUTHENTICATION) {
                    if (existingAttempt.peerId == event.authentication.peerId) {
                        _state.update { state ->
                            appendLog(state, "Ignored duplicate connection initiation callback.")
                        }
                        return
                    }
                    launchTransportCall {
                        runTransportCatching { transport.rejectConnection(event.authentication.peerId) }
                    }
                    _state.update { state ->
                        appendLog(
                            state,
                            "Rejected competing connection request while authenticating another peer.",
                        )
                    }
                    return
                }

                if (existingAttempt?.kind == AttemptKind.OUTGOING_REQUEST &&
                    existingAttempt.peerId != event.authentication.peerId
                ) {
                    launchTransportCall {
                        runTransportCatching { transport.rejectConnection(event.authentication.peerId) }
                    }
                    _state.update { state ->
                        appendLog(
                            state,
                            "Rejected competing connection request while connecting to another peer.",
                        )
                    }
                    return
                }

                // Always allocate a new attempt generation when entering mutual authentication so
                // any late result from a prior attempt (even for the same peer ID) is rejected.
                if (existingAttempt != null) {
                    cancelTimeoutForAttempt(existingAttempt.id)
                }
                val authAttempt = ConnectionAttempt(
                    id = nextAttemptId++,
                    kind = AttemptKind.AUTHENTICATION,
                    peerId = event.authentication.peerId,
                    localAccepted = false,
                )
                activeAttempt = authAttempt
                startConnectionTimeout(
                    authAttempt,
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
                val attempt = activeAttempt
                val matchesAcceptedPending =
                    _state.value.connectedPeer == null &&
                        attempt != null &&
                        attempt.kind == AttemptKind.AUTHENTICATION &&
                        attempt.peerId == event.peer.peerId &&
                        attempt.localAccepted
                if (!matchesAcceptedPending) {
                    if (_state.value.connectedPeer?.peerId != event.peer.peerId) {
                        launchTransportCall {
                            runTransportUnit { transport.disconnectFromPeer(event.peer.peerId) }
                        }
                    }
                    _state.update { state ->
                        appendLog(state, "Ignored stale or unconfirmed connection-established callback.")
                    }
                    return
                }

                cancelTimeoutForAttempt(attempt!!.id)
                activeAttempt = null
                startNewPingSession()
                // Stop advertising/discovery during the active one-to-one test session.
                launchTransportCall {
                    runTransportUnit { transport.stopAdvertising() }
                    runTransportUnit { transport.stopDiscovery() }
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
                val attempt = activeAttempt
                if (attempt == null || attempt.peerId != event.peerId) {
                    _state.update { state ->
                        appendLog(state, "Ignored stale rejection callback.")
                    }
                    return
                }
                cancelTimeoutForAttempt(attempt.id)
                activeAttempt = null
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
                val attempt = activeAttempt
                if (attempt == null || attempt.peerId != event.peerId) {
                    _state.update { state ->
                        appendLog(state, "Ignored stale connection-failure callback.")
                    }
                    return
                }
                cancelTimeoutForAttempt(attempt.id)
                activeAttempt = null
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
                val matchesConnected = _state.value.connectedPeer?.peerId == event.peerId
                val matchingAttempt = activeAttempt?.takeIf { it.peerId == event.peerId }
                if (!matchesConnected && matchingAttempt == null) {
                    _state.update { state ->
                        appendLog(state, "Ignored stale disconnect callback.")
                    }
                    return
                }
                if (matchingAttempt != null) {
                    cancelTimeoutForAttempt(matchingAttempt.id)
                    activeAttempt = null
                } else {
                    cancelAnyTimeout()
                }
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
                        val sessionAtReceive = activeSessionId ?: return
                        val pong = PrototypeMessage.Pong(
                            sessionId = message.sessionId,
                            sequence = message.sequence,
                            echoedSentAtEpochMs = message.sentAtEpochMs,
                            respondedAtEpochMs = clockMs(),
                        )
                        val pongBytes = PingPongProtocol.encode(pong)
                        launchTransportCall {
                            val result = runTransportCatching {
                                transport.sendBytes(peerId, pongBytes)
                            }.fold(
                                onSuccess = { it },
                                onFailure = { Result.failure(it) },
                            )
                            if (!closeRequested.get()) {
                                enqueue(
                                    Command.SendPongFinished(
                                        sessionId = sessionAtReceive,
                                        peerId = peerId,
                                        sequence = message.sequence,
                                        result = result,
                                    )
                                )
                            }
                        }
                    }

                    is PrototypeMessage.Pong -> {
                        val currentSession = activeSessionId
                        val matchedSentAt = if (currentSession == null || message.sessionId != currentSession) {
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

    private fun startConnectionTimeout(attempt: ConnectionAttempt, message: String) {
        cancelAnyTimeout()
        val job = operationsScope.launch {
            delay(connectionTimeoutMs)
            if (!isActive || closeRequested.get()) return@launch
            enqueue(
                Command.TimeoutExpired(
                    attemptId = attempt.id,
                    kind = attempt.kind,
                    peerId = attempt.peerId,
                    message = message,
                )
            )
        }
        activeTimeout = AttemptTimeout(
            attemptId = attempt.id,
            kind = attempt.kind,
            job = job,
        )
    }

    private fun cancelTimeoutForAttempt(attemptId: Long) {
        val current = activeTimeout ?: return
        if (current.attemptId == attemptId) {
            current.job.cancel()
            activeTimeout = null
        }
    }

    private fun cancelAnyTimeout() {
        activeTimeout?.job?.cancel()
        activeTimeout = null
    }

    private fun startNewPingSession() {
        activeSessionId = sessionIdGenerator()
        nextPingSequence = 1L
        pendingPings.clear()
    }

    private fun clearPingSession() {
        activeSessionId = null
        nextPingSequence = 1L
        pendingPings.clear()
    }

    private fun launchTransportCall(block: suspend () -> Unit) {
        if (closeRequested.get()) return
        operationsScope.launch {
            if (closeRequested.get()) return@launch
            block()
        }
    }

    private fun finalizeClose() {
        closed = true
        eventsJob.cancel()
        operationsJob.cancel()
        cancelAnyTimeout()
        activeAttempt = null
        clearPingSession()
        activeSessionErrorMessage = null
        if (releasedOnce.compareAndSet(false, true)) {
            runCatching { transport.release() }
        }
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
        commandQueue.close()
        ownerJob.cancel()
    }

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
