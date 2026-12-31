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

    private fun createController(
        transport: TrackingFakeTransport,
        maxQueuedPayloadEvents: Int = SessionController.DEFAULT_MAX_QUEUED_PAYLOAD_EVENTS,
        maxQueuedPayloadBytes: Long = SessionController.DEFAULT_MAX_QUEUED_PAYLOAD_BYTES,
    ): SessionController {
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
            maxQueuedPayloadEvents = maxQueuedPayloadEvents,
            maxQueuedPayloadBytes = maxQueuedPayloadBytes,
        )
    }

    @Test
    fun singleTransportEventCollector_isCreatedAndPersistsAcrossMultipleViewModels() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        assertEquals(1, transport.totalCollectorSubscriptions)
        assertEquals(1, transport.activeCollectorCount)

        val vm1 = PrototypeViewModel(sessionController = controller)
        val vm2 = PrototypeViewModel(sessionController = controller)
        runCurrent()
        assertEquals(1, transport.totalCollectorSubscriptions)
        assertEquals(1, transport.activeCollectorCount)
        assertEquals(vm1.uiState.value.localDisplayName, vm2.uiState.value.localDisplayName)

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
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())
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

        fakeClock += 30L
        transport.emit(TransportEvent.BytesReceived("ep-pp", 1L, s1Pong))
        runCurrent()
        assertNull(controller.state.value.lastPongSequence)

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
                PendingAuthentication("ep-ct", "LINK-Temp-CT", "1122", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()

        controller.acceptPendingAuthentication()
        runCurrent()
        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals("ep-ct", controller.state.value.pendingAuthentication?.peerId)
        assertNull(controller.state.value.errorMessage)
        assertTrue(transport.rejectedPeers.isEmpty())

        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-ct", "LINK-Temp-CT"), attemptToken = 1L))
        runCurrent()
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals("ep-ct", controller.state.value.connectedPeer?.peerId)
        assertNull(controller.state.value.errorMessage)
        assertTrue(transport.rejectedPeers.isEmpty())
    }

    // Task 3.3I.3 Test 1: Stale ConnectionEstablished with same peerId cannot establish a new attempt.
    @Test
    fun staleConnectionEstablished_samePeerId_cannotEstablishNewAttempt() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        // Attempt 1 (token 1) times out and cleanup finishes cleanly.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-A1", "1111", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()
        advanceTimeBy(10_001L)
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())

        // Attempt 2 (token 2) on the EXACT SAME peerId — user accepts, waiting for peer.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-A2", "2222", isIncoming = true, attemptToken = 2L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()
        assertTrue(controller.state.value.localAcceptedAuth)

        // Stale ConnectionEstablished carrying token 1 MUST NOT connect attempt 2 or disconnect ep-same!
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer("ep-same", "LINK-Temp-A1"),
                attemptToken = 1L,
            )
        )
        runCurrent()
        assertNull(controller.state.value.connectedPeer)
        assertEquals("2222", controller.state.value.pendingAuthentication?.authToken)
        assertTrue(transport.disconnectedPeers.isEmpty())

        // Genuine ConnectionEstablished carrying token 2 succeeds cleanly.
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer("ep-same", "LINK-Temp-A2"),
                attemptToken = 2L,
            )
        )
        runCurrent()
        assertEquals("ep-same", controller.state.value.connectedPeer?.peerId)
    }

    // Task 3.3I.3 Test 2, 3, 4: Stale ConnectionRejected, ConnectionFailed, and Disconnected
    // carrying an old attemptToken cannot clear or terminate a newer attempt (same peerId).
    @Test
    fun staleLifecycleEvents_samePeerId_cannotClearOrTerminateNewAttempt() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        // New authentication attempt (token 20) on ep-same.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-NEW", "4444", isIncoming = true, attemptToken = 20L)
            )
        )
        runCurrent()

        // Stale ConnectionRejected (token 10), ConnectionFailed (token 10), Disconnected (token 10),
        // and untagged (null) events MUST all be ignored.
        transport.emit(TransportEvent.ConnectionRejected("ep-same", "stale reject", attemptToken = 10L))
        transport.emit(TransportEvent.ConnectionFailed("ep-same", "stale fail", attemptToken = 10L))
        transport.emit(TransportEvent.Disconnected("ep-same", "stale disconnect", attemptToken = 10L))
        transport.emit(TransportEvent.Disconnected("ep-same", "untagged disconnect", attemptToken = null))
        runCurrent()

        assertEquals("4444", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)

        // Establish attempt 20, then send stale Disconnected (token 10) -> must stay connected.
        controller.acceptPendingAuthentication()
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer("ep-same", "LINK-Temp-NEW"),
                attemptToken = 20L,
            )
        )
        runCurrent()
        assertEquals("ep-same", controller.state.value.connectedPeer?.peerId)

        transport.emit(TransportEvent.Disconnected("ep-same", "old session dropped", attemptToken = 10L))
        runCurrent()
        assertEquals("ep-same", controller.state.value.connectedPeer?.peerId)

        // Genuine Disconnected (token 20) terminates cleanly.
        transport.emit(TransportEvent.Disconnected("ep-same", "current session dropped", attemptToken = 20L))
        runCurrent()
        assertNull(controller.state.value.connectedPeer)
    }

    // Task 3.3I.3 Test 5: Timeout cleanup quarantines the same endpoint until resolved,
    // does not interfere with a different peer, and allows clean reuse once resolved.
    @Test
    fun timeoutCleanup_quarantinesSamePeer_andNeverInterferesWithNewPeer() = runTest(dispatcher) {
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-old", "LINK-Temp-OLD", "1111", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()

        // Timeout triggers suspended rejectConnection for ep-old -> ep-old is quarantined.
        advanceTimeBy(10_001L)
        runCurrent()
        assertEquals(listOf("ep-old"), transport.rejectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-old"))

        // Premature reuse of ep-old while cleanup is unresolved MUST be blocked!
        controller.connectToPeer(DiscoveredPeer("ep-old", "LINK-Temp-OLD"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-old", "LINK-Temp-OLD", "9999", isIncoming = true, attemptToken = 2L)
            )
        )
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)

        // A DIFFERENT peer (ep-new) may connect normally while ep-old cleanup is still suspended.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-new", "LINK-Temp-NEW", "2222", isIncoming = true, attemptToken = 3L)
            )
        )
        runCurrent()
        assertEquals("ep-new", controller.state.value.pendingAuthentication?.peerId)
        assertEquals("2222", controller.state.value.pendingAuthentication?.authToken)

        // Resolving ep-old's cleanup clears quarantine for ep-old WITHOUT overwriting ep-new.
        rejectGate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-old"))
        assertEquals("ep-new", controller.state.value.pendingAuthentication?.peerId)
        assertEquals("2222", controller.state.value.pendingAuthentication?.authToken)
    }

    // Task 3.3I.3 Test 6: Explicit rejection cleanup quarantines endpoint (including on cleanup failure)
    // and never interferes with a later attempt after resolution.
    @Test
    fun explicitRejectionCleanup_quarantinesOnUnresolvedOrFailedCleanup() = runTest(dispatcher) {
        val rejectGate1 = CompletableDeferred<Result<Unit>>()
        val rejectGates = ArrayDeque(listOf(rejectGate1))
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGates.removeFirstOrNull() })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-R1", "3003", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication()
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-reuse"))

        // While explicit rejection cleanup is unresolved, same-endpoint reuse is blocked.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-R2", "4004", isIncoming = true, attemptToken = 2L)
            )
        )
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)

        // If cleanup FAILS, endpoint stays quarantined and logs an error (never falsely ready!).
        rejectGate1.complete(Result.failure(IllegalStateException("reject RPC failed")))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-reuse"))
        assertTrue(controller.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)

        controller.connectToPeer(DiscoveredPeer("ep-reuse", "LINK-Temp-R2"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)
    }

    // Task 3.3I.2 Test 4: Late connection-request failure (same peerId) cannot cancel a newer timeout.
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

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-REUSE", "3344", isIncoming = false, attemptToken = 1L)
            )
        )
        runCurrent()
        assertEquals("3344", controller.state.value.pendingAuthentication?.authToken)

        requestGate1.complete(Result.failure(IllegalStateException("late request failure")))
        runCurrent()
        assertEquals("3344", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)

        advanceTimeBy(10_001L)
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertEquals(listOf("ep-reuse"), transport.rejectedPeers)
    }

    // Task 3.3I.2 Test 5: Late authentication-accept failure (same peerId) cannot clear a newer attempt.
    @Test
    fun lateAcceptFailure_samePeerId_cannotClearNewerAuthenticationAttempt() = runTest(dispatcher) {
        val acceptGate1 = CompletableDeferred<Result<Unit>>()
        val acceptGates = ArrayDeque(listOf(acceptGate1))
        val transport = TrackingFakeTransport(acceptGateProvider = { acceptGates.removeFirstOrNull() })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-A1", "1001", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()

        advanceTimeBy(10_001L)
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-reuse", "LINK-Temp-A2", "2002", isIncoming = true, attemptToken = 2L)
            )
        )
        runCurrent()
        assertEquals("2002", controller.state.value.pendingAuthentication?.authToken)

        acceptGate1.complete(Result.failure(IllegalStateException("stale accept boom")))
        runCurrent()
        assertEquals("2002", controller.state.value.pendingAuthentication?.authToken)
        assertFalse(controller.state.value.localAcceptedAuth)
        assertNull(controller.state.value.errorMessage)
    }

    // Task 3.3I.3 Test 7: Late startAdvertising completion cannot undo stopAdvertising.
    @Test
    fun lateStartAdvertisingCompletion_cannotUndoStopAdvertising() = runTest(dispatcher) {
        val startGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(startAdvertisingGateProvider = { startGate })
        val controller = createController(transport)
        runCurrent()

        controller.startAdvertising()
        runCurrent()
        assertEquals(1, transport.startAdvertisingCalls)

        // User stops advertising while startAdvertising is still in flight.
        controller.stopAdvertising()
        runCurrent()
        assertFalse(controller.state.value.isAdvertising)
        // Must not launch duplicate overlapping radio call while start is still in flight.
        assertEquals(0, transport.stopAdvertisingCalls)

        // Start succeeds late -> state MUST stay false AND reconciling stopAdvertising must run!
        startGate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.state.value.isAdvertising)
        assertEquals(1, transport.stopAdvertisingCalls)
    }

    // Task 3.3I.3 Test 8: Late startDiscovery completion cannot undo stopDiscovery.
    @Test
    fun lateStartDiscoveryCompletion_cannotUndoStopDiscovery() = runTest(dispatcher) {
        val startGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(startDiscoveryGateProvider = { startGate })
        val controller = createController(transport)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        assertEquals(1, transport.startDiscoveryCalls)

        controller.stopDiscovery()
        runCurrent()
        assertFalse(controller.state.value.isDiscovering)
        assertEquals(0, transport.stopDiscoveryCalls)

        startGate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.state.value.isDiscovering)
        assertEquals(1, transport.stopDiscoveryCalls)
    }

    // Task 3.3I.3 Test 9 & 10: Stop/start ordering preserves latest user intent, including
    // connection-established cleanup racing against a newer user start.
    @Test
    fun stopThenStartOrdering_andConnectionCleanup_preserveLatestUserIntent() = runTest(dispatcher) {
        val stopAdvGate = CompletableDeferred<Unit>()
        val transport = TrackingFakeTransport(stopAdvertisingGateProvider = { stopAdvGate })
        val controller = createController(transport)
        runCurrent()

        // Establish a session -> triggers stopAdvertising (suspended on stopAdvGate).
        connectPeer(transport, controller, peerId = "ep-seq", displayName = "LINK-Temp-SEQ", token = "3232")
        assertEquals(1, transport.stopAdvertisingCalls)
        assertFalse(controller.state.value.isAdvertising)

        // User explicitly restarts advertising while session cleanup stop is still in flight.
        controller.startAdvertising()
        runCurrent()
        // No duplicate overlapping call while stop is still in flight.
        assertEquals(0, transport.startAdvertisingCalls)

        // Session cleanup stop finishes -> MUST reconcile by executing the newer startAdvertising!
        stopAdvGate.complete(Unit)
        runCurrent()
        assertEquals(1, transport.startAdvertisingCalls)
        assertTrue(controller.state.value.isAdvertising)
    }

    // Task 3.3I.2 Test 8: Stopping discovery cancels only outgoing request timeouts, never auth timeouts.
    @Test
    fun stopDiscovery_doesNotCancelAuthenticationTimeout_butCancelsOutgoingRequestTimeout() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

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

        controller.startDiscovery()
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-auth", "LINK-Temp-AUTH", "5050", isIncoming = true, attemptToken = 1L)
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

    // Task 3.3I.3 Test 11 & 12: Bounded payload queue prevents unbounded memory growth and keeps
    // critical connection lifecycle events observable during overload.
    @Test
    fun payloadQueueSaturation_boundsMemoryDropsNewest_andPreservesLifecycleEvents() = runTest(dispatcher) {
        val transport = TrackingFakeTransport(extraBufferCapacity = 128)
        val maxEvents = 4
        val maxBytes = 64L
        val controller = createController(
            transport = transport,
            maxQueuedPayloadEvents = maxEvents,
            maxQueuedPayloadBytes = maxBytes,
        )
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-sat", displayName = "LINK-Temp-SAT", token = "8080")

        // Burst 20 payloads of 16 bytes each (320 bytes > 64-byte cap, 20 > 4-event cap) + critical Disconnected.
        val payload = ByteArray(16) { 0x41 }
        repeat(20) { index ->
            transport.tryEmit(TransportEvent.BytesReceived("ep-sat", index.toLong(), payload))
        }
        assertTrue(transport.tryEmit(TransportEvent.Disconnected("ep-sat", "Peer disconnected under load.")))

        runCurrent()

        // Bounds strictly respected, overload recorded, and critical Disconnected event NOT dropped!
        assertTrue(controller.queuedPayloadCount <= maxEvents)
        assertTrue(controller.queuedPayloadBytes <= maxBytes)
        assertTrue(controller.state.value.droppedPayloadCount > 0L)
        assertNull(controller.state.value.connectedPeer)
        assertEquals("Peer disconnected under load.", controller.state.value.statusMessage)
        assertTrue(
            controller.state.value.sessionLog.any { it.isError && it.message.contains("overloaded", ignoreCase = true) }
        )
    }

    // Task 3.3I.2 Test 9: Concurrent multi-threaded commands serialize cleanly through the owner loop.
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

        controller.close()
        assertTrue(controller.isClosedOrClosing)
        controller.startDiscovery()
        controller.connectToPeer(DiscoveredPeer("ep-after", "LINK-Temp-AFT"))
        runCurrent()

        assertTrue(controller.state.value.isClosed)
        assertEquals(1, transport.releaseCalls)
        assertEquals(0, transport.startDiscoveryCalls)
        assertEquals(0, transport.requestConnectionCalls)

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
                PendingAuthentication("ep-c", "LINK-Temp-C", "7070", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()

        assertNull(controller.state.value.errorMessage)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.connectPeer(
        transport: TrackingFakeTransport,
        controller: SessionController,
        peerId: String,
        displayName: String,
        token: String,
        attemptToken: Long? = null,
    ) {
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(peerId, displayName, token, isIncoming = false, attemptToken = attemptToken)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication()
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer(peerId, displayName),
                attemptToken = attemptToken,
            )
        )
        runCurrent()
        assertEquals(peerId, controller.state.value.connectedPeer?.peerId)
    }

    private class TrackingFakeTransport(
        extraBufferCapacity: Int = 32,
        private val startAdvertisingGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val stopAdvertisingGateProvider: (() -> CompletableDeferred<Unit>?)? = null,
        private val startDiscoveryGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val requestGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val acceptGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val rejectGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val throwCancellationOnAccept: Boolean = false,
    ) : LocalTransport {
        override val transportLabel: String = "Tracking Fake Transport"
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = extraBufferCapacity)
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
        var stopAdvertisingCalls = 0
        var startDiscoveryCalls = 0
        var stopDiscoveryCalls = 0
        var requestConnectionCalls = 0
        var releaseCalls = 0
        val acceptedPeers = mutableListOf<String>()
        val rejectedPeers = mutableListOf<String>()
        val disconnectedPeers = mutableListOf<String>()
        val sentPayloads = mutableListOf<ByteArray>()

        suspend fun emit(event: TransportEvent) = _events.emit(event)
        fun tryEmit(event: TransportEvent): Boolean = _events.tryEmit(event)

        override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
        override suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit> {
            startAdvertisingCalls++
            val gate = startAdvertisingGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun stopAdvertising() {
            stopAdvertisingCalls++
            stopAdvertisingGateProvider?.invoke()?.await()
        }
        override suspend fun startDiscovery(serviceId: String): Result<Unit> {
            startDiscoveryCalls++
            val gate = startDiscoveryGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun stopDiscovery() {
            stopDiscoveryCalls++
        }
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
