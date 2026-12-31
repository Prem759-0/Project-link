package dev.projectlink.prototype.state

import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.LocalTransport
import dev.projectlink.prototype.transport.PendingAuthentication
import dev.projectlink.prototype.transport.TransferStatus
import dev.projectlink.prototype.transport.TransportAvailability
import dev.projectlink.prototype.transport.TransportEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class SessionControllerTest {

    private val dispatcher = StandardTestDispatcher()
    private var fakeClock = 5_000L
    private var nextSessionIndex = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fakeClock = 5_000L
        nextSessionIndex = 0
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createController(transport: TrackingFakeTransport): SessionController {
        return SessionController(
            transport = transport,
            serviceId = "dev.projectlink.test",
            localDisplayName = "LINK-Temp-CTRL",
            connectionTimeoutMs = 10_000L,
            clockMs = { fakeClock },
            sessionIdGenerator = {
                nextSessionIndex++
                nextSessionIndex.toString(16).padStart(16, '0')
            },
            dispatcher = dispatcher,
        )
    }

    @Test
    fun singleTransportEventCollector_isCreatedAndPersistsAcrossMultipleViewModels() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        assertEquals(1, transport.totalCollectorSubscriptions)
        assertEquals(1, transport.activeCollectorCount)

        // Attaching and clearing multiple ViewModels must never subscribe additional transport collectors.
        val vm1 = PrototypeViewModel(sessionController = controller)
        val vm2 = PrototypeViewModel(sessionController = controller)
        runCurrent()
        assertEquals(1, transport.totalCollectorSubscriptions)
        assertEquals(1, transport.activeCollectorCount)
        assertEquals(vm1.uiState.value.localDisplayName, vm2.uiState.value.localDisplayName)

        // Closing the controller cancels the sole event collector.
        controller.close()
        runCurrent()
        assertEquals(1, transport.totalCollectorSubscriptions)
        assertEquals(0, transport.activeCollectorCount)
    }

    @Test
    fun explicitDisconnect_releasesActiveSessionWithoutClosingController() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-1", displayName = "LINK-Temp-ONE", token = "1234")
        controller.sendPing()
        runCurrent()
        assertEquals(1L, controller.state.value.lastPingSequence)

        controller.disconnect()
        runCurrent()

        assertEquals(listOf("ep-1"), transport.disconnectedPeers)
        assertNull(controller.state.value.connectedPeer)
        assertNull(controller.state.value.pendingAuthentication)
        assertNull(controller.state.value.requestingPeerId)
        assertEquals(0L, controller.state.value.lastPingSequence)
        assertNull(controller.state.value.lastPongSequence)
        assertNull(controller.state.value.lastPongRoundTripMs)
        assertFalse(controller.state.value.isClosed)
        assertEquals(0, transport.releaseCalls)
    }

    @Test
    fun close_isIdempotentAndCancelsPendingTimeouts() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-pend", "LINK-Temp-PEND", "9876", isIncoming = true)
            )
        )
        runCurrent()
        assertEquals("ep-pend", controller.state.value.pendingAuthentication?.peerId)

        controller.close()
        controller.close()
        controller.close()
        runCurrent()

        assertTrue(controller.state.value.isClosed)
        assertNull(controller.state.value.pendingAuthentication)
        assertFalse(controller.state.value.isAdvertising)
        assertFalse(controller.state.value.isDiscovering)
        assertEquals(1, transport.releaseCalls)
        assertEquals(0, transport.activeCollectorCount)

        // Advancing past the original timeout must not trigger a post-close reject or state mutation.
        advanceTimeBy(15_000L)
        runCurrent()
        assertTrue(transport.rejectedPeers.isEmpty())
    }

    @Test
    fun closedController_ignoresCommandsAndTransportEvents_andCannotSilentlyReconnect() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        controller.close()
        runCurrent()
        assertTrue(controller.state.value.isClosed)

        val peer = DiscoveredPeer("ep-ghost", "LINK-Temp-GHST")
        controller.startAdvertising()
        controller.startDiscovery()
        controller.connectToPeer(peer)
        controller.acceptPendingAuthentication()
        controller.rejectPendingAuthentication()
        controller.sendPing()
        controller.disconnect()
        controller.stopAdvertising()
        controller.stopDiscovery()
        runCurrent()

        assertEquals(0, transport.startAdvertisingCalls)
        assertEquals(0, transport.startDiscoveryCalls)
        assertEquals(0, transport.requestConnectionCalls)
        assertEquals(0, transport.acceptedPeers.size)
        assertEquals(0, transport.rejectedPeers.size)
        assertEquals(0, transport.sentPayloads.size)
        assertEquals(0, transport.disconnectedPeers.size)
        assertFalse(controller.state.value.isAdvertising)
        assertFalse(controller.state.value.isDiscovering)
        assertNull(controller.state.value.connectedPeer)

        // Even late/direct transport emissions after close must not re-open state or reconnect.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-ghost", "LINK-Temp-GHST", "1111", isIncoming = true)
            )
        )
        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-ghost", "LINK-Temp-GHST"))
        )
        runCurrent()
        assertTrue(controller.state.value.isClosed)
        assertNull(controller.state.value.pendingAuthentication)
        assertNull(controller.state.value.connectedPeer)
        assertEquals(1, transport.releaseCalls)
    }

    @Test
    fun controller_preservesSessionErrorCleanupAndUnrelatedErrors() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-err", displayName = "LINK-Temp-ERR", token = "5555")
        transport.emit(
            TransportEvent.PayloadTransferProgress(
                peerId = "ep-err",
                payloadId = 99L,
                bytesTransferred = 0L,
                totalBytes = 48L,
                status = TransferStatus.FAILURE,
            )
        )
        runCurrent()
        assertEquals("Payload transfer failure.", controller.state.value.errorMessage)
        assertTrue(controller.state.value.sessionLog.any { it.isError && it.message == "Payload #99 failure." })

        transport.emit(TransportEvent.Disconnected("ep-err", "Peer left range."))
        runCurrent()
        assertNull(controller.state.value.errorMessage)
        assertEquals("Peer left range.", controller.state.value.statusMessage)
        assertTrue(controller.state.value.sessionLog.any { it.isError && it.message == "Payload #99 failure." })

        // Unrelated non-session error must survive disconnect.
        connectPeer(transport, controller, peerId = "ep-err2", displayName = "LINK-Temp-ERR2", token = "6666")
        controller.reportNonSessionError("Permission revoked.")
        transport.emit(TransportEvent.Disconnected("ep-err2", "Peer left range."))
        runCurrent()
        assertEquals("Permission revoked.", controller.state.value.errorMessage)
    }

    @Test
    fun controller_preservesPingPongSessionCorrelation() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-pp", displayName = "LINK-Temp-PP", token = "7777")
        controller.sendPing()
        runCurrent()
        val s1Ping = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        val s1Pong = PingPongProtocol.encode(
            PrototypeMessage.Pong(s1Ping.sessionId, s1Ping.sequence, s1Ping.sentAtEpochMs, fakeClock + 5L)
        )

        controller.disconnect()
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-pp", displayName = "LINK-Temp-PP", token = "8888")
        controller.sendPing()
        runCurrent()
        val s2Ping = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        assertTrue(s1Ping.sessionId != s2Ping.sessionId)

        // Delayed PONG from session 1 must not complete session 2's PING #1.
        fakeClock += 30L
        transport.emit(TransportEvent.BytesReceived("ep-pp", 1L, s1Pong))
        runCurrent()
        assertNull(controller.state.value.lastPongSequence)

        // Genuine matching PONG from session 2 succeeds with exact RTT.
        val s2Pong = PingPongProtocol.encode(
            PrototypeMessage.Pong(s2Ping.sessionId, s2Ping.sequence, s2Ping.sentAtEpochMs, fakeClock)
        )
        transport.emit(TransportEvent.BytesReceived("ep-pp", 2L, s2Pong))
        runCurrent()
        assertEquals(1L, controller.state.value.lastPongSequence)
        assertEquals(30L, controller.state.value.lastPongRoundTripMs)
    }

    // Task 3.3I.2 Test 2: A cancelled timeout cannot write timeout state.
    @Test
    fun cancelledTimeout_cannotWriteTimeoutState() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-ct", "LINK-Temp-CT", "1122", isIncoming = true)
            )
        )
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()

        // Accepting refreshes the timeout (cancelling the first timeout job).
        controller.acceptPendingAuthentication()
        runCurrent()
        advanceTimeBy(5_001L)
        runCurrent()
        // Past the FIRST timeout's 10s mark, but before the refreshed timeout expires.
        assertEquals("ep-ct", controller.state.value.pendingAuthentication?.peerId)
        assertNull(controller.state.value.errorMessage)
        assertTrue(transport.rejectedPeers.isEmpty())

        // Establishing cancels the refreshed timeout completely.
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-ct", "LINK-Temp-CT")))
        runCurrent()
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals("ep-ct", controller.state.value.connectedPeer?.peerId)
        assertNull(controller.state.value.errorMessage)
        assertTrue(transport.rejectedPeers.isEmpty())
    }

    // Task 3.3I.2 Test 3: A connection event arriving during a suspended timeout rejection
    // cannot be overwritten by the old timeout.
    @Test
    fun connectionEventDuringTimeoutRejection_isNotOverwrittenByOldTimeout() = runTest(dispatcher) {
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-OLD", "1111", isIncoming = true)
            )
        )
        runCurrent()

        // Trigger timeout; old rejectConnection suspends on rejectGate.
        advanceTimeBy(10_001L)
        runCurrent()
        assertEquals(listOf("ep-same"), transport.rejectedPeers)
        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.errorMessage?.contains("timed out", ignoreCase = true) == true)

        // New connection arrives (even reusing the SAME peerId!) while old rejectConnection is still suspended.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-NEW", "2222", isIncoming = true)
            )
        )
        runCurrent()
        assertEquals("2222", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)

        // Release the old rejectConnection -> must NOT overwrite or clear the new attempt.
        rejectGate.complete(Result.success(Unit))
        runCurrent()
        assertEquals("2222", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)
    }

    // Task 3.3I.2 Test 4 & 7: Late connection-request failure (same peerId!) cannot cancel a newer timeout.
    @Test
    fun lateRequestConnectionFailure_samePeerId_cannotCancelNewerTimeout() = runTest(dispatcher) {
        val requestGate1 = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(requestGateProvider = { requestGate1 })
        val controller = createController(transport)
        runCurrent()

        val peer = DiscoveredPeer("ep-reuse", "LINK-Temp-REUSE")
        controller.connectToPeer(peer)
        runCurrent()
        assertEquals("ep-reuse", controller.state.value.requestingPeerId)

        // ConnectionInitiated arrives for the SAME peerId and allocates a NEW authentication attempt generation.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-REUSE", "3344", isIncoming = false)
            )
        )
        runCurrent()
        assertEquals("3344", controller.state.value.pendingAuthentication?.authToken)

        // Now the stale outgoing requestConnection fails -> must NOT clear pending auth or cancel its timeout!
        requestGate1.complete(Result.failure(IllegalStateException("late request failure")))
        runCurrent()
        assertEquals("3344", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)

        // Authentication timeout MUST still fire on schedule.
        advanceTimeBy(10_001L)
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertEquals(listOf("ep-reuse"), transport.rejectedPeers)
    }

    // Task 3.3I.2 Test 5 & 7: Late authentication-accept failure (same peerId!) cannot clear a newer attempt.
    @Test
    fun lateAcceptFailure_samePeerId_cannotClearNewerAuthenticationAttempt() = runTest(dispatcher) {
        val acceptGate1 = CompletableDeferred<Result<Unit>>()
        val acceptGates = ArrayDeque(listOf(acceptGate1))
        val transport = TrackingFakeTransport(acceptGateProvider = { acceptGates.removeFirstOrNull() })
        val controller = createController(transport)
        runCurrent()

        // Attempt 1 on ep-reuse.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-A1", "1001", isIncoming = true)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()
        assertTrue(controller.state.value.localAcceptedAuth)

        // Attempt 1 times out while acceptConnection is still suspended.
        advanceTimeBy(10_001L)
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)

        // Attempt 2 starts on the EXACT SAME peerId with new auth digits.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-A2", "2002", isIncoming = true)
            )
        )
        runCurrent()
        assertEquals("2002", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)

        // Late failure from Attempt 1's acceptConnection arrives -> must be ignored completely!
        acceptGate1.complete(Result.failure(IllegalStateException("stale accept boom")))
        runCurrent()
        assertEquals("2002", controller.state.value.pendingAuthentication?.authToken)
        assertFalse(controller.state.value.localAcceptedAuth)
        assertNull(controller.state.value.errorMessage)
    }

    // Task 3.3I.2 Test 6 & 7: Late rejection result (same peerId!) cannot clear a newer attempt.
    @Test
    fun lateRejectResult_samePeerId_cannotClearNewerAttempt() = runTest(dispatcher) {
        val rejectGate1 = CompletableDeferred<Result<Unit>>()
        val rejectGates = ArrayDeque(listOf(rejectGate1))
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGates.removeFirstOrNull() })
        val controller = createController(transport)
        runCurrent()

        // Attempt 1 initiated and rejected locally; rejectConnection suspends.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-R1", "3003", isIncoming = true)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication()
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertEquals(listOf("ep-reuse"), transport.rejectedPeers)

        // Attempt 2 initiated on the EXACT SAME peerId while Attempt 1's rejectConnection is still suspended.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-R2", "4004", isIncoming = true)
            )
        )
        runCurrent()
        assertEquals("4004", controller.state.value.pendingAuthentication?.authToken)

        // Attempt 1's rejectConnection finishes with failure -> must NOT touch Attempt 2 or show error.
        rejectGate1.complete(Result.failure(IllegalStateException("late reject error")))
        runCurrent()
        assertEquals("4004", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)
    }

    // Task 3.3I.2 Test 8: Stopping discovery cancels only outgoing request timeouts, never auth timeouts.
    @Test
    fun stopDiscovery_doesNotCancelAuthenticationTimeout_butCancelsOutgoingRequestTimeout() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        // Case A: Outgoing discovery request timeout IS cancelled when discovery stops.
        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-out", "LINK-Temp-OUT"))
        runCurrent()
        assertEquals("ep-out", controller.state.value.requestingPeerId)

        controller.stopDiscovery()
        runCurrent()
        assertNull(controller.state.value.requestingPeerId)
        advanceTimeBy(15_000L)
        runCurrent()
        assertTrue(transport.disconnectedPeers.isEmpty())
        assertNull(controller.state.value.errorMessage)

        // Case B: Authentication timeout is NOT cancelled when stopDiscovery() is called.
        controller.startDiscovery()
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-auth", "LINK-Temp-AUTH", "5050", isIncoming = true)
            )
        )
        runCurrent()
        controller.stopDiscovery()
        runCurrent()
        assertEquals("ep-auth", controller.state.value.pendingAuthentication?.peerId)

        advanceTimeBy(10_001L)
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertEquals(listOf("ep-auth"), transport.rejectedPeers)
        assertTrue(controller.state.value.errorMessage?.contains("timed out", ignoreCase = true) == true)
    }

    // Task 3.3I.2 Test 9: Concurrent multi-threaded commands serialize cleanly through the single owner queue.
    @Test
    fun concurrentCommandsFromMultipleThreads_serializeCleanly() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-mt", displayName = "LINK-Temp-MT", token = "6060")

        val threads = 4
        val pingsPerThread = 10
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val executor = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) {
                executor.execute {
                    try {
                        startLatch.await()
                        repeat(pingsPerThread) {
                            controller.sendPing()
                            controller.reportNonSessionError("Concurrent check")
                            controller.clearError()
                        }
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            startLatch.countDown()
            assertTrue(doneLatch.await(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        runCurrent()

        val expectedCount = threads * pingsPerThread
        assertEquals(expectedCount, transport.sentPayloads.size)
        val sequences = transport.sentPayloads.map {
            (PingPongProtocol.decode(it).getOrThrow() as PrototypeMessage.Ping).sequence
        }.toSet()
        assertEquals(expectedCount, sequences.size)
        assertEquals((1L..expectedCount.toLong()).toSet(), sequences)
        assertEquals(1, transport.totalCollectorSubscriptions)
        assertEquals(1, transport.activeCollectorCount)

        controller.close()
        runCurrent()
        assertEquals(1, transport.releaseCalls)
        assertEquals(0, transport.activeCollectorCount)
    }

    // Task 3.3I.2 Test 10: Closing during an in-flight operation cancels it and blocks later mutations/actions.
    @Test
    fun closeDuringInFlightOperation_preventsStateMutationAndLaterTransportActions() = runTest(dispatcher) {
        val startGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(startAdvertisingGateProvider = { startGate })
        val controller = createController(transport)
        runCurrent()

        controller.startAdvertising()
        runCurrent()
        assertEquals(1, transport.startAdvertisingCalls)

        // Close while startAdvertising is suspended.
        controller.close()
        assertTrue(controller.isClosedOrClosing)
        // Queue additional commands immediately after close() request -> must never execute.
        controller.startDiscovery()
        controller.connectToPeer(DiscoveredPeer("ep-after", "LINK-Temp-AFT"))
        runCurrent()

        assertTrue(controller.state.value.isClosed)
        assertEquals(1, transport.releaseCalls)
        assertEquals(0, transport.startDiscoveryCalls)
        assertEquals(0, transport.requestConnectionCalls)

        // Late completion of the in-flight operation must NOT flip isAdvertising or mutate state.
        startGate.complete(Result.success(Unit))
        runCurrent()
        assertTrue(controller.state.value.isClosed)
        assertFalse(controller.state.value.isAdvertising)
        assertNull(controller.state.value.errorMessage)
        assertEquals(1, transport.releaseCalls)
    }

    // Task 3.3I.2 Test 1 (controller side): CancellationException from transport does not write a failure banner.
    @Test
    fun transportCancellationException_doesNotWriteMisleadingError() = runTest(dispatcher) {
        val transport = TrackingFakeTransport(throwCancellationOnAccept = true)
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-c", "LINK-Temp-C", "7070", isIncoming = true)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()

        // CancellationException propagates inside the operation coroutine without turning into an error banner.
        assertNull(controller.state.value.errorMessage)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.connectPeer(
        transport: TrackingFakeTransport,
        controller: SessionController,
        peerId: String,
        displayName: String,
        token: String,
    ) {
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(peerId, displayName, token, isIncoming = false)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer(peerId, displayName)))
        runCurrent()
        assertEquals(peerId, controller.state.value.connectedPeer?.peerId)
    }

    private class TrackingFakeTransport(
        private val startAdvertisingGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val requestGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val acceptGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val rejectGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val throwCancellationOnAccept: Boolean = false,
    ) : LocalTransport {
        override val transportLabel: String = "Tracking Fake Transport"
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
        var totalCollectorSubscriptions = 0
        var activeCollectorCount = 0

        override val events: Flow<TransportEvent> = _events
            .onStart {
                totalCollectorSubscriptions++
                activeCollectorCount++
            }
            .onCompletion {
                activeCollectorCount--
            }

        var startAdvertisingCalls = 0
        var startDiscoveryCalls = 0
        var requestConnectionCalls = 0
        var releaseCalls = 0
        val acceptedPeers = mutableListOf<String>()
        val rejectedPeers = mutableListOf<String>()
        val disconnectedPeers = mutableListOf<String>()
        val sentPayloads = mutableListOf<ByteArray>()

        suspend fun emit(event: TransportEvent) = _events.emit(event)
        override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
        override suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit> {
            startAdvertisingCalls++
            val gate = startAdvertisingGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun stopAdvertising() = Unit
        override suspend fun startDiscovery(serviceId: String): Result<Unit> {
            startDiscoveryCalls++
            return Result.success(Unit)
        }
        override suspend fun stopDiscovery() = Unit
        override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> {
            requestConnectionCalls++
            val gate = requestGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun acceptConnection(peerId: String): Result<Unit> {
            if (throwCancellationOnAccept) throw CancellationException("transport cancelled")
            acceptedPeers.add(peerId)
            val gate = acceptGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun rejectConnection(peerId: String): Result<Unit> {
            rejectedPeers.add(peerId)
            val gate = rejectGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long> {
            sentPayloads.add(bytes)
            return Result.success(sentPayloads.size.toLong())
        }
        override suspend fun disconnectFromPeer(peerId: String) {
            disconnectedPeers.add(peerId)
        }
        override fun release() {
            releaseCalls++
        }
    }
}
