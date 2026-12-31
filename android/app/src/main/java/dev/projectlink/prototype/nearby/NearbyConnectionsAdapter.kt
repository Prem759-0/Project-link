package dev.projectlink.prototype.nearby

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.tasks.Task
import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.LocalTransport
import dev.projectlink.prototype.transport.PendingAuthentication
import dev.projectlink.prototype.transport.TransferStatus
import dev.projectlink.prototype.transport.TransportAvailability
import dev.projectlink.prototype.transport.TransportEvent
import dev.projectlink.prototype.transport.runTransportCatching
import dev.projectlink.prototype.transport.runTransportUnit
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Awaits a callback-driven task outcome while preserving coroutine cancellation.
 *
 * Important: Cancelling the coroutine ignores any late callback via [completed] and
 * `continuation.isActive`, preventing double resumption or stale errors. It does NOT cancel an
 * underlying Google Play services [Task], because `Task` exposes no cancellation API.
 */
internal suspend fun <T> awaitTaskOutcome(
    register: (
        onSuccess: (T) -> Unit,
        onFailure: (Throwable) -> Unit,
        onCanceled: () -> Unit,
    ) -> Unit,
): T = suspendCancellableCoroutine { continuation ->
    val completed = AtomicBoolean(false)
    continuation.invokeOnCancellation {
        completed.set(true)
    }
    register(
        { value ->
            if (completed.compareAndSet(false, true) && continuation.isActive) {
                continuation.resume(value)
            }
        },
        { exception ->
            if (completed.compareAndSet(false, true) && continuation.isActive) {
                continuation.resumeWith(Result.failure(exception))
            }
        },
        {
            if (completed.compareAndSet(false, true) && continuation.isActive) {
                continuation.cancel()
            }
        },
    )
}

/**
 * Bounded, fail-closed retained emitter for critical transport control/lifecycle events.
 *
 * Uses a bounded [Channel] (single-consumer retained queue) rather than a `replay = 0`
 * `MutableSharedFlow`, because `MutableSharedFlow.tryEmit()` drops events and returns `true`
 * when no collector has subscribed yet.
 *
 * Guarantees:
 * - Events emitted before subscription are retained up to [capacity] in FIFO order.
 * - Never silently evicts older critical events.
 * - If the buffer is full when [emit] is called, latches a sticky [overflowError] message so
 *   `SessionController` halts safely instead of silently diverging.
 * - Exposes explicit [isCollectorReady] state while the single consumer is subscribed.
 */
internal class BoundedControlEventEmitter<T>(
    capacity: Int,
) {
    private val channel = Channel<T>(
        capacity = capacity,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    private val _isCollectorReady = MutableStateFlow(false)
    val isCollectorReady: StateFlow<Boolean> = _isCollectorReady.asStateFlow()

    private val _overflowError = MutableStateFlow<String?>(null)
    val overflowError: StateFlow<String?> = _overflowError.asStateFlow()

    private val closed = AtomicBoolean(false)

    val events: Flow<T> = channel
        .receiveAsFlow()
        .onStart { _isCollectorReady.value = true }
        .onCompletion { _isCollectorReady.value = false }

    fun emit(event: T, label: String): Boolean {
        if (closed.get()) return false
        val result = channel.trySend(event)
        if (result.isFailure && !closed.get()) {
            _overflowError.compareAndSet(
                null,
                "Critical transport control buffer overflowed while delivering $label; session halted safely.",
            )
            return false
        }
        return result.isSuccess
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            channel.close()
        }
    }
}

