package dev.projectlink.prototype.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs a suspending transport call, wrapping ordinary [Exception]s into [Result.failure] while
 * always rethrowing [CancellationException] so structured concurrency is preserved.
 */
internal suspend fun <T> runTransportCatching(block: suspend () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (ex: Exception) {
        Result.failure(ex)
    }
}

/**
 * Runs a best-effort transport cleanup/stop call, ignoring ordinary [Exception]s while always
 * rethrowing [CancellationException].
 */
internal suspend fun runTransportUnit(block: suspend () -> Unit) {
    try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Exception) {
        // Best-effort cleanup errors must not crash lifecycle teardown.
    }
}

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
    val attemptToken: Long? = null,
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

/**
 * Adapter-level disposition of an incoming `STATUS_OK` (`onConnectionResult`) callback.
 *
 * Defaults to [UNTRACKED] (fail-closed) so callers must explicitly mark a callback as [MATCHED]
 * only when the adapter's lifecycle registry confirmed an active, uncancelled, unambiguous
 * `INITIATED` attempt.
 */
enum class EstablishmentDisposition {
    MATCHED,
    CANCELLED_OR_AMBIGUOUS,
    UNTRACKED,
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
    data class ConnectionEstablished(
        val peer: ConnectedPeer,
        val attemptToken: Long? = null,
        val disposition: EstablishmentDisposition = EstablishmentDisposition.UNTRACKED,
    ) : TransportEvent
    data class ConnectionRejected(
        val peerId: String,
        val detail: String,
        val attemptToken: Long? = null,
    ) : TransportEvent
    data class ConnectionFailed(
        val peerId: String,
        val detail: String,
        val attemptToken: Long? = null,
    ) : TransportEvent
    data class Disconnected(
        val peerId: String,
        val reason: String,
        val attemptToken: Long? = null,
    ) : TransportEvent
    data class LifecycleAmbiguous(
        val peerId: String,
        val attemptToken: Long?,
        val reason: String,
    ) : TransportEvent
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
private val NO_CONTROL_OVERFLOW: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()
private val NOT_COLLECTOR_READY: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()

interface LocalTransport {
    val transportLabel: String
    val events: Flow<TransportEvent>

    /**
     * Sticky fail-closed error signal raised if an adapter's bounded critical control buffer
     * overflows and cannot guarantee delivery of a lifecycle event. Never silently evicts older
     * critical events.
     */
    val controlOverflowError: StateFlow<String?>
        get() = NO_CONTROL_OVERFLOW

    /**
     * Explicit subscriber-readiness signal for the transport's single critical-event consumer.
     *
     * Defaults to `false` (fail-safe): concrete adapters and test transports MUST explicitly
     * declare readiness once their single retained critical-event collector is active.
     * Callback-producing operations (advertising, discovery, connecting) are gated while `false`.
     */
    val isEventCollectorReady: StateFlow<Boolean>
        get() = NOT_COLLECTOR_READY

    /**
     * Returns the adapter-observed active attempt token for [peerId] if the adapter has already
     * observed `onConnectionInitiated()` for that endpoint and has not yet observed a terminal
     * lifecycle callback (`onConnectionResult` failure/rejection or `onDisconnected`).
     *
     * Returns `null` when no initiated lifecycle has been observed for [peerId].
     */
    fun observedAttemptToken(peerId: String): Long? = null

    fun checkAvailability(): TransportAvailability

    suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit>
    suspend fun stopAdvertising()

    suspend fun startDiscovery(serviceId: String): Result<Unit>
    suspend fun stopDiscovery()

    suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit>
    suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long? = null): Result<Unit>
    suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long? = null): Result<Unit>

    suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long>
    suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long? = null)

    fun release()
}
