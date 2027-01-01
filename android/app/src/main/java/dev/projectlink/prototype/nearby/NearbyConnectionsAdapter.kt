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
import dev.projectlink.prototype.transport.EstablishmentDisposition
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
 * Single-consumer contract: backed by a bounded [Channel] (`receiveAsFlow()`), so events emitted
 * before the single transport collector subscribes are retained in FIFO order up to [capacity]
 * rather than dropped by a `replay = 0` `MutableSharedFlow`.
 *
 * Overflow contract: never silently evicts older critical events; exceeding [capacity] latches a
 * sticky [overflowError] so `SessionController` halts safely.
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
 * Synchronized per-endpoint lifecycle registry and atomic cancellation barrier.
 *
 * Coordinates `onConnectionInitiated`, `onConnectionResult`, `onDisconnected`, and cancellation
 * calls (`disconnectFromEndpoint` / `rejectConnection`) strictly in memory — the lock is never
 * held across Play services RPCs, channel emissions, or callbacks, preventing deadlocks.
 *
 * Platform limitation: Google Nearby Connections `ConnectionLifecycleCallback` supplies only
 * `endpointId` (no opaque per-attempt handle). This registry guarantees coherent in-adapter token
 * ownership and an atomic cancellation barrier between adapter callbacks and cancel RPCs, but
 * cannot prove that every platform-queued callback has already drained. Ambiguous or conflicting
 * lifecycles fail closed as [EndpointLifecyclePhase.AMBIGUOUS_BLOCKED] until [clear] on release.
 */
internal class EndpointLifecycleRegistry {

    enum class EndpointLifecyclePhase {
        REQUESTING,
        INITIATED,
        CONNECTED,
        CANCELLING,
        AMBIGUOUS_BLOCKED,
    }

    data class LifecycleRecord(
        val token: Long,
        val phase: EndpointLifecyclePhase,
        val activeCancellationIds: Set<Long> = emptySet(),
        val activeAcceptIds: Set<Long> = emptySet(),
        val terminalObserved: Boolean = false,
        val requestReservationId: Long = 0L,
    ) {
        val cancellationInFlight: Boolean
            get() = activeCancellationIds.isNotEmpty()

        val acceptInFlight: Boolean
            get() = activeAcceptIds.isNotEmpty()
    }

    sealed interface AcceptStart {
        data class Armed(val opId: Long, val token: Long) : AcceptStart
        data class Rejected(val reason: String) : AcceptStart
    }

    sealed interface AcceptCompletionOutcome {
        data object Completed : AcceptCompletionOutcome
        data object AlreadyCleared : AcceptCompletionOutcome
        data object IgnoredStaleOrDuplicate : AcceptCompletionOutcome
        data class TokenMismatch(val currentToken: Long) : AcceptCompletionOutcome
        data class CancellationPending(val token: Long) : AcceptCompletionOutcome
        data class Ambiguous(val token: Long) : AcceptCompletionOutcome
    }

    sealed interface RequestReservation {
        data class Reserved(val reservationId: Long) : RequestReservation
        data class Blocked(val reason: String) : RequestReservation
    }

    sealed interface InitiationDecision {
        data class Accepted(val token: Long) : InitiationDecision
        data class Duplicate(val token: Long) : InitiationDecision
        data class ObservedDuringCancellation(val token: Long) : InitiationDecision
        data class Ambiguous(val token: Long, val reason: String) : InitiationDecision
    }

    sealed interface CancellationStart {
        data class Armed(val opId: Long, val token: Long?) : CancellationStart
        data object AlreadyRetired : CancellationStart
        data class TokenMismatch(val currentToken: Long) : CancellationStart
        data class Ambiguous(val opId: Long?, val token: Long?) : CancellationStart
        data class AmbiguousDisconnectPermitted(val opId: Long, val token: Long?) : CancellationStart
    }

    sealed interface CancelCompletionOutcome {
        data object AlreadyCleared : CancelCompletionOutcome
        data object ClearedWithoutInitiation : CancelCompletionOutcome
        data class CancellationsStillInFlight(val token: Long?, val remainingOps: Int) : CancelCompletionOutcome
        data class AwaitingTerminalCallback(val token: Long) : CancelCompletionOutcome
        data class Retired(val token: Long?) : CancelCompletionOutcome
        data class TokenMismatch(val currentToken: Long) : CancelCompletionOutcome
        data class Ambiguous(val token: Long) : CancelCompletionOutcome
    }

    sealed interface ConnectedDecision {
        data class Matched(val token: Long) : ConnectedDecision
        data class CancelledOrAmbiguous(val token: Long) : ConnectedDecision
        data object Untracked : ConnectedDecision
    }

