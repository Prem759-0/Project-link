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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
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
 *   caller-supplied attempt handle). This adapter assigns monotonic `attemptToken` values on
 *   `onConnectionInitiated` and carries them through `onConnectionResult` / `onDisconnected` so
 *   downstream state machines can distinguish sequential lifecycles. It cannot prove wire-level
 *   provenance if Play services itself delivered overlapping callbacks for the same `endpointId`;
 *   `SessionController` therefore also quarantines endpoints whose cleanup is unresolved.
 *
 * Overload isolation:
 * - Control/lifecycle events and payload events use separate bounded buffers merged into [events]
 *   so a high-rate peer flooding BYTES payloads cannot evict authentication, connection, rejection,
 *   or disconnect events.
 */
class NearbyConnectionsAdapter(
    context: Context,
) : LocalTransport {

    private val appContext: Context = context.applicationContext
    private val connectionsClient: ConnectionsClient by lazy {
        Nearby.getConnectionsClient(appContext)
    }

    private val released = AtomicBoolean(false)

    private val _controlEvents = MutableSharedFlow<TransportEvent>(
        replay = 0,
        extraBufferCapacity = CONTROL_EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _payloadEvents = MutableSharedFlow<TransportEvent>(
        replay = 0,
        extraBufferCapacity = PAYLOAD_EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_LATEST,
    )
    override val transportLabel: String = "Google Nearby Connections (P2P_POINT_TO_POINT)"
    override val events: Flow<TransportEvent> = merge(
        _controlEvents.asSharedFlow(),
        _payloadEvents.asSharedFlow(),
    )

    private val knownEndpointNames = ConcurrentHashMap<String, String>()
    private val activeAttemptTokens = ConcurrentHashMap<String, Long>()
    private val nextAttemptToken = AtomicLong(1L)

    private val strategy: Strategy = Strategy.P2P_POINT_TO_POINT

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (released.get()) return
            knownEndpointNames[endpointId] = info.endpointName
            _controlEvents.tryEmit(
                TransportEvent.PeerFound(
                    DiscoveredPeer(
                        id = endpointId,
                        displayName = info.endpointName,
                    )
                )
            )
        }

        override fun onEndpointLost(endpointId: String) {
            if (released.get()) return
            knownEndpointNames.remove(endpointId)
            _controlEvents.tryEmit(TransportEvent.PeerLost(endpointId))
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (released.get()) return
            if (payload.type != Payload.Type.BYTES) {
                _controlEvents.tryEmit(
                    TransportEvent.ErrorOccurred(
                        "Ignored non-BYTES payload (type=${payload.type}) from temporary peer."
                    )
                )
                return
            }

            val bytes = payload.asBytes()
            if (bytes == null) {
                _controlEvents.tryEmit(
                    TransportEvent.ErrorOccurred("Received empty/null BYTES payload.")
                )
                return
            }

            if (bytes.size > PingPongProtocol.NEARBY_HARD_LIMIT_BYTES) {
                _controlEvents.tryEmit(
                    TransportEvent.ErrorOccurred(
                        "Rejected oversized payload (${bytes.size} bytes) exceeding 32 KB limit."
                    )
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
            // Only terminal failure/cancel updates belong on the control lane.
            if (mappedStatus == TransferStatus.FAILURE || mappedStatus == TransferStatus.CANCELED) {
                _controlEvents.tryEmit(event)
            } else {
                _payloadEvents.tryEmit(event)
            }
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            if (released.get()) return
            knownEndpointNames[endpointId] = connectionInfo.endpointName
            val token = activeAttemptTokens.computeIfAbsent(endpointId) {
                nextAttemptToken.getAndIncrement()
            }
            // Never auto-accept. Emit authenticationDigits so both users must compare and decide.
            _controlEvents.tryEmit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication(
                        peerId = endpointId,
                        unverifiedDisplayName = connectionInfo.endpointName,
                        authToken = connectionInfo.authenticationDigits,
                        isIncoming = connectionInfo.isIncomingConnection,
                        attemptToken = token,
                    )
                )
            )
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (released.get()) return
            val peerName = knownEndpointNames[endpointId] ?: "Unknown"
            val code = result.status.statusCode
            when (code) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    val token = activeAttemptTokens[endpointId]
                    _controlEvents.tryEmit(
                        TransportEvent.ConnectionEstablished(
                            peer = ConnectedPeer(
                                peerId = endpointId,
                                unverifiedDisplayName = peerName,
                            ),
                            attemptToken = token,
                        )
                    )
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    knownEndpointNames.remove(endpointId)
                    val token = activeAttemptTokens.remove(endpointId)
                    _controlEvents.tryEmit(
                        TransportEvent.ConnectionRejected(
                            peerId = endpointId,
                            detail = "Connection was rejected by a device.",
                            attemptToken = token,
                        )
                    )
                }
                else -> {
                    knownEndpointNames.remove(endpointId)
                    val token = activeAttemptTokens.remove(endpointId)
                    val label = ConnectionsStatusCodes.getStatusCodeString(code)
                    _controlEvents.tryEmit(
                        TransportEvent.ConnectionFailed(
                            peerId = endpointId,
                            detail = "Connection failed ($label / code $code).",
                            attemptToken = token,
                        )
                    )
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (released.get()) return
            knownEndpointNames.remove(endpointId)
            val token = activeAttemptTokens.remove(endpointId)
            _controlEvents.tryEmit(
                TransportEvent.Disconnected(
                    peerId = endpointId,
                    reason = "Peer disconnected or left range.",
                    attemptToken = token,
                )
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
        private const val CONTROL_EVENT_BUFFER_CAPACITY: Int = 64
        private const val PAYLOAD_EVENT_BUFFER_CAPACITY: Int = 32
    }
}
