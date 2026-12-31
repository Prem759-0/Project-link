package dev.projectlink.prototype.transport

import dev.projectlink.prototype.nearby.BoundedControlEventEmitter
import dev.projectlink.prototype.nearby.EndpointLifecycleRegistry
import dev.projectlink.prototype.nearby.awaitTaskOutcome
import dev.projectlink.prototype.nearby.executeDisconnectWithRegistry
import dev.projectlink.prototype.nearby.executeRejectWithRegistry
import dev.projectlink.prototype.nearby.executeRequestConnectionWithRegistry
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
        assertTrue(start is EndpointLifecycleRegistry.CancellationStart.Armed)
        val armed = start as EndpointLifecycleRegistry.CancellationStart.Armed
        assertNull(armed.token)

        // 2. Initiation races in BEFORE disconnectFromEndpoint() finishes -> fresh token assigned under barrier.
        val decision = registry.onInitiated("ep-race")
        assertTrue(decision is EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation)
        val token = (decision as EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation).token
        assertEquals(token, registry.observedToken("ep-race"))

        // 3. Completing cancellation MUST observe initiation and keep record awaiting terminal callback!
        val outcome = registry.completeCancellation("ep-race", opId = armed.opId)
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
        val start = registry.beginCancellation("ep-clean") as EndpointLifecycleRegistry.CancellationStart.Armed
        assertNull(start.token)
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.ClearedWithoutInitiation,
            registry.completeCancellation("ep-clean", opId = start.opId),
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

        val start2sig = registry.beginCancellation("ep-2sig", expectedToken = token) as EndpointLifecycleRegistry.CancellationStart.Armed
        assertEquals(token, start2sig.token)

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
        val startClean = registry.beginCancellation("ep-retire", expectedToken = clean.token) as EndpointLifecycleRegistry.CancellationStart.Armed
        assertEquals(clean.token, startClean.token)
        assertEquals(clean.token, registry.onTerminal("ep-retire"))
        assertTrue(registry.hasRecord("ep-retire"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.Retired(clean.token),
            registry.completeCancellation("ep-retire", opId = startClean.opId, expectedToken = clean.token),
        )
        assertFalse(registry.hasRecord("ep-retire"))

        // Late cancellation targeting the retired token MUST NOT recreate a lifecycle record.
        assertEquals(
            EndpointLifecycleRegistry.CancellationStart.AlreadyRetired,
            registry.beginCancellation("ep-retire", expectedToken = clean.token),
        )
        assertFalse(registry.hasRecord("ep-retire"))
    }

    // Task 3.3I.8 Test 12: Overlapping disconnect + reject operations with a terminal callback in between
    // retire the registry record ONLY after BOTH operations complete (both completion orders tested).
    @Test
    fun endpointLifecycleRegistry_overlappingCancellations_retireOnlyAfterBothOpsAndTerminal() {
        // Order A: disconnect finishes -> terminal arrives -> reject finishes.
        val regA = EndpointLifecycleRegistry()
        val dcStartA = regA.beginCancellation("ep-ov") as EndpointLifecycleRegistry.CancellationStart.Armed
        val lateA = regA.onInitiated("ep-ov") as EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation
        val rejStartA = regA.beginCancellation("ep-ov", expectedToken = lateA.token) as EndpointLifecycleRegistry.CancellationStart.Armed

        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.CancellationsStillInFlight(lateA.token, 1),
            regA.completeCancellation("ep-ov", opId = dcStartA.opId),
        )
        assertEquals(lateA.token, regA.onTerminal("ep-ov"))
        assertTrue(regA.hasRecord("ep-ov"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.Retired(lateA.token),
            regA.completeCancellation("ep-ov", opId = rejStartA.opId, expectedToken = lateA.token),
        )
        assertFalse(regA.hasRecord("ep-ov"))

        // Order B: reject finishes -> terminal arrives -> disconnect finishes.
        val regB = EndpointLifecycleRegistry()
        val dcStartB = regB.beginCancellation("ep-ov") as EndpointLifecycleRegistry.CancellationStart.Armed
        val lateB = regB.onInitiated("ep-ov") as EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation
        val rejStartB = regB.beginCancellation("ep-ov", expectedToken = lateB.token) as EndpointLifecycleRegistry.CancellationStart.Armed

        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.CancellationsStillInFlight(lateB.token, 1),
            regB.completeCancellation("ep-ov", opId = rejStartB.opId, expectedToken = lateB.token),
        )
        assertEquals(lateB.token, regB.onTerminal("ep-ov"))
        assertTrue(regB.hasRecord("ep-ov"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.Retired(lateB.token),
            regB.completeCancellation("ep-ov", opId = dcStartB.opId),
        )
        assertFalse(regB.hasRecord("ep-ov"))
    }

    // Task 3.3I.8 Test 13: Stale cancellation targeting a retired lifecycle through the REAL adapter
    // cancellation helpers does NOT recreate a registry record and does NOT invoke Play services.
    @Test
    fun adapterCancellationHelpers_staleOrMismatchedToken_neverRecreatesOrHarmsNewAttempt() = runTest {
        val registry = EndpointLifecycleRegistry()
        val first = registry.onInitiated("ep-path") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertEquals(first.token, registry.onTerminal("ep-path"))
        assertFalse(registry.hasRecord("ep-path"))

        var rejectInvocations = 0
        var disconnectInvocations = 0

        val rejectResult = executeRejectWithRegistry(
            registry = registry,
            peerId = "ep-path",
            expectedAttemptToken = first.token,
            invokeReject = { rejectInvocations++ },
        )
        assertTrue(rejectResult.isSuccess)
        assertEquals(0, rejectInvocations)
        assertFalse(registry.hasRecord("ep-path"))

        executeDisconnectWithRegistry(
            registry = registry,
            peerId = "ep-path",
            expectedAttemptToken = first.token,
            invokeDisconnect = { disconnectInvocations++ },
        )
        assertEquals(0, disconnectInvocations)
        assertFalse(registry.hasRecord("ep-path"))

        // Start a brand-new lifecycle (token 2): stale cancel with token 1 MUST fail without touching token 2.
        val second = registry.onInitiated("ep-path") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertTrue(second.token > first.token)

        val mismatchReject = executeRejectWithRegistry(
            registry = registry,
            peerId = "ep-path",
            expectedAttemptToken = first.token,
            invokeReject = { rejectInvocations++ },
        )
        assertTrue(mismatchReject.isFailure)
        assertEquals(0, rejectInvocations)
        assertEquals(second.token, registry.observedToken("ep-path"))

        var mismatchThrew = false
        try {
            executeDisconnectWithRegistry(
                registry = registry,
                peerId = "ep-path",
                expectedAttemptToken = first.token,
                invokeDisconnect = { disconnectInvocations++ },
            )
        } catch (_: IllegalStateException) {
            mismatchThrew = true
        }
        assertTrue(mismatchThrew)
        assertEquals(0, disconnectInvocations)
        assertEquals(second.token, registry.observedToken("ep-path"))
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

    // Task 3.3I.9: Strict token matching rejects non-null expectedToken against token 0L,
    // while null expectedToken continues to work for legitimate pre-initiation cancellation.
    @Test
    fun endpointLifecycleRegistry_strictTokenMatching_rejectsNonNullAgainstZeroToken() = runTest {
        val registry = EndpointLifecycleRegistry()

        // Arm pre-initiation cancellation -> record exists with token = 0L.
        val preInit = registry.beginCancellation("ep-zero") as EndpointLifecycleRegistry.CancellationStart.Armed
        assertNull(preInit.token)

        // Non-null expectedToken MUST NOT match token 0L in beginCancellation or completeCancellation.
        assertEquals(
            EndpointLifecycleRegistry.CancellationStart.TokenMismatch(0L),
            registry.beginCancellation("ep-zero", expectedToken = 1L),
        )
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.TokenMismatch(0L),
            registry.completeCancellation("ep-zero", opId = preInit.opId, expectedToken = 1L),
        )

        var rejectInvocations = 0
        var disconnectInvocations = 0
        val rejectMismatch = executeRejectWithRegistry(
            registry = registry,
            peerId = "ep-zero",
            expectedAttemptToken = 1L,
            invokeReject = { rejectInvocations++ },
        )
        assertTrue(rejectMismatch.isFailure)
        assertEquals(0, rejectInvocations)

        var disconnectThrew = false
        try {
            executeDisconnectWithRegistry(
                registry = registry,
                peerId = "ep-zero",
                expectedAttemptToken = 1L,
                invokeDisconnect = { disconnectInvocations++ },
            )
        } catch (_: IllegalStateException) {
            disconnectThrew = true
        }
        assertTrue(disconnectThrew)
        assertEquals(0, disconnectInvocations)

        // Legitimate null expectedToken still completes and clears pre-initiation record.
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.ClearedWithoutInitiation,
            registry.completeCancellation("ep-zero", opId = preInit.opId, expectedToken = null),
        )
        assertFalse(registry.hasRecord("ep-zero"))
    }

    // Task 3.3I.9: Duplicate opId completion and stale opId completion after a new lifecycle starts
    // must not disturb remaining in-flight ops or the newer lifecycle.
    @Test
    fun endpointLifecycleRegistry_duplicateAndStaleOpCompletion_neverDisturbsActiveOrNewerLifecycle() {
        val registry = EndpointLifecycleRegistry()

        // Two overlapping cancellations during an initiated lifecycle.
        val dcStart = registry.beginCancellation("ep-dup") as EndpointLifecycleRegistry.CancellationStart.Armed
        val initiated = registry.onInitiated("ep-dup") as EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation
        val rejStart = registry.beginCancellation("ep-dup", expectedToken = initiated.token) as EndpointLifecycleRegistry.CancellationStart.Armed

        // Complete disconnect once, then duplicate it -> reject op MUST remain in flight.
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.CancellationsStillInFlight(initiated.token, 1),
            registry.completeCancellation("ep-dup", opId = dcStart.opId),
        )
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.CancellationsStillInFlight(initiated.token, 1),
            registry.completeCancellation("ep-dup", opId = dcStart.opId),
        )
        assertTrue(registry.hasRecord("ep-dup"))

        // Complete reject, then terminal -> retired.
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(initiated.token),
            registry.completeCancellation("ep-dup", opId = rejStart.opId, expectedToken = initiated.token),
        )
        assertEquals(initiated.token, registry.onTerminal("ep-dup"))
        assertFalse(registry.hasRecord("ep-dup"))

        // Brand-new lifecycle begins; stale completion for old opId (even with null expectedToken)
        // must NOT disturb the newer lifecycle record.
        val fresh = registry.onInitiated("ep-dup") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertTrue(fresh.token > initiated.token)
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(fresh.token),
            registry.completeCancellation("ep-dup", opId = dcStart.opId, expectedToken = null),
        )
        assertEquals(fresh.token, registry.observedToken("ep-dup"))
    }

    // Task 3.3I.9 Test F: Adapter requestConnection reuse barrier blocks active cancellation,
    // terminal-awaiting state, and AMBIGUOUS_BLOCKED; permits after full retirement; keeps endpoints independent.
    @Test
    fun adapterRequestConnectionBarrier_blocksUnresolvedLifecyclesAndIsolatesEndpoints() = runTest {
        val registry = EndpointLifecycleRegistry()
        var invokeCount = 0

        // 1. Active cancellation (pre-initiation) blocks requestConnection.
        val preInit = registry.beginCancellation("ep-blk") as EndpointLifecycleRegistry.CancellationStart.Armed
        val blockedCancelling = executeRequestConnectionWithRegistry(registry, "ep-blk") { invokeCount++ }
        assertTrue(blockedCancelling.isFailure)
        assertEquals(0, invokeCount)

        // Independent endpoint is allowed immediately.
        val allowedOther = executeRequestConnectionWithRegistry(registry, "ep-indep") { invokeCount++ }
        assertTrue(allowedOther.isSuccess)
        assertEquals(1, invokeCount)

        // 2. Late initiation + cancel RPC finished -> still awaiting terminal callback -> blocked.
        val late = registry.onInitiated("ep-blk") as EndpointLifecycleRegistry.InitiationDecision.ObservedDuringCancellation
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(late.token),
            registry.completeCancellation("ep-blk", opId = preInit.opId),
        )
        val blockedAwaitingTerminal = executeRequestConnectionWithRegistry(registry, "ep-blk") { invokeCount++ }
        assertTrue(blockedAwaitingTerminal.isFailure)
        assertEquals(1, invokeCount)

        // 3. After full retirement -> requestConnection is permitted.
        assertEquals(late.token, registry.onTerminal("ep-blk"))
        assertFalse(registry.hasRecord("ep-blk"))
        val allowedAfterRetire = executeRequestConnectionWithRegistry(registry, "ep-blk") { invokeCount++ }
        assertTrue(allowedAfterRetire.isSuccess)
        assertEquals(2, invokeCount)

        // 4. Active connected lifecycle blocks reuse; AMBIGUOUS_BLOCKED stays blocked even after onTerminal.
        val active = registry.onInitiated("ep-amb") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertEquals(EndpointLifecycleRegistry.ConnectedDecision.Matched(active.token), registry.onConnected("ep-amb"))
        val blockedConnected = executeRequestConnectionWithRegistry(registry, "ep-amb") { invokeCount++ }
        assertTrue(blockedConnected.isFailure)
        assertEquals(2, invokeCount)

        val conflict = registry.onInitiated("ep-amb")
        assertTrue(conflict is EndpointLifecycleRegistry.InitiationDecision.Ambiguous)
        assertEquals(active.token, registry.onTerminal("ep-amb"))
        val blockedAmbiguous = executeRequestConnectionWithRegistry(registry, "ep-amb") { invokeCount++ }
        assertTrue(blockedAmbiguous.isFailure)
        assertEquals(2, invokeCount)

        // Independent endpoint still succeeds.
        val allowedIndep2 = executeRequestConnectionWithRegistry(registry, "ep-indep-2") { invokeCount++ }
        assertTrue(allowedIndep2.isSuccess)
        assertEquals(3, invokeCount)
    }
}