    data class TerminalDecision(
        val token: Long?,
        val taintedRequesting: Boolean = false,
    )

    private val lock = Any()
    private val records = HashMap<String, LifecycleRecord>()
    private var nextToken: Long = 1L
    private var nextCancellationOpId: Long = 1L
    private var nextAcceptOpId: Long = 1L
    private var nextRequestReservationId: Long = 1L

    fun onInitiated(endpointId: String): InitiationDecision = synchronized(lock) {
        val existing = records[endpointId]
        when {
            existing == null ||
                (existing.phase == EndpointLifecyclePhase.REQUESTING &&
                    !existing.cancellationInFlight &&
                    !existing.terminalObserved) -> {
                val token = nextToken++
                records[endpointId] = LifecycleRecord(
                    token = token,
                    phase = EndpointLifecyclePhase.INITIATED,
                )
                InitiationDecision.Accepted(token)
            }
            existing.phase == EndpointLifecyclePhase.INITIATED &&
                !existing.cancellationInFlight &&
                !existing.terminalObserved -> {
                InitiationDecision.Duplicate(existing.token)
            }
            existing.phase == EndpointLifecyclePhase.CANCELLING && !existing.terminalObserved -> {
                val token = if (existing.token > 0L) existing.token else nextToken++
                records[endpointId] = existing.copy(
                    token = token,
                    phase = EndpointLifecyclePhase.CANCELLING,
                )
                InitiationDecision.ObservedDuringCancellation(token)
            }
            else -> {
                records[endpointId] = existing.copy(
                    phase = EndpointLifecyclePhase.AMBIGUOUS_BLOCKED,
                )
                InitiationDecision.Ambiguous(
                    token = existing.token,
                    reason = "Conflicting initiation while endpoint lifecycle is ${existing.phase} (terminalObserved=${existing.terminalObserved}).",
                )
            }
        }
    }

    fun beginCancellation(
        endpointId: String,
        expectedToken: Long? = null,
        allowWhenAmbiguous: Boolean = false,
    ): CancellationStart = synchronized(lock) {
        val existing = records[endpointId]
        if (existing == null) {
            // Do not let a late cancellation targeting a known retired lifecycle recreate a record.
            if (expectedToken != null) {
                return CancellationStart.AlreadyRetired
            }
            val opId = nextCancellationOpId++
            records[endpointId] = LifecycleRecord(
                token = 0L,
                phase = EndpointLifecyclePhase.CANCELLING,
                activeCancellationIds = setOf(opId),
                terminalObserved = false,
            )
            return CancellationStart.Armed(opId = opId, token = null)
        }
        if (existing.phase == EndpointLifecyclePhase.AMBIGUOUS_BLOCKED) {
            if (allowWhenAmbiguous) {
                // Permit explicit teardown RPC without weakening ambiguity or retiring the record.
                val opId = nextCancellationOpId++
                records[endpointId] = existing.copy(
                    activeCancellationIds = existing.activeCancellationIds + opId,
                )
                return CancellationStart.AmbiguousDisconnectPermitted(
                    opId = opId,
                    token = existing.token.takeIf { it > 0L },
                )
            }
            return CancellationStart.Ambiguous(opId = null, token = existing.token.takeIf { it > 0L })
        }
        if (expectedToken != null && existing.token != expectedToken) {
            return CancellationStart.TokenMismatch(existing.token)
        }
        val opId = nextCancellationOpId++
        records[endpointId] = existing.copy(
            phase = EndpointLifecyclePhase.CANCELLING,
            activeCancellationIds = existing.activeCancellationIds + opId,
            requestReservationId = 0L,
        )
        return CancellationStart.Armed(opId = opId, token = existing.token.takeIf { it > 0L })
    }

