package dev.projectlink.prototype.transport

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
}
