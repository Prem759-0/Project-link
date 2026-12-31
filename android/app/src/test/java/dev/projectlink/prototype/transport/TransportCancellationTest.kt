package dev.projectlink.prototype.transport

import dev.projectlink.prototype.nearby.BoundedControlEventEmitter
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
}