    fun completeCancellation(
        endpointId: String,
        opId: Long,
        expectedToken: Long? = null,
    ): CancelCompletionOutcome = synchronized(lock) {
        val existing = records[endpointId] ?: return CancelCompletionOutcome.AlreadyCleared
        if (existing.phase == EndpointLifecyclePhase.AMBIGUOUS_BLOCKED) {
            // Never retire or leave AMBIGUOUS_BLOCKED; only remove the settled teardown opId so
            // repeated user disconnects cannot grow activeCancellationIds without bound.
            if (opId in existing.activeCancellationIds) {
                records[endpointId] = existing.copy(
                    activeCancellationIds = existing.activeCancellationIds - opId,
                )
            }
            return CancelCompletionOutcome.Ambiguous(existing.token)
        }
        if (expectedToken != null && existing.token != expectedToken) {
            return CancelCompletionOutcome.TokenMismatch(existing.token)
        }
        if (opId !in existing.activeCancellationIds) {
            // Duplicate or stale op completion must not disturb remaining ops or newer lifecycle.
            return if (existing.activeCancellationIds.isNotEmpty()) {
                CancelCompletionOutcome.CancellationsStillInFlight(
                    token = existing.token.takeIf { it > 0L },
                    remainingOps = existing.activeCancellationIds.size,
                )
            } else if (existing.token > 0L) {
                CancelCompletionOutcome.AwaitingTerminalCallback(existing.token)
            } else {
                CancelCompletionOutcome.AlreadyCleared
            }
        }
        val remainingIds = existing.activeCancellationIds - opId
        val updated = existing.copy(activeCancellationIds = remainingIds)
        if (remainingIds.isNotEmpty()) {
            records[endpointId] = updated
            return CancelCompletionOutcome.CancellationsStillInFlight(
                token = updated.token.takeIf { it > 0L },
                remainingOps = remainingIds.size,
            )
        }
        return when {
            updated.acceptInFlight -> {
                // Keep record until in-flight acceptance also settles so late accept completion
                // cannot race against a retired/reused endpoint ID.
                records[endpointId] = updated
                if (updated.token > 0L) {
                    CancelCompletionOutcome.AwaitingTerminalCallback(updated.token)
                } else {
                    CancelCompletionOutcome.CancellationsStillInFlight(token = null, remainingOps = updated.activeAcceptIds.size)
                }
            }
            updated.terminalObserved -> {
                records.remove(endpointId)
                CancelCompletionOutcome.Retired(updated.token.takeIf { it > 0L })
            }
            updated.token == 0L && updated.phase == EndpointLifecyclePhase.CANCELLING -> {
                records.remove(endpointId)
                CancelCompletionOutcome.ClearedWithoutInitiation
            }
            else -> {
                records[endpointId] = updated
                CancelCompletionOutcome.AwaitingTerminalCallback(updated.token)
            }
        }
    }

    fun onConnected(endpointId: String): ConnectedDecision = synchronized(lock) {
        val existing = records[endpointId] ?: return ConnectedDecision.Untracked
        return when {
            existing.phase == EndpointLifecyclePhase.INITIATED &&
                !existing.cancellationInFlight &&
                !existing.terminalObserved -> {
                records[endpointId] = existing.copy(phase = EndpointLifecyclePhase.CONNECTED)
                ConnectedDecision.Matched(existing.token)
            }
            existing.phase == EndpointLifecyclePhase.CANCELLING && existing.terminalObserved -> {
                // Delayed STATUS_OK arrived after an earlier terminal callback while cancelling:
                // invalidate the stale terminal observation so cancellation cannot retire early
                // before a fresh terminal callback arrives.
                records[endpointId] = existing.copy(terminalObserved = false)
                if (existing.token > 0L) {
                    ConnectedDecision.CancelledOrAmbiguous(existing.token)
                } else {
                    ConnectedDecision.Untracked
                }
            }
            existing.token > 0L -> ConnectedDecision.CancelledOrAmbiguous(existing.token)
            else -> ConnectedDecision.Untracked
        }
    }

    fun onTerminalWithDisposition(endpointId: String): TerminalDecision = synchronized(lock) {
        val existing = records[endpointId] ?: return TerminalDecision(token = null)
        if (existing.phase == EndpointLifecyclePhase.AMBIGUOUS_BLOCKED) {
            return TerminalDecision(token = existing.token.takeIf { it > 0L })
        }
        if (existing.phase == EndpointLifecyclePhase.REQUESTING && !existing.cancellationInFlight) {
            // An untagged terminal callback carrying no attempt identity must NOT retire an
            // uninitiated REQUESTING reservation or allow it to graduate normally later.
            // Retain the reservation and taint terminalObserved = true; a subsequent onInitiated()
            // will transition to AMBIGUOUS_BLOCKED without exposing an auth prompt.
            records[endpointId] = existing.copy(terminalObserved = true)
            return TerminalDecision(token = null, taintedRequesting = true)
        }
        if (existing.cancellationInFlight || existing.acceptInFlight) {
            // Preserve lifecycle identity until pending cancellation or accept RPCs finish too.
            records[endpointId] = existing.copy(terminalObserved = true)
            return TerminalDecision(token = existing.token.takeIf { it > 0L })
        }
        records.remove(endpointId)
        return TerminalDecision(token = existing.token.takeIf { it > 0L })
    }