/**
 * Google Play Services Nearby Connections adapter using [Strategy.P2P_POINT_TO_POINT].
 *
 * Security & lifecycle boundaries:
 * - Never auto-accepts an incoming or outgoing connection.
 * - Surfaces [ConnectionInfo.authenticationDigits] for explicit human confirmation on both phones.
 * - Enforces Nearby's 32 KB BYTES ceiling and forwards only BYTES payloads to protocol validation.
 * - Never persists trusted-device state.
 * - Never swallows `CancellationException` in suspend transport operations.
 * - Rejects new transport calls and drops late callbacks after [release].
 *
 * Callback provenance limitation:
 * - Google Nearby Connections `ConnectionLifecycleCallback` supplies only `endpointId` (no
 *   caller-supplied attempt handle). `activeAttemptTokens` assigns monotonic tokens on
 *   `onConnectionInitiated` and looks up the current token by `endpointId` on `onConnectionResult`
 *   and `onDisconnected`. This is NOT guaranteed wire-level per-callback provenance if Play
 *   services ever delivered overlapping callbacks for the same `endpointId`. `SessionController`
 *   therefore enforces conservative endpoint quarantine until terminal lifecycle confirmation.
 * - `onEndpointIdRotation(String)` applies to advertising endpoint ID rotation and does not
 *   provide per-attempt correlation provenance; standard non-rotating advertising is used here.
 *
 * Overload isolation:
 * - Critical control/lifecycle events go through [BoundedControlEventEmitter] (never `DROP_OLDEST`;
 *   latches sticky [controlOverflowError] if saturated).
 * - Payload events go through a separate `DROP_LATEST` buffer so high-rate BYTES payloads cannot
 *   crowd or evict control/lifecycle events.
 */
