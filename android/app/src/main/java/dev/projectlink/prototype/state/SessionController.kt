package dev.projectlink.prototype.state

import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.protocol.TemporaryDeviceName
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.EstablishmentDisposition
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
import java.util.concurrent.atomic.AtomicReference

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
    val ambiguousPeerIds: Set<String> = emptySet(),
    val droppedPayloadCount: Long = 0L,
    val controlOverflowed: Boolean = false,
    val isClosed: Boolean = false,
)

/**
 * Service-ready owner of a single temporary [LocalTransport] session.
 *
 * Concurrency & delivery guarantees:
 * - Bounded [controlQueue] (`controlQueueCapacity`, default `256`) processed before payloads.
 * - Dedicated 1-slot conflated channels for:
 *   - [closeChannel]: shutdown always wakes the owner immediately even under saturation.
 *   - [failClosedChannel]: critical overflow / adapter overflow immediately halts session safely.
 *   - [timeoutChannel]: the single active timeout expiration can never be dropped by a full queue.
 *   - [radioCompletionChannel]: advertising and discovery each have at most one in-flight call,
 *     so their completion can never be dropped and `inFlight` flags can never stick indefinitely.
 *   - [overloadChannel]: coalesced payload-overload notification can never be dropped or
 *     permanently suppressed by a full control queue.
 * - Fail-closed policy: if any non-coalescible command, operation completion, or critical
 *   lifecycle event fails to enqueue into [controlQueue] (or [LocalTransport.controlOverflowError]
 *   trips), the controller halts active session/radio state safely, reports the error, and stops
 *   further unsafe operations. It never silently discards critical events or commands.
 *
 * Endpoint cleanup confirmation model (Google Nearby Connections contract):
 * - `ESTABLISHED_DISCONNECT`: calling `disconnectFromEndpoint()` returns `void` and does NOT
 *   confirm lifecycle teardown; the endpoint remains quarantined until a matching `Disconnected`
 *   callback arrives.
 * - `PENDING_AUTH_REJECT`: `rejectConnection()` Task completion does NOT confirm terminal
 *   lifecycle completion; the endpoint remains quarantined until matching `ConnectionRejected`,
 *   `ConnectionFailed`, or `Disconnected` arrives.
 * - `PRE_INITIATION_CANCEL`: cancelling `requestConnection()` before `onConnectionInitiated()`
 *   cannot prove platform callback drainage from two `null` token observations. Successful RPC
 *   retains a fail-closed `PRE_INITIATION_DRAIN_UNPROVEN` tombstone until `close()` / `release()`
 *   (or upgrades to `POST_INITIATION_CANCEL` with explicit rejection if delayed initiation arrives).
 * - Any cleanup RPC failure keeps the endpoint quarantined (`CleanupState.FAILED`) with no manual
 *   bypass exposed.
 */