    fun onTerminal(endpointId: String): Long? = onTerminalWithDisposition(endpointId).token

    /**
     * Atomically validates acceptance eligibility and registers an accept-in-progress operation ID
     * without holding [lock] across Play services RPCs.
     *
     * State transitions:
     * - `INITIATED` (no cancel, no terminal, no accept in flight, exact non-null token match)
     *   -> `INITIATED` with `activeAcceptIds += opId`.
     * - All other states / null or mismatched tokens -> [AcceptStart.Rejected].
     */
    fun beginAccept(endpointId: String, expectedToken: Long?): AcceptStart = synchronized(lock) {
        val existing = records[endpointId]
            ?: return AcceptStart.Rejected(
                "Blocked acceptConnection for endpoint $endpointId: no active initiated lifecycle."
            )
        if (existing.phase != EndpointLifecyclePhase.INITIATED ||
            existing.cancellationInFlight ||
            existing.terminalObserved ||
            existing.acceptInFlight
        ) {
            return AcceptStart.Rejected(
                "Blocked acceptConnection for endpoint $endpointId: lifecycle not eligible " +
                    "(phase=${existing.phase}, token=${existing.token}, activeCancelOps=${existing.activeCancellationIds.size}, " +
                    "activeAcceptOps=${existing.activeAcceptIds.size}, terminalObserved=${existing.terminalObserved})."
            )
        }
        if (expectedToken == null || existing.token <= 0L || existing.token != expectedToken) {
            return AcceptStart.Rejected(
                "Blocked acceptConnection for endpoint $endpointId: attempt token mismatch " +
                    "($expectedToken vs ${existing.token})."
            )
        }
        val opId = nextAcceptOpId++
        records[endpointId] = existing.copy(
            activeAcceptIds = existing.activeAcceptIds + opId,
        )
        return AcceptStart.Armed(opId = opId, token = existing.token)
    }

    /**
     * Settles an accept-in-progress operation.
     *
     * State transitions:
     * - Missing record -> [AcceptCompletionOutcome.AlreadyCleared] (never recreates).
     * - `AMBIGUOUS_BLOCKED` -> removes settled `opId` only, preserves `AMBIGUOUS_BLOCKED`.
     * - Token mismatch -> [AcceptCompletionOutcome.TokenMismatch] (never touches newer lifecycle).
     * - Unknown/duplicate `opId` -> [AcceptCompletionOutcome.IgnoredStaleOrDuplicate].
     * - `CANCELLING` or cancellation in flight -> removes `opId` only; never clears cancellation or
     *   promotes to `CONNECTED`. Retires only if no cancel ops remain AND `terminalObserved == true`.
     * - `terminalObserved` with no cancel in flight -> removes `opId`; retires record once empty.
     * - Normal `INITIATED` / `CONNECTED` -> removes `opId`; ordinary failure leaves `INITIATED` intact.
     */
    fun completeAccept(
        endpointId: String,
        opId: Long,
        expectedToken: Long?,
        @Suppress("UNUSED_PARAMETER") succeeded: Boolean,
    ): AcceptCompletionOutcome = synchronized(lock) {
        val existing = records[endpointId] ?: return AcceptCompletionOutcome.AlreadyCleared
        if (existing.phase == EndpointLifecyclePhase.AMBIGUOUS_BLOCKED) {
            if (opId in existing.activeAcceptIds) {
                records[endpointId] = existing.copy(activeAcceptIds = existing.activeAcceptIds - opId)
            }
            return AcceptCompletionOutcome.Ambiguous(existing.token)
        }
        if (expectedToken != null && existing.token != expectedToken) {
            return AcceptCompletionOutcome.TokenMismatch(existing.token)
        }
        if (opId !in existing.activeAcceptIds) {
            return AcceptCompletionOutcome.IgnoredStaleOrDuplicate
        }
        val remainingAcceptIds = existing.activeAcceptIds - opId
        val updated = existing.copy(activeAcceptIds = remainingAcceptIds)
        return when {
            updated.phase == EndpointLifecyclePhase.CANCELLING || updated.cancellationInFlight -> {
                if (remainingAcceptIds.isEmpty() && !updated.cancellationInFlight && updated.terminalObserved) {
                    records.remove(endpointId)
                } else {
                    records[endpointId] = updated
                }
                AcceptCompletionOutcome.CancellationPending(updated.token)
            }
            updated.terminalObserved -> {
                if (remainingAcceptIds.isEmpty()) {
                    records.remove(endpointId)
                } else {
                    records[endpointId] = updated
                }
                AcceptCompletionOutcome.Completed
            }
            else -> {
                records[endpointId] = updated
                AcceptCompletionOutcome.Completed
            }
        }
    }

