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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    val pendingCleanupPeerIds: Set<String> = emptySet(),
    val droppedPayloadCount: Long = 0L,
    val isClosed: Boolean = false,
)

/**
 * Service-ready owner of a single temporary [LocalTransport] session.
 *
 * Concurrency & ownership model:
 * - Two bounded lanes processed by one owner coroutine:
 *   1. Control lane ([controlQueue], bounded): commands, timeouts, operation completions, and
 *      critical lifecycle events (`ConnectionInitiated`, `ConnectionEstablished`,
 *      `ConnectionRejected`, `ConnectionFailed`, `Disconnected`, `ErrorOccurred`). Always drained
 *      before payloads.
 *   2. Payload lane ([payloadQueue], bounded by both count AND total queued bytes): incoming
 *      `BytesReceived` events only. On overload, the newest payload is dropped without blocking
 *      control/lifecycle traffic and a single coalesced overload notice is enqueued.
 * - A dedicated conflated [closeChannel] guarantees [close] wakes the owner immediately even under
 *   heavy queue saturation.
 * - All session state, attempt generations, endpoint cleanup quarantine, radio operation
 *   generations, timeout ownership, PING/PONG correlation, session error tracking, and shutdown
 *   decisions are confined to the single owner coroutine.
 *
 * Event correlation & endpoint reuse policy:
 * - Each attempt gets a monotonic [ConnectionAttempt.id] and tracks the adapter-assigned
 *   `transportAttemptToken` when provided.
 * - Events carrying a mismatched `attemptToken` (or missing a token when the active attempt is
 *   token-bound) are rejected as stale even if `peerId` matches identically.
 * - While a reject/timeout/disconnect cleanup for an endpoint is `IN_PROGRESS` or `FAILED`, that
 *   endpoint is quarantined in [cleaningUpEndpoints] and cannot be reused by a new connect or
 *   authentication attempt. Cleanup failures remain quarantined and are logged/reported honestly.
 *
 * Radio operation sequencing:
 * - Advertising and discovery each maintain monotonic `opGen`, latest accepted `intent`, and an
 *   `inFlight` flag so stale starts/stops/session cleanups never overwrite newer user intent and
 *   never launch duplicate overlapping radio calls.
 *
 * Security & protocol guarantees:
 * - Zero Android UI / navigation dependencies.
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
    private val maxQueuedPayloadEvents: Int = DEFAULT_MAX_QUEUED_PAYLOAD_EVENTS,
    private val maxQueuedPayloadBytes: Long = DEFAULT_MAX_QUEUED_PAYLOAD_BYTES,
) {

    private enum class AttemptKind {
        OUTGOING_REQUEST,
        AUTHENTICATION,
    }

    private enum class CleanupState {
        IN_PROGRESS,
        FAILED,
    }

    private data class EndpointCleanup(
        val peerId: String,
        val attemptToken: Long?,
        val reason: String,
        val state: CleanupState,
    )

    private data class ConnectionAttempt(
        val id: Long,
        val kind: AttemptKind,
        val peerId: String,
        val transportAttemptToken: Long? = null,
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

    private data class QueuedPayload(
        val peerId: String,
        val bytes: ByteArray,
    )

    private sealed interface Command {
        data object RefreshAvailability : Command
        data class ReportNonSessionError(val message: String) : Command
        data object ClearError : Command

        data object StartAdvertising : Command
        data class StartAdvertisingFinished(val opGen: Long, val result: Result<Unit>) : Command
        data object StopAdvertising : Command
        data class StopAdvertisingFinished(val opGen: Long) : Command

        data object StartDiscovery : Command
        data class StartDiscoveryFinished(val opGen: Long, val result: Result<Unit>) : Command
        data object StopDiscovery : Command
        data class StopDiscoveryFinished(val opGen: Long) : Command

        data class ConnectToPeer(val peer: DiscoveredPeer) : Command
        data class RequestConnectionFinished(val attemptId: Long, val result: Result<Unit>) : Command

        data object AcceptPendingAuthentication : Command
        data class AcceptAuthenticationFinished(val attemptId: Long, val result: Result<Unit>) : Command
        data object RejectPendingAuthentication : Command

        data class EndpointCleanupFinished(
            val cleanupId: Long,
            val peerId: String,
            val result: Result<Unit>,
        ) : Command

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

        data class TimeoutExpired(
            val attemptId: Long,
            val kind: AttemptKind,
            val peerId: String,
            val message: String,
        ) : Command

        data class TransportEventReceived(val event: TransportEvent) : Command
        data object PayloadOverloadDetected : Command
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

    private val controlQueue = Channel<Command>(capacity = CONTROL_QUEUE_CAPACITY)
    private val payloadQueue = Channel<QueuedPayload>(capacity = maxQueuedPayloadEvents)
    private val closeChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val queuedPayloadCountCounter = AtomicInteger(0)
    private val queuedPayloadBytesCounter = AtomicLong(0L)
    private val droppedPayloadCounter = AtomicLong(0L)
    private val overloadNoticePending = AtomicBoolean(false)

    internal val queuedPayloadCount: Int
        get() = queuedPayloadCountCounter.get()

    internal val queuedPayloadBytes: Long
        get() = queuedPayloadBytesCounter.get()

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
    private var nextCleanupId: Long = 1L
    private var activeAttempt: ConnectionAttempt? = null
    private var activeTimeout: AttemptTimeout? = null
    private var activeSessionId: String? = null
    private var activeTransportAttemptToken: Long? = null
    private var nextPingSequence: Long = 1L
    private val pendingPings = mutableMapOf<Long, PendingPing>()
    private var activeSessionErrorMessage: String? = null

    private val cleaningUpEndpoints = mutableMapOf<String, EndpointCleanup>()
    private val cleanupIdsByPeer = mutableMapOf<String, Long>()

    private var advertisingOpGen: Long = 0L
    private var advertisingIntent: Boolean = false
    private var advertisingInFlight: Boolean = false

    private var discoveryOpGen: Long = 0L
    private var discoveryIntent: Boolean = false
    private var discoveryInFlight: Boolean = false

    init {
        ownerScope.launch {
            processLoop()
        }
        eventsScope.launch {
            transport.events.collect { event ->
                if (closeRequested.get()) return@collect
                when (event) {
                    is TransportEvent.BytesReceived -> {
                        enqueuePayload(event.peerId, event.bytes)
                    }
                    is TransportEvent.PayloadTransferProgress -> {
                        if (event.status == TransferStatus.FAILURE || event.status == TransferStatus.CANCELED) {
                            enqueueControl(Command.TransportEventReceived(event))
                        }
                    }
                    is TransportEvent.PeerFound,
                    is TransportEvent.PeerLost,
                    -> {
                        controlQueue.trySend(Command.TransportEventReceived(event))
                    }
                    // Critical connection lifecycle events must never be dropped silently.
                    is TransportEvent.ConnectionInitiated,
                    is TransportEvent.ConnectionEstablished,
                    is TransportEvent.ConnectionRejected,
                    is TransportEvent.ConnectionFailed,
                    is TransportEvent.Disconnected,
                    is TransportEvent.ErrorOccurred,
                    -> {
                        if (!closeRequested.get()) {
                            controlQueue.send(Command.TransportEventReceived(event))
                        }
                    }
                }
            }
        }
    }

    fun refreshAvailability() = enqueueControl(Command.RefreshAvailability)

    /**
     * Records an unrelated (non-session) error message so a subsequent session disconnect does not
     * silently clear it (e.g., missing runtime permissions or service availability issues).
     */
    fun reportNonSessionError(message: String) = enqueueControl(Command.ReportNonSessionError(message))

    fun clearError() = enqueueControl(Command.ClearError)

    fun startAdvertising() = enqueueControl(Command.StartAdvertising)

    fun stopAdvertising() = enqueueControl(Command.StopAdvertising)

    fun startDiscovery() = enqueueControl(Command.StartDiscovery)

    fun stopDiscovery() = enqueueControl(Command.StopDiscovery)

    fun connectToPeer(peer: DiscoveredPeer) = enqueueControl(Command.ConnectToPeer(peer))

    fun acceptPendingAuthentication() = enqueueControl(Command.AcceptPendingAuthentication)

    fun rejectPendingAuthentication() = enqueueControl(Command.RejectPendingAuthentication)

    fun sendPing() {
        if (closeRequested.get()) return
        // Capture timestamp at request time so queued rapid PINGs keep distinct send timestamps.
        enqueueControl(Command.SendPing(requestedAtEpochMs = clockMs()))
    }

    /**
     * Explicitly terminates the active/pending temporary session while keeping the controller open
     * for future user-initiated actions. Never triggers automatic reconnection.
     */
    fun disconnect() = enqueueControl(Command.Disconnect)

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
        closeChannel.trySend(Unit)
        controlQueue.trySend(Command.Close)
        if (!ownerJob.isActive) {
            finalizeClose()
        }
    }

    private fun enqueueControl(command: Command) {
        if (closeRequested.get() && command !is Command.Close) return
        controlQueue.trySend(command)
    }

    private fun enqueuePayload(peerId: String, bytes: ByteArray) {
        if (closeRequested.get()) return
        val size = bytes.size.toLong()
        while (true) {
            val currentCount = queuedPayloadCountCounter.get()
            val currentBytes = queuedPayloadBytesCounter.get()
            if (currentCount >= maxQueuedPayloadEvents || currentBytes + size > maxQueuedPayloadBytes) {
                recordDroppedPayload()
                return
            }
            if (queuedPayloadCountCounter.compareAndSet(currentCount, currentCount + 1)) {
                val newBytes = queuedPayloadBytesCounter.addAndGet(size)
                if (newBytes > maxQueuedPayloadBytes) {
                    queuedPayloadBytesCounter.addAndGet(-size)
                    queuedPayloadCountCounter.decrementAndGet()
                    recordDroppedPayload()
                    return
                }
                val sent = payloadQueue.trySend(QueuedPayload(peerId = peerId, bytes = bytes))
                if (sent.isFailure) {
                    queuedPayloadBytesCounter.addAndGet(-size)
                    queuedPayloadCountCounter.decrementAndGet()
                    recordDroppedPayload()
                }
                return
            }
        }
    }

    private fun recordDroppedPayload() {
        droppedPayloadCounter.incrementAndGet()
        if (overloadNoticePending.compareAndSet(false, true)) {
            controlQueue.trySend(Command.PayloadOverloadDetected)
        }
    }

    private fun releasePayloadAccounting(payload: QueuedPayload) {
        queuedPayloadCountCounter.decrementAndGet()
        queuedPayloadBytesCounter.addAndGet(-payload.bytes.size.toLong())
    }

    private suspend fun processLoop() {
        try {
            while (!closed) {
                if (closeRequested.get()) {
                    finalizeClose()
                    return
                }

                // Strictly prioritize control/lifecycle traffic over queued payloads.
                val nextControl = controlQueue.tryReceive().getOrNull()
                if (nextControl != null) {
                    if (nextControl is Command.Close || closeRequested.get()) {
                        finalizeClose()
                        return
                    }
                    handleCommand(nextControl)
                    continue
                }

                val nextPayload = payloadQueue.tryReceive().getOrNull()
                if (nextPayload != null) {
                    releasePayloadAccounting(nextPayload)
                    if (!closeRequested.get()) {
                        handleIncomingBytes(nextPayload.peerId, nextPayload.bytes)
                    }
                    continue
                }

                // Wait for whichever lane becomes ready first.
                select<Unit> {
                    closeChannel.onReceiveCatching { }
                    controlQueue.onReceiveCatching { result ->
                        val command = result.getOrNull() ?: return@onReceiveCatching
                        if (command is Command.Close || closeRequested.get()) {
                            finalizeClose()
                        } else {
                            handleCommand(command)
                        }
                    }
                    payloadQueue.onReceiveCatching { result ->
                        val payload = result.getOrNull() ?: return@onReceiveCatching
                        releasePayloadAccounting(payload)
                        if (!closeRequested.get()) {
                            handleIncomingBytes(payload.peerId, payload.bytes)
                        }
                    }
                }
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

            Command.StartAdvertising -> requestStartAdvertising()
            is Command.StartAdvertisingFinished -> onStartAdvertisingFinished(command.opGen, command.result)
            Command.StopAdvertising -> requestStopAdvertising(logStopped = true)
            is Command.StopAdvertisingFinished -> onStopAdvertisingFinished(command.opGen)

            Command.StartDiscovery -> requestStartDiscovery()
            is Command.StartDiscoveryFinished -> onStartDiscoveryFinished(command.opGen, command.result)
            Command.StopDiscovery -> requestStopDiscovery(cancelOutgoingRequest = true)
            is Command.StopDiscoveryFinished -> onStopDiscoveryFinished(command.opGen)

            is Command.ConnectToPeer -> {
                if (activeAttempt != null || _state.value.connectedPeer != null) {
                    return
                }
                val cleanup = cleaningUpEndpoints[command.peer.id]
                if (cleanup != null) {
                    val message = if (cleanup.state == CleanupState.FAILED) {
                        "Endpoint cleanup failed earlier; refusing unsafe reuse."
                    } else {
                        "Previous cleanup for this device is still in progress. Please wait."
                    }
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                statusMessage = message,
                                errorMessage = message,
                            ),
                            "Blocked connect to quarantined endpoint (${cleanup.state}).",
                            isError = true,
                        )
                    }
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
                        enqueueControl(Command.RequestConnectionFinished(attempt.id, result))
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
                        enqueueControl(Command.AcceptAuthenticationFinished(acceptedAttempt.id, result))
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

                // Clear local attempt and quarantine endpoint BEFORE suspending on rejectConnection.
                cancelTimeoutForAttempt(attempt.id)
                activeAttempt = null
                val cleanupId = beginEndpointCleanup(
                    peerId = attempt.peerId,
                    attemptToken = attempt.transportAttemptToken,
                    reason = "local rejection",
                )
                _state.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            requestingPeerId = null,
                            pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                            statusMessage = "Connection rejected locally.",
                            errorMessage = null,
                        ),
                        "Rejected pending connection from ${pending.unverifiedDisplayName}.",
                    )
                }

                launchTransportCall {
                    val result = runTransportCatching { transport.rejectConnection(attempt.peerId) }
                        .fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                    if (!closeRequested.get()) {
                        enqueueControl(Command.EndpointCleanupFinished(cleanupId, attempt.peerId, result))
                    }
                }
            }

            is Command.EndpointCleanupFinished -> {
                val currentCleanupId = cleanupIdsByPeer[command.peerId]
                if (currentCleanupId != command.cleanupId) {
                    return
                }
                val existing = cleaningUpEndpoints[command.peerId] ?: return
                command.result.fold(
                    onSuccess = {
                        cleaningUpEndpoints.remove(command.peerId)
                        cleanupIdsByPeer.remove(command.peerId)
                        _state.update { current ->
                            appendLog(
                                current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet()),
                                "Endpoint cleanup completed (${existing.reason}).",
                            )
                        }
                    },
                    onFailure = { error ->
                        // Keep endpoint quarantined on failure so we never falsely claim it is ready for reuse.
                        cleaningUpEndpoints[command.peerId] = existing.copy(state = CleanupState.FAILED)
                        val message = "Endpoint cleanup failed (${existing.reason}): ${error.message ?: "unknown"}."
                        _state.update { current ->
                            activeSessionErrorMessage = null
                            appendLog(
                                current.copy(
                                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                                    errorMessage = current.errorMessage ?: message,
                                ),
                                message,
                                isError = true,
                            )
                        }
                    },
                )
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
                        enqueueControl(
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
                val token = activeTransportAttemptToken ?: activeAttempt?.transportAttemptToken
                cancelAnyTimeout()
                activeAttempt = null
                clearPingSession()
                val cleanupId = if (peerId != null) {
                    beginEndpointCleanup(peerId = peerId, attemptToken = token, reason = "disconnect")
                } else {
                    null
                }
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
                            pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                            statusMessage = "Disconnected. Temporary session cleared.",
                            errorMessage = null,
                        ),
                        "Disconnected from temporary session.",
                    )
                }
                if (peerId != null && cleanupId != null) {
                    launchTransportCall {
                        val result = runTransportCatching { transport.disconnectFromPeer(peerId) }
                        if (!closeRequested.get()) {
                            enqueueControl(Command.EndpointCleanupFinished(cleanupId, peerId, result))
                        }
                    }
                }
            }

            is Command.TimeoutExpired -> {
                val currentAttempt = activeAttempt ?: return
                if (currentAttempt.id != command.attemptId || currentAttempt.kind != command.kind) {
                    return
                }
                if (activeTimeout?.attemptId != command.attemptId) {
                    return
                }
                // Clear attempt, quarantine endpoint, and record timeout BEFORE suspending cleanup.
                activeTimeout = null
                activeAttempt = null
                val cleanupId = beginEndpointCleanup(
                    peerId = command.peerId,
                    attemptToken = currentAttempt.transportAttemptToken,
                    reason = "timeout",
                )
                _state.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
                            requestingPeerId = null,
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                            statusMessage = command.message,
                            errorMessage = command.message,
                        ),
                        command.message,
                        isError = true,
                    )
                }

                launchTransportCall {
                    val result = if (command.kind == AttemptKind.AUTHENTICATION) {
                        runTransportCatching { transport.rejectConnection(command.peerId) }
                            .fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                    } else {
                        runTransportCatching { transport.disconnectFromPeer(command.peerId) }
                    }
                    if (!closeRequested.get()) {
                        enqueueControl(Command.EndpointCleanupFinished(cleanupId, command.peerId, result))
                    }
                }
            }

            is Command.TransportEventReceived -> {
                handleTransportEvent(command.event)
            }

            Command.PayloadOverloadDetected -> {
                overloadNoticePending.set(false)
                val totalDropped = droppedPayloadCounter.get()
                val errMsg = "Receive queue overloaded; dropped incoming payload(s) (total dropped: $totalDropped)."
                _state.update { current ->
                    activeSessionErrorMessage = errMsg
                    appendLog(
                        current.copy(
                            droppedPayloadCount = totalDropped,
                            errorMessage = errMsg,
                        ),
                        errMsg,
                        isError = true,
                    )
                }
            }

            Command.Close -> {
                finalizeClose()
            }
        }
    }

    private fun requestStartAdvertising() {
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
        advertisingIntent = true
        val gen = ++advertisingOpGen
        if (advertisingInFlight) {
            _state.update { current ->
                current.copy(statusMessage = "Starting advertising...")
            }
            return
        }
        launchStartAdvertising(gen)
    }

    private fun launchStartAdvertising(gen: Long) {
        advertisingInFlight = true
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
                enqueueControl(Command.StartAdvertisingFinished(gen, result))
            }
        }
    }

    private fun onStartAdvertisingFinished(gen: Long, result: Result<Unit>) {
        advertisingInFlight = false
        if (gen != advertisingOpGen) {
            when {
                !advertisingIntent && result.isSuccess -> launchStopAdvertising(advertisingOpGen)
                advertisingIntent && result.isFailure -> launchStartAdvertising(advertisingOpGen)
                advertisingIntent && result.isSuccess -> {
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
                }
            }
            return
        }
        if (!advertisingIntent) {
            if (result.isSuccess) {
                launchStopAdvertising(advertisingOpGen)
            }
            return
        }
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
                advertisingIntent = false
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

    private fun requestStopAdvertising(logStopped: Boolean) {
        advertisingIntent = false
        val gen = ++advertisingOpGen
        _state.update { current ->
            val updated = current.copy(
                isAdvertising = false,
                statusMessage = if (logStopped) "Advertising stopped." else current.statusMessage,
            )
            if (logStopped) appendLog(updated, "Stopped advertising.") else updated
        }
        if (advertisingInFlight) {
            return
        }
        launchStopAdvertising(gen)
    }

    private fun launchStopAdvertising(gen: Long) {
        advertisingInFlight = true
        launchTransportCall {
            runTransportUnit { transport.stopAdvertising() }
            if (!closeRequested.get()) {
                enqueueControl(Command.StopAdvertisingFinished(gen))
            }
        }
    }

    private fun onStopAdvertisingFinished(gen: Long) {
        advertisingInFlight = false
        if (gen != advertisingOpGen && advertisingIntent) {
            // A newer start arrived while this stop was in flight; fulfill latest accepted user intent.
            launchStartAdvertising(advertisingOpGen)
        }
    }

    private fun requestStartDiscovery() {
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
        discoveryIntent = true
        val gen = ++discoveryOpGen
        if (discoveryInFlight) {
            _state.update { current ->
                current.copy(statusMessage = "Starting nearby discovery...")
            }
            return
        }
        launchStartDiscovery(gen)
    }

    private fun launchStartDiscovery(gen: Long) {
        discoveryInFlight = true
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
                enqueueControl(Command.StartDiscoveryFinished(gen, result))
            }
        }
    }

    private fun onStartDiscoveryFinished(gen: Long, result: Result<Unit>) {
        discoveryInFlight = false
        if (gen != discoveryOpGen) {
            when {
                !discoveryIntent && result.isSuccess -> launchStopDiscovery(discoveryOpGen)
                discoveryIntent && result.isFailure -> launchStartDiscovery(discoveryOpGen)
                discoveryIntent && result.isSuccess -> {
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
                }
            }
            return
        }
        if (!discoveryIntent) {
            if (result.isSuccess) {
                launchStopDiscovery(discoveryOpGen)
            }
            return
        }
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
                discoveryIntent = false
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

    private fun requestStopDiscovery(cancelOutgoingRequest: Boolean, logStopped: Boolean = true) {
        discoveryIntent = false
        val gen = ++discoveryOpGen
        // Cancel only an outgoing discovery-initiated request timeout; never cancel an
        // active authentication timeout.
        val outgoingAttempt = if (cancelOutgoingRequest) {
            activeAttempt?.takeIf { it.kind == AttemptKind.OUTGOING_REQUEST }
        } else {
            null
        }
        if (outgoingAttempt != null) {
            cancelTimeoutForAttempt(outgoingAttempt.id)
            activeAttempt = null
        }
        _state.update { current ->
            val updated = current.copy(
                isDiscovering = false,
                requestingPeerId = if (outgoingAttempt != null) null else current.requestingPeerId,
                discoveredPeers = emptyList(),
                statusMessage = if (logStopped) "Discovery stopped." else current.statusMessage,
            )
            if (logStopped) appendLog(updated, "Stopped discovery.") else updated
        }
        if (discoveryInFlight) {
            return
        }
        launchStopDiscovery(gen)
    }

    private fun launchStopDiscovery(gen: Long) {
        discoveryInFlight = true
        launchTransportCall {
            runTransportUnit { transport.stopDiscovery() }
            if (!closeRequested.get()) {
                enqueueControl(Command.StopDiscoveryFinished(gen))
            }
        }
    }

    private fun onStopDiscoveryFinished(gen: Long) {
        discoveryInFlight = false
        if (gen != discoveryOpGen && discoveryIntent) {
            launchStartDiscovery(discoveryOpGen)
        }
    }

    private fun beginEndpointCleanup(
        peerId: String,
        attemptToken: Long?,
        reason: String,
    ): Long {
        val cleanupId = nextCleanupId++
        cleanupIdsByPeer[peerId] = cleanupId
        cleaningUpEndpoints[peerId] = EndpointCleanup(
            peerId = peerId,
            attemptToken = attemptToken,
            reason = reason,
            state = CleanupState.IN_PROGRESS,
        )
        return cleanupId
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
                val auth = event.authentication
                val cleanup = cleaningUpEndpoints[auth.peerId]
                if (cleanup != null) {
                    // Quarantine: do not enter authentication or overlap a second reject call while
                    // previous cleanup for this exact endpoint is unresolved.
                    _state.update { state ->
                        appendLog(
                            state,
                            "Ignored connection initiation for quarantined endpoint (cleanup ${cleanup.state.name.lowercase()}).",
                        )
                    }
                    return
                }

                // Never clobber an active session or an existing pending confirmation.
                if (_state.value.connectedPeer != null) {
                    launchTransportCall {
                        runTransportCatching { transport.rejectConnection(auth.peerId) }
                    }
                    _state.update { state ->
                        appendLog(state, "Ignored connection request while already connected.")
                    }
                    return
                }

                val existingAttempt = activeAttempt
                if (existingAttempt?.kind == AttemptKind.AUTHENTICATION) {
                    if (existingAttempt.peerId == auth.peerId &&
                        tokensMatch(existingAttempt.transportAttemptToken, auth.attemptToken)
                    ) {
                        _state.update { state ->
                            appendLog(state, "Ignored duplicate connection initiation callback.")
                        }
                        return
                    }
                    if (existingAttempt.peerId != auth.peerId) {
                        launchTransportCall {
                            runTransportCatching { transport.rejectConnection(auth.peerId) }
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

                if (existingAttempt?.kind == AttemptKind.OUTGOING_REQUEST &&
                    existingAttempt.peerId != auth.peerId
                ) {
                    launchTransportCall {
                        runTransportCatching { transport.rejectConnection(auth.peerId) }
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
                    peerId = auth.peerId,
                    transportAttemptToken = auth.attemptToken,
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
                            pendingAuthentication = auth,
                            localAcceptedAuth = false,
                            statusMessage = "Compare the digits on both phones, then Accept or Reject.",
                            errorMessage = null,
                        ),
                        "Connection initiated (${auth.unverifiedDisplayName}, unverified). Digits: ${auth.authToken}.",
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
                        attempt.localAccepted &&
                        attemptTokenMatchesForAuth(attempt.transportAttemptToken, event.attemptToken)
                if (!matchesAcceptedPending) {
                    val isUnconfirmedCurrentAttempt =
                        attempt != null &&
                            attempt.kind == AttemptKind.AUTHENTICATION &&
                            attempt.peerId == event.peer.peerId &&
                            attemptTokenMatchesForAuth(attempt.transportAttemptToken, event.attemptToken) &&
                            !attempt.localAccepted
                    val peerInUseByDifferentLifecycle =
                        _state.value.connectedPeer?.peerId == event.peer.peerId ||
                            (activeAttempt?.peerId == event.peer.peerId && !isUnconfirmedCurrentAttempt) ||
                            cleaningUpEndpoints.containsKey(event.peer.peerId)
                    if (!peerInUseByDifferentLifecycle) {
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
                activeTransportAttemptToken = attempt.transportAttemptToken
                activeAttempt = null
                startNewPingSession()
                // Stop advertising/discovery through the sequenced radio controllers so stale stops
                // cannot overwrite a later user start.
                requestStopAdvertising(logStopped = false)
                requestStopDiscovery(cancelOutgoingRequest = false, logStopped = false)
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
                if (attempt == null ||
                    attempt.peerId != event.peerId ||
                    !attemptTokenMatchesForAttempt(attempt, event.attemptToken)
                ) {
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
                if (attempt == null ||
                    attempt.peerId != event.peerId ||
                    !attemptTokenMatchesForAttempt(attempt, event.attemptToken)
                ) {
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
                val matchesConnected = _state.value.connectedPeer?.peerId == event.peerId &&
                    attemptTokenMatchesForAuth(activeTransportAttemptToken, event.attemptToken)
                val matchingAttempt = activeAttempt?.takeIf {
                    it.peerId == event.peerId && attemptTokenMatchesForAttempt(it, event.attemptToken)
                }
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

    private fun tokensMatch(expected: Long?, actual: Long?): Boolean {
        if (expected == null && actual == null) return true
        return expected != null && expected == actual
    }

    private fun attemptTokenMatchesForAuth(expected: Long?, actual: Long?): Boolean {
        if (expected == null && actual == null) return true
        if (expected != null) return actual == expected
        // Expected null (untagged attempt) should never accept an event bearing a different session token.
        return actual == null
    }

    private fun attemptTokenMatchesForAttempt(attempt: ConnectionAttempt, actual: Long?): Boolean {
        return when (attempt.kind) {
            AttemptKind.AUTHENTICATION -> attemptTokenMatchesForAuth(attempt.transportAttemptToken, actual)
            AttemptKind.OUTGOING_REQUEST -> actual == null || attempt.transportAttemptToken == actual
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
                                enqueueControl(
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
            enqueueControl(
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
        activeTransportAttemptToken = null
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
        if (closed) return
        closed = true
        eventsJob.cancel()
        operationsJob.cancel()
        cancelAnyTimeout()
        activeAttempt = null
        clearPingSession()
        cleaningUpEndpoints.clear()
        cleanupIdsByPeer.clear()
        activeSessionErrorMessage = null
        advertisingIntent = false
        advertisingInFlight = false
        discoveryIntent = false
        discoveryInFlight = false
        queuedPayloadCountCounter.set(0)
        queuedPayloadBytesCounter.set(0L)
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
                    pendingCleanupPeerIds = emptySet(),
                    droppedPayloadCount = droppedPayloadCounter.get(),
                    statusMessage = "Session controller closed.",
                    errorMessage = null,
                    isClosed = true,
                ),
                "Session controller closed.",
            )
        }
        controlQueue.close()
        payloadQueue.close()
        closeChannel.close()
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
        const val DEFAULT_MAX_QUEUED_PAYLOAD_EVENTS: Int = 32
        const val DEFAULT_MAX_QUEUED_PAYLOAD_BYTES: Long = 256L * 1024L
        private const val CONTROL_QUEUE_CAPACITY: Int = 256
        private const val MAX_LOG_ENTRIES: Int = 25
    }
}