class NearbyConnectionsAdapter(
    context: Context,
) : LocalTransport {

    private val appContext: Context = context.applicationContext
    private val connectionsClient: ConnectionsClient by lazy {
        Nearby.getConnectionsClient(appContext)
    }

    private val released = AtomicBoolean(false)

    private val controlEmitter = BoundedControlEventEmitter<TransportEvent>(
        capacity = CONTROL_EVENT_BUFFER_CAPACITY,
    )
    private val _payloadEvents = MutableSharedFlow<TransportEvent>(
        replay = 0,
        extraBufferCapacity = PAYLOAD_EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_LATEST,
    )
    override val transportLabel: String = "Google Nearby Connections (P2P_POINT_TO_POINT)"
    override val events: Flow<TransportEvent> = merge(
        controlEmitter.events,
        _payloadEvents.asSharedFlow(),
    )
    override val controlOverflowError: StateFlow<String?> = controlEmitter.overflowError
    override val isEventCollectorReady: StateFlow<Boolean> = controlEmitter.isCollectorReady

    private val knownEndpointNames = ConcurrentHashMap<String, String>()
    private val activeAttemptTokens = ConcurrentHashMap<String, Long>()
    private val nextAttemptToken = AtomicLong(1L)

    override fun observedAttemptToken(peerId: String): Long? = activeAttemptTokens[peerId]

    private val strategy: Strategy = Strategy.P2P_POINT_TO_POINT

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (released.get()) return
            knownEndpointNames[endpointId] = info.endpointName
            controlEmitter.emit(
                TransportEvent.PeerFound(
                    DiscoveredPeer(
                        id = endpointId,
                        displayName = info.endpointName,
                    )
                ),
                label = "PeerFound",
            )
        }

        override fun onEndpointLost(endpointId: String) {
            if (released.get()) return
            knownEndpointNames.remove(endpointId)
            controlEmitter.emit(TransportEvent.PeerLost(endpointId), label = "PeerLost")
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (released.get()) return
            if (payload.type != Payload.Type.BYTES) {
                controlEmitter.emit(
                    TransportEvent.ErrorOccurred(
                        "Ignored non-BYTES payload (type=${payload.type}) from temporary peer."
                    ),
                    label = "NonBytesPayloadError",
                )
                return
            }

            val bytes = payload.asBytes()
            if (bytes == null) {
                controlEmitter.emit(
                    TransportEvent.ErrorOccurred("Received empty/null BYTES payload."),
                    label = "NullPayloadError",
                )
                return
            }

            if (bytes.size > PingPongProtocol.NEARBY_HARD_LIMIT_BYTES) {
                controlEmitter.emit(
                    TransportEvent.ErrorOccurred(
                        "Rejected oversized payload (${bytes.size} bytes) exceeding 32 KB limit."
                    ),
                    label = "OversizedPayloadError",
                )
                return
            }

            _payloadEvents.tryEmit(
                TransportEvent.BytesReceived(
                    peerId = endpointId,
                    payloadId = payload.id,
                    bytes = bytes,
                )
            )
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (released.get()) return
            val mappedStatus = when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> TransferStatus.IN_PROGRESS
                PayloadTransferUpdate.Status.SUCCESS -> TransferStatus.SUCCESS
                PayloadTransferUpdate.Status.FAILURE -> TransferStatus.FAILURE
                PayloadTransferUpdate.Status.CANCELED -> TransferStatus.CANCELED
                else -> TransferStatus.FAILURE
            }
            val event = TransportEvent.PayloadTransferProgress(
                peerId = endpointId,
                payloadId = update.payloadId,
                bytesTransferred = update.bytesTransferred,
                totalBytes = update.totalBytes,
                status = mappedStatus,
            )
            if (mappedStatus == TransferStatus.FAILURE || mappedStatus == TransferStatus.CANCELED) {
                controlEmitter.emit(event, label = "PayloadTransfer${mappedStatus.name}")
            } else {
                _payloadEvents.tryEmit(event)
            }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            if (released.get()) return
            knownEndpointNames[endpointId] = connectionInfo.endpointName
            // Keep existing token if a duplicate initiation arrives before terminal result/disconnect.
            val token = activeAttemptTokens.computeIfAbsent(endpointId) {
                nextAttemptToken.getAndIncrement()
            }
            // Never auto-accept. Emit authenticationDigits so both users must compare and decide.
            controlEmitter.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication(
                        peerId = endpointId,
                        unverifiedDisplayName = connectionInfo.endpointName,
                        authToken = connectionInfo.authenticationDigits,
                        isIncoming = connectionInfo.isIncomingConnection,
                        attemptToken = token,
                    )
                ),
                label = "ConnectionInitiated",
            )
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (released.get()) return
            val peerName = knownEndpointNames[endpointId] ?: "Unknown"
            val code = result.status.statusCode
            when (code) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    val token = activeAttemptTokens[endpointId]
                    controlEmitter.emit(
                        TransportEvent.ConnectionEstablished(
                            peer = ConnectedPeer(
                                peerId = endpointId,
                                unverifiedDisplayName = peerName,
                            ),
                            attemptToken = token,
                        ),
                        label = "ConnectionEstablished",
                    )
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    knownEndpointNames.remove(endpointId)
                    val token = activeAttemptTokens.remove(endpointId)
                    controlEmitter.emit(
                        TransportEvent.ConnectionRejected(
                            peerId = endpointId,
                            detail = "Connection was rejected by a device.",
                            attemptToken = token,
                        ),
                        label = "ConnectionRejected",
                    )
                }
                else -> {
                    knownEndpointNames.remove(endpointId)
                    val token = activeAttemptTokens.remove(endpointId)
                    val label = ConnectionsStatusCodes.getStatusCodeString(code)
                    controlEmitter.emit(
                        TransportEvent.ConnectionFailed(
                            peerId = endpointId,
                            detail = "Connection failed ($label / code $code).",
                            attemptToken = token,
                        ),
                        label = "ConnectionFailed",
                    )
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (released.get()) return
            knownEndpointNames.remove(endpointId)
            val token = activeAttemptTokens.remove(endpointId)
            controlEmitter.emit(
                TransportEvent.Disconnected(
                    peerId = endpointId,
                    reason = "Peer disconnected or left range.",
                    attemptToken = token,
                ),
                label = "Disconnected",
            )
        }
    }

    override fun checkAvailability(): TransportAvailability {
        val apiAvailability = GoogleApiAvailability.getInstance()
        val resultCode = try {
            apiAvailability.isGooglePlayServicesAvailable(appContext)
        } catch (ex: Exception) {
            return TransportAvailability.Unavailable(
                reason = "Unable to query Google Play services (${ex.message ?: "unknown error"}).",
                resolutionHint = "Google Nearby Connections requires Google Play services.",
            )
        }

        return if (resultCode == ConnectionResult.SUCCESS) {
            TransportAvailability.Available
        } else {
            val label = apiAvailability.getErrorString(resultCode)
            TransportAvailability.Unavailable(
                reason = "Google Play services unavailable ($label).",
                resolutionHint = "Nearby Connections cannot run without Google Play services. " +
                    "A future LAN/TLS adapter will handle devices without Play services.",
            )
        }
    }

    override suspend fun startAdvertising(
        localDisplayName: String,
        serviceId: String,
    ): Result<Unit> {
        if (released.get()) return releasedFailure()
        val options = AdvertisingOptions.Builder()
            .setStrategy(strategy)
            .build()

        return runTransportCatching {
            connectionsClient
                .startAdvertising(
                    localDisplayName,
                    serviceId,
                    connectionLifecycleCallback,
                    options,
                )
                .awaitResult()
            Unit
        }
    }

    override suspend fun stopAdvertising() {
        if (released.get()) return
        runTransportUnit { connectionsClient.stopAdvertising() }
    }

    override suspend fun startDiscovery(serviceId: String): Result<Unit> {
        if (released.get()) return releasedFailure()
        val options = DiscoveryOptions.Builder()
            .setStrategy(strategy)
            .build()

        return runTransportCatching {
            connectionsClient
                .startDiscovery(
                    serviceId,
                    endpointDiscoveryCallback,
                    options,
                )
                .awaitResult()
            Unit
        }
    }

    override suspend fun stopDiscovery() {
        if (released.get()) return
        runTransportUnit { connectionsClient.stopDiscovery() }
    }

    override suspend fun requestConnection(
        localDisplayName: String,
        peerId: String,
    ): Result<Unit> {
        if (released.get()) return releasedFailure()
        return runTransportCatching {
            connectionsClient
                .requestConnection(
                    localDisplayName,
                    peerId,
                    connectionLifecycleCallback,
                )
                .awaitResult()
            Unit
        }
    }

    override suspend fun acceptConnection(peerId: String): Result<Unit> {
        if (released.get()) return releasedFailure()
        return runTransportCatching {
            connectionsClient
                .acceptConnection(peerId, payloadCallback)
                .awaitResult()
            Unit
        }
    }

    override suspend fun rejectConnection(peerId: String): Result<Unit> {
        if (released.get()) return releasedFailure()
        return runTransportCatching {
            connectionsClient
                .rejectConnection(peerId)
                .awaitResult()
            Unit
        }
    }

    override suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long> {
        if (released.get()) return releasedFailure()
        if (bytes.size > ConnectionsClient.MAX_BYTES_DATA_SIZE) {
            return Result.failure(
                IllegalArgumentException(
                    "Payload size ${bytes.size} exceeds Nearby BYTES limit (${ConnectionsClient.MAX_BYTES_DATA_SIZE})."
                )
            )
        }
        val payload = Payload.fromBytes(bytes)
        return runTransportCatching {
            connectionsClient.sendPayload(peerId, payload).awaitResult()
            payload.id
        }
    }

    override suspend fun disconnectFromPeer(peerId: String) {
        if (released.get()) return
        runTransportUnit { connectionsClient.disconnectFromEndpoint(peerId) }
        knownEndpointNames.remove(peerId)
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        controlEmitter.close()
        runCatching { connectionsClient.stopAdvertising() }
        runCatching { connectionsClient.stopDiscovery() }
        runCatching { connectionsClient.stopAllEndpoints() }
        knownEndpointNames.clear()
        activeAttemptTokens.clear()
    }

    private fun <T> releasedFailure(): Result<T> =
        Result.failure(IllegalStateException("Transport has been released."))

    private suspend fun <T> Task<T>.awaitResult(): T = awaitTaskOutcome { onSuccess, onFailure, onCanceled ->
        addOnSuccessListener { value -> onSuccess(value) }
        addOnFailureListener { exception -> onFailure(exception) }
        addOnCanceledListener { onCanceled() }
    }

    companion object {
        internal const val CONTROL_EVENT_BUFFER_CAPACITY: Int = 64
        private const val PAYLOAD_EVENT_BUFFER_CAPACITY: Int = 32
    }
}