    /**
     * Read-only mirror of [beginAccept] checking that [acceptConnection] is currently eligible.
     */
    fun checkAcceptAllowed(endpointId: String, expectedToken: Long?): Result<Unit> = synchronized(lock) {
        val existing = records[endpointId]
            ?: return Result.failure(
                IllegalStateException(
                    "Blocked acceptConnection for endpoint $endpointId: no active initiated lifecycle."
                )
            )
        if (existing.phase != EndpointLifecyclePhase.INITIATED ||
            existing.cancellationInFlight ||
            existing.terminalObserved ||
            existing.acceptInFlight
        ) {
            return Result.failure(
                IllegalStateException(
                    "Blocked acceptConnection for endpoint $endpointId: lifecycle not eligible " +
                        "(phase=${existing.phase}, token=${existing.token}, activeCancelOps=${existing.activeCancellationIds.size}, " +
                        "activeAcceptOps=${existing.activeAcceptIds.size}, terminalObserved=${existing.terminalObserved})."
                )
            )
        }
        if (expectedToken == null || existing.token <= 0L || existing.token != expectedToken) {
            return Result.failure(
                IllegalStateException(
                    "Blocked acceptConnection for endpoint $endpointId: attempt token mismatch " +
                        "($expectedToken vs ${existing.token})."
                )
            )
        }
        return Result.success(Unit)
    }

    /**
     * Atomically reserves [endpointId] before invoking `connectionsClient.requestConnection()`.
     *
     * Prevents concurrent check-then-act duplicate requests without holding [lock] across Play
     * services RPCs. Fails closed whenever any unresolved lifecycle record exists (including
     * `REQUESTING`, `INITIATED`, `CONNECTED`, `CANCELLING`, awaiting terminal callback, or
     * `AMBIGUOUS_BLOCKED`).
     *
     * Note: absence of a registry record does NOT prove a prior controller-side tombstone
     * (`PRE_INITIATION_DRAIN_UNPROVEN`) is safe to clear.
     */
    fun tryReserveRequest(endpointId: String): RequestReservation = synchronized(lock) {
        val existing = records[endpointId]
        if (existing != null) {
            return RequestReservation.Blocked(
                "Blocked requestConnection for endpoint $endpointId: unresolved lifecycle " +
                    "(phase=${existing.phase}, token=${existing.token}, activeCancelOps=${existing.activeCancellationIds.size}, " +
                    "terminalObserved=${existing.terminalObserved})."
            )
        }
        val reservationId = nextRequestReservationId++
        records[endpointId] = LifecycleRecord(
            token = 0L,
            phase = EndpointLifecyclePhase.REQUESTING,
            requestReservationId = reservationId,
        )
        return RequestReservation.Reserved(reservationId)
    }

    /**
     * Releases a request reservation ONLY if [endpointId] is still in `REQUESTING` with the exact
     * [reservationId] and has neither graduated (`onInitiated`), entered cancellation, nor seen a
     * terminal callback. Safe no-op if superseded by any newer lifecycle or cleared on release.
     */
    fun releaseRequestReservation(endpointId: String, reservationId: Long): Boolean = synchronized(lock) {
        val existing = records[endpointId] ?: return false
        if (existing.phase != EndpointLifecyclePhase.REQUESTING ||
            existing.requestReservationId != reservationId ||
            existing.cancellationInFlight ||
            existing.terminalObserved
        ) {
            return false
        }
        records.remove(endpointId)
        return true
    }

    /**
     * Fail-closed read-only check mirroring [tryReserveRequest] without creating a reservation.
     */
    fun checkRequestAllowed(endpointId: String): Result<Unit> = synchronized(lock) {
        val existing = records[endpointId] ?: return Result.success(Unit)
        return Result.failure(
            IllegalStateException(
                "Blocked requestConnection for endpoint $endpointId: unresolved lifecycle " +
                    "(phase=${existing.phase}, token=${existing.token}, activeCancelOps=${existing.activeCancellationIds.size}, " +
                    "terminalObserved=${existing.terminalObserved})."
            )
        )
    }

    fun observedToken(endpointId: String): Long? = synchronized(lock) {
        records[endpointId]?.token?.takeIf { it > 0L }
    }

    fun hasRecord(endpointId: String): Boolean = synchronized(lock) {
        records.containsKey(endpointId)
    }

