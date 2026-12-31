package dev.projectlink.prototype.transport

import dev.projectlink.prototype.nearby.BoundedControlEventEmitter
import dev.projectlink.prototype.nearby.EndpointLifecycleRegistry
import dev.projectlink.prototype.nearby.awaitTaskOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransportCancellationTest {

    @Test
    fun runTransportCatching_rethrowsCancellationAndWrapsOrdinaryFailure() = runTest {
        var caughtCancel: CancellationException? = null
        try {
            runTransportCatching<Unit> {
                throw CancellationException("caller cancelled")
            }
        } catch (ce: CancellationException) {
            caughtCancel = ce
        }
        assertEquals("caller cancelled", caughtCancel?.message)

        val failureResult = runTransportCatching<Unit> {
            throw IllegalStateException("radio offline")
        }
        assertTrue(failureResult.isFailure)
        assertEquals("radio offline", failureResult.exceptionOrNull()?.message)

        val successResult = runTransportCatching { 42 }
        assertEquals(42, successResult.getOrNull())
    }

    @Test
    fun runTransportUnit_rethrowsCancellationAndSwallowsOrdinaryFailure() = runTest {
        var caughtCancel = false
        try {
            runTransportUnit { throw CancellationException("cancelled") }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)

        // Ordinary exceptions are swallowed for best-effort stop/disconnect cleanup.
        runTransportUnit { throw IllegalStateException("ignore me") }
    }

    @Test
    fun awaitTaskOutcome_ignoresLateAndDuplicateCallbacksAfterCancellation() = runTest {
        var lateSuccess: ((String) -> Unit)? = null
        var lateFailure: ((Throwable) -> Unit)? = null
        var lateCanceled: (() -> Unit)? = null
        var cancelledFlag = false

        val job = launch {
            try {
                awaitTaskOutcome<String> { onSuccess, onFailure, onCanceled ->
                    lateSuccess = onSuccess
                    lateFailure = onFailure
                    lateCanceled = onCanceled
                }
            } catch (_: CancellationException) {
                cancelledFlag = true
            }
        }

        runCurrent()
        assertFalse(cancelledFlag)
        job.cancelAndJoin()
        assertTrue(cancelledFlag)

        // Late Google Task callbacks after coroutine cancellation must be harmless no-ops.
        lateSuccess?.invoke("late-value")
        lateFailure?.invoke(IllegalStateException("late-failure"))
        lateCanceled?.invoke()
    }

    @Test
    fun awaitTaskOutcome_deliversFirstOutcomeAndIgnoresDuplicates() = runTest {
        var onSuccessRef: ((String) -> Unit)? = null
        var onFailureRef: ((Throwable) -> Unit)? = null

        val deferred = async {
            awaitTaskOutcome<String> { onSuccess, onFailure, _ ->
                onSuccessRef = onSuccess
                onFailureRef = onFailure
            }
        }

        runCurrent()
        onSuccessRef?.invoke("first")
        onSuccessRef?.invoke("second")
        onFailureRef?.invoke(IllegalStateException("late-err"))
        runCurrent()

        assertEquals("first", deferred.await())
    }

    // Task 3.3I.5 Test 17, 19, 20: Events emitted before subscription are retained in FIFO order,
    // saturation never evicts older critical events and trips fail-closed overflow, and close is safe.
    @Test
    fun boundedControlEventEmitter_retainsPreSubscriptionEvents_andTripsOverflowOnConnectionInitiated() = runTest {
        val emitter = BoundedControlEventEmitter<TransportEvent>(capacity = 2)
        assertFalse(emitter.isCollectorReady.value)

        val e1 = TransportEvent.PeerFound(DiscoveredPeer("ep-1", "One"))
        val e2 = TransportEvent.PeerFound(DiscoveredPeer("ep-2", "Two"))
        val criticalAuth = TransportEvent.ConnectionInitiated(
            PendingAuthentication("ep-3", "Three", "1234", isIncoming = true, attemptToken = 1L)
        )

        // Emit BEFORE any subscriber attaches: e1 and e2 MUST be retained (never dropped).
        assertTrue(emitter.emit(e1, "PeerFound"))
        assertTrue(emitter.emit(e2, "PeerFound"))
        assertNull(emitter.overflowError.value)

        // Third emission saturates capacity=2 -> MUST return false and trip fail-closed error,
        // without evicting e1 or e2.
        assertFalse(emitter.emit(criticalAuth, "ConnectionInitiated"))
        assertNotNull(emitter.overflowError.value)
        assertTrue(emitter.overflowError.value!!.contains("ConnectionInitiated"))

        val collected = mutableListOf<TransportEvent>()
        val collectorJob = launch {
            emitter.events.collect { collected.add(it) }
        }
        runCurrent()
        assertTrue(emitter.isCollectorReady.value)
        assertEquals(listOf(e1, e2), collected)

        collectorJob.cancelAndJoin()
        assertFalse(emitter.isCollectorReady.value)
    }

    @Test
    fun boundedControlEventEmitter_tripsOverflowOnDisconnectedWithoutEvictingOlderEvents() = runTest {
        val emitter = BoundedControlEventEmitter<TransportEvent>(capacity = 2)
        val e1 = TransportEvent.ConnectionInitiated(
            PendingAuthentication("ep-1", "One", "1111", isIncoming = true, attemptToken = 1L)
        )
        val e2 = TransportEvent.ConnectionEstablished(ConnectedPeer("ep-1", "One"), attemptToken = 1L)
        val e3 = TransportEvent.Disconnected("ep-1", "Dropped", attemptToken = 1L)

        assertTrue(emitter.emit(e1, "ConnectionInitiated"))
        assertTrue(emitter.emit(e2, "ConnectionEstablished"))
        assertFalse(emitter.emit(e3, "Disconnected"))
        assertNotNull(emitter.overflowError.value)
        assertTrue(emitter.overflowError.value!!.contains("Disconnected"))

        val collected = mutableListOf<TransportEvent>()
        val collectorJob = launch {
            emitter.events.collect { collected.add(it) }
        }
        runCurrent()
        assertEquals(listOf(e1, e2), collected)
        collectorJob.cancel()
    }

    @Test
    fun boundedControlEventEmitter_closeWhileBufferedIsSafeAndDoesNotTripOverflow() = runTest {
        val emitter = BoundedControlEventEmitter<TransportEvent>(capacity = 2)
        val e1 = TransportEvent.PeerFound(DiscoveredPeer("ep-1", "One"))
        assertTrue(emitter.emit(e1, "PeerFound"))

        emitter.close()
        assertNull(emitter.overflowError.value)
        // Emitting after close is a safe no-op without falsely tripping overflow.
        assertFalse(emitter.emit(TransportEvent.PeerLost("ep-1"), "PeerLost"))
        assertNull(emitter.overflowError.value)
    }

    // Task 3.3I.6 Tests 8–10, 14–17: Atomic EndpointLifecycleRegistry cancellation barrier and token ownership.
    @Test
    fun endpointLifecycleRegistry_cancellationBarrier_retainsInitiationRacingWithDisconnect() {
        val registry = EndpointLifecycleRegistry()

        // 1. Begin pre-initiation cancellation -> arms barrier with no token yet.
        val start = registry.beginCancellation("ep-race")
        assertEquals(EndpointLifecycleRegistry.CancellationStart.Armed(null), start)

        // 2. Initiation races in BEFORE disconnectFromEndpoint() finishes -> fresh token assigned under barrier.
        val decision = registry.onInitiated("ep-race")
        assertTrue(decision is EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation)
        val token = (decision as EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation).token
        assertEquals(token, registry.observedToken("ep-race"))

        // 3. Completing cancellation MUST observe initiation and keep record awaiting terminal callback!
        val outcome = registry.completeCancellation("ep-race")
        assertEquals(EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(token), outcome)
        assertEquals(token, registry.observedToken("ep-race"))

        // 4. Terminal callback clears that exact record; a later attempt MUST get a brand-new token.
        assertEquals(token, registry.onTerminal("ep-race"))
        assertNull(registry.observedToken("ep-race"))

        val next = registry.onInitiated("ep-race")
        assertTrue(next is EndpointLifecycleRegistry.InitiationDecision.Accepted)
        val nextToken = (next as EndpointLifecycleRegistry.InitiationDecision.Accepted).token
        assertTrue(nextToken > token)
    }

    @Test
    fun endpointLifecycleRegistry_preInitiationWithoutInitiation_clearsCleanly() {
        val registry = EndpointLifecycleRegistry()
        assertEquals(EndpointLifecycleRegistry.CancellationStart.Armed(null), registry.beginCancellation("ep-clean"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.ClearedWithoutInitiation,
            registry.completeCancellation("ep-clean"),
        )
        assertNull(registry.observedToken("ep-clean"))
        assertFalse(registry.hasRecord("ep-clean"))
    }

    // Task 3.3I.7 Test 13 & 14: Terminal callback while cancellation is in flight preserves identity
    // until RPC completes, retires only after both signals, and prevents late cancel from recreating record.
    @Test
    fun endpointLifecycleRegistry_terminalWhileCancelInFlight_retiresOnlyAfterBothAndNeverRecreates() {
        val registry = EndpointLifecycleRegistry()
        val initiated = registry.onInitiated("ep-2sig") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val token = initiated.token

        assertEquals(
            EndpointLifecycleRegistry.CancellationStart.Armed(token),
            registry.beginCancellation("ep-2sig", expectedToken = token),
        )

        // Terminal callback arrives BEFORE cancellation RPC finishes -> MUST retain record!
        assertEquals(token, registry.onTerminal("ep-2sig"))
        assertTrue(registry.hasRecord("ep-2sig"))
        assertEquals(token, registry.observedToken("ep-2sig"))

        // Conflicting initiation while terminalObserved & cancel in flight -> AMBIGUOUS_BLOCKED.
        val conflict = registry.onInitiated("ep-2sig")
        assertTrue(conflict is EndpointLifecycleRegistry.InitiationDecision.Ambiguous)
        assertTrue(registry.isAmbiguous("ep-2sig"))

        // Separate clean endpoint verifying normal two-signal retirement + no recreation.
        val clean = registry.onInitiated("ep-retire") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertEquals(
            EndpointLifecycleRegistry.CancellationStart.Armed(clean.token),
            registry.beginCancellation("ep-retire", expectedToken = clean.token),
        )
        assertEquals(clean.token, registry.onTerminal("ep-retire"))
        assertTrue(registry.hasRecord("ep-retire"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.Retired(clean.token),
            registry.completeCancellation("ep-retire", expectedToken = clean.token),
        )
        assertFalse(registry.hasRecord("ep-retire"))

        // Late cancellation targeting the retired token MUST NOT recreate a lifecycle record.
        assertEquals(
            EndpointLifecycleRegistry.CancellationStart.AlreadyRetired,
            registry.beginCancellation("ep-retire", expectedToken = clean.token),
        )
        assertFalse(registry.hasRecord("ep-retire"))
    }

    @Test
    fun endpointLifecycleRegistry_duplicateAndConflictingTokens_andEndpointIndependence() {
        val registry = EndpointLifecycleRegistry()

        // Accepted -> duplicate keeps same token.
        val first = registry.onInitiated("ep-a") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val dup = registry.onInitiated("ep-a")
        assertEquals(EndpointLifecycleRegistry.InitiationDecision.Duplicate(first.token), dup)

        // Connected -> conflicting initiation marks AMBIGUOUS_BLOCKED and stays blocked even after onTerminal.
        assertEquals(EndpointLifecycleRegistry.ConnectedDecision.Matched(first.token), registry.onConnected("ep-a"))
        val conflict = registry.onInitiated("ep-a")
        assertTrue(conflict is EndpointLifecycleRegistry.InitiationDecision.Ambiguous)
        assertTrue(registry.isAmbiguous("ep-a"))
        assertEquals(first.token, registry.onTerminal("ep-a"))
        assertTrue(registry.isAmbiguous("ep-a"))

        // Different endpoint ep-b operates completely independently.
        val other = registry.onInitiated("ep-b")
        assertTrue(other is EndpointLifecycleRegistry.InitiationDecision.Accepted)
        assertFalse(registry.isAmbiguous("ep-b"))
    }
}
