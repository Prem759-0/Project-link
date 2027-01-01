package dev.projectlink.prototype.transport

import dev.projectlink.prototype.nearby.BoundedControlEventEmitter
import dev.projectlink.prototype.nearby.EndpointLifecycleRegistry
import dev.projectlink.prototype.nearby.awaitTaskOutcome
import dev.projectlink.prototype.nearby.executeAcceptWithRegistry
import dev.projectlink.prototype.nearby.executeDisconnectWithRegistry
import dev.projectlink.prototype.nearby.executeRejectWithRegistry
import dev.projectlink.prototype.nearby.executeRequestConnectionWithRegistry
import dev.projectlink.prototype.nearby.resolveConnectionEstablishedEvent
import dev.projectlink.prototype.nearby.resolveInitiationEvents
import dev.projectlink.prototype.nearby.resolveTerminalEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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

    // Task 3.3I.10 Tests 1 & 2: Concurrent requestConnection calls for the same endpoint cannot
    // both pass the registry check; different endpoints remain independent.
    @Test
    fun executeRequestConnection_concurrentSameEndpointBlocked_differentEndpointsIndependent() = runTest {
        val registry = EndpointLifecycleRegistry()
        val firstGate = CompletableDeferred<Unit>()
        var samePeerInvocations = 0
        var otherPeerInvocations = 0

        val firstJob = async {
            executeRequestConnectionWithRegistry(registry, "ep-conc") {
                samePeerInvocations++
                firstGate.await()
            }
        }
        runCurrent()
        assertEquals(1, samePeerInvocations)
        assertTrue(registry.hasRecord("ep-conc"))

        // Second concurrent request for the SAME endpoint must be rejected without invoking RPC.
        val secondResult = executeRequestConnectionWithRegistry(registry, "ep-conc") {
            samePeerInvocations++
        }
        assertTrue(secondResult.isFailure)
        assertEquals(1, samePeerInvocations)

        // Concurrent request for a DIFFERENT endpoint succeeds independently.
        val otherResult = executeRequestConnectionWithRegistry(registry, "ep-other") {
            otherPeerInvocations++
        }
        assertTrue(otherResult.isSuccess)
        assertEquals(1, otherPeerInvocations)

        // Completing the first RPC retains REQUESTING until onInitiated/onTerminal/cancel arrives.
        firstGate.complete(Unit)
        assertTrue(firstJob.await().isSuccess)
        assertTrue(registry.hasRecord("ep-conc"))
        val thirdWhileAwaitingInitiation = executeRequestConnectionWithRegistry(registry, "ep-conc") {
            samePeerInvocations++
        }
        assertTrue(thirdWhileAwaitingInitiation.isFailure)
        assertEquals(1, samePeerInvocations)

        // Once onInitiated arrives, it graduates cleanly to INITIATED with a fresh token.
        val initiated = registry.onInitiated("ep-conc")
        assertTrue(initiated is EndpointLifecycleRegistry.InitiationDecision.Accepted)
        val token = (initiated as EndpointLifecycleRegistry.InitiationDecision.Accepted).token
        assertEquals(token, registry.observedToken("ep-conc"))
    }

    // Task 3.3I.10 Tests 3, 10 & 11: Request failure releases only the matching un-superseded
    // REQUESTING reservation; never releases graduated, cancelled, cleared, or newer reservations.
    @Test
    fun requestReservation_failureReleasesOnlyMatchingUnsupersededReservation() = runTest {
        val registry = EndpointLifecycleRegistry()
        var attempts = 0

        // Ordinary failure releases reservation so a later request can proceed.
        val failResult = executeRequestConnectionWithRegistry(registry, "ep-fail-req") {
            attempts++
            throw IllegalStateException("transient error")
        }
        assertTrue(failResult.isFailure)
        assertEquals(1, attempts)
        assertFalse(registry.hasRecord("ep-fail-req"))

        val retryResult = executeRequestConnectionWithRegistry(registry, "ep-fail-req") {
            attempts++
        }
        assertTrue(retryResult.isSuccess)
        assertEquals(2, attempts)
        assertTrue(registry.hasRecord("ep-fail-req"))

        // If onInitiated fires BEFORE request RPC fails, failure MUST NOT release the INITIATED record.
        val gate = CompletableDeferred<Unit>()
        val job = async {
            executeRequestConnectionWithRegistry(registry, "ep-race-fail") {
                gate.await()
                throw IllegalStateException("late failure after initiation")
            }
        }
        runCurrent()
        val initiated = registry.onInitiated("ep-race-fail") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        gate.complete(Unit)
        assertTrue(job.await().isFailure)
        assertEquals(initiated.token, registry.observedToken("ep-race-fail"))

        // Stale reservation ID cannot release a newer reservation or after clear().
        val r1 = registry.tryReserveRequest("ep-stale-res") as EndpointLifecycleRegistry.RequestReservation.Reserved
        assertTrue(registry.releaseRequestReservation("ep-stale-res", r1.reservationId))
        val r2 = registry.tryReserveRequest("ep-stale-res") as EndpointLifecycleRegistry.RequestReservation.Reserved
        assertFalse(registry.releaseRequestReservation("ep-stale-res", r1.reservationId))
        assertTrue(registry.hasRecord("ep-stale-res"))

        registry.clear()
        assertFalse(registry.releaseRequestReservation("ep-stale-res", r2.reservationId))
        assertFalse(registry.hasRecord("ep-stale-res"))
    }

    // Task 3.3I.10 Test 4: Cancellation during request initiation propagates cleanly and keeps the
    // reservation fail-closed (because Google Play services Task cannot be cancelled).
    @Test
    fun executeRequestConnection_cancellationPropagatesAndRetainsFailClosedReservation() = runTest {
        val registry = EndpointLifecycleRegistry()
        val gate = CompletableDeferred<Unit>()
        var caughtCancel = false

        val job = launch {
            try {
                executeRequestConnectionWithRegistry(registry, "ep-cancel-req") {
                    gate.await()
                }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        runCurrent()
        assertTrue(registry.hasRecord("ep-cancel-req"))

        job.cancelAndJoin()
        assertTrue(caughtCancel)
        // Reservation remains fail-closed until onInitiated, cancel barrier, or terminal callback.
        assertTrue(registry.hasRecord("ep-cancel-req"))
        var secondCalls = 0
        assertTrue(executeRequestConnectionWithRegistry(registry, "ep-cancel-req") { secondCalls++ }.isFailure)
        assertEquals(0, secondCalls)

        // Pre-initiation cancel barrier still transitions REQUESTING -> CANCELLING cleanly.
        val cancelStart = registry.beginCancellation("ep-cancel-req")
        assertTrue(cancelStart is EndpointLifecycleRegistry.CancellationStart.Armed)
        val armed = cancelStart as EndpointLifecycleRegistry.CancellationStart.Armed
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.ClearedWithoutInitiation,
            registry.completeCancellation("ep-cancel-req", opId = armed.opId),
        )
        assertFalse(registry.hasRecord("ep-cancel-req"))
    }

    // Task 3.3I.10 Tests 5 & 6: Failed reject and disconnect RPCs retain cancellation op in flight
    // and never retire even after onTerminal arrives.
    @Test
    fun failedRejectAndDisconnectRpcs_retainQuarantineEvenAfterTerminalCallback() = runTest {
        val registry = EndpointLifecycleRegistry()

        // Failed reject RPC.
        val rejInit = registry.onInitiated("ep-rej-fail") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val rejResult = executeRejectWithRegistry(
            registry = registry,
            peerId = "ep-rej-fail",
            expectedAttemptToken = rejInit.token,
            invokeReject = { throw IllegalStateException("reject RPC failed") },
        )
        assertTrue(rejResult.isFailure)
        assertEquals(rejInit.token, registry.onTerminal("ep-rej-fail"))
        assertTrue(registry.hasRecord("ep-rej-fail"))
        assertTrue(registry.checkRequestAllowed("ep-rej-fail").isFailure)

        // Failed disconnect RPC.
        val dcInit = registry.onInitiated("ep-dc-fail") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        var dcThrew = false
        try {
            executeDisconnectWithRegistry(
                registry = registry,
                peerId = "ep-dc-fail",
                expectedAttemptToken = dcInit.token,
                invokeDisconnect = { throw IllegalStateException("disconnect RPC failed") },
            )
        } catch (_: IllegalStateException) {
            dcThrew = true
        }
        assertTrue(dcThrew)
        assertEquals(dcInit.token, registry.onTerminal("ep-dc-fail"))
        assertTrue(registry.hasRecord("ep-dc-fail"))
        assertTrue(registry.checkRequestAllowed("ep-dc-fail").isFailure)
    }

    // Task 3.3I.10 Tests 8 & 9: Terminal callback before delayed ConnectionEstablished invalidates
    // terminalObserved so completing the in-flight cancel RPC cannot retire early; delayed
    // ConnectionEstablished before terminal callback also waits for both signals.
    @Test
    fun terminalVsDelayedConnectedDuringCancellation_neverRetiresBeforeFreshTerminal() {
        // Order 8: onTerminal -> delayed onConnected -> cancel RPC completes -> STILL retained until fresh onTerminal!
        val regA = EndpointLifecycleRegistry()
        val initA = regA.onInitiated("ep-t-then-c") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val cancelA = regA.beginCancellation("ep-t-then-c", expectedToken = initA.token) as EndpointLifecycleRegistry.CancellationStart.Armed

        assertEquals(initA.token, regA.onTerminal("ep-t-then-c"))
        assertTrue(regA.hasRecord("ep-t-then-c"))

        // Delayed STATUS_OK arrives after terminal while cancel is still in flight -> invalidates terminalObserved!
        assertEquals(
            EndpointLifecycleRegistry.ConnectedDecision.CancelledOrAmbiguous(initA.token),
            regA.onConnected("ep-t-then-c"),
        )
        // Cancel RPC completes -> MUST NOT retire on the stale pre-established terminal!
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(initA.token),
            regA.completeCancellation("ep-t-then-c", opId = cancelA.opId, expectedToken = initA.token),
        )
        assertTrue(regA.hasRecord("ep-t-then-c"))
        assertTrue(regA.checkRequestAllowed("ep-t-then-c").isFailure)

        // Fresh terminal callback retires cleanly.
        assertEquals(initA.token, regA.onTerminal("ep-t-then-c"))
        assertFalse(regA.hasRecord("ep-t-then-c"))

        // Order 9: delayed onConnected -> cancel RPC completes -> STILL retained until terminal callback.
        val regB = EndpointLifecycleRegistry()
        val initB = regB.onInitiated("ep-c-then-t") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val cancelB = regB.beginCancellation("ep-c-then-t", expectedToken = initB.token) as EndpointLifecycleRegistry.CancellationStart.Armed

        assertEquals(
            EndpointLifecycleRegistry.ConnectedDecision.CancelledOrAmbiguous(initB.token),
            regB.onConnected("ep-c-then-t"),
        )
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(initB.token),
            regB.completeCancellation("ep-c-then-t", opId = cancelB.opId, expectedToken = initB.token),
        )
        assertTrue(regB.hasRecord("ep-c-then-t"))
        assertEquals(initB.token, regB.onTerminal("ep-c-then-t"))
        assertFalse(regB.hasRecord("ep-c-then-t"))
    }

    // Task 3.3I.11 Finding A: acceptConnection barrier requires strictly matching active INITIATED
    // token and blocks null, mismatched, requesting, connected, cancelling, and ambiguous states.
    @Test
    fun executeAcceptWithRegistry_enforcesExactInitiatedTokenAndBlocksIneligibleStates() = runTest {
        val registry = EndpointLifecycleRegistry()
        var acceptInvocations = 0

        // No lifecycle record -> blocked.
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", 1L) { acceptInvocations++ }.isFailure)
        assertEquals(0, acceptInvocations)

        // REQUESTING -> blocked.
        registry.tryReserveRequest("ep-acc")
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", null) { acceptInvocations++ }.isFailure)
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", 1L) { acceptInvocations++ }.isFailure)
        assertEquals(0, acceptInvocations)

        // INITIATED -> null and wrong token blocked; exact token allowed.
        val initiated = registry.onInitiated("ep-acc") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", null) { acceptInvocations++ }.isFailure)
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", initiated.token + 1L) { acceptInvocations++ }.isFailure)
        assertEquals(0, acceptInvocations)

        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", initiated.token) { acceptInvocations++ }.isSuccess)
        assertEquals(1, acceptInvocations)

        // CANCELLING -> blocked even with matching token.
        registry.beginCancellation("ep-acc", expectedToken = initiated.token)
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc", initiated.token) { acceptInvocations++ }.isFailure)
        assertEquals(1, acceptInvocations)

        // AMBIGUOUS_BLOCKED -> blocked even with matching token.
        val active = registry.onInitiated("ep-acc-amb") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        registry.onConnected("ep-acc-amb")
        registry.onInitiated("ep-acc-amb")
        assertTrue(registry.isAmbiguous("ep-acc-amb"))
        assertTrue(executeAcceptWithRegistry(registry, "ep-acc-amb", active.token) { acceptInvocations++ }.isFailure)
        assertEquals(1, acceptInvocations)
    }

    // Task 3.3I.11 Finding C (Tests 7 & 8): Ambiguous endpoints can still invoke real
    // disconnectFromEndpoint() teardown while staying AMBIGUOUS_BLOCKED and refusing reuse/reject/accept.
    @Test
    fun ambiguousEndpoint_allowsExplicitDisconnectWithoutRetiringOrPermittingReuse() = runTest {
        val registry = EndpointLifecycleRegistry()
        val init = registry.onInitiated("ep-amb-dc") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertEquals(EndpointLifecycleRegistry.ConnectedDecision.Matched(init.token), registry.onConnected("ep-amb-dc"))
        assertTrue(registry.onInitiated("ep-amb-dc") is EndpointLifecycleRegistry.InitiationDecision.Ambiguous)
        assertTrue(registry.isAmbiguous("ep-amb-dc"))

        var disconnectInvocations = 0
        executeDisconnectWithRegistry(
            registry = registry,
            peerId = "ep-amb-dc",
            expectedAttemptToken = null,
            invokeDisconnect = { disconnectInvocations++ },
        )
        assertEquals(1, disconnectInvocations)
        // Must remain AMBIGUOUS_BLOCKED even after disconnect RPC succeeds and onTerminal arrives.
        assertTrue(registry.isAmbiguous("ep-amb-dc"))
        assertEquals(init.token, registry.onTerminal("ep-amb-dc"))
        assertTrue(registry.isAmbiguous("ep-amb-dc"))

        // Reuse, accept, and reject remain strictly blocked.
        var blockedCalls = 0
        assertTrue(executeRequestConnectionWithRegistry(registry, "ep-amb-dc") { blockedCalls++ }.isFailure)
        assertTrue(executeAcceptWithRegistry(registry, "ep-amb-dc", init.token) { blockedCalls++ }.isFailure)
        assertTrue(executeRejectWithRegistry(registry, "ep-amb-dc", init.token) { blockedCalls++ }.isFailure)
        assertEquals(0, blockedCalls)

        // Repeated explicit disconnect still invokes teardown cleanly without clearing AMBIGUOUS_BLOCKED.
        executeDisconnectWithRegistry(
            registry = registry,
            peerId = "ep-amb-dc",
            expectedAttemptToken = init.token,
            invokeDisconnect = { disconnectInvocations++ },
        )
        assertEquals(2, disconnectInvocations)
        assertTrue(registry.isAmbiguous("ep-amb-dc"))
    }

    // Task 3.3I.11 Finding E (Test 10): Untagged terminal callback during REQUESTING must NOT
    // retire the reservation or unlock a duplicate outgoing request.
    @Test
    fun terminalCallbackDuringRequesting_doesNotRetireReservation() = runTest {
        val registry = EndpointLifecycleRegistry()
        val res = registry.tryReserveRequest("ep-req-term")
        assertTrue(res is EndpointLifecycleRegistry.RequestReservation.Reserved)

        // Untagged terminal callback returns null and preserves REQUESTING.
        assertNull(registry.onTerminal("ep-req-term"))
        assertTrue(registry.hasRecord("ep-req-term"))

        var secondCalls = 0
        assertTrue(executeRequestConnectionWithRegistry(registry, "ep-req-term") { secondCalls++ }.isFailure)
        assertEquals(0, secondCalls)
    }

    // Task 3.3I.12 Finding B (Tests 6, 7 & 8): Cancellation starting while acceptance is in flight
    // preserves accept-in-progress ownership; late accept success or failure cannot clear
    // cancellation or retire prematurely before both ops and terminal callback settle.
    @Test
    fun acceptAndCancelRace_acceptSucceedsOrFailsAfterCancelBegins_retainsCancellationAndWaitsForBoth() = runTest {
        // Case 1: accept succeeds AFTER cancellation begins.
        val regS = EndpointLifecycleRegistry()
        val initS = regS.onInitiated("ep-ac-s") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val acceptGateS = CompletableDeferred<Unit>()
        val acceptJobS = async {
            executeAcceptWithRegistry(regS, "ep-ac-s", initS.token) { acceptGateS.await() }
        }
        runCurrent()
        // Concurrent second accept is rejected while first accept is in flight.
        assertTrue(executeAcceptWithRegistry(regS, "ep-ac-s", initS.token) {}.isFailure)

        // Cancel starts while accept is suspended; terminal arrives early.
        val cancelS = regS.beginCancellation("ep-ac-s", expectedToken = initS.token) as EndpointLifecycleRegistry.CancellationStart.Armed
        assertEquals(initS.token, regS.onTerminal("ep-ac-s"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(initS.token),
            regS.completeCancellation("ep-ac-s", opId = cancelS.opId, expectedToken = initS.token),
        )
        // Record MUST stay retained because accept is still in flight!
        assertTrue(regS.hasRecord("ep-ac-s"))
        assertTrue(regS.checkRequestAllowed("ep-ac-s").isFailure)

        // Now accept succeeds -> record retires cleanly once BOTH cancel + terminal + accept settled.
        acceptGateS.complete(Unit)
        assertTrue(acceptJobS.await().isSuccess)
        assertFalse(regS.hasRecord("ep-ac-s"))

        // Case 2: accept fails AFTER cancellation begins (terminal NOT yet arrived).
        val regF = EndpointLifecycleRegistry()
        val initF = regF.onInitiated("ep-ac-f") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val acceptGateF = CompletableDeferred<Unit>()
        val acceptJobF = async {
            executeAcceptWithRegistry(regF, "ep-ac-f", initF.token) {
                acceptGateF.await()
                throw IllegalStateException("accept failed during cancel")
            }
        }
        runCurrent()
        val cancelF = regF.beginCancellation("ep-ac-f", expectedToken = initF.token) as EndpointLifecycleRegistry.CancellationStart.Armed
        acceptGateF.complete(Unit)
        assertTrue(acceptJobF.await().isFailure)
        // Still quarantined awaiting cancel RPC + terminal callback!
        assertTrue(regF.hasRecord("ep-ac-f"))
        assertEquals(
            EndpointLifecycleRegistry.CancelCompletionOutcome.AwaitingTerminalCallback(initF.token),
            regF.completeCancellation("ep-ac-f", opId = cancelF.opId, expectedToken = initF.token),
        )
        assertTrue(regF.hasRecord("ep-ac-f"))
        assertEquals(initF.token, regF.onTerminal("ep-ac-f"))
        assertFalse(regF.hasRecord("ep-ac-f"))
    }

    // Task 3.3I.12 Finding B (Tests 9 & 10): Ordinary accept failure leaves INITIATED cleanly
    // retryable; duplicate/stale accept completions cannot mutate newer lifecycles; coroutine
    // cancellation stays fail-closed.
    @Test
    fun acceptLifecycle_ordinaryFailureRetryable_duplicateAndStaleIgnored_cancelFailClosed() = runTest {
        val registry = EndpointLifecycleRegistry()
        val init1 = registry.onInitiated("ep-ac-op") as EndpointLifecycleRegistry.InitiationDecision.Accepted

        // Ordinary failure removes opId and keeps INITIATED cleanly eligible for retry.
        val failRes = executeAcceptWithRegistry(registry, "ep-ac-op", init1.token) {
            throw IllegalStateException("transient accept error")
        }
        assertTrue(failRes.isFailure)
        assertTrue(registry.checkAcceptAllowed("ep-ac-op", init1.token).isSuccess)

        val armed = registry.beginAccept("ep-ac-op", init1.token) as EndpointLifecycleRegistry.AcceptStart.Armed
        assertEquals(
            EndpointLifecycleRegistry.AcceptCompletionOutcome.Completed,
            registry.completeAccept("ep-ac-op", armed.opId, init1.token, succeeded = true),
        )
        // Duplicate completion is safely ignored.
        assertEquals(
            EndpointLifecycleRegistry.AcceptCompletionOutcome.IgnoredStaleOrDuplicate,
            registry.completeAccept("ep-ac-op", armed.opId, init1.token, succeeded = true),
        )

        // Retire lifecycle 1, start lifecycle 2: stale completion cannot mutate lifecycle 2.
        assertEquals(init1.token, registry.onTerminal("ep-ac-op"))
        val init2 = registry.onInitiated("ep-ac-op") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertTrue(init2.token > init1.token)
        assertEquals(
            EndpointLifecycleRegistry.AcceptCompletionOutcome.TokenMismatch(init2.token),
            registry.completeAccept("ep-ac-op", armed.opId, init1.token, succeeded = true),
        )
        assertEquals(init2.token, registry.observedToken("ep-ac-op"))

        // Coroutine cancellation during accept keeps acceptInFlight fail-closed (Task cannot be cancelled).
        val gate = CompletableDeferred<Unit>()
        var cancelled = false
        val job = launch {
            try {
                executeAcceptWithRegistry(registry, "ep-ac-op", init2.token) { gate.await() }
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertTrue(registry.checkAcceptAllowed("ep-ac-op", init2.token).isFailure)
    }

    // Task 3.3I.13 Finding C: Real adapter initiation decision helper emits ONLY structured
    // LifecycleAmbiguous (no acceptable ConnectionInitiated prompt) for ambiguous/tainted lifecycles,
    // including REQUESTING + untagged terminal + delayed initiation.
    @Test
    fun resolveInitiationEvents_emitsStructuredLifecycleAmbiguousWithExistingAndNullTokens() {
        val registry = EndpointLifecycleRegistry()

        // 1. CONNECTED + conflicting initiation -> ONLY LifecycleAmbiguous carrying existing token.
        val init = registry.onInitiated("ep-amb-1") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        assertEquals(EndpointLifecycleRegistry.ConnectedDecision.Matched(init.token), registry.onConnected("ep-amb-1"))
        val events1 = resolveInitiationEvents(registry, "ep-amb-1", "LINK-Temp-1", "1111", isIncoming = true)
        assertEquals(1, events1.size)
        val amb1 = events1[0] as TransportEvent.LifecycleAmbiguous
        assertEquals("ep-amb-1", amb1.peerId)
        assertEquals(init.token, amb1.attemptToken)
        assertTrue(registry.isAmbiguous("ep-amb-1"))

        // 2. CANCELLING with token == 0L and terminalObserved == true -> ONLY LifecycleAmbiguous(null).
        val preCancel = registry.beginCancellation("ep-amb-0") as EndpointLifecycleRegistry.CancellationStart.Armed
        assertNull(preCancel.token)
        assertNull(registry.onTerminal("ep-amb-0"))
        val events0 = resolveInitiationEvents(registry, "ep-amb-0", "LINK-Temp-0", "0000", isIncoming = false)
        assertEquals(1, events0.size)
        val amb0 = events0[0] as TransportEvent.LifecycleAmbiguous
        assertEquals("ep-amb-0", amb0.peerId)
        assertNull(amb0.attemptToken)
        assertTrue(registry.isAmbiguous("ep-amb-0"))

        // 3. REQUESTING + untagged terminal -> immediately tainted & emits LifecycleAmbiguous;
        //    delayed initiation MUST transition to AMBIGUOUS_BLOCKED with NO auth prompt!
        assertTrue(registry.tryReserveRequest("ep-req-init") is EndpointLifecycleRegistry.RequestReservation.Reserved)
        val termEvents = resolveTerminalEvents(registry, "ep-req-init") { token ->
            TransportEvent.Disconnected("ep-req-init", "untagged", attemptToken = token)
        }
        assertEquals(2, termEvents.size)
        assertTrue(termEvents[0] is TransportEvent.LifecycleAmbiguous)
        assertNull((termEvents[0] as TransportEvent.LifecycleAmbiguous).attemptToken)
        assertTrue(registry.hasRecord("ep-req-init"))
        assertTrue(registry.checkRequestAllowed("ep-req-init").isFailure)

        val reqEvents = resolveInitiationEvents(registry, "ep-req-init", "LINK-Temp-R", "2222", isIncoming = false)
        assertEquals(1, reqEvents.size)
        val reqAmb = reqEvents[0] as TransportEvent.LifecycleAmbiguous
        assertEquals("ep-req-init", reqAmb.peerId)
        assertNull(reqAmb.attemptToken)
        assertTrue(registry.isAmbiguous("ep-req-init"))
    }

    // Task 3.3I.13 Finding B (Tests 6, 7 & 8): Adapter maps ConnectedDecision distinctly to
    // MATCHED, CANCELLED_OR_AMBIGUOUS, or UNTRACKED without discarding cancellation/ambiguity meaning.
    @Test
    fun resolveConnectionEstablishedEvent_preservesMatchedCancelledAndUntrackedDispositions() {
        val registry = EndpointLifecycleRegistry()

        // UNTRACKED (no lifecycle record).
        val untracked = resolveConnectionEstablishedEvent(registry, "ep-un", "LINK-Temp-UN")
        assertEquals(EstablishmentDisposition.UNTRACKED, untracked.disposition)
        assertNull(untracked.attemptToken)

        // MATCHED (active uncancelled INITIATED).
        val init = registry.onInitiated("ep-ok") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        val matched = resolveConnectionEstablishedEvent(registry, "ep-ok", "LINK-Temp-OK")
        assertEquals(EstablishmentDisposition.MATCHED, matched.disposition)
        assertEquals(init.token, matched.attemptToken)

        // CANCELLED_OR_AMBIGUOUS (cancelling endpoint receives late STATUS_OK after terminal).
        val initC = registry.onInitiated("ep-can") as EndpointLifecycleRegistry.InitiationDecision.Accepted
        registry.beginCancellation("ep-can", expectedToken = initC.token)
        assertEquals(initC.token, registry.onTerminal("ep-can"))
        val cancelled = resolveConnectionEstablishedEvent(registry, "ep-can", "LINK-Temp-CAN")
        assertEquals(EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS, cancelled.disposition)
        assertEquals(initC.token, cancelled.attemptToken)

        // Other endpoint ep-ok remains completely independent and unaffected.
        assertEquals(init.token, registry.observedToken("ep-ok"))
    }
}