    fun isAmbiguous(endpointId: String): Boolean = synchronized(lock) {
        records[endpointId]?.phase == EndpointLifecyclePhase.AMBIGUOUS_BLOCKED
    }

    fun clear() = synchronized(lock) {
        records.clear()
    }
}

internal suspend fun executeRequestConnectionWithRegistry(
    registry: EndpointLifecycleRegistry,
    peerId: String,
    invokeRequest: suspend () -> Unit,
): Result<Unit> {
    val reservation = registry.tryReserveRequest(peerId)
    val reservationId = when (reservation) {
        is EndpointLifecycleRegistry.RequestReservation.Reserved -> reservation.reservationId
        is EndpointLifecycleRegistry.RequestReservation.Blocked -> {
            return Result.failure(IllegalStateException(reservation.reason))
        }
    }
    // Note: Do NOT release on coroutine cancellation after invokeRequest() begins because
    // Google Play services Task exposes no cancellation API; keeping the reservation fails
    // closed against a second overlapping request racing the still-live platform task.
    // Ordinary RPC failure releases ONLY if this exact REQUESTING reservation was not superseded.
    val result = runTransportCatching { invokeRequest() }
    if (result.isFailure) {
        registry.releaseRequestReservation(peerId, reservationId)
    }
    return result
}

internal suspend fun executeAcceptWithRegistry(
    registry: EndpointLifecycleRegistry,
    peerId: String,
    expectedAttemptToken: Long?,
    invokeAccept: suspend () -> Unit,
): Result<Unit> {
    val start = registry.beginAccept(peerId, expectedAttemptToken)
    val (opId, token) = when (start) {
        is EndpointLifecycleRegistry.AcceptStart.Armed -> start.opId to start.token
        is EndpointLifecycleRegistry.AcceptStart.Rejected -> {
            return Result.failure(IllegalStateException(start.reason))
        }
    }
    // Coroutine cancellation rethrows before completeAccept() so cancellation is never mistaken
    // for completed platform teardown (Play services Task exposes no cancellation API).
    val result = runTransportCatching { invokeAccept() }
    registry.completeAccept(peerId, opId = opId, expectedToken = token, succeeded = result.isSuccess)
    return result
}

internal fun resolveInitiationEvents(
    registry: EndpointLifecycleRegistry,
    endpointId: String,
    displayName: String,
    authToken: String,
    isIncoming: Boolean,
): List<TransportEvent> {
    val decision = registry.onInitiated(endpointId)
    return when (decision) {
        is EndpointLifecycleRegistry.InitiationDecision.Accepted -> listOf(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(
                    peerId = endpointId,
                    unverifiedDisplayName = displayName,
                    authToken = authToken,
                    isIncoming = isIncoming,
                    attemptToken = decision.token,
                )
            )
        )
        is EndpointLifecycleRegistry.InitiationDecision.Duplicate -> listOf(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(
                    peerId = endpointId,
                    unverifiedDisplayName = displayName,
                    authToken = authToken,
                    isIncoming = isIncoming,
                    attemptToken = decision.token,
                )
            )
        )
        is EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation -> listOf(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(
                    peerId = endpointId,
                    unverifiedDisplayName = displayName,
                    authToken = authToken,
                    isIncoming = isIncoming,
                    attemptToken = decision.token,
                )
            )
        )
        is EndpointLifecycleRegistry.InitiationDecision.Ambiguous -> listOf(
            // Do NOT emit a normal ConnectionInitiated prompt for ambiguous/tainted lifecycles.
            TransportEvent.LifecycleAmbiguous(
                peerId = endpointId,
                attemptToken = decision.token.takeIf { it > 0L },
                reason = decision.reason,
            )
        )
    }
}

internal fun resolveConnectionEstablishedEvent(
    registry: EndpointLifecycleRegistry,
    endpointId: String,
    peerName: String,
): TransportEvent.ConnectionEstablished {
    return when (val decision = registry.onConnected(endpointId)) {
        is EndpointLifecycleRegistry.ConnectedDecision.Matched -> TransportEvent.ConnectionEstablished(
            peer = ConnectedPeer(peerId = endpointId, unverifiedDisplayName = peerName),
            attemptToken = decision.token,
            disposition = EstablishmentDisposition.MATCHED,
        )
        is EndpointLifecycleRegistry.ConnectedDecision.CancelledOrAmbiguous -> TransportEvent.ConnectionEstablished(
            peer = ConnectedPeer(peerId = endpointId, unverifiedDisplayName = peerName),
            attemptToken = decision.token.takeIf { it > 0L },
            disposition = EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS,
        )
        EndpointLifecycleRegistry.ConnectedDecision.Untracked -> TransportEvent.ConnectionEstablished(
            peer = ConnectedPeer(peerId = endpointId, unverifiedDisplayName = peerName),
            attemptToken = null,
            disposition = EstablishmentDisposition.UNTRACKED,
        )
    }
}