class SessionController(
    private val transport: LocalTransport,
    private val serviceId: String = DEFAULT_SERVICE_ID,
    private val localDisplayName: String = TemporaryDeviceName.generate(),
    private val connectionTimeoutMs: Long = DEFAULT_CONNECTION_TIMEOUT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sessionIdGenerator: () -> String = { PingPongProtocol.generateSessionId() },
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val controlQueueCapacity: Int = DEFAULT_CONTROL_QUEUE_CAPACITY,
    private val maxQueuedPayloadEvents: Int = DEFAULT_MAX_QUEUED_PAYLOAD_EVENTS,
    private val maxQueuedPayloadBytes: Long = DEFAULT_MAX_QUEUED_PAYLOAD_BYTES,
) {

    private enum class AttemptKind {
        OUTGOING_REQUEST,
        AUTHENTICATION,
    }

    private enum class CleanupReason {
        ESTABLISHED_DISCONNECT,
        PENDING_AUTH_REJECT,
        POST_INITIATION_CANCEL,
        PRE_INITIATION_CANCEL,
    }

    private enum class CleanupState {
        AWAITING_RPC_AND_CALLBACK,
        AWAITING_RPC_COMPLETION,
        AWAITING_LIFECYCLE_CALLBACK,
        PRE_INITIATION_DRAIN_UNPROVEN,
        FAILED,
        AMBIGUOUS_BLOCKED,
    }

    private enum class CleanupOpKind {
        PRE_INIT_DISCONNECT,
        LATE_INIT_REJECT,
        LATE_ESTABLISHED_DISCONNECT,
        DISCONNECT,
        REJECT,
    }

    private data class CleanupOpRecord(
        val opId: Long,
        val kind: CleanupOpKind,
        val completedSuccessfully: Boolean = false,
        val failed: Boolean = false,
    )

    private data class EndpointCleanup(
        val cleanupId: Long,
        val peerId: String,
        val attemptToken: Long?,
        val reason: CleanupReason,
        val state: CleanupState,
        val operations: Map<Long, CleanupOpRecord> = emptyMap(),
        val terminalConfirmed: Boolean = false,
    ) {
        val hasPendingOperations: Boolean
            get() = operations.values.any { !it.completedSuccessfully && !it.failed }

        val hasFailedOperations: Boolean
            get() = operations.values.any { it.failed }

        val allOperationsSucceeded: Boolean
            get() = operations.isNotEmpty() && operations.values.all { it.completedSuccessfully }
    }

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

    private sealed interface RadioCompletion {
        data class StartAdvertisingFinished(val opGen: Long, val result: Result<Unit>) : RadioCompletion
        data class StopAdvertisingFinished(val opGen: Long) : RadioCompletion
        data class StartDiscoveryFinished(val opGen: Long, val result: Result<Unit>) : RadioCompletion
        data class StopDiscoveryFinished(val opGen: Long) : RadioCompletion
    }

    private data class TimeoutSignal(
        val attemptId: Long,
        val kind: AttemptKind,
        val peerId: String,
        val message: String,
    )

    private sealed interface Command {
        data object RefreshAvailability : Command
        data class ReportNonSessionError(val message: String) : Command
        data object ClearError : Command

        data object StartAdvertising : Command
        data object StopAdvertising : Command
        data object StartDiscovery : Command
        data object StopDiscovery : Command

        data class ConnectToPeer(val peer: DiscoveredPeer) : Command
        data class RequestConnectionFinished(val attemptId: Long, val result: Result<Unit>) : Command

        data class AcceptPendingAuthentication(
            val expectedPeerId: String,
            val expectedAttemptToken: Long?,
        ) : Command
        data class AcceptAuthenticationFinished(
            val attemptId: Long,
            val peerId: String,
            val result: Result<Unit>,
        ) : Command
        data class RejectPendingAuthentication(
            val expectedPeerId: String,
            val expectedAttemptToken: Long?,
        ) : Command

        data class EndpointCleanupRpcFinished(
            val cleanupId: Long,
            val opId: Long,
            val peerId: String,
            val result: Result<Unit>,
            val observedTokenAfterRpc: Long? = null,
        ) : Command

        data object CollectorReady : Command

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
        data class DisconnectAmbiguousEndpoint(val peerId: String) : Command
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

    private val controlQueue = Channel<Command>(capacity = controlQueueCapacity)
    private val payloadQueue = Channel<QueuedPayload>(capacity = maxQueuedPayloadEvents)
    private val closeChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val failClosedChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val timeoutChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val radioCompletionChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val overloadChannel = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    // Dedicated O(1) slots that can never be dropped by a saturated controlQueue.
    private val pendingFailClosedReason = AtomicReference<String?>(null)
    private val pendingTimeoutSignal = AtomicReference<TimeoutSignal?>(null)
    private val pendingAdvertisingCompletion = AtomicReference<RadioCompletion?>(null)
    private val pendingDiscoveryCompletion = AtomicReference<RadioCompletion?>(null)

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
    private var failedClosed: Boolean = false
    private var nextAttemptId: Long = 1L
    private var nextCleanupId: Long = 1L
    private var nextCleanupOpId: Long = 1L
    private var activeAttempt: ConnectionAttempt? = null
    private var activeTimeout: AttemptTimeout? = null
    private var activeSessionId: String? = null
    private var activeTransportAttemptToken: Long? = null
    private var nextPingSequence: Long = 1L
    private val pendingPings = mutableMapOf<Long, PendingPing>()
    private var activeSessionErrorMessage: String? = null

    private val cleaningUpEndpoints = mutableMapOf<String, EndpointCleanup>()

    private var advertisingOpGen: Long = 0L
    private var advertisingIntent: Boolean = false
    private var advertisingInFlight: Boolean = false
    private var advertisingAwaitingCollector: Boolean = false

    private var discoveryOpGen: Long = 0L
    private var discoveryIntent: Boolean = false
    private var discoveryInFlight: Boolean = false
    private var discoveryAwaitingCollector: Boolean = false

    init {
        ownerScope.launch {
            processLoop()
        }
        eventsScope.launch {
            transport.controlOverflowError.collect { overflowMsg ->
                if (overflowMsg != null && !closeRequested.get()) {
                    triggerFailClosed(overflowMsg)
                }
            }
        }
        eventsScope.launch {
            transport.isEventCollectorReady.collect { ready ->
                if (ready && !closeRequested.get()) {
                    enqueueControlOrFailClosed(
                        Command.CollectorReady,
                        reason = "Control queue saturated during collector readiness signal.",
                    )
                }
            }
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
                            controlQueue.trySend(Command.TransportEventReceived(event))
                        }
                    }
                    is TransportEvent.PeerFound,
                    is TransportEvent.PeerLost,
                    -> {
                        controlQueue.trySend(Command.TransportEventReceived(event))
                    }
                    // Critical connection lifecycle events fail closed rather than silently dropping.
                    is TransportEvent.ConnectionInitiated,
                    is TransportEvent.ConnectionEstablished,
                    is TransportEvent.ConnectionRejected,
                    is TransportEvent.ConnectionFailed,
                    is TransportEvent.Disconnected,
                    is TransportEvent.LifecycleAmbiguous,
                    is TransportEvent.ErrorOccurred,
                    -> {
                        if (!enqueueControlOrFailClosed(
                                Command.TransportEventReceived(event),
                                reason = "Control queue saturated during critical transport event (${event::class.simpleName}).",
                            )
                        ) {
                            return@collect
                        }
                    }
                }
            }
        }
    }

    fun refreshAvailability() {
        enqueueControlOrFailClosed(
            Command.RefreshAvailability,
            reason = "Control queue saturated during refreshAvailability.",
        )
    }

    /**
     * Records an unrelated (non-session) error message so a subsequent session disconnect does not
     * silently clear it (e.g., missing runtime permissions or service availability issues).
     */
    fun reportNonSessionError(message: String) {
        enqueueControlOrFailClosed(
            Command.ReportNonSessionError(message),
            reason = "Control queue saturated during reportNonSessionError.",
        )
    }

    fun clearError() {
        enqueueControlOrFailClosed(
            Command.ClearError,
            reason = "Control queue saturated during clearError.",
        )
    }

    fun startAdvertising() {
        enqueueControlOrFailClosed(
            Command.StartAdvertising,
            reason = "Control queue saturated during startAdvertising.",
        )
    }

    fun stopAdvertising() {
        enqueueControlOrFailClosed(
            Command.StopAdvertising,
            reason = "Control queue saturated during stopAdvertising.",
        )
    }

    fun startDiscovery() {
        enqueueControlOrFailClosed(
            Command.StartDiscovery,
            reason = "Control queue saturated during startDiscovery.",
        )
    }

    fun stopDiscovery() {
        enqueueControlOrFailClosed(
            Command.StopDiscovery,
            reason = "Control queue saturated during stopDiscovery.",
        )
    }

    fun connectToPeer(peer: DiscoveredPeer) {
        enqueueControlOrFailClosed(
            Command.ConnectToPeer(peer),
            reason = "Control queue saturated during connectToPeer.",
        )
    }

    fun acceptPendingAuthentication(expectedPeerId: String, expectedAttemptToken: Long?) {
        enqueueControlOrFailClosed(
            Command.AcceptPendingAuthentication(expectedPeerId, expectedAttemptToken),
            reason = "Control queue saturated during acceptPendingAuthentication.",
        )
    }

    fun rejectPendingAuthentication(expectedPeerId: String, expectedAttemptToken: Long?) {
        enqueueControlOrFailClosed(
            Command.RejectPendingAuthentication(expectedPeerId, expectedAttemptToken),
            reason = "Control queue saturated during rejectPendingAuthentication.",
        )
    }

    fun sendPing() {
        if (closeRequested.get()) return
        // Capture timestamp at request time so queued rapid PINGs keep distinct send timestamps.
        enqueueControlOrFailClosed(
            Command.SendPing(requestedAtEpochMs = clockMs()),
            reason = "Control queue saturated during sendPing.",
        )
    }

    /**
     * Explicitly terminates the active/pending temporary session while keeping the controller open
     * for future user-initiated actions. Never triggers automatic reconnection.
     */
    fun disconnect() {
        enqueueControlOrFailClosed(
            Command.Disconnect,
            reason = "Control queue saturated during disconnect.",
        )
    }

    /**
     * Explicitly requests teardown for a specific `AMBIGUOUS_BLOCKED` endpoint without affecting
     * unrelated active sessions or clearing ambiguous quarantine.
     */
    fun disconnectAmbiguousEndpoint(peerId: String) {
        enqueueControlOrFailClosed(
            Command.DisconnectAmbiguousEndpoint(peerId),
            reason = "Control queue saturated during ambiguous endpoint disconnect.",
        )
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
        closeChannel.trySend(Unit)
        controlQueue.trySend(Command.Close)
        if (!ownerJob.isActive) {
            finalizeClose()
        }
    }

    private fun enqueueControlOrFailClosed(command: Command, reason: String): Boolean {
        if (closeRequested.get() && command !is Command.Close) return false
        val sent = controlQueue.trySend(command)
        if (sent.isFailure && !closeRequested.get()) {
            triggerFailClosed(reason)
            return false
        }
        return sent.isSuccess
    }

    private fun triggerFailClosed(reason: String) {
        if (closeRequested.get()) return
        pendingFailClosedReason.compareAndSet(null, reason)
        failClosedChannel.trySend(Unit)
    }

    private fun postRadioCompletion(isAdvertising: Boolean, completion: RadioCompletion) {
        if (closeRequested.get()) return
        if (isAdvertising) {
            pendingAdvertisingCompletion.set(completion)
        } else {
            pendingDiscoveryCompletion.set(completion)
        }
        radioCompletionChannel.trySend(Unit)
    }

    private fun postTimeoutSignal(signal: TimeoutSignal) {
        if (closeRequested.get()) return
        pendingTimeoutSignal.set(signal)
        timeoutChannel.trySend(Unit)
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
            // Dedicated conflated channel avoids permanent suppression if controlQueue is full.
            if (overloadChannel.trySend(Unit).isFailure) {
                overloadNoticePending.set(false)
            }
        }
    }

    private fun releasePayloadAccounting(payload: QueuedPayload) {
        queuedPayloadCountCounter.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        queuedPayloadBytesCounter.updateAndGet { current ->
            (current - payload.bytes.size.toLong()).coerceAtLeast(0L)
        }
    }

    private suspend fun processLoop() {
        try {
            while (!closed) {
                if (closeRequested.get()) {
                    finalizeClose()
                    return
                }

                // 1. Fail-closed signal always preempts all session activity.
                val failReason = pendingFailClosedReason.getAndSet(null)
                if (failReason != null) {
                    enterFailClosedState(failReason)
                    continue
                }

                // 2. Dedicated O(1) radio completions & timeout signals never get stuck behind a full queue.
                if (drainDedicatedSignals()) {
                    continue
                }

                // 3. Control/lifecycle queue always preempts payloads.
                val nextControl = controlQueue.tryReceive().getOrNull()
                if (nextControl != null) {
                    if (nextControl is Command.Close || closeRequested.get()) {
                        finalizeClose()
                        return
                    }
                    handleCommand(nextControl)
                    continue
                }

                // 4. Payload overload notice.
                if (overloadChannel.tryReceive().isSuccess) {
                    handlePayloadOverload()
                    continue
                }

                // 5. Payload lane.
                val nextPayload = payloadQueue.tryReceive().getOrNull()
                if (nextPayload != null) {
                    releasePayloadAccounting(nextPayload)
                    if (!closeRequested.get() && !failedClosed) {
                        handleIncomingBytes(nextPayload.peerId, nextPayload.bytes)
                    }
                    continue
                }

                // Wait for whichever lane signals next.
                select<Unit> {
                    closeChannel.onReceiveCatching { }
                    failClosedChannel.onReceiveCatching { }
                    timeoutChannel.onReceiveCatching { }
                    radioCompletionChannel.onReceiveCatching { }
                    overloadChannel.onReceiveCatching { result ->
                        if (result.isSuccess && !closeRequested.get()) {
                            handlePayloadOverload()
                        }
                    }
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
                        if (!closeRequested.get() && !failedClosed) {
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

    private fun drainDedicatedSignals(): Boolean {
        var handled = false
        timeoutChannel.tryReceive()
        val timeout = pendingTimeoutSignal.getAndSet(null)
        if (timeout != null) {
            handleTimeoutExpired(timeout)
            handled = true
        }
        radioCompletionChannel.tryReceive()
        val advCompletion = pendingAdvertisingCompletion.getAndSet(null)
        if (advCompletion != null) {
            handleRadioCompletion(advCompletion)
            handled = true
        }
        val discCompletion = pendingDiscoveryCompletion.getAndSet(null)
        if (discCompletion != null) {
            handleRadioCompletion(discCompletion)
            handled = true
        }
        return handled
    }

    private fun handleRadioCompletion(completion: RadioCompletion) {
        when (completion) {
            is RadioCompletion.StartAdvertisingFinished -> onStartAdvertisingFinished(completion.opGen, completion.result)
            is RadioCompletion.StopAdvertisingFinished -> onStopAdvertisingFinished(completion.opGen)
            is RadioCompletion.StartDiscoveryFinished -> onStartDiscoveryFinished(completion.opGen, completion.result)
            is RadioCompletion.StopDiscoveryFinished -> onStopDiscoveryFinished(completion.opGen)
        }
    }

    private fun handlePayloadOverload() {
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

    private fun enterFailClosedState(reason: String) {
        failedClosed = true
        val peerId = _state.value.connectedPeer?.peerId ?: activeAttempt?.peerId
        val token = activeTransportAttemptToken ?: activeAttempt?.transportAttemptToken
        val hadEstablished = _state.value.connectedPeer != null
        val hadAttempt = activeAttempt
        cancelAnyTimeout()
        activeAttempt = null
        clearPingSession()
        advertisingIntent = false
        discoveryIntent = false
        advertisingOpGen++
        discoveryOpGen++

        if (peerId != null) {
            val cleanupReason = when {
                hadEstablished -> CleanupReason.ESTABLISHED_DISCONNECT
                hadAttempt?.kind == AttemptKind.AUTHENTICATION -> CleanupReason.PENDING_AUTH_REJECT
                else -> CleanupReason.PRE_INITIATION_CANCEL
            }
            val cleanupOpKind = when {
                hadEstablished -> CleanupOpKind.DISCONNECT
                hadAttempt?.kind == AttemptKind.AUTHENTICATION -> CleanupOpKind.REJECT
                else -> CleanupOpKind.PRE_INIT_DISCONNECT
            }
            val (cleanupId, opId) = beginEndpointCleanup(peerId, token, cleanupReason, cleanupOpKind)
            val current = cleaningUpEndpoints[peerId]
            if (current != null) {
                val failedOp = current.operations[opId]?.copy(failed = true)
                    ?: CleanupOpRecord(opId, cleanupOpKind, failed = true)
                cleaningUpEndpoints[peerId] = current.copy(
                    cleanupId = cleanupId,
                    state = if (current.state == CleanupState.AMBIGUOUS_BLOCKED) {
                        CleanupState.AMBIGUOUS_BLOCKED
                    } else {
                        CleanupState.FAILED
                    },
                    operations = current.operations + (opId to failedOp),
                )
            }
        }

        _state.update { current ->
            activeSessionErrorMessage = null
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
                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds(),
                    droppedPayloadCount = droppedPayloadCounter.get(),
                    controlOverflowed = true,
                    statusMessage = "Session halted safely due to control overflow.",
                    errorMessage = reason,
                ),
                reason,
                isError = true,
            )
        }

        launchTransportCall {
            runTransportUnit { transport.stopAdvertising() }
            runTransportUnit { transport.stopDiscovery() }
            if (peerId != null) {
                runTransportUnit { transport.disconnectFromPeer(peerId, expectedAttemptToken = token) }
            }
        }
    }

    private fun handleCommand(command: Command) {
        if (failedClosed && command !is Command.Close && command !is Command.ClearError) {
            return
        }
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

            Command.CollectorReady -> {
                if (advertisingAwaitingCollector && advertisingIntent && !advertisingInFlight) {
                    advertisingAwaitingCollector = false
                    launchStartAdvertising(advertisingOpGen)
                }
                if (discoveryAwaitingCollector && discoveryIntent && !discoveryInFlight) {
                    discoveryAwaitingCollector = false
                    launchStartDiscovery(discoveryOpGen)
                }
            }

            Command.StartAdvertising -> requestStartAdvertising()
            Command.StopAdvertising -> requestStopAdvertising(logStopped = true)
            Command.StartDiscovery -> requestStartDiscovery()
            Command.StopDiscovery -> requestStopDiscovery(cancelOutgoingRequest = true)

            is Command.ConnectToPeer -> {
                if (activeAttempt != null || _state.value.connectedPeer != null) {
                    return
                }
                if (!transport.isEventCollectorReady.value) {
                    val message = "Transport event collector is not ready yet. Please try again."
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(statusMessage = message, errorMessage = message),
                            "Blocked connect before transport event collector became ready.",
                            isError = true,
                        )
                    }
                    return
                }
                val cleanup = cleaningUpEndpoints[command.peer.id]
                if (cleanup != null) {
                    val message = when (cleanup.state) {
                        CleanupState.AMBIGUOUS_BLOCKED ->
                            "Endpoint lifecycle became ambiguous; blocked until controller closure."
                        CleanupState.PRE_INITIATION_DRAIN_UNPROVEN ->
                            "Previous cancellation completed, but callback drainage is unproven; refusing unsafe reuse until session closure."
                        CleanupState.FAILED -> "Endpoint cleanup failed earlier; refusing unsafe reuse."
                        CleanupState.AWAITING_RPC_COMPLETION ->
                            "Terminal callback received; awaiting cleanup operation completion before reusing this device."
                        CleanupState.AWAITING_LIFECYCLE_CALLBACK ->
                            "Awaiting terminal disconnect/reject confirmation before reusing this device."
                        CleanupState.AWAITING_RPC_AND_CALLBACK ->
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
                        enqueueControlOrFailClosed(
                            Command.RequestConnectionFinished(attempt.id, result),
                            reason = "Control queue saturated during requestConnection completion.",
                        )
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

            is Command.AcceptPendingAuthentication -> {
                if (command.expectedAttemptToken == null) {
                    _state.update { current ->
                        appendLog(
                            current,
                            "Refused accept: missing attempt token cannot authorize connection.",
                            isError = true,
                        )
                    }
                    return
                }
                val attempt = activeAttempt ?: return
                if (attempt.kind != AttemptKind.AUTHENTICATION || attempt.localAccepted) {
                    return
                }
                val pending = _state.value.pendingAuthentication ?: return
                if (pending.peerId != attempt.peerId) return
                if (command.expectedPeerId != attempt.peerId || command.expectedPeerId != pending.peerId) {
                    _state.update { current ->
                        appendLog(
                            current,
                            "Ignored stale accept: prompt peer did not match active authentication prompt.",
                            isError = true,
                        )
                    }
                    return
                }
                if (attempt.transportAttemptToken == null ||
                    pending.attemptToken == null ||
                    command.expectedAttemptToken != attempt.transportAttemptToken ||
                    command.expectedAttemptToken != pending.attemptToken
                ) {
                    _state.update { current ->
                        appendLog(
                            current,
                            "Ignored stale accept: prompt attempt token did not match active authentication prompt.",
                            isError = true,
                        )
                    }
                    return
                }
                if (cleaningUpEndpoints.containsKey(attempt.peerId)) {
                    cancelTimeoutForAttempt(attempt.id)
                    activeAttempt = null
                    val message = "Cannot accept connection while endpoint cleanup is active."
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                pendingAuthentication = null,
                                localAcceptedAuth = false,
                                requestingPeerId = null,
                                statusMessage = message,
                                errorMessage = current.errorMessage ?: message,
                            ),
                            "Blocked AcceptPendingAuthentication for quarantined endpoint (${cleaningUpEndpoints[attempt.peerId]?.state}).",
                            isError = true,
                        )
                    }
                    return
                }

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

                startConnectionTimeout(
                    acceptedAttempt,
                    "Timed out waiting for the other device to confirm.",
                )

                launchTransportCall {
                    val result = runTransportCatching {
                        transport.acceptConnection(
                            acceptedAttempt.peerId,
                            expectedAttemptToken = acceptedAttempt.transportAttemptToken,
                        )
                    }.fold(
                        onSuccess = { it },
                        onFailure = { Result.failure(it) },
                    )
                    if (!closeRequested.get()) {
                        enqueueControlOrFailClosed(
                            Command.AcceptAuthenticationFinished(
                                attemptId = acceptedAttempt.id,
                                peerId = acceptedAttempt.peerId,
                                result = result,
                            ),
                            reason = "Control queue saturated during acceptConnection completion.",
                        )
                    }
                }
            }

            is Command.AcceptAuthenticationFinished -> {
                val currentAttempt = activeAttempt
                if (currentAttempt == null ||
                    currentAttempt.id != command.attemptId ||
                    currentAttempt.kind != AttemptKind.AUTHENTICATION
                ) {
                    if (command.result.isSuccess && cleaningUpEndpoints.containsKey(command.peerId)) {
                        _state.update { current ->
                            appendLog(
                                current,
                                "Late acceptConnection succeeded after cancellation began; retaining quarantine and awaiting teardown.",
                            )
                        }
                    }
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

            is Command.RejectPendingAuthentication -> {
                val attempt = activeAttempt ?: return
                if (attempt.kind != AttemptKind.AUTHENTICATION) return
                val pending = _state.value.pendingAuthentication ?: return
                if (pending.peerId != attempt.peerId) return
                if (command.expectedPeerId != attempt.peerId ||
                    command.expectedPeerId != pending.peerId ||
                    command.expectedAttemptToken == null ||
                    attempt.transportAttemptToken == null ||
                    pending.attemptToken == null ||
                    command.expectedAttemptToken != attempt.transportAttemptToken ||
                    command.expectedAttemptToken != pending.attemptToken
                ) {
                    _state.update { current ->
                        appendLog(
                            current,
                            "Ignored stale reject: prompt identity or attempt token did not match active authentication prompt.",
                        )
                    }
                    return
                }

                cancelTimeoutForAttempt(attempt.id)
                activeAttempt = null
                val (cleanupId, opId) = beginEndpointCleanup(
                    peerId = attempt.peerId,
                    attemptToken = attempt.transportAttemptToken,
                    reason = CleanupReason.PENDING_AUTH_REJECT,
                    opKind = CleanupOpKind.REJECT,
                )
                _state.update { current ->
                    activeSessionErrorMessage = null
                    appendLog(
                        current.copy(
                            pendingAuthentication = null,
                            localAcceptedAuth = false,
                            requestingPeerId = null,
                            pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds(),
                            statusMessage = "Connection rejected locally; awaiting terminal confirmation.",
                            errorMessage = null,
                        ),
                        "Rejected pending connection from ${pending.unverifiedDisplayName}; awaiting terminal callback.",
                    )
                }

                launchTransportCall {
                    val result = runTransportCatching {
                        transport.rejectConnection(attempt.peerId, expectedAttemptToken = attempt.transportAttemptToken)
                    }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                    if (!closeRequested.get()) {
                        enqueueControlOrFailClosed(
                            Command.EndpointCleanupRpcFinished(
                                cleanupId = cleanupId,
                                opId = opId,
                                peerId = attempt.peerId,
                                result = result,
                                observedTokenAfterRpc = transport.observedAttemptToken(attempt.peerId),
                            ),
                            reason = "Control queue saturated during rejectConnection cleanup.",
                        )
                    }
                }
            }

            is Command.EndpointCleanupRpcFinished -> {
                val existing = cleaningUpEndpoints[command.peerId] ?: return
                val opRecord = existing.operations[command.opId] ?: return
                if (opRecord.completedSuccessfully || opRecord.failed) {
                    // Duplicate completion for an already-settled operation is a harmless no-op.
                    return
                }
                if (existing.state == CleanupState.AMBIGUOUS_BLOCKED) {
                    // Preserve operation outcome inside the ambiguous lineage without leaving AMBIGUOUS_BLOCKED.
                    val settledOp = if (command.result.isSuccess) {
                        opRecord.copy(completedSuccessfully = true)
                    } else {
                        opRecord.copy(failed = true)
                    }
                    cleaningUpEndpoints[command.peerId] = existing.copy(
                        operations = existing.operations + (command.opId to settledOp),
                        state = CleanupState.AMBIGUOUS_BLOCKED,
                    )
                    if (command.result.isFailure) {
                        val error = command.result.exceptionOrNull()
                        val message = "Teardown failed for AMBIGUOUS_BLOCKED endpoint ${command.peerId}: ${error?.message ?: "unknown"}."
                        _state.update { current ->
                            appendLog(
                                current.copy(
                                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                                    ambiguousPeerIds = currentAmbiguousPeerIds(),
                                    errorMessage = current.errorMessage ?: message,
                                ),
                                message,
                                isError = true,
                            )
                        }
                    } else {
                        _state.update { current ->
                            appendLog(
                                current.copy(
                                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                                    ambiguousPeerIds = currentAmbiguousPeerIds(),
                                ),
                                "Teardown RPC completed for AMBIGUOUS_BLOCKED endpoint ${command.peerId}; quarantine retained.",
                            )
                        }
                    }
                    return
                }

                val updatedOp = if (command.result.isSuccess) {
                    opRecord.copy(completedSuccessfully = true)
                } else {
                    opRecord.copy(failed = true)
                }
                val updatedOps = existing.operations + (command.opId to updatedOp)

                if (command.result.isFailure) {
                    val error = command.result.exceptionOrNull()
                    // Any failed operation in the lineage retains FAILED quarantine until close().
                    cleaningUpEndpoints[command.peerId] = existing.copy(
                        operations = updatedOps,
                        state = CleanupState.FAILED,
                    )
                    val message = "Endpoint cleanup failed (${existing.reason.name.lowercase()} / ${opRecord.kind.name.lowercase()}): ${error?.message ?: "unknown"}."
                    _state.update { current ->
                        activeSessionErrorMessage = null
                        appendLog(
                            current.copy(
                                pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds(),
                                errorMessage = current.errorMessage ?: message,
                            ),
                            message,
                            isError = true,
                        )
                    }
                    return
                }

                // RPC succeeded for this specific opId.
                if (existing.reason == CleanupReason.PRE_INITIATION_CANCEL) {
                    val lateObservedToken = command.observedTokenAfterRpc
                    if (lateObservedToken != null) {
                        // Adapter observed initiation before/during cancel RPC: preserve all
                        // operations in the lineage, assign new cleanupId, add explicit reject op.
                        upgradeToPostInitiationCancel(
                            peerId = command.peerId,
                            existing = existing.copy(operations = updatedOps),
                            observedToken = lateObservedToken,
                            logMessage = "Adapter observed initiation during cancel (token=$lateObservedToken); upgraded to POST_INITIATION_CANCEL and rejecting explicitly.",
                        )
                    } else {
                        // Fail-closed: two null token observations do NOT prove platform drainage.
                        cleaningUpEndpoints[command.peerId] = existing.copy(
                            operations = updatedOps,
                            state = if (existing.hasFailedOperations) CleanupState.FAILED else CleanupState.PRE_INITIATION_DRAIN_UNPROVEN,
                        )
                        _state.update { current ->
                            appendLog(
                                current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                                "Pre-initiation cancel RPC succeeded, but callback drainage is unproven (PRE_INITIATION_DRAIN_UNPROVEN); keeping endpoint quarantined until close/release.",
                            )
                        }
                    }
                    return
                }

                val observedAfter = command.observedTokenAfterRpc
                if (existing.attemptToken != null &&
                    observedAfter != null &&
                    observedAfter != existing.attemptToken
                ) {
                    markCleanupAmbiguous(
                        peerId = command.peerId,
                        existing = existing.copy(operations = updatedOps),
                        message = "Conflicting lifecycle token observed after cleanup RPC ($observedAfter vs ${existing.attemptToken}); endpoint blocked until closure.",
                    )
                    return
                }
                val updatedToken = existing.attemptToken ?: observedAfter
                reconcileCleanupCompletion(
                    peerId = command.peerId,
                    updated = existing.copy(
                        attemptToken = updatedToken,
                        operations = updatedOps,
                    ),
                    completionLog = "Cleanup operation ${opRecord.kind.name.lowercase()} completed (${existing.reason.name.lowercase()}).",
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
                        enqueueControlOrFailClosed(
                            Command.SendPingFinished(
                                sessionId = currentSession,
                                peerId = peer.peerId,
                                sequence = sequence,
                                pending = pending,
                                payloadSize = payload.size,
                                result = result,
                            ),
                            reason = "Control queue saturated during sendPing completion.",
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
                val hadConnectedPeer = _state.value.connectedPeer != null
                val priorAttempt = activeAttempt
                val ambiguousPeers = if (!hadConnectedPeer && priorAttempt == null) {
                    cleaningUpEndpoints.entries
                        .filter { it.value.state == CleanupState.AMBIGUOUS_BLOCKED }
                        .map { it.key }
                } else {
                    emptyList()
                }
                if (ambiguousPeers.isNotEmpty()) {
                    ambiguousPeers.forEach { ambiguousPeerId ->
                        scheduleAmbiguousEndpointTeardown(
                            peerId = ambiguousPeerId,
                            opKind = CleanupOpKind.DISCONNECT,
                            statusMessage = "Teardown requested for ambiguous endpoint(s); reuse remains blocked.",
                            logMessage = "Requested disconnectFromPeer for AMBIGUOUS_BLOCKED endpoint $ambiguousPeerId; keeping ambiguous quarantine.",
                            duplicateLogMessage = "Teardown already in flight for AMBIGUOUS_BLOCKED endpoint $ambiguousPeerId; skipped duplicate disconnect.",
                        )
                    }
                    return
                }
                val peerId = _state.value.connectedPeer?.peerId ?: priorAttempt?.peerId
                val adapterObservedToken = if (peerId != null) transport.observedAttemptToken(peerId) else null
                val token = activeTransportAttemptToken ?: priorAttempt?.transportAttemptToken ?: adapterObservedToken
                val peerIsAmbiguous = peerId != null && cleaningUpEndpoints[peerId]?.state == CleanupState.AMBIGUOUS_BLOCKED
                cancelAnyTimeout()
                activeAttempt = null
                clearPingSession()

                val cleanupReason = when {
                    hadConnectedPeer -> CleanupReason.ESTABLISHED_DISCONNECT
                    priorAttempt?.kind == AttemptKind.AUTHENTICATION -> CleanupReason.PENDING_AUTH_REJECT
                    adapterObservedToken != null -> CleanupReason.POST_INITIATION_CANCEL
                    else -> CleanupReason.PRE_INITIATION_CANCEL
                }
                val cleanupOpKind = when {
                    peerIsAmbiguous -> CleanupOpKind.DISCONNECT
                    cleanupReason == CleanupReason.ESTABLISHED_DISCONNECT -> CleanupOpKind.DISCONNECT
                    cleanupReason == CleanupReason.PENDING_AUTH_REJECT -> CleanupOpKind.REJECT
                    cleanupReason == CleanupReason.POST_INITIATION_CANCEL -> CleanupOpKind.DISCONNECT
                    else -> CleanupOpKind.PRE_INIT_DISCONNECT
                }
                val ids = if (peerId != null) {
                    beginEndpointCleanup(peerId = peerId, attemptToken = if (peerIsAmbiguous) null else token, reason = cleanupReason, opKind = cleanupOpKind)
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
                            pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds(),
                            statusMessage = when {
                                peerIsAmbiguous -> "Teardown requested for ambiguous endpoint; reuse remains blocked."
                                peerId != null && cleanupReason == CleanupReason.PRE_INITIATION_CANCEL ->
                                    "Disconnected locally; callback drainage unproven."
                                peerId != null ->
                                    "Disconnected locally; awaiting transport confirmation."
                                else -> "Disconnected. Temporary session cleared."
                            },
                            errorMessage = null,
                        ),
                        if (cleanupReason == CleanupReason.POST_INITIATION_CANCEL) {
                            "Adapter already observed initiation (token=$adapterObservedToken); keeping endpoint quarantined until terminal callback."
                        } else {
                            "Disconnected from temporary session."
                        },
                    )
                }
                if (peerId != null && ids != null) {
                    val (cleanupId, opId) = ids
                    launchTransportCall {
                        val result = if (!peerIsAmbiguous && cleanupReason == CleanupReason.PENDING_AUTH_REJECT) {
                            runTransportCatching {
                                transport.rejectConnection(peerId, expectedAttemptToken = token)
                            }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                        } else {
                            runTransportCatching {
                                transport.disconnectFromPeer(peerId, expectedAttemptToken = if (peerIsAmbiguous) null else token)
                            }
                        }
                        if (!closeRequested.get()) {
                            enqueueControlOrFailClosed(
                                Command.EndpointCleanupRpcFinished(
                                    cleanupId = cleanupId,
                                    opId = opId,
                                    peerId = peerId,
                                    result = result,
                                    observedTokenAfterRpc = transport.observedAttemptToken(peerId),
                                ),
                                reason = "Control queue saturated during disconnect cleanup.",
                            )
                        }
                    }
                }
            }

            is Command.DisconnectAmbiguousEndpoint -> {
                scheduleAmbiguousEndpointTeardown(
                    peerId = command.peerId,
                    opKind = CleanupOpKind.DISCONNECT,
                    statusMessage = "Teardown requested for ambiguous endpoint; reuse remains blocked.",
                    logMessage = "Requested explicit teardown for AMBIGUOUS_BLOCKED endpoint ${command.peerId}; keeping ambiguous quarantine.",
                    duplicateLogMessage = "Teardown already in flight for AMBIGUOUS_BLOCKED endpoint ${command.peerId}; skipped duplicate disconnect.",
                )
            }

            is Command.TransportEventReceived -> {
                handleTransportEvent(command.event)
            }

            Command.Close -> {
                finalizeClose()
            }
        }
    }

    private fun handleTimeoutExpired(timeout: TimeoutSignal) {
        if (failedClosed) return
        val currentAttempt = activeAttempt ?: return
        if (currentAttempt.id != timeout.attemptId || currentAttempt.kind != timeout.kind) {
            return
        }
        if (activeTimeout?.attemptId != timeout.attemptId) {
            return
        }
        activeTimeout = null
        activeAttempt = null
        val adapterObservedToken = transport.observedAttemptToken(timeout.peerId)
        val cleanupReason = when {
            timeout.kind == AttemptKind.AUTHENTICATION -> CleanupReason.PENDING_AUTH_REJECT
            adapterObservedToken != null -> CleanupReason.POST_INITIATION_CANCEL
            else -> CleanupReason.PRE_INITIATION_CANCEL
        }
        val cleanupToken = currentAttempt.transportAttemptToken ?: adapterObservedToken
        val cleanupOpKind = when (cleanupReason) {
            CleanupReason.PENDING_AUTH_REJECT -> CleanupOpKind.REJECT
            CleanupReason.POST_INITIATION_CANCEL -> CleanupOpKind.DISCONNECT
            CleanupReason.PRE_INITIATION_CANCEL -> CleanupOpKind.PRE_INIT_DISCONNECT
            CleanupReason.ESTABLISHED_DISCONNECT -> CleanupOpKind.DISCONNECT
        }
        val (cleanupId, opId) = beginEndpointCleanup(
            peerId = timeout.peerId,
            attemptToken = cleanupToken,
            reason = cleanupReason,
            opKind = cleanupOpKind,
        )
        _state.update { current ->
            activeSessionErrorMessage = null
            appendLog(
                current.copy(
                    requestingPeerId = null,
                    pendingAuthentication = null,
                    localAcceptedAuth = false,
                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds(),
                    statusMessage = timeout.message,
                    errorMessage = timeout.message,
                ),
                if (cleanupReason == CleanupReason.POST_INITIATION_CANCEL) {
                    "${timeout.message} Adapter already observed initiation (token=$adapterObservedToken); keeping quarantined until terminal callback."
                } else {
                    timeout.message
                },
                isError = true,
            )
        }

        launchTransportCall {
            val result = if (timeout.kind == AttemptKind.AUTHENTICATION) {
                runTransportCatching {
                    transport.rejectConnection(timeout.peerId, expectedAttemptToken = cleanupToken)
                }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
            } else {
                runTransportCatching {
                    transport.disconnectFromPeer(timeout.peerId, expectedAttemptToken = cleanupToken)
                }
            }
            if (!closeRequested.get()) {
                enqueueControlOrFailClosed(
                    Command.EndpointCleanupRpcFinished(
                        cleanupId = cleanupId,
                        opId = opId,
                        peerId = timeout.peerId,
                        result = result,
                        observedTokenAfterRpc = transport.observedAttemptToken(timeout.peerId),
                    ),
                    reason = "Control queue saturated during timeout cleanup.",
                )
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
        if (!transport.isEventCollectorReady.value) {
            advertisingAwaitingCollector = true
            _state.update { current ->
                current.copy(statusMessage = "Waiting for transport event collector readiness...")
            }
            return
        }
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
            postRadioCompletion(
                isAdvertising = true,
                completion = RadioCompletion.StartAdvertisingFinished(gen, result),
            )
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
        advertisingAwaitingCollector = false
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
            postRadioCompletion(
                isAdvertising = true,
                completion = RadioCompletion.StopAdvertisingFinished(gen),
            )
        }
    }

    private fun onStopAdvertisingFinished(gen: Long) {
        advertisingInFlight = false
        if (gen != advertisingOpGen && advertisingIntent) {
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
        if (!transport.isEventCollectorReady.value) {
            discoveryAwaitingCollector = true
            _state.update { current ->
                current.copy(statusMessage = "Waiting for transport event collector readiness...")
            }
            return
        }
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
            postRadioCompletion(
                isAdvertising = false,
                completion = RadioCompletion.StartDiscoveryFinished(gen, result),
            )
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
        discoveryAwaitingCollector = false
        val gen = ++discoveryOpGen
        val outgoingAttempt = if (cancelOutgoingRequest) {
            activeAttempt?.takeIf { it.kind == AttemptKind.OUTGOING_REQUEST }
        } else {
            null
        }
        if (outgoingAttempt != null) {
            cancelOutgoingAttemptWithTrackedCleanup(
                attempt = outgoingAttempt,
                statusMessage = if (logStopped) "Discovery stopped; cancelling outgoing request." else null,
                logMessage = "Stop Discovery cancelled outgoing request via tracked pre-initiation cleanup.",
            )
        }
        _state.update { current ->
            val updated = current.copy(
                isDiscovering = false,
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

    private fun cancelOutgoingAttemptWithTrackedCleanup(
        attempt: ConnectionAttempt,
        statusMessage: String?,
        logMessage: String,
    ) {
        cancelTimeoutForAttempt(attempt.id)
        activeAttempt = null
        val adapterObservedToken = transport.observedAttemptToken(attempt.peerId)
        val cleanupReason = if (adapterObservedToken != null) {
            CleanupReason.POST_INITIATION_CANCEL
        } else {
            CleanupReason.PRE_INITIATION_CANCEL
        }
        val cleanupToken = attempt.transportAttemptToken ?: adapterObservedToken
        val cleanupOpKind = if (cleanupReason == CleanupReason.POST_INITIATION_CANCEL) {
            CleanupOpKind.DISCONNECT
        } else {
            CleanupOpKind.PRE_INIT_DISCONNECT
        }
        val (cleanupId, opId) = beginEndpointCleanup(
            peerId = attempt.peerId,
            attemptToken = cleanupToken,
            reason = cleanupReason,
            opKind = cleanupOpKind,
        )
        _state.update { current ->
            appendLog(
                current.copy(
                    requestingPeerId = null,
                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds(),
                    statusMessage = statusMessage ?: current.statusMessage,
                ),
                logMessage,
            )
        }
        launchTransportCall {
            val result = runTransportCatching {
                transport.disconnectFromPeer(attempt.peerId, expectedAttemptToken = cleanupToken)
            }
            if (!closeRequested.get()) {
                enqueueControlOrFailClosed(
                    Command.EndpointCleanupRpcFinished(
                        cleanupId = cleanupId,
                        opId = opId,
                        peerId = attempt.peerId,
                        result = result,
                        observedTokenAfterRpc = transport.observedAttemptToken(attempt.peerId),
                    ),
                    reason = "Control queue saturated during outgoing-request cancellation.",
                )
            }
        }
    }

    private fun launchStopDiscovery(gen: Long) {
        discoveryInFlight = true
        launchTransportCall {
            runTransportUnit { transport.stopDiscovery() }
            postRadioCompletion(
                isAdvertising = false,
                completion = RadioCompletion.StopDiscoveryFinished(gen),
            )
        }
    }

    private fun onStopDiscoveryFinished(gen: Long) {
        discoveryInFlight = false
        if (gen != discoveryOpGen && discoveryIntent) {
            launchStartDiscovery(discoveryOpGen)
        }
    }

    private fun handleConnectionInitiatedDuringQuarantine(
        auth: PendingAuthentication,
        cleanup: EndpointCleanup,
    ) {
        when {
            cleanup.state == CleanupState.AMBIGUOUS_BLOCKED -> {
                _state.update { state ->
                    appendLog(
                        state,
                        "Ignored initiation for AMBIGUOUS_BLOCKED endpoint (token=${auth.attemptToken}).",
                    )
                }
            }
            cleanup.reason == CleanupReason.PRE_INITIATION_CANCEL -> {
                upgradeToPostInitiationCancel(
                    peerId = auth.peerId,
                    existing = cleanup,
                    observedToken = auth.attemptToken,
                    logMessage = "Late initiation arrived during pre-initiation cancel (token=${auth.attemptToken}); upgraded to POST_INITIATION_CANCEL and rejecting explicitly.",
                )
            }
            cleanup.attemptToken != null && auth.attemptToken == cleanup.attemptToken -> {
                // Duplicate initiation for the exact same already-quarantined lifecycle.
                _state.update { state ->
                    appendLog(
                        state,
                        "Duplicate initiation for already-quarantined lifecycle (token=${auth.attemptToken}); awaiting terminal callback.",
                    )
                }
            }
            cleanup.attemptToken == null && auth.attemptToken == null -> {
                _state.update { state ->
                    appendLog(
                        state,
                        "Ignored untagged initiation for quarantined endpoint (cleanup ${cleanup.state.name.lowercase()}).",
                    )
                }
            }
            else -> {
                // Conflicting attempt token while endpoint cleanup is unresolved -> fail closed!
                markCleanupAmbiguous(
                    peerId = auth.peerId,
                    existing = cleanup,
                    message = "Conflicting initiation token (${auth.attemptToken} vs ${cleanup.attemptToken}) during quarantine; endpoint marked AMBIGUOUS_BLOCKED until closure.",
                )
            }
        }
    }

    private fun upgradeToPostInitiationCancel(
        peerId: String,
        existing: EndpointCleanup,
        observedToken: Long?,
        logMessage: String,
    ) {
        // Preserve every still-outstanding operation from the previous cleanup lineage, assign a
        // fresh cleanupId, add the new reject op, and require ALL ops + matching terminal callback.
        val upgradedCleanupId = nextCleanupId++
        val rejectOpId = nextCleanupOpId++
        val combinedOps = existing.operations + (rejectOpId to CleanupOpRecord(rejectOpId, CleanupOpKind.LATE_INIT_REJECT))
        cleaningUpEndpoints[peerId] = EndpointCleanup(
            cleanupId = upgradedCleanupId,
            peerId = peerId,
            attemptToken = observedToken,
            reason = CleanupReason.POST_INITIATION_CANCEL,
            state = if (existing.hasFailedOperations) CleanupState.FAILED else CleanupState.AWAITING_RPC_AND_CALLBACK,
            operations = combinedOps,
            terminalConfirmed = false,
        )
        _state.update { state ->
            appendLog(
                state.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                logMessage,
            )
        }
        launchTransportCall {
            val result = runTransportCatching {
                transport.rejectConnection(peerId, expectedAttemptToken = observedToken)
            }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
            if (!closeRequested.get()) {
                enqueueControlOrFailClosed(
                    Command.EndpointCleanupRpcFinished(
                        cleanupId = upgradedCleanupId,
                        opId = rejectOpId,
                        peerId = peerId,
                        result = result,
                        observedTokenAfterRpc = transport.observedAttemptToken(peerId),
                    ),
                    reason = "Control queue saturated during late-initiation rejection.",
                )
            }
        }
    }

    private fun hasPendingDisconnectOp(cleanup: EndpointCleanup): Boolean =
        cleanup.operations.values.any { op ->
            !op.completedSuccessfully &&
                !op.failed &&
                (op.kind == CleanupOpKind.DISCONNECT ||
                    op.kind == CleanupOpKind.LATE_ESTABLISHED_DISCONNECT ||
                    op.kind == CleanupOpKind.PRE_INIT_DISCONNECT)
        }

    private fun scheduleAmbiguousEndpointTeardown(
        peerId: String,
        opKind: CleanupOpKind,
        statusMessage: String,
        logMessage: String,
        duplicateLogMessage: String,
    ) {
        val existing = cleaningUpEndpoints[peerId]
        if (existing == null || existing.state != CleanupState.AMBIGUOUS_BLOCKED) {
            return
        }
        if (hasPendingDisconnectOp(existing)) {
            _state.update { state ->
                appendLog(state, duplicateLogMessage)
            }
            return
        }
        val (cleanupId, opId) = beginEndpointCleanup(
            peerId = peerId,
            attemptToken = null,
            reason = CleanupReason.ESTABLISHED_DISCONNECT,
            opKind = opKind,
        )
        _state.update { current ->
            appendLog(
                current.copy(
                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                    ambiguousPeerIds = currentAmbiguousPeerIds(),
                    statusMessage = statusMessage,
                ),
                logMessage,
            )
        }
        launchTransportCall {
            val result = runTransportCatching {
                transport.disconnectFromPeer(peerId, expectedAttemptToken = null)
            }
            if (!closeRequested.get()) {
                enqueueControlOrFailClosed(
                    Command.EndpointCleanupRpcFinished(
                        cleanupId = cleanupId,
                        opId = opId,
                        peerId = peerId,
                        result = result,
                        observedTokenAfterRpc = transport.observedAttemptToken(peerId),
                    ),
                    reason = "Control queue saturated during ambiguous endpoint disconnect.",
                )
            }
        }
    }

    private fun handleConnectionEstablishedDuringQuarantine(
        event: TransportEvent.ConnectionEstablished,
        cleanup: EndpointCleanup,
    ) {
        val peerId = event.peer.peerId
        if (cleanup.state == CleanupState.AMBIGUOUS_BLOCKED) {
            // Do NOT ignore late ConnectionEstablished on an ambiguous endpoint: schedule explicit
            // teardown with expectedAttemptToken = null while preserving AMBIGUOUS_BLOCKED and
            // avoiding duplicate concurrent disconnect operations while one is already pending.
            scheduleAmbiguousEndpointTeardown(
                peerId = peerId,
                opKind = CleanupOpKind.LATE_ESTABLISHED_DISCONNECT,
                statusMessage = "Late connection observed for ambiguous endpoint; teardown requested and reuse remains blocked.",
                logMessage = "Late ConnectionEstablished for AMBIGUOUS_BLOCKED endpoint (disposition=${event.disposition}, token=${event.attemptToken}); scheduling teardown with null token and retaining quarantine.",
                duplicateLogMessage = "Late ConnectionEstablished for AMBIGUOUS_BLOCKED endpoint (token=${event.attemptToken}); teardown already in flight, skipping duplicate disconnect.",
            )
            return
        }

        val identityPermitsDisconnect = when {
            cleanup.state == CleanupState.PRE_INITIATION_DRAIN_UNPROVEN ||
                cleanup.reason == CleanupReason.PRE_INITIATION_CANCEL ->
                event.attemptToken != null
            cleanup.attemptToken != null && event.attemptToken == cleanup.attemptToken -> true
            cleanup.attemptToken == null && event.attemptToken == null -> true
            else -> false
        }

        if (!identityPermitsDisconnect) {
            markCleanupAmbiguous(
                peerId = peerId,
                existing = cleanup,
                message = "Late ConnectionEstablished token (${event.attemptToken} vs ${cleanup.attemptToken}) conflicted with active cleanup; endpoint marked AMBIGUOUS_BLOCKED until closure.",
            )
            return
        }

        // Track a fresh disconnect operation inside the same endpoint lineage and invalidate any
        // prior terminal confirmation because STATUS_OK arrived AFTER earlier rejection/terminal.
        val upgradedCleanupId = nextCleanupId++
        val disconnectOpId = nextCleanupOpId++
        val combinedOps = cleanup.operations +
            (disconnectOpId to CleanupOpRecord(disconnectOpId, CleanupOpKind.LATE_ESTABLISHED_DISCONNECT))
        val targetToken = event.attemptToken ?: cleanup.attemptToken
        cleaningUpEndpoints[peerId] = EndpointCleanup(
            cleanupId = upgradedCleanupId,
            peerId = peerId,
            attemptToken = targetToken,
            reason = CleanupReason.ESTABLISHED_DISCONNECT,
            state = if (cleanup.hasFailedOperations) CleanupState.FAILED else CleanupState.AWAITING_RPC_AND_CALLBACK,
            operations = combinedOps,
            terminalConfirmed = false,
        )
        _state.update { state ->
            appendLog(
                state.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                "Late ConnectionEstablished during quarantine (token=$targetToken); scheduling tracked disconnect and invalidating prior terminal confirmation.",
            )
        }
        launchTransportCall {
            val result = runTransportCatching {
                transport.disconnectFromPeer(peerId, expectedAttemptToken = targetToken)
            }
            if (!closeRequested.get()) {
                enqueueControlOrFailClosed(
                    Command.EndpointCleanupRpcFinished(
                        cleanupId = upgradedCleanupId,
                        opId = disconnectOpId,
                        peerId = peerId,
                        result = result,
                        observedTokenAfterRpc = transport.observedAttemptToken(peerId),
                    ),
                    reason = "Control queue saturated during late ConnectionEstablished disconnect.",
                )
            }
        }
    }

    private fun rejectAndQuarantineCompetingEndpoint(
        peerId: String,
        attemptToken: Long?,
        logMessage: String,
    ) {
        val (cleanupId, opId) = beginEndpointCleanup(
            peerId = peerId,
            attemptToken = attemptToken,
            reason = CleanupReason.PENDING_AUTH_REJECT,
            opKind = CleanupOpKind.REJECT,
        )
        _state.update { state ->
            appendLog(
                state.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                logMessage,
            )
        }
        launchTransportCall {
            val result = runTransportCatching {
                transport.rejectConnection(peerId, expectedAttemptToken = attemptToken)
            }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
            if (!closeRequested.get()) {
                enqueueControlOrFailClosed(
                    Command.EndpointCleanupRpcFinished(
                        cleanupId = cleanupId,
                        opId = opId,
                        peerId = peerId,
                        result = result,
                        observedTokenAfterRpc = transport.observedAttemptToken(peerId),
                    ),
                    reason = "Control queue saturated during competing-endpoint rejection cleanup.",
                )
            }
        }
    }

    private fun cleanupReasonPriority(reason: CleanupReason): Int = when (reason) {
        CleanupReason.PRE_INITIATION_CANCEL -> 1
        CleanupReason.PENDING_AUTH_REJECT -> 2
        CleanupReason.POST_INITIATION_CANCEL -> 3
        CleanupReason.ESTABLISHED_DISCONNECT -> 4
    }

    private fun beginEndpointCleanup(
        peerId: String,
        attemptToken: Long?,
        reason: CleanupReason,
        opKind: CleanupOpKind,
    ): Pair<Long, Long> {
        val cleanupId = nextCleanupId++
        val opId = nextCleanupOpId++
        val existing = cleaningUpEndpoints[peerId]
        if (existing == null) {
            cleaningUpEndpoints[peerId] = EndpointCleanup(
                cleanupId = cleanupId,
                peerId = peerId,
                attemptToken = attemptToken,
                reason = reason,
                state = CleanupState.AWAITING_RPC_AND_CALLBACK,
                operations = mapOf(opId to CleanupOpRecord(opId, opKind)),
            )
            return cleanupId to opId
        }
        // Preserve existing cleanup lineage: never drop pending/failed ops or weaken AMBIGUOUS_BLOCKED.
        val tokensConflict = existing.attemptToken != null &&
            attemptToken != null &&
            existing.attemptToken != attemptToken
        val mergedOps = existing.operations + (opId to CleanupOpRecord(opId, opKind))
        val mergedToken = existing.attemptToken ?: attemptToken
        val mergedReason = if (cleanupReasonPriority(reason) >= cleanupReasonPriority(existing.reason)) {
            reason
        } else {
            existing.reason
        }
        val mergedState = when {
            existing.state == CleanupState.AMBIGUOUS_BLOCKED || tokensConflict -> CleanupState.AMBIGUOUS_BLOCKED
            existing.hasFailedOperations -> CleanupState.FAILED
            else -> CleanupState.AWAITING_RPC_AND_CALLBACK
        }
        cleaningUpEndpoints[peerId] = EndpointCleanup(
            cleanupId = cleanupId,
            peerId = peerId,
            attemptToken = mergedToken,
            reason = mergedReason,
            state = mergedState,
            operations = mergedOps,
            terminalConfirmed = false,
        )
        return cleanupId to opId
    }

    private fun reconcileCleanupCompletion(
        peerId: String,
        updated: EndpointCleanup,
        completionLog: String,
    ) {
        when {
            updated.hasFailedOperations -> {
                cleaningUpEndpoints[peerId] = updated.copy(state = CleanupState.FAILED)
                _state.update { current ->
                    appendLog(
                        current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                        "$completionLog Quarantine retained due to failed operation in cleanup lineage.",
                        isError = true,
                    )
                }
            }
            updated.allOperationsSucceeded && updated.terminalConfirmed -> {
                cleaningUpEndpoints.remove(peerId)
                _state.update { current ->
                    appendLog(
                        current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                        "Endpoint cleanup completed: all operations succeeded and matching terminal callback confirmed.",
                    )
                }
            }
            updated.hasPendingOperations && updated.terminalConfirmed -> {
                cleaningUpEndpoints[peerId] = updated.copy(state = CleanupState.AWAITING_RPC_COMPLETION)
                _state.update { current ->
                    appendLog(
                        current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                        "$completionLog Awaiting remaining cleanup operation(s) before releasing quarantine.",
                    )
                }
            }
            updated.allOperationsSucceeded && !updated.terminalConfirmed -> {
                cleaningUpEndpoints[peerId] = updated.copy(state = CleanupState.AWAITING_LIFECYCLE_CALLBACK)
                _state.update { current ->
                    appendLog(
                        current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                        "$completionLog Awaiting terminal lifecycle callback.",
                    )
                }
            }
            else -> {
                cleaningUpEndpoints[peerId] = updated.copy(state = CleanupState.AWAITING_RPC_AND_CALLBACK)
                _state.update { current ->
                    appendLog(
                        current.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                        completionLog,
                    )
                }
            }
        }
    }

    private fun tryConfirmCleanupFromLifecycle(peerId: String, eventToken: Long?, callbackLabel: String): Boolean {
        val cleanup = cleaningUpEndpoints[peerId] ?: return false
        if (cleanup.state == CleanupState.FAILED || cleanup.state == CleanupState.AMBIGUOUS_BLOCKED) {
            return false
        }
        if (cleanup.state == CleanupState.PRE_INITIATION_DRAIN_UNPROVEN) {
            if (eventToken != null) {
                markCleanupAmbiguous(
                    peerId = peerId,
                    existing = cleanup,
                    message = "Unexpected terminal callback (token=$eventToken) arrived during PRE_INITIATION_DRAIN_UNPROVEN tombstone; endpoint marked AMBIGUOUS_BLOCKED until closure.",
                )
                return true
            }
            return false
        }
        // Strictly newer token while cleaning up an older lifecycle is genuinely ambiguous.
        if (cleanup.attemptToken != null && eventToken != null && eventToken > cleanup.attemptToken) {
            markCleanupAmbiguous(
                peerId = peerId,
                existing = cleanup,
                message = "Conflicting newer terminal callback token ($eventToken vs ${cleanup.attemptToken}) during cleanup; endpoint marked AMBIGUOUS_BLOCKED until closure.",
            )
            return true
        }
        val tokenMatches = attemptTokenMatchesForAuth(cleanup.attemptToken, eventToken)
        if (!tokenMatches) {
            return false
        }
        reconcileCleanupCompletion(
            peerId = peerId,
            updated = cleanup.copy(terminalConfirmed = true),
            completionLog = "Terminal callback ($callbackLabel) observed;",
        )
        return true
    }

    private fun currentAmbiguousPeerIds(): Set<String> =
        cleaningUpEndpoints.entries
            .filter { it.value.state == CleanupState.AMBIGUOUS_BLOCKED }
            .map { it.key }
            .toSet()

    private fun markCleanupAmbiguous(
        peerId: String,
        existing: EndpointCleanup,
        message: String,
    ) {
        cleaningUpEndpoints[peerId] = existing.copy(state = CleanupState.AMBIGUOUS_BLOCKED)
        _state.update { current ->
            activeSessionErrorMessage = null
            appendLog(
                current.copy(
                    pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                    ambiguousPeerIds = currentAmbiguousPeerIds(),
                    errorMessage = current.errorMessage ?: message,
                ),
                message,
                isError = true,
            )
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
                _state.update { current ->
                    val updated = current.discoveredPeers.filterNot { it.id == event.peerId }
                    appendLog(
                        current.copy(
                            discoveredPeers = updated,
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
                if (lostOutgoingAttempt != null) {
                    cancelOutgoingAttemptWithTrackedCleanup(
                        attempt = lostOutgoingAttempt,
                        statusMessage = "Nearby device disappeared before connecting.",
                        logMessage = "PeerLost cancelled outgoing request via tracked pre-initiation cleanup.",
                    )
                }
            }

            is TransportEvent.ConnectionInitiated -> {
                val auth = event.authentication
                val cleanup = cleaningUpEndpoints[auth.peerId]
                if (cleanup != null) {
                    handleConnectionInitiatedDuringQuarantine(auth, cleanup)
                    return
                }

                if (_state.value.connectedPeer != null) {
                    rejectAndQuarantineCompetingEndpoint(
                        peerId = auth.peerId,
                        attemptToken = auth.attemptToken,
                        logMessage = "Rejected competing connection request while already connected; awaiting terminal callback.",
                    )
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
                        rejectAndQuarantineCompetingEndpoint(
                            peerId = auth.peerId,
                            attemptToken = auth.attemptToken,
                            logMessage = "Rejected competing connection request while authenticating another peer; awaiting terminal callback.",
                        )
                        return
                    }
                    _state.update { state ->
                        appendLog(
                            state,
                            "Ignored competing initiation for endpoint with active authentication.",
                        )
                    }
                    return
                }

                if (existingAttempt?.kind == AttemptKind.OUTGOING_REQUEST &&
                    existingAttempt.peerId != auth.peerId
                ) {
                    rejectAndQuarantineCompetingEndpoint(
                        peerId = auth.peerId,
                        attemptToken = auth.attemptToken,
                        logMessage = "Rejected competing connection request while connecting to another peer; awaiting terminal callback.",
                    )
                    return
                }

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
                // Cleanup ALWAYS takes priority over normal accepted-session processing.
                val quarantinedCleanup = cleaningUpEndpoints[event.peer.peerId]
                if (quarantinedCleanup != null) {
                    val staleAttempt = activeAttempt?.takeIf { it.peerId == event.peer.peerId }
                    if (staleAttempt != null) {
                        cancelTimeoutForAttempt(staleAttempt.id)
                        activeAttempt = null
                    }
                    _state.update { state ->
                        if (state.pendingAuthentication?.peerId == event.peer.peerId ||
                            state.requestingPeerId == event.peer.peerId
                        ) {
                            state.copy(
                                requestingPeerId = if (state.requestingPeerId == event.peer.peerId) null else state.requestingPeerId,
                                pendingAuthentication = if (state.pendingAuthentication?.peerId == event.peer.peerId) null else state.pendingAuthentication,
                                localAcceptedAuth = if (state.pendingAuthentication?.peerId == event.peer.peerId) false else state.localAcceptedAuth,
                            )
                        } else {
                            state
                        }
                    }
                    handleConnectionEstablishedDuringQuarantine(event, quarantinedCleanup)
                    return
                }
                if (event.disposition != EstablishmentDisposition.MATCHED) {
                    val peerId = event.peer.peerId
                    val staleAttempt = activeAttempt?.takeIf { it.peerId == peerId }
                    if (staleAttempt != null) {
                        cancelTimeoutForAttempt(staleAttempt.id)
                        activeAttempt = null
                    }
                    val markAmbiguous =
                        event.disposition == EstablishmentDisposition.UNTRACKED || event.attemptToken == null
                    val (cleanupId, opId) = beginEndpointCleanup(
                        peerId = peerId,
                        attemptToken = event.attemptToken,
                        reason = CleanupReason.ESTABLISHED_DISCONNECT,
                        opKind = CleanupOpKind.DISCONNECT,
                    )
                    if (markAmbiguous) {
                        cleaningUpEndpoints[peerId]?.let { created ->
                            cleaningUpEndpoints[peerId] = created.copy(state = CleanupState.AMBIGUOUS_BLOCKED)
                        }
                    }
                    val message = if (markAmbiguous) {
                        "Received ${event.disposition.name} connection establishment without valid lifecycle provenance; marked AMBIGUOUS_BLOCKED and requesting teardown."
                    } else {
                        "Received CANCELLED_OR_AMBIGUOUS connection establishment (token=${event.attemptToken}); scheduling tracked disconnect."
                    }
                    _state.update { state ->
                        appendLog(
                            state.copy(
                                requestingPeerId = if (state.requestingPeerId == peerId) null else state.requestingPeerId,
                                pendingAuthentication = if (state.pendingAuthentication?.peerId == peerId) null else state.pendingAuthentication,
                                localAcceptedAuth = if (state.pendingAuthentication?.peerId == peerId) false else state.localAcceptedAuth,
                                pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                                ambiguousPeerIds = currentAmbiguousPeerIds(),
                                errorMessage = if (markAmbiguous) (state.errorMessage ?: message) else state.errorMessage,
                            ),
                            message,
                            isError = markAmbiguous,
                        )
                    }
                    launchTransportCall {
                        val result = runTransportCatching {
                            transport.disconnectFromPeer(peerId, expectedAttemptToken = event.attemptToken)
                        }
                        if (!closeRequested.get()) {
                            enqueueControlOrFailClosed(
                                Command.EndpointCleanupRpcFinished(
                                    cleanupId = cleanupId,
                                    opId = opId,
                                    peerId = peerId,
                                    result = result,
                                    observedTokenAfterRpc = transport.observedAttemptToken(peerId),
                                ),
                                reason = "Control queue saturated during non-matched ConnectionEstablished cleanup.",
                            )
                        }
                    }
                    return
                }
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
                            (activeAttempt?.peerId == event.peer.peerId && !isUnconfirmedCurrentAttempt)
                    if (!peerInUseByDifferentLifecycle) {
                        val (cleanupId, opId) = beginEndpointCleanup(
                            peerId = event.peer.peerId,
                            attemptToken = event.attemptToken,
                            reason = CleanupReason.ESTABLISHED_DISCONNECT,
                            opKind = CleanupOpKind.DISCONNECT,
                        )
                        _state.update { state ->
                            appendLog(
                                state.copy(pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(), ambiguousPeerIds = currentAmbiguousPeerIds()),
                                "Ignored stale or unconfirmed connection-established callback; disconnecting and quarantining endpoint.",
                            )
                        }
                        launchTransportCall {
                            val result = runTransportCatching {
                                transport.disconnectFromPeer(
                                    event.peer.peerId,
                                    expectedAttemptToken = event.attemptToken,
                                )
                            }
                            if (!closeRequested.get()) {
                                enqueueControlOrFailClosed(
                                    Command.EndpointCleanupRpcFinished(
                                        cleanupId = cleanupId,
                                        opId = opId,
                                        peerId = event.peer.peerId,
                                        result = result,
                                        observedTokenAfterRpc = transport.observedAttemptToken(event.peer.peerId),
                                    ),
                                    reason = "Control queue saturated during stale established cleanup.",
                                )
                            }
                        }
                    } else {
                        _state.update { state ->
                            appendLog(state, "Ignored stale or unconfirmed connection-established callback.")
                        }
                    }
                    return
                }

                cancelTimeoutForAttempt(attempt!!.id)
                activeTransportAttemptToken = attempt.transportAttemptToken
                activeAttempt = null
                startNewPingSession()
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
                val cleanupReason = cleaningUpEndpoints[event.peerId]?.reason
                if ((cleanupReason == CleanupReason.PENDING_AUTH_REJECT ||
                        cleanupReason == CleanupReason.POST_INITIATION_CANCEL) &&
                    tryConfirmCleanupFromLifecycle(event.peerId, event.attemptToken, "ConnectionRejected")
                ) {
                    return
                }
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
                val cleanupReason = cleaningUpEndpoints[event.peerId]?.reason
                if ((cleanupReason == CleanupReason.PENDING_AUTH_REJECT ||
                        cleanupReason == CleanupReason.POST_INITIATION_CANCEL) &&
                    tryConfirmCleanupFromLifecycle(event.peerId, event.attemptToken, "ConnectionFailed")
                ) {
                    return
                }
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
                if (tryConfirmCleanupFromLifecycle(event.peerId, event.attemptToken, "onDisconnected")) {
                    return
                }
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

            is TransportEvent.LifecycleAmbiguous -> {
                val peerId = event.peerId
                val matchingAttempt = activeAttempt?.takeIf { it.peerId == peerId }
                if (matchingAttempt != null) {
                    cancelTimeoutForAttempt(matchingAttempt.id)
                    activeAttempt = null
                }
                val wasConnected = _state.value.connectedPeer?.peerId == peerId
                if (wasConnected) {
                    cancelAnyTimeout()
                    clearPingSession()
                }
                val existing = cleaningUpEndpoints[peerId]
                cleaningUpEndpoints[peerId] = if (existing != null) {
                    existing.copy(
                        attemptToken = existing.attemptToken ?: event.attemptToken,
                        state = CleanupState.AMBIGUOUS_BLOCKED,
                    )
                } else {
                    EndpointCleanup(
                        cleanupId = nextCleanupId++,
                        peerId = peerId,
                        attemptToken = event.attemptToken,
                        reason = CleanupReason.ESTABLISHED_DISCONNECT,
                        state = CleanupState.AMBIGUOUS_BLOCKED,
                    )
                }
                val message = "Endpoint lifecycle ambiguous (AMBIGUOUS_BLOCKED, token=${event.attemptToken}): ${event.reason}"
                _state.update { state ->
                    activeSessionErrorMessage = null
                    appendLog(
                        state.copy(
                            connectedPeer = if (wasConnected) null else state.connectedPeer,
                            requestingPeerId = if (state.requestingPeerId == peerId) null else state.requestingPeerId,
                            pendingAuthentication = if (state.pendingAuthentication?.peerId == peerId) null else state.pendingAuthentication,
                            localAcceptedAuth = if (state.pendingAuthentication?.peerId == peerId) false else state.localAcceptedAuth,
                            lastPingSequence = if (wasConnected) 0L else state.lastPingSequence,
                            lastPongSequence = if (wasConnected) null else state.lastPongSequence,
                            lastPongRoundTripMs = if (wasConnected) null else state.lastPongRoundTripMs,
                            pendingCleanupPeerIds = cleaningUpEndpoints.keys.toSet(),
                            ambiguousPeerIds = currentAmbiguousPeerIds(),
                            statusMessage = "Endpoint blocked due to ambiguous lifecycle; use Disconnect to request teardown.",
                            errorMessage = state.errorMessage ?: message,
                        ),
                        message,
                        isError = true,
                    )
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
        return actual == null
    }

    private fun attemptTokenMatchesForAttempt(attempt: ConnectionAttempt, actual: Long?): Boolean {
        return when (attempt.kind) {
            AttemptKind.AUTHENTICATION -> attemptTokenMatchesForAuth(attempt.transportAttemptToken, actual)
            // Uninitiated outgoing requests carry no attempt identity; ambiguous/untagged terminal
            // callbacks must NOT clear the outgoing attempt or unlock a duplicate request.
            AttemptKind.OUTGOING_REQUEST -> false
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
                                enqueueControlOrFailClosed(
                                    Command.SendPongFinished(
                                        sessionId = sessionAtReceive,
                                        peerId = peerId,
                                        sequence = message.sequence,
                                        result = result,
                                    ),
                                    reason = "Control queue saturated during PONG completion.",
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
            postTimeoutSignal(
                TimeoutSignal(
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
        pendingFailClosedReason.set(null)
        pendingTimeoutSignal.set(null)
        pendingAdvertisingCompletion.set(null)
        pendingDiscoveryCompletion.set(null)
        activeSessionErrorMessage = null
        advertisingIntent = false
        advertisingInFlight = false
        advertisingAwaitingCollector = false
        discoveryIntent = false
        discoveryInFlight = false
        discoveryAwaitingCollector = false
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
                    ambiguousPeerIds = emptySet(),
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
        failClosedChannel.close()
        timeoutChannel.close()
        radioCompletionChannel.close()
        overloadChannel.close()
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
        const val DEFAULT_CONTROL_QUEUE_CAPACITY: Int = 256
        const val DEFAULT_MAX_QUEUED_PAYLOAD_EVENTS: Int = 32
        const val DEFAULT_MAX_QUEUED_PAYLOAD_BYTES: Long = 256L * 1024L
        private const val MAX_LOG_ENTRIES: Int = 25
    }
}
