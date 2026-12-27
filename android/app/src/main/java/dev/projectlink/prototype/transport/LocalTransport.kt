package dev.projectlink.prototype.transport

import kotlinx.coroutines.flow.Flow

/**
 * Discovered peer metadata shown before connection.
 * Display names are unverified hints, never cryptographic identities.
 */
data class DiscoveredPeer(
    val id: String,
    val displayName: String,
)

/**
 * Pending mutual confirmation details surfaced while a connection is initiated.
 * Both devices must explicitly compare [authToken] and approve before session start.
 */
data class PendingAuthentication(
    val peerId: String,
    val unverifiedDisplayName: String,
    val authToken: String,
    val isIncoming: Boolean,
)

/**
 * Ephemeral connected peer for the active session only (never persisted as trusted).
 */
data class ConnectedPeer(
    val peerId: String,
    val unverifiedDisplayName: String,
)

enum class TransferStatus {
    IN_PROGRESS,
    SUCCESS,
    FAILURE,
    CANCELED,
}

sealed interface TransportAvailability {
    data object Available : TransportAvailability

    data class Unavailable(
        val reason: String,
        val resolutionHint: String,
    ) : TransportAvailability
}

sealed interface TransportEvent {
    data class PeerFound(val peer: DiscoveredPeer) : TransportEvent
    data class PeerLost(val peerId: String) : TransportEvent
    data class ConnectionInitiated(val authentication: PendingAuthentication) : TransportEvent
    data class ConnectionEstablished(val peer: ConnectedPeer) : TransportEvent
    data class ConnectionRejected(val peerId: String, val detail: String) : TransportEvent
    data class ConnectionFailed(val peerId: String, val detail: String) : TransportEvent
    data class Disconnected(val peerId: String, val reason: String) : TransportEvent
    data class BytesReceived(val peerId: String, val payloadId: Long, val bytes: ByteArray) : TransportEvent
    data class PayloadTransferProgress(
        val peerId: String,
        val payloadId: Long,
        val bytesTransferred: Long,
        val totalBytes: Long,
        val status: TransferStatus,
    ) : TransportEvent
    data class ErrorOccurred(val message: String) : TransportEvent
}

/**
 * Transport abstraction decoupling UI and session state from the underlying radio SDK.
 * Future adapters (e.g., LAN/TLS sockets, LocalOnlyHotspot, WebRTC) implement this interface
 * without rewriting Compose screens or state management.
 */
interface LocalTransport {
    val transportLabel: String
    val events: Flow<TransportEvent>

    fun checkAvailability(): TransportAvailability

    suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit>
    suspend fun stopAdvertising()

    suspend fun startDiscovery(serviceId: String): Result<Unit>
    suspend fun stopDiscovery()

    suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit>
    suspend fun acceptConnection(peerId: String): Result<Unit>
    suspend fun rejectConnection(peerId: String): Result<Unit>

    suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long>
    suspend fun disconnectFromPeer(peerId: String)

    fun release()
}