internal fun resolveTerminalEvents(
    registry: EndpointLifecycleRegistry,
    endpointId: String,
    buildTerminalEvent: (attemptToken: Long?) -> TransportEvent,
): List<TransportEvent> {
    val decision = registry.onTerminalWithDisposition(endpointId)
    return if (decision.taintedRequesting) {
        // Emit structured ambiguity immediately when an untagged terminal callback arrives while
        // REQUESTING so controller fails closed right away rather than waiting for delayed initiation.
        listOf(
            TransportEvent.LifecycleAmbiguous(
                peerId = endpointId,
                attemptToken = null,
                reason = "Untagged terminal callback arrived while outgoing request (REQUESTING) had no initiated attempt token.",
            ),
            buildTerminalEvent(null),
        )
    } else {
        listOf(buildTerminalEvent(decision.token))
    }
}

internal suspend fun executeRejectWithRegistry(
    registry: EndpointLifecycleRegistry,
    peerId: String,
    expectedAttemptToken: Long?,
    invokeReject: suspend () -> Unit,
): Result<Unit> {
    val start = registry.beginCancellation(peerId, expectedToken = expectedAttemptToken)
    val (opId, trackedToken) = when (start) {
        is EndpointLifecycleRegistry.CancellationStart.Armed -> start.opId to (expectedAttemptToken ?: start.token)
        EndpointLifecycleRegistry.CancellationStart.AlreadyRetired -> return Result.success(Unit)
        is EndpointLifecycleRegistry.CancellationStart.TokenMismatch -> return Result.failure(
            IllegalStateException(
                "Lifecycle token mismatch for rejectConnection ($expectedAttemptToken vs ${start.currentToken}); refusing to cancel newer attempt."
            )
        )
        is EndpointLifecycleRegistry.CancellationStart.Ambiguous,
        is EndpointLifecycleRegistry.CancellationStart.AmbiguousDisconnectPermitted,
        -> return Result.failure(
            IllegalStateException("Endpoint lifecycle is ambiguous; refusing rejectConnection.")
        )
    }
    val result = runTransportCatching { invokeReject() }
    if (result.isSuccess) {
        registry.completeCancellation(peerId, opId = opId, expectedToken = trackedToken)
    }
    return result
}

