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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Google Play Services Nearby Connections adapter using [Strategy.P2P_POINT_TO_POINT].
 *
 * Security boundaries:
 * - Never auto-accepts an incoming or outgoing connection.
 * - Surfaces [ConnectionInfo.authenticationDigits] for explicit human confirmation on both phones.
 * - Enforces Nearby's 32 KB BYTES ceiling and forwards only BYTES payloads to protocol validation.
 * - Never persists trusted-device state.
 */
class NearbyConnectionsAdapter(
    context: Context,
) : LocalTransport {

    private val appContext: Context = context.applicationContext
    private val connectionsClient: ConnectionsClient by lazy {
        Nearby.getConnectionsClient(appContext)
    }

    private val _events = MutableSharedFlow<TransportEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val transportLabel: String = "Google Nearby Connections (P2P_POINT_TO_POINT)"
    override val events: Flow<TransportEvent> = _events.asSharedFlow()

    private val knownEndpointNames = ConcurrentHashMap<String, String>()

    private val strategy: Strategy = Strategy.P2P_POINT_TO_POINT

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            knownEndpointNames[endpointId] = info.endpointName
            _events.tryEmit(
                TransportEvent.PeerFound(
                    DiscoveredPeer(
                        id = endpointId,
                        displayName = info.endpointName,
                    )
                )
            )
        }

        override fun onEndpointLost(endpointId: String) {
            knownEndpointNames.remove(endpointId)
            _events.tryEmit(TransportEvent.PeerLost(endpointId))
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) {
                _events.tryEmit(
                    TransportEvent.ErrorOccurred(
                        "Ignored non-BYTES payload (type=${payload.type}) from temporary peer."
                    )
                )
                return
            }

            val bytes = payload.asBytes()
            if (bytes == null) {
                _events.tryEmit(
                    TransportEvent.ErrorOccurred("Received empty/null BYTES payload.")
                )
                return
            }

            if (bytes.size > PingPongProtocol.NEARBY_HARD_LIMIT_BYTES) {
                _events.tryEmit(
                    TransportEvent.ErrorOccurred(
                        "Rejected oversized payload (${bytes.size} bytes) exceeding 32 KB limit."
                    )
                )
                return
            }

            _events.tryEmit(
                TransportEvent.BytesReceived(
                    peerId = endpointId,
                    payloadId = payload.id,
                    bytes = bytes,
                )
            )
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val mappedStatus = when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> TransferStatus.IN_PROGRESS
                PayloadTransferUpdate.Status.SUCCESS -> TransferStatus.SUCCESS
                PayloadTransferUpdate.Status.FAILURE -> TransferStatus.FAILURE
                PayloadTransferUpdate.Status.CANCELED -> TransferStatus.CANCELED
                else -> TransferStatus.FAILURE
            }
            _events.tryEmit(
                TransportEvent.PayloadTransferProgress(
                    peerId = endpointId,
                    payloadId = update.payloadId,
                    bytesTransferred = update.bytesTransferred,
                    totalBytes = update.totalBytes,
                    status = mappedStatus,
                )
            )
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            knownEndpointNames[endpointId] = connectionInfo.endpointName
            // Never auto-accept. Emit authenticationDigits so both users must compare and decide.
            _events.tryEmit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication(
                        peerId = endpointId,
                        unverifiedDisplayName = connectionInfo.endpointName,
                        authToken = connectionInfo.authenticationDigits,
                        isIncoming = connectionInfo.isIncomingConnection,
                    )
                )
            )
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val peerName = knownEndpointNames[endpointId] ?: "Unknown"
            val code = result.status.statusCode
            when (code) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    _events.tryEmit(
                        TransportEvent.ConnectionEstablished(
                            ConnectedPeer(
                                peerId = endpointId,
                                unverifiedDisplayName = peerName,
                            )
                        )
                    )
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    knownEndpointNames.remove(endpointId)
                    _events.tryEmit(
                        TransportEvent.ConnectionRejected(
                            peerId = endpointId,
                            detail = "Connection was rejected by a device.",
                        )
                    )
                }
                else -> {
                    knownEndpointNames.remove(endpointId)
                    val label = ConnectionsStatusCodes.getStatusCodeString(code)
                    _events.tryEmit(
                        TransportEvent.ConnectionFailed(
                            peerId = endpointId,
                            detail = "Connection failed ($label / code $code).",
                        )
                    )
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            knownEndpointNames.remove(endpointId)
            _events.tryEmit(
                TransportEvent.Disconnected(
                    peerId = endpointId,
                    reason = "Peer disconnected or left range.",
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
        val options = AdvertisingOptions.Builder()
            .setStrategy(strategy)
            .build()

        return runCatching {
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
        runCatching { connectionsClient.stopAdvertising() }
    }

    override suspend fun startDiscovery(serviceId: String): Result<Unit> {
        val options = DiscoveryOptions.Builder()
            .setStrategy(strategy)
            .build()

        return runCatching {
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
        runCatching { connectionsClient.stopDiscovery() }
    }

    override suspend fun requestConnection(
        localDisplayName: String,
        peerId: String,
    ): Result<Unit> {
        return runCatching {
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
        return runCatching {
            connectionsClient
                .acceptConnection(peerId, payloadCallback)
                .awaitResult()
            Unit
        }
    }

    override suspend fun rejectConnection(peerId: String): Result<Unit> {
        return runCatching {
            connectionsClient
                .rejectConnection(peerId)
                .awaitResult()
            Unit
        }
    }

    override suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long> {
        if (bytes.size > ConnectionsClient.MAX_BYTES_DATA_SIZE) {
            return Result.failure(
                IllegalArgumentException(
                    "Payload size ${bytes.size} exceeds Nearby BYTES limit (${ConnectionsClient.MAX_BYTES_DATA_SIZE})."
                )
            )
        }
        val payload = Payload.fromBytes(bytes)
        return runCatching {
            connectionsClient.sendPayload(peerId, payload).awaitResult()
            payload.id
        }
    }

    override suspend fun disconnectFromPeer(peerId: String) {
        runCatching { connectionsClient.disconnectFromEndpoint(peerId) }
        knownEndpointNames.remove(peerId)
    }

    override fun release() {
        runCatching { connectionsClient.stopAdvertising() }
        runCatching { connectionsClient.stopDiscovery() }
        runCatching { connectionsClient.stopAllEndpoints() }
        knownEndpointNames.clear()
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { value ->
            if (continuation.isActive) {
                continuation.resume(value)
            }
        }
        addOnFailureListener { exception ->
            if (continuation.isActive) {
                continuation.resumeWith(Result.failure(exception))
            }
        }
        addOnCanceledListener {
            continuation.cancel()
        }
    }
}