internal suspend fun executeDisconnectWithRegistry(
    registry: EndpointLifecycleRegistry,
    peerId: String,
    expectedAttemptToken: Long?,
    invokeDisconnect: suspend () -> Unit,
    onFinished: () -> Unit = {},
) {
    val start = registry.beginCancellation(
        peerId,
        expectedToken = expectedAttemptToken,
        allowWhenAmbiguous = true,
    )
    val (opId, trackedToken) = when (start) {
        is EndpointLifecycleRegistry.CancellationStart.Armed -> start.opId to (expectedAttemptToken ?: start.token)
        is EndpointLifecycleRegistry.CancellationStart.AmbiguousDisconnectPermitted -> start.opId to null
        EndpointLifecycleRegistry.CancellationStart.AlreadyRetired -> {
            onFinished()
            return
        }
        is EndpointLifecycleRegistry.CancellationStart.TokenMismatch -> throw IllegalStateException(
            "Lifecycle token mismatch for disconnectFromPeer ($expectedAttemptToken vs ${start.currentToken}); refusing to disconnect newer attempt."
        )
        is EndpointLifecycleRegistry.CancellationStart.Ambiguous -> throw IllegalStateException(
            "Endpoint lifecycle is ambiguous; refusing disconnectFromPeer."
        )
    }
    var succeeded = false
    try {
        invokeDisconnect()
        succeeded = true
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } finally {
        if (succeeded) {
            registry.completeCancellation(peerId, opId = opId, expectedToken = trackedToken)
        }
        onFinished()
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
 *   caller-supplied attempt handle). [EndpointLifecycleRegistry] coordinates adapter-observed
 *   tokens and an atomic cancellation barrier, but cannot guarantee wire-level per-callback
 *   provenance or prove every platform-queued callback has drained.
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
    private val lifecycleRegistry = EndpointLifecycleRegistry()

    private val strategy: Strategy = Strategy.P2P_POINT_TO_POINT

    override fun observedAttemptToken(peerId: String): Long? = lifecycleRegistry.observedToken(peerId)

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
            // Never auto-accept. Emit structured ambiguity (if any) before ConnectionInitiated
            // so SessionController marks AMBIGUOUS_BLOCKED before handling the initiation event.
            val events = resolveInitiationEvents(
                registry = lifecycleRegistry,
                endpointId = endpointId,
                displayName = connectionInfo.endpointName,
                authToken = connectionInfo.authenticationDigits,
                isIncoming = connectionInfo.isIncomingConnection,
            )
            events.forEach { event ->
                val label = when (event) {
                    is TransportEvent.LifecycleAmbiguous -> "LifecycleAmbiguous"
                    is TransportEvent.ConnectionInitiated -> "ConnectionInitiated"
                    else -> "LifecycleEvent"
                }
                controlEmitter.emit(event, label = label)
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            if (released.get()) return
            val peerName = knownEndpointNames[endpointId] ?: "Unknown"
            val code = result.status.statusCode
            when (code) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    val event = resolveConnectionEstablishedEvent(
                        registry = lifecycleRegistry,
                        endpointId = endpointId,
                        peerName = peerName,
                    )
                    controlEmitter.emit(event, label = "ConnectionEstablished")
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    knownEndpointNames.remove(endpointId)
                    resolveTerminalEvents(lifecycleRegistry, endpointId) { token ->
                        TransportEvent.ConnectionRejected(
                            peerId = endpointId,
                            detail = "Connection was rejected by a device.",
                            attemptToken = token,
                        )
                    }.forEach { event ->
                        val label = if (event is TransportEvent.LifecycleAmbiguous) "LifecycleAmbiguous" else "ConnectionRejected"
                        controlEmitter.emit(event, label = label)
                    }
                }
                else -> {
                    knownEndpointNames.remove(endpointId)
                    val codeLabel = ConnectionsStatusCodes.getStatusCodeString(code)
                    resolveTerminalEvents(lifecycleRegistry, endpointId) { token ->
                        TransportEvent.ConnectionFailed(
                            peerId = endpointId,
                            detail = "Connection failed ($codeLabel / code $code).",
                            attemptToken = token,
                        )
                    }.forEach { event ->
                        val label = if (event is TransportEvent.LifecycleAmbiguous) "LifecycleAmbiguous" else "ConnectionFailed"
                        controlEmitter.emit(event, label = label)
                    }
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (released.get()) return
            knownEndpointNames.remove(endpointId)
            resolveTerminalEvents(lifecycleRegistry, endpointId) { token ->
                TransportEvent.Disconnected(
                    peerId = endpointId,
                    reason = "Peer disconnected or left range.",
                    attemptToken = token,
                )
            }.forEach { event ->
                val label = if (event is TransportEvent.LifecycleAmbiguous) "LifecycleAmbiguous" else "Disconnected"
                controlEmitter.emit(event, label = label)
            }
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
        return executeRequestConnectionWithRegistry(
            registry = lifecycleRegistry,
            peerId = peerId,
            invokeRequest = {
                connectionsClient
                    .requestConnection(
                        localDisplayName,
                        peerId,
                        connectionLifecycleCallback,
                    )
                    .awaitResult()
            },
        )
    }

    override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?): Result<Unit> {
        if (released.get()) return releasedFailure()
        return executeAcceptWithRegistry(
            registry = lifecycleRegistry,
            peerId = peerId,
            expectedAttemptToken = expectedAttemptToken,
            invokeAccept = {
                connectionsClient
                    .acceptConnection(peerId, payloadCallback)
                    .awaitResult()
            },
        )
    }

    override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?): Result<Unit> {
        if (released.get()) return releasedFailure()
        return executeRejectWithRegistry(
            registry = lifecycleRegistry,
            peerId = peerId,
            expectedAttemptToken = expectedAttemptToken,
            invokeReject = {
                connectionsClient
                    .rejectConnection(peerId)
                    .awaitResult()
            },
        )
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

    override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) {
        if (released.get()) return
        executeDisconnectWithRegistry(
            registry = lifecycleRegistry,
            peerId = peerId,
            expectedAttemptToken = expectedAttemptToken,
            invokeDisconnect = {
                connectionsClient.disconnectFromEndpoint(peerId)
            },
            onFinished = {
                knownEndpointNames.remove(peerId)
            },
        )
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        controlEmitter.close()
        runCatching { connectionsClient.stopAdvertising() }
        runCatching { connectionsClient.stopDiscovery() }
        runCatching { connectionsClient.stopAllEndpoints() }
        knownEndpointNames.clear()
        lifecycleRegistry.clear()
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
