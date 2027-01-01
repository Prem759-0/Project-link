package dev.projectlink.prototype.state

import dev.projectlink.prototype.nearby.EndpointLifecycleRegistry
import dev.projectlink.prototype.nearby.executeDisconnectWithRegistry
import dev.projectlink.prototype.nearby.resolveConnectionEstablishedEvent
import dev.projectlink.prototype.nearby.resolveInitiationEvents
import dev.projectlink.prototype.nearby.resolveTerminalEvents
import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.EstablishmentDisposition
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        controlQueueCapacity: Int = SessionController.DEFAULT_CONTROL_QUEUE_CAPACITY,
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
            controlQueueCapacity = controlQueueCapacity,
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

    // Task 3.3I.4 Endpoint Test 1, 2, 4: Established disconnect stays quarantined until matching onDisconnected.
    @Test
    fun establishedDisconnect_remainsQuarantinedUntilMatchingOnDisconnected() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-1", displayName = "LINK-Temp-ONE", token = "1234", attemptToken = 10L)
        controller.sendPing()
        runCurrent()
        assertEquals(1L, controller.state.value.lastPingSequence)

        controller.disconnect()
        runCurrent()

        // disconnectFromEndpoint() returned, but onDisconnected has NOT arrived yet -> MUST remain quarantined!
        assertEquals(listOf("ep-1"), transport.disconnectedPeers)
        assertNull(controller.state.value.connectedPeer)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-1"))
        assertTrue(controller.state.value.statusMessage.contains("awaiting", ignoreCase = true))

        // Premature reuse with same peerId MUST be blocked.
        controller.connectToPeer(DiscoveredPeer("ep-1", "LINK-Temp-ONE"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)

        // Stale onDisconnected with wrong attemptToken MUST NOT release quarantine.
        transport.emit(TransportEvent.Disconnected("ep-1", "old disconnect", attemptToken = 9L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-1"))

        // Matching onDisconnected confirms terminal teardown and releases quarantine.
        transport.emit(TransportEvent.Disconnected("ep-1", "confirmed disconnect", attemptToken = 10L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())
    }

    @Test
    fun close_isIdempotentAndCancelsPendingTimeouts() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-pend", "LINK-Temp-PEND", "9876", isIncoming = true, attemptToken = 1L)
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
        controller.acceptPendingAuthentication("ep-ghost", 1L)
        controller.rejectPendingAuthentication("ep-ghost", 1L)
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
                PendingAuthentication("ep-ghost", "LINK-Temp-GHST", "1111", isIncoming = true, attemptToken = 1L)
            )
        )
        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-ghost", "LINK-Temp-GHST"), attemptToken = 1L, disposition = EstablishmentDisposition.MATCHED)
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

        connectPeer(transport, controller, peerId = "ep-err", displayName = "LINK-Temp-ERR", token = "5555", attemptToken = 1L)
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

        transport.emit(TransportEvent.Disconnected("ep-err", "Peer left range.", attemptToken = 1L))
        runCurrent()
        assertNull(controller.state.value.errorMessage)
        assertEquals("Peer left range.", controller.state.value.statusMessage)
        assertTrue(controller.state.value.sessionLog.any { it.isError && it.message == "Payload #99 failure." })

        connectPeer(transport, controller, peerId = "ep-err2", displayName = "LINK-Temp-ERR2", token = "6666", attemptToken = 2L)
        controller.reportNonSessionError("Permission revoked.")
        transport.emit(TransportEvent.Disconnected("ep-err2", "Peer left range.", attemptToken = 2L))
        runCurrent()
        assertEquals("Permission revoked.", controller.state.value.errorMessage)
    }

    @Test
    fun controller_preservesPingPongSessionCorrelation() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-pp", displayName = "LINK-Temp-PP", token = "7777", attemptToken = 1L)
        controller.sendPing()
        runCurrent()
        val s1Ping = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        val s1Pong = PingPongProtocol.encode(
            PrototypeMessage.Pong(s1Ping.sessionId, s1Ping.sequence, s1Ping.sentAtEpochMs, fakeClock + 5L)
        )

        controller.disconnect()
        runCurrent()
        // Terminal onDisconnected confirms teardown before ep-pp can be reused.
        transport.emit(TransportEvent.Disconnected("ep-pp", "Disconnected.", attemptToken = 1L))
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-pp", displayName = "LINK-Temp-PP", token = "8888", attemptToken = 2L)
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

    // Task 3.3I.8 Tests 1, 2, 9: PRE_INITIATION_CANCEL RPC succeeding with null token observations
    // before and after MUST retain a PRE_INITIATION_DRAIN_UNPROVEN tombstone until close/release,
    // blocking same-peer reconnect while leaving other endpoints independent.
    @Test
    fun preInitiationCancelledRequest_retainsTombstoneUntilCloseAndBlocksReuse() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-pre", "LINK-Temp-PRE"))
        runCurrent()
        assertEquals("ep-pre", controller.state.value.requestingPeerId)

        controller.disconnect()
        runCurrent()

        // Both pre-RPC and post-RPC observedAttemptToken were null -> tombstone MUST remain!
        assertEquals(listOf("ep-pre"), transport.disconnectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-pre"))
        assertTrue(
            controller.state.value.sessionLog.any { it.message.contains("PRE_INITIATION_DRAIN_UNPROVEN") }
        )
        assertEquals(PrototypeScreen.DISCOVERY, vm.uiState.value.screen)
        assertNull(vm.uiState.value.pendingAuthentication)

        // Same-peer reconnect MUST NOT call requestConnection.
        controller.connectToPeer(DiscoveredPeer("ep-pre", "LINK-Temp-PRE"))
        runCurrent()
        assertEquals(1, transport.requestConnectionCalls)
        assertTrue(controller.state.value.errorMessage?.contains("drainage is unproven", ignoreCase = true) == true)

        // Different endpoint operates independently.
        controller.connectToPeer(DiscoveredPeer("ep-other", "LINK-Temp-OTH"))
        runCurrent()
        assertEquals(2, transport.requestConnectionCalls)
        assertEquals("ep-other", controller.state.value.requestingPeerId)

        // If no delayed callback ever arrives, tombstone persists until close/release.
        controller.close()
        runCurrent()
        assertTrue(controller.state.value.isClosed)
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())
        assertEquals(1, transport.releaseCalls)
    }

    // Task 3.3I.8 Tests 3–7, 8, 10: Delayed ConnectionInitiated arriving AFTER pre-initiation RPC
    // completion upgrades the tombstone to POST_INITIATION_CANCEL, rejects explicitly, never shows
    // auth UI or permits acceptance, and releases only after BOTH reject RPC success AND matching
    // terminal callback (both completion orders tested).
    @Test
    fun delayedInitiationAfterPreInitiationTombstone_upgradesRejectsAndRequiresBothSignals() = runTest(dispatcher) {
        // Order A: reject RPC completes first, then matching terminal callback.
        val rejectGateA = CompletableDeferred<Result<Unit>>()
        val transportA = TrackingFakeTransport(rejectGateProvider = { rejectGateA })
        val controllerA = createController(transportA)
        val vmA = PrototypeViewModel(sessionController = controllerA)
        runCurrent()

        controllerA.startDiscovery()
        runCurrent()
        controllerA.connectToPeer(DiscoveredPeer("ep-d1", "LINK-Temp-D1"))
        runCurrent()
        controllerA.disconnect()
        runCurrent()
        assertTrue(controllerA.state.value.pendingCleanupPeerIds.contains("ep-d1"))

        // Delayed initiation arrives AFTER the pre-initiation RPC already succeeded.
        transportA.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-d1", "LINK-Temp-D1", "1199", isIncoming = false, attemptToken = 50L)
            )
        )
        runCurrent()

        assertEquals(listOf("ep-d1"), transportA.rejectedPeers)
        assertNull(controllerA.state.value.pendingAuthentication)
        assertNull(vmA.uiState.value.pendingAuthentication)
        assertTrue(vmA.uiState.value.screen != PrototypeScreen.AUTHENTICATION)
        assertFalse(controllerA.state.value.localAcceptedAuth)
        assertTrue(controllerA.state.value.pendingCleanupPeerIds.contains("ep-d1"))

        // Reject RPC succeeds first -> MUST stay quarantined awaiting terminal callback.
        rejectGateA.complete(Result.success(Unit))
        runCurrent()
        assertTrue(controllerA.state.value.pendingCleanupPeerIds.contains("ep-d1"))

        // Matching terminal callback completes second -> quarantine released!
        transportA.emit(TransportEvent.ConnectionRejected("ep-d1", "rejected", attemptToken = 50L))
        runCurrent()
        assertFalse(controllerA.state.value.pendingCleanupPeerIds.contains("ep-d1"))

        // Order B: matching terminal callback arrives first, then reject RPC succeeds.
        val rejectGateB = CompletableDeferred<Result<Unit>>()
        val transportB = TrackingFakeTransport(rejectGateProvider = { rejectGateB })
        val controllerB = createController(transportB)
        runCurrent()

        controllerB.startDiscovery()
        runCurrent()
        controllerB.connectToPeer(DiscoveredPeer("ep-d2", "LINK-Temp-D2"))
        runCurrent()
        controllerB.disconnect()
        runCurrent()
        transportB.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-d2", "LINK-Temp-D2", "2299", isIncoming = false, attemptToken = 60L)
            )
        )
        runCurrent()

        transportB.emit(TransportEvent.ConnectionRejected("ep-d2", "rejected", attemptToken = 60L))
        runCurrent()
        assertTrue(controllerB.state.value.pendingCleanupPeerIds.contains("ep-d2"))

        rejectGateB.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controllerB.state.value.pendingCleanupPeerIds.contains("ep-d2"))

        // Order C: terminal callback arrives first, then reject RPC fails -> remains FAILED!
        val rejectGateC = CompletableDeferred<Result<Unit>>()
        val transportC = TrackingFakeTransport(rejectGateProvider = { rejectGateC })
        val controllerC = createController(transportC)
        runCurrent()

        controllerC.startDiscovery()
        runCurrent()
        controllerC.connectToPeer(DiscoveredPeer("ep-d3", "LINK-Temp-D3"))
        runCurrent()
        controllerC.disconnect()
        runCurrent()
        transportC.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-d3", "LINK-Temp-D3", "3399", isIncoming = false, attemptToken = 70L)
            )
        )
        runCurrent()
        transportC.emit(TransportEvent.ConnectionRejected("ep-d3", "rejected", attemptToken = 70L))
        runCurrent()
        rejectGateC.complete(Result.failure(IllegalStateException("reject failed")))
        runCurrent()
        assertTrue(controllerC.state.value.pendingCleanupPeerIds.contains("ep-d3"))
        assertTrue(controllerC.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)

        controllerA.close()
        controllerB.close()
        controllerC.close()
        runCurrent()
    }

    // Task 3.3I.4 Endpoint Test 6, 7, 8: rejectConnection Task completion before ConnectionResult does NOT
    // prematurely release quarantine; failure keeps it quarantined; other peers continue independently.
    @Test
    fun rejectTaskCompletion_awaitsTerminalCallback_andKeepsQuarantineOnFailure() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-rej", "LINK-Temp-REJ", "3003", isIncoming = true, attemptToken = 5L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()

        // Task completed successfully, but terminal ConnectionRejected has NOT arrived yet!
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-rej"))

        // Duplicate initiation for the already-quarantined attempt (same token 5) stays blocked
        // without issuing a second overlapping reject RPC.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-rej", "LINK-Temp-REJ", "3003", isIncoming = true, attemptToken = 5L)
            )
        )
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertEquals(listOf("ep-rej"), transport.rejectedPeers)

        // Different endpoint ID can proceed independently!
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-other", "LINK-Temp-OTH", "7777", isIncoming = true, attemptToken = 7L)
            )
        )
        runCurrent()
        assertEquals("ep-other", controller.state.value.pendingAuthentication?.peerId)

        // Terminal ConnectionRejected for ep-rej (token 5) clears ep-rej's quarantine without touching ep-other.
        transport.emit(TransportEvent.ConnectionRejected("ep-rej", "rejected", attemptToken = 5L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-rej"))
        assertEquals("ep-other", controller.state.value.pendingAuthentication?.peerId)
    }

    @Test
    fun explicitRejectionCleanupFailure_keepsEndpointQuarantined() = runTest(dispatcher) {
        val rejectGate1 = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate1 })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-fail", "LINK-Temp-F1", "3003", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-fail"))

        rejectGate1.complete(Result.failure(IllegalStateException("reject RPC failed")))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-fail"))
        assertTrue(controller.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)

        controller.connectToPeer(DiscoveredPeer("ep-fail", "LINK-Temp-F2"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)
    }

    @Test
    fun staleConnectionEstablished_samePeerId_cannotEstablishNewAttempt() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-A1", "1111", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        advanceTimeBy(10_001L)
        runCurrent()
        // Terminal ConnectionRejected confirms timeout teardown before reuse.
        transport.emit(TransportEvent.ConnectionRejected("ep-same", "timed out", attemptToken = 1L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-A2", "2222", isIncoming = true, attemptToken = 2L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-same", "LINK-Temp-A1"), attemptToken = 1L, disposition = EstablishmentDisposition.MATCHED)
        )
        runCurrent()
        assertNull(controller.state.value.connectedPeer)
        assertEquals("2222", controller.state.value.pendingAuthentication?.authToken)
        assertTrue(transport.disconnectedPeers.isEmpty())

        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-same", "LINK-Temp-A2"), attemptToken = 2L, disposition = EstablishmentDisposition.MATCHED)
        )
        runCurrent()
        assertEquals("ep-same", controller.state.value.connectedPeer?.peerId)
    }

    // Task 3.3I.4 Endpoint Test 3: Stale lifecycle events (including onDisconnected) cannot clear newer attempt.
    @Test
    fun staleLifecycleEvents_samePeerId_cannotClearOrTerminateNewAttempt() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-NEW", "4444", isIncoming = true, attemptToken = 20L)
            )
        )
        runCurrent()

        transport.emit(TransportEvent.ConnectionRejected("ep-same", "stale reject", attemptToken = 10L))
        transport.emit(TransportEvent.ConnectionFailed("ep-same", "stale fail", attemptToken = 10L))
        transport.emit(TransportEvent.Disconnected("ep-same", "stale disconnect", attemptToken = 10L))
        transport.emit(TransportEvent.Disconnected("ep-same", "untagged disconnect", attemptToken = null))
        runCurrent()

        assertEquals("4444", controller.state.value.pendingAuthentication?.authToken)
        assertNull(controller.state.value.errorMessage)

        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-same", "LINK-Temp-NEW"), attemptToken = 20L, disposition = EstablishmentDisposition.MATCHED)
        )
        runCurrent()
        assertEquals("ep-same", controller.state.value.connectedPeer?.peerId)

        transport.emit(TransportEvent.Disconnected("ep-same", "old session dropped", attemptToken = 10L))
        runCurrent()
        assertEquals("ep-same", controller.state.value.connectedPeer?.peerId)

        transport.emit(TransportEvent.Disconnected("ep-same", "current session dropped", attemptToken = 20L))
        runCurrent()
        assertNull(controller.state.value.connectedPeer)
    }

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
        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()

        advanceTimeBy(10_001L)
        runCurrent()
        transport.emit(TransportEvent.ConnectionRejected("ep-reuse", "timed out", attemptToken = 1L))
        runCurrent()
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

    // Task 3.3I.4 Queue Test 3 & 4: Saturated controlQueue cannot drop TimeoutExpired or radio completion.
    @Test
    fun saturatedControlQueue_stillDeliversTimeoutAndRadioCompletion_andTriggersFailClosedOnOverflow() =
        runTest(dispatcher) {
            val advGate = CompletableDeferred<Result<Unit>>()
            val transport = TrackingFakeTransport(startAdvertisingGateProvider = { advGate })
            val controller = createController(transport, controlQueueCapacity = 2)
            runCurrent()

            // Start advertising (in flight on advGate).
            controller.startAdvertising()
            runCurrent()
            assertEquals(1, transport.startAdvertisingCalls)

            // Fill suspended rendezvous waiter + 2-slot buffer, then overflow on the 4th command.
            controller.reportNonSessionError("fill-rendezvous")
            controller.reportNonSessionError("fill-slot-1")
            controller.reportNonSessionError("fill-slot-2")
            controller.reportNonSessionError("fill-overflow")

            // Complete radio call while queue is saturated -> dedicated channel must still process cleanly.
            advGate.complete(Result.success(Unit))
            runCurrent()

            assertTrue(controller.state.value.controlOverflowed)
            assertFalse(controller.state.value.isAdvertising)
            assertTrue(controller.state.value.errorMessage?.contains("saturated", ignoreCase = true) == true)
        }

    // Task 3.3I.4 Queue Test 5: Adapter controlOverflowError trips fail-closed state immediately.
    @Test
    fun adapterControlOverflowError_transitionsControllerToFailClosed() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-ovf", displayName = "LINK-Temp-OVF", token = "9090", attemptToken = 1L)
        transport.triggerControlOverflow("Critical transport control buffer overflowed while delivering Disconnected.")
        runCurrent()

        assertTrue(controller.state.value.controlOverflowed)
        assertNull(controller.state.value.connectedPeer)
        assertFalse(controller.state.value.isAdvertising)
        assertFalse(controller.state.value.isDiscovering)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-ovf"))
        assertTrue(controller.state.value.errorMessage?.contains("overflowed", ignoreCase = true) == true)
    }

    // Task 3.3I.4 Queue Test 3 (explicit timeout under full controlQueue):
    @Test
    fun dedicatedTimeoutChannel_firesEvenWhenControlQueueIsBusy() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport, controlQueueCapacity = 8)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-to", "LINK-Temp-TO", "1212", isIncoming = true, attemptToken = 1L)
            )
        )
        runCurrent()
        // Queue several non-blocking commands, then advance past timeout.
        controller.reportNonSessionError("busy-1")
        controller.clearError()
        advanceTimeBy(10_001L)
        runCurrent()

        assertNull(controller.state.value.pendingAuthentication)
        assertEquals(listOf("ep-to"), transport.rejectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-to"))
    }

    // Task 3.3I.4 Queue Test 6, 7, 8: Payload overload never suppresses future notices,
    // close works while both queues are saturated, and counters stay valid (>= 0, reset on close).
    @Test
    fun payloadOverloadAndCloseUnderSaturation_keepCountersValidAndPreserveLifecycle() = runTest(dispatcher) {
        val transport = TrackingFakeTransport(extraBufferCapacity = 128)
        val maxEvents = 4
        val maxBytes = 64L
        val controller = createController(
            transport = transport,
            controlQueueCapacity = 16,
            maxQueuedPayloadEvents = maxEvents,
            maxQueuedPayloadBytes = maxBytes,
        )
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-sat", displayName = "LINK-Temp-SAT", token = "8080", attemptToken = 1L)

        // Burst 1 overflows payload queue.
        val payload = ByteArray(16) { 0x41 }
        repeat(20) { idx ->
            transport.tryEmit(TransportEvent.BytesReceived("ep-sat", idx.toLong(), payload))
        }
        runCurrent()
        val droppedAfterBurst1 = controller.state.value.droppedPayloadCount
        assertTrue(droppedAfterBurst1 > 0L)
        assertTrue(controller.queuedPayloadCount >= 0)
        assertTrue(controller.queuedPayloadBytes >= 0L)

        // Burst 2 must STILL report overload (never permanently suppressed!).
        repeat(20) { idx ->
            transport.tryEmit(TransportEvent.BytesReceived("ep-sat", 100L + idx, payload))
        }
        // Close immediately while both queues are receiving traffic.
        controller.close()
        runCurrent()

        assertTrue(controller.state.value.isClosed)
        assertEquals(1, transport.releaseCalls)
        assertEquals(0, controller.queuedPayloadCount)
        assertEquals(0L, controller.queuedPayloadBytes)
        assertTrue(controller.state.value.droppedPayloadCount >= droppedAfterBurst1)
    }

    // Task 3.3I.4 Part 6: Rapid Start/Stop/Start/Stop + connection cleanup racing with user start.
    @Test
    fun rapidAdvertisingStartStopSequence_preservesLatestUserIntent() = runTest(dispatcher) {
        val startGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(startAdvertisingGateProvider = { startGate })
        val controller = createController(transport)
        runCurrent()

        controller.startAdvertising()
        controller.stopAdvertising()
        controller.startAdvertising()
        controller.stopAdvertising()
        runCurrent()

        assertEquals(1, transport.startAdvertisingCalls)
        assertFalse(controller.state.value.isAdvertising)

        startGate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.state.value.isAdvertising)
        assertEquals(1, transport.stopAdvertisingCalls)
    }

    @Test
    fun stopThenStartOrdering_andConnectionCleanup_preserveLatestUserIntent() = runTest(dispatcher) {
        val stopAdvGate = CompletableDeferred<Unit>()
        val transport = TrackingFakeTransport(stopAdvertisingGateProvider = { stopAdvGate })
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-seq", displayName = "LINK-Temp-SEQ", token = "3232", attemptToken = 1L)
        assertEquals(1, transport.stopAdvertisingCalls)
        assertFalse(controller.state.value.isAdvertising)

        controller.startAdvertising()
        runCurrent()
        assertEquals(0, transport.startAdvertisingCalls)

        stopAdvGate.complete(Unit)
        runCurrent()
        assertEquals(1, transport.startAdvertisingCalls)
        assertTrue(controller.state.value.isAdvertising)
    }

    @Test
    fun concurrentCommandsFromMultipleThreads_serializeCleanly() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-mt", displayName = "LINK-Temp-MT", token = "6060", attemptToken = 1L)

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

        controller.close()
        runCurrent()
        assertEquals(1, transport.releaseCalls)
        assertEquals(0, transport.activeCollectorCount)
    }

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
        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()

        assertNull(controller.state.value.errorMessage)
    }

    // Task 3.3I.5 Tests 1–5 & 7: Adapter observed onConnectionInitiated BEFORE controller processed it,
    // timeout runs first -> endpoint MUST remain quarantined until matching terminal callback (never released on void disconnect).
    @Test
    fun timeoutBeforeQueuedConnectionInitiated_keepsQuarantineUsingAdapterObservedToken() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-race", "LINK-Temp-RACE"))
        runCurrent()
        assertEquals("ep-race", controller.state.value.requestingPeerId)

        // Simulate adapter observing onConnectionInitiated (assigns token 42) right before timeout fires,
        // WITHOUT letting SessionController dequeue ConnectionInitiated first!
        transport.setObservedAttemptToken("ep-race", 42L)
        advanceTimeBy(10_001L)
        runCurrent()

        // Timeout ran while activeAttempt was still OUTGOING_REQUEST, yet adapter observed token 42 ->
        // disconnectFromEndpoint() returned, and ep-race MUST remain quarantined!
        assertEquals(listOf("ep-race"), transport.disconnectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-race"))
        assertTrue(
            controller.state.value.sessionLog.any { it.message.contains("token=42") }
        )

        // Delayed ConnectionInitiated (token 42) arrives now -> MUST be ignored by quarantine.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-race", "LINK-Temp-RACE", "4242", isIncoming = false, attemptToken = 42L)
            )
        )
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)

        // Same-peer reconnect is blocked while quarantine is unresolved.
        controller.connectToPeer(DiscoveredPeer("ep-race", "LINK-Temp-RACE"))
        runCurrent()
        assertEquals(1, transport.requestConnectionCalls)

        // Stale terminal callback (wrong token) does NOT release quarantine.
        transport.emit(TransportEvent.Disconnected("ep-race", "stale", attemptToken = 41L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-race"))

        // Matching terminal callback (token 42) releases quarantine cleanly.
        transport.clearObservedAttemptToken("ep-race")
        transport.emit(TransportEvent.Disconnected("ep-race", "confirmed", attemptToken = 42L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-race"))
    }

    // Task 3.3I.5 Test 7: Failed disconnect RPC on pre-initiation cancel keeps endpoint quarantined.
    @Test
    fun preInitiationDisconnectFailure_keepsEndpointQuarantined() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val transport = TrackingFakeTransport(
            disconnectGateProvider = { disconnectGate },
            throwOnDisconnect = true,
        )
        val controller = createController(transport)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-df", "LINK-Temp-DF"))
        runCurrent()

        controller.disconnect()
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-df"))

        disconnectGate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-df"))
        assertTrue(controller.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)
    }

    // Task 3.3I.5 Tests 8–12: Competing endpoints while connected or authenticating are quarantined
    // until terminal callback, leaving the unrelated active peer session unaffected.
    @Test
    fun competingEndpoints_areQuarantinedUntilTerminalCallback_withoutAffectingActivePeer() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        // Case A: Peer A is CONNECTED, competing Peer B initiates.
        connectPeer(transport, controller, peerId = "ep-a", displayName = "LINK-Temp-A", token = "1111", attemptToken = 1L)
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-b", "LINK-Temp-B", "2222", isIncoming = true, attemptToken = 20L)
            )
        )
        runCurrent()

        // Peer B reject Task completed, but terminal ConnectionRejected has NOT arrived -> stays quarantined!
        assertEquals(listOf("ep-b"), transport.rejectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-b"))
        // Peer A stays completely unaffected.
        assertEquals("ep-a", controller.state.value.connectedPeer?.peerId)

        // Duplicate initiation for Peer B (same token 20) stays blocked without a duplicate reject RPC.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-b", "LINK-Temp-B", "2222", isIncoming = true, attemptToken = 20L)
            )
        )
        runCurrent()
        assertEquals(listOf("ep-b"), transport.rejectedPeers)
        assertEquals("ep-a", controller.state.value.connectedPeer?.peerId)

        // Terminal ConnectionRejected for Peer B (token 20) clears only Peer B's quarantine.
        transport.emit(TransportEvent.ConnectionRejected("ep-b", "rejected", attemptToken = 20L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-b"))
        assertEquals("ep-a", controller.state.value.connectedPeer?.peerId)

        // Disconnect Peer A and confirm.
        controller.disconnect()
        runCurrent()
        transport.emit(TransportEvent.Disconnected("ep-a", "done", attemptToken = 1L))
        runCurrent()

        // Case B: Peer C is AUTHENTICATING, competing Peer D initiates.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-c", "LINK-Temp-C", "4444", isIncoming = true, attemptToken = 30L)
            )
        )
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-d", "LINK-Temp-D", "5555", isIncoming = true, attemptToken = 40L)
            )
        )
        runCurrent()

        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))
        assertEquals("ep-c", controller.state.value.pendingAuthentication?.peerId)
        assertEquals("4444", controller.state.value.pendingAuthentication?.authToken)

        // Stale terminal callback for Peer D (wrong token) does NOT release quarantine.
        transport.emit(TransportEvent.ConnectionRejected("ep-d", "stale", attemptToken = 39L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))

        // Matching terminal callback releases Peer D without touching Peer C.
        transport.emit(TransportEvent.ConnectionRejected("ep-d", "rejected", attemptToken = 40L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))
        assertEquals("ep-c", controller.state.value.pendingAuthentication?.peerId)
    }

    // Task 3.3I.5 Tests 13–16: Stale ConnectionEstablished triggers tracked quarantine cleanup,
    // blocks same-peer overlap, cannot harm a newer session, and releases only on matching callback.
    @Test
    fun staleConnectionEstablished_triggersTrackedQuarantineCleanup() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        // Unmatched stale ConnectionEstablished arrives while idle.
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer("ep-stale", "LINK-Temp-STALE"),
                attemptToken = 77L,
                disposition = EstablishmentDisposition.MATCHED,
            )
        )
        runCurrent()

        assertEquals(listOf("ep-stale"), transport.disconnectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-stale"))
        assertNull(controller.state.value.connectedPeer)

        // Same-peer attempt MUST be blocked while stale cleanup is unresolved.
        controller.connectToPeer(DiscoveredPeer("ep-stale", "LINK-Temp-STALE"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)

        // Different peer can connect cleanly while ep-stale is quarantined.
        connectPeer(transport, controller, peerId = "ep-fresh", displayName = "LINK-Temp-FRESH", token = "8888", attemptToken = 88L)

        // Stale disconnect with wrong token does NOT clear ep-stale quarantine or touch ep-fresh.
        transport.emit(TransportEvent.Disconnected("ep-stale", "wrong token", attemptToken = 76L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-stale"))
        assertEquals("ep-fresh", controller.state.value.connectedPeer?.peerId)

        // Matching disconnect releases ONLY ep-stale's quarantine; ep-fresh remains connected.
        transport.emit(TransportEvent.Disconnected("ep-stale", "confirmed", attemptToken = 77L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-stale"))
        assertEquals("ep-fresh", controller.state.value.connectedPeer?.peerId)
    }

    // Task 3.3I.5 Test 18: Radio start operations wait for explicit collector readiness.
    @Test
    fun radioOperations_waitForEventCollectorReadiness() = runTest(dispatcher) {
        val transport = TrackingFakeTransport(initialCollectorReady = false)
        val controller = createController(transport)
        runCurrent()

        controller.startAdvertising()
        controller.startDiscovery()
        runCurrent()
        // Not started before collector readiness is confirmed.
        assertEquals(0, transport.startAdvertisingCalls)
        assertEquals(0, transport.startDiscoveryCalls)
        assertFalse(controller.state.value.isAdvertising)
        assertFalse(controller.state.value.isDiscovering)

        // Once collector reports ready, deferred intents launch cleanly.
        transport.setCollectorReady(true)
        runCurrent()
        assertEquals(1, transport.startAdvertisingCalls)
        assertEquals(1, transport.startDiscoveryCalls)
        assertTrue(controller.state.value.isAdvertising)
        assertTrue(controller.state.value.isDiscovering)
    }

    // Task 3.3I.6 Tests 1–7: Late ConnectionInitiated during pending PRE_INITIATION_CANCEL upgrades
    // cleanup to POST_INITIATION_CANCEL, explicitly rejects, never shows auth UI, ignores old cancel
    // RPC completion, and stays quarantined until matching terminal callback.
    @Test
    fun lateConnectionInitiatedDuringPreInitiationCancel_upgradesAndRejectsExplicitly() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val transport = TrackingFakeTransport(disconnectGateProvider = { disconnectGate })
        val controller = createController(transport)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-late-init", "LINK-Temp-LI"))
        runCurrent()

        // Start PRE_INITIATION_CANCEL (disconnectFromEndpoint suspended on disconnectGate).
        controller.disconnect()
        runCurrent()
        assertEquals(listOf("ep-late-init"), transport.disconnectedPeers)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-late-init"))

        // Late ConnectionInitiated (token 91) arrives while PRE_INITIATION_CANCEL is pending!
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-late-init", "LINK-Temp-LI", "9191", isIncoming = false, attemptToken = 91L)
            )
        )
        runCurrent()

        // MUST upgrade, reject explicitly, NEVER show auth UI, and stay quarantined.
        assertEquals(listOf("ep-late-init"), transport.rejectedPeers)
        assertNull(controller.state.value.pendingAuthentication)
        assertFalse(controller.state.value.localAcceptedAuth)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-late-init"))
        assertTrue(
            controller.state.value.sessionLog.any {
                it.message.contains("upgraded to POST_INITIATION_CANCEL") && it.message.contains("token=91")
            }
        )

        // Old PRE_INITIATION_CANCEL disconnect RPC finishes -> MUST NOT release upgraded quarantine!
        disconnectGate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-late-init"))

        // Same-peer reconnect stays blocked until matching terminal callback.
        controller.connectToPeer(DiscoveredPeer("ep-late-init", "LINK-Temp-LI"))
        runCurrent()
        assertEquals(1, transport.requestConnectionCalls)

        // Stale terminal callback (wrong token) does NOT clear quarantine.
        transport.emit(TransportEvent.ConnectionRejected("ep-late-init", "stale", attemptToken = 90L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-late-init"))

        // Matching terminal callback (token 91) releases quarantine cleanly.
        transport.emit(TransportEvent.ConnectionRejected("ep-late-init", "rejected", attemptToken = 91L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-late-init"))
    }

    // Task 3.3I.6 Test 16: Conflicting initiation token during quarantine fails closed as AMBIGUOUS_BLOCKED.
    @Test
    fun conflictingInitiationTokenDuringQuarantine_marksAmbiguousBlockedFailClosed() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-amb", "LINK-Temp-AMB", "1111", isIncoming = true, attemptToken = 10L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb"))

        // Conflicting token 11 arrives while token 10 cleanup is unresolved -> AMBIGUOUS_BLOCKED!
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-amb", "LINK-Temp-AMB2", "2222", isIncoming = true, attemptToken = 11L)
            )
        )
        runCurrent()
        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.errorMessage?.contains("AMBIGUOUS_BLOCKED") == true)

        // Even terminal callback for token 10 MUST NOT clear an AMBIGUOUS_BLOCKED endpoint.
        transport.emit(TransportEvent.ConnectionRejected("ep-amb", "old rejected", attemptToken = 10L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb"))
    }

    // Task 3.3I.6 Test 18: A transport that does NOT override isEventCollectorReady inherits false
    // and cannot start advertising, discovery, or connecting.
    @Test
    fun transportWithoutExplicitReadiness_inheritsFailSafeFalseAndBlocksOperations() = runTest(dispatcher) {
        val defaultReadinessTransport = object : LocalTransport {
            override val transportLabel: String = "Default Readiness Transport"
            private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 8)
            override val events: Flow<TransportEvent> = _events
            var startAdvCalls = 0
            var startDiscCalls = 0
            var connectCalls = 0
            override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
            override suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit> {
                startAdvCalls++
                return Result.success(Unit)
            }
            override suspend fun stopAdvertising() = Unit
            override suspend fun startDiscovery(serviceId: String): Result<Unit> {
                startDiscCalls++
                return Result.success(Unit)
            }
            override suspend fun stopDiscovery() = Unit
            override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> {
                connectCalls++
                return Result.success(Unit)
            }
            override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
            override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
            override suspend fun sendBytes(peerId: String, bytes: ByteArray) = Result.success(1L)
            override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) = Unit
            override fun release() = Unit
        }
        assertFalse(defaultReadinessTransport.isEventCollectorReady.value)

        val controller = SessionController(
            transport = defaultReadinessTransport,
            serviceId = "dev.projectlink.test",
            localDisplayName = "LINK-Temp-SAFE",
            dispatcher = dispatcher,
        )
        runCurrent()

        controller.startAdvertising()
        controller.startDiscovery()
        controller.connectToPeer(DiscoveredPeer("ep-x", "LINK-Temp-X"))
        runCurrent()

        assertEquals(0, defaultReadinessTransport.startAdvCalls)
        assertEquals(0, defaultReadinessTransport.startDiscCalls)
        assertEquals(0, defaultReadinessTransport.connectCalls)
        assertFalse(controller.state.value.isAdvertising)
        assertFalse(controller.state.value.isDiscovering)

        controller.close()
        runCurrent()
    }

    // Task 3.3I.7 Tests 1, 2, 4: Terminal ConnectionRejected arriving BEFORE rejectConnection Task
    // completes keeps endpoint quarantined until BOTH signals succeed.
    @Test
    fun rejectTerminalBeforeTaskCompletion_staysQuarantinedUntilBothSignalsSatisfied() = runTest(dispatcher) {
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-2sig-rej", "LINK-Temp-R", "1234", isIncoming = true, attemptToken = 5L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-rej"))

        // Terminal ConnectionRejected arrives FIRST while rejectConnection Task is still suspended!
        transport.emit(TransportEvent.ConnectionRejected("ep-2sig-rej", "rejected", attemptToken = 5L))
        runCurrent()

        // MUST remain quarantined awaiting Task completion!
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-rej"))
        assertTrue(
            controller.state.value.sessionLog.any {
                it.message.contains("remaining cleanup operation", ignoreCase = true)
            }
        )

        // Same-peer reconnect MUST remain blocked before Task completes.
        controller.connectToPeer(DiscoveredPeer("ep-2sig-rej", "LINK-Temp-R"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)

        // Now Task succeeds -> BOTH conditions satisfied -> quarantine released!
        rejectGate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-rej"))
    }

    // Task 3.3I.7 Test 5: Reject Task failing AFTER terminal callback MUST retain quarantine as FAILED.
    @Test
    fun rejectTaskFailureAfterTerminalCallback_retainsQuarantineFailed() = runTest(dispatcher) {
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-2sig-fail", "LINK-Temp-F", "2345", isIncoming = true, attemptToken = 6L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()

        // Terminal callback arrives first.
        transport.emit(TransportEvent.ConnectionRejected("ep-2sig-fail", "rejected", attemptToken = 6L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-fail"))

        // Task subsequently fails -> MUST stay quarantined as FAILED!
        rejectGate.complete(Result.failure(IllegalStateException("reject RPC failed")))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-fail"))
        assertTrue(controller.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)

        controller.connectToPeer(DiscoveredPeer("ep-2sig-fail", "LINK-Temp-F"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)
    }

    // Task 3.3I.7 Tests 6 & 7: Disconnected arriving BEFORE disconnectFromPeer completes stays
    // quarantined until disconnect RPC also completes.
    @Test
    fun disconnectCallbackBeforeRpcCompletion_staysQuarantinedUntilBothSatisfied() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val transport = TrackingFakeTransport(disconnectGateProvider = { disconnectGate })
        val controller = createController(transport)
        runCurrent()

        connectPeer(transport, controller, peerId = "ep-2sig-dc", displayName = "LINK-Temp-DC", token = "3456", attemptToken = 7L)
        controller.disconnect()
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-dc"))

        // onDisconnected arrives BEFORE disconnectFromPeer returns -> MUST stay quarantined!
        transport.emit(TransportEvent.Disconnected("ep-2sig-dc", "disconnected", attemptToken = 7L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-dc"))

        // Completing disconnect RPC satisfies the second signal -> releases quarantine!
        disconnectGate.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-2sig-dc"))
    }

    // Task 3.3I.7 Test 11: Conflicting newer terminal callback token during cleanup marks AMBIGUOUS_BLOCKED.
    @Test
    fun conflictingNewerTerminalCallbackTokenDuringCleanup_marksAmbiguousBlocked() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-amb-term", "LINK-Temp-AT", "4567", isIncoming = true, attemptToken = 10L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-term"))

        // Strictly newer token 11 arrives while cleaning up token 10 -> AMBIGUOUS_BLOCKED!
        transport.emit(TransportEvent.ConnectionRejected("ep-amb-term", "newer token?", attemptToken = 11L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-term"))
        assertTrue(controller.state.value.errorMessage?.contains("AMBIGUOUS_BLOCKED") == true)

        // Even original token 10 arriving afterwards MUST NOT clear AMBIGUOUS_BLOCKED.
        transport.emit(TransportEvent.ConnectionRejected("ep-amb-term", "original rejected", attemptToken = 10L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-term"))
    }

    // Task 3.3I.7 Test 12: Closing controller while cleanup RPC and terminal callback are pending shuts down cleanly.
    @Test
    fun closeWhileCleanupRpcAndCallbackPending_shutsDownCleanly() = runTest(dispatcher) {
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-close-clean", "LINK-Temp-CC", "5678", isIncoming = true, attemptToken = 12L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-close-clean"))

        controller.close()
        runCurrent()
        assertTrue(controller.state.value.isClosed)
        assertTrue(controller.state.value.pendingCleanupPeerIds.isEmpty())
        assertEquals(1, transport.releaseCalls)

        // Late RPC completion after close must be harmless.
        rejectGate.complete(Result.success(Unit))
        runCurrent()
        assertTrue(controller.state.value.isClosed)
        assertEquals(1, transport.releaseCalls)
    }

    // Task 3.3I.9 Test A: Old PRE_INIT_DISCONNECT still in flight during upgrade to POST_INITIATION_CANCEL.
    // Completing the newer LATE_INIT_REJECT + matching terminal callback MUST NOT release quarantine
    // while the original disconnect is still pending; quarantine clears ONLY after old disconnect succeeds too.
    @Test
    fun upgradeLineage_oldDisconnectStillInFlight_blocksUntilAllOpsAndTerminalComplete() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(
            rejectGateProvider = { rejectGate },
            disconnectGateProvider = { disconnectGate },
        )
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-a", "LINK-Temp-A"))
        runCurrent()

        // Start PRE_INIT_DISCONNECT (suspended on disconnectGate).
        controller.disconnect()
        runCurrent()
        assertEquals(listOf("ep-a" to null), transport.disconnectCalls)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-a"))

        // Upgrade via late ConnectionInitiated while old disconnect is still in flight.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-a", "LINK-Temp-A", "1010", isIncoming = false, attemptToken = 101L)
            )
        )
        runCurrent()
        assertEquals(listOf("ep-a" to 101L), transport.rejectCalls)
        assertNull(controller.state.value.pendingAuthentication)
        assertNull(vm.uiState.value.pendingAuthentication)
        assertNull(vm.uiState.value.connectedPeer)
        assertTrue(vm.uiState.value.screen != PrototypeScreen.AUTHENTICATION)

        // Complete newer reject AND matching terminal callback FIRST -> MUST stay quarantined!
        rejectGate.complete(Result.success(Unit))
        runCurrent()
        transport.emit(TransportEvent.ConnectionRejected("ep-a", "rejected", attemptToken = 101L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-a"))
        assertTrue(
            controller.state.value.sessionLog.any {
                it.message.contains("remaining cleanup operation", ignoreCase = true)
            }
        )

        // Same-peer requestConnection MUST NOT be invoked while old disconnect is still in flight.
        controller.connectToPeer(DiscoveredPeer("ep-a", "LINK-Temp-A"))
        runCurrent()
        assertEquals(1, transport.requestConnectionCalls)

        // Completing old disconnect finishes the final signal -> quarantine released!
        disconnectGate.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-a"))
        controller.close()
        runCurrent()
    }

    // Task 3.3I.9 Test B: Original PRE_INIT_DISCONNECT fails AFTER newer reject + terminal succeeded.
    // Quarantine MUST remain FAILED until close() and surface the error to both controller and ViewModel.
    @Test
    fun upgradeLineage_oldDisconnectFailsAfterNewerSuccess_retainsFailedQuarantine() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(
            rejectGateProvider = { rejectGate },
            disconnectGateProvider = { disconnectGate },
            throwOnDisconnect = true,
        )
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-b", "LINK-Temp-B"))
        runCurrent()
        controller.disconnect()
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-b", "LINK-Temp-B", "2020", isIncoming = false, attemptToken = 202L)
            )
        )
        runCurrent()

        rejectGate.complete(Result.success(Unit))
        runCurrent()
        transport.emit(TransportEvent.ConnectionRejected("ep-b", "rejected", attemptToken = 202L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-b"))

        // Old disconnect fails now -> FAILED quarantine MUST remain!
        disconnectGate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-b"))
        assertTrue(controller.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)
        assertTrue(vm.uiState.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)

        controller.connectToPeer(DiscoveredPeer("ep-b", "LINK-Temp-B"))
        runCurrent()
        assertEquals(1, transport.requestConnectionCalls)
        controller.close()
        runCurrent()
    }

    // Task 3.3I.9 Test C: Original PRE_INIT_DISCONNECT completes BEFORE newer LATE_INIT_REJECT.
    // Endpoint MUST stay quarantined until newer reject AND matching terminal both complete.
    @Test
    fun upgradeLineage_oldDisconnectCompletesBeforeNewerReject_awaitsBothRejectAndTerminal() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(
            rejectGateProvider = { rejectGate },
            disconnectGateProvider = { disconnectGate },
        )
        val controller = createController(transport)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-c", "LINK-Temp-C"))
        runCurrent()
        controller.disconnect()
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-c", "LINK-Temp-C", "3030", isIncoming = false, attemptToken = 303L)
            )
        )
        runCurrent()

        // Old disconnect succeeds FIRST -> still quarantined awaiting reject + terminal.
        disconnectGate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-c"))

        // Terminal arrives second -> still quarantined awaiting reject RPC.
        transport.emit(TransportEvent.ConnectionRejected("ep-c", "rejected", attemptToken = 303L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-c"))

        // Newer reject RPC succeeds last -> released!
        rejectGate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-c"))
        controller.close()
        runCurrent()
    }

    // Task 3.3I.9 Test D: Late ConnectionEstablished during POST_INITIATION_CANCEL (even after an
    // earlier ConnectionRejected already marked terminalConfirmed = true) MUST never create a
    // connected session/UI/ping-pong, MUST schedule a tracked disconnect, MUST invalidate prior
    // terminal confirmation, and MUST require fresh Disconnected + all ops before releasing.
    @Test
    fun lateConnectionEstablishedDuringPostInitiationCancel_invalidatesTerminalAndDisconnectsTracked() =
        runTest(dispatcher) {
            val preDisconnectGate = CompletableDeferred<Unit>()
            val rejectGate = CompletableDeferred<Result<Unit>>()
            val lateDisconnectGate = CompletableDeferred<Unit>()
            val disconnectGates = ArrayDeque(listOf(preDisconnectGate, lateDisconnectGate))
            val transport = TrackingFakeTransport(
                rejectGateProvider = { rejectGate },
                disconnectGateProvider = { disconnectGates.removeFirstOrNull() },
            )
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            controller.startDiscovery()
            runCurrent()
            controller.connectToPeer(DiscoveredPeer("ep-d", "LINK-Temp-D"))
            runCurrent()
            controller.disconnect()
            runCurrent()

            transport.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-d", "LINK-Temp-D", "4040", isIncoming = false, attemptToken = 404L)
                )
            )
            runCurrent()

            // Earlier ConnectionRejected confirms terminal while ops are still pending.
            transport.emit(TransportEvent.ConnectionRejected("ep-d", "rejected", attemptToken = 404L))
            runCurrent()
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))

            // Unexpected late ConnectionEstablished arrives for the same token 404L!
            transport.emit(
                TransportEvent.ConnectionEstablished(ConnectedPeer("ep-d", "LINK-Temp-D"), attemptToken = 404L, disposition = EstablishmentDisposition.MATCHED)
            )
            runCurrent()

            // MUST NOT expose connected peer, auth UI, or allow ping/pong.
            assertNull(controller.state.value.connectedPeer)
            assertNull(vm.uiState.value.connectedPeer)
            assertNull(vm.uiState.value.pendingAuthentication)
            assertTrue(vm.uiState.value.screen != PrototypeScreen.CONNECTED)
            controller.sendPing()
            runCurrent()
            assertEquals(0, transport.sentPayloads.size)

            // Tracked disconnect MUST have been scheduled with expectedAttemptToken = 404L.
            assertEquals(listOf("ep-d" to null, "ep-d" to 404L), transport.disconnectCalls)
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))

            // Completing all three ops (pre-disconnect, reject, late-disconnect) MUST STILL stay
            // quarantined because prior terminalConfirmed was invalidated!
            preDisconnectGate.complete(Unit)
            rejectGate.complete(Result.success(Unit))
            lateDisconnectGate.complete(Unit)
            runCurrent()
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))

            // ConnectionRejected must NOT satisfy ESTABLISHED_DISCONNECT; only Disconnected does.
            transport.emit(TransportEvent.ConnectionRejected("ep-d", "not enough", attemptToken = 404L))
            runCurrent()
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))

            // Same-peer requestConnection stays blocked.
            controller.connectToPeer(DiscoveredPeer("ep-d", "LINK-Temp-D"))
            runCurrent()
            assertEquals(1, transport.requestConnectionCalls)

            // Fresh Disconnected for 404L releases quarantine cleanly.
            transport.emit(TransportEvent.Disconnected("ep-d", "disconnected", attemptToken = 404L))
            runCurrent()
            assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-d"))
            controller.close()
            runCurrent()
        }

    // Task 3.3I.9 Test E: Late ConnectionEstablished during PRE_INITIATION_DRAIN_UNPROVEN.
    // Non-null token schedules tracked disconnect; null token fails closed as AMBIGUOUS_BLOCKED.
    @Test
    fun lateConnectionEstablishedDuringPreInitiationDrainUnproven_disconnectsOrBlocksAmbiguous() =
        runTest(dispatcher) {
            // Case E1: Non-null attemptToken -> tracked disconnect without auth/connected UI.
            val disconnectGates = ArrayDeque<CompletableDeferred<Unit>>()
            val secondDisconnectGate = CompletableDeferred<Unit>()
            val transportE1 = TrackingFakeTransport(
                disconnectGateProvider = { disconnectGates.removeFirstOrNull() },
            )
            val controllerE1 = createController(transportE1)
            val vmE1 = PrototypeViewModel(sessionController = controllerE1)
            runCurrent()

            controllerE1.startDiscovery()
            runCurrent()
            controllerE1.connectToPeer(DiscoveredPeer("ep-e1", "LINK-Temp-E1"))
            runCurrent()
            controllerE1.disconnect()
            runCurrent()
            assertTrue(controllerE1.state.value.pendingCleanupPeerIds.contains("ep-e1"))
            assertTrue(controllerE1.state.value.sessionLog.any { it.message.contains("PRE_INITIATION_DRAIN_UNPROVEN") })

            disconnectGates.add(secondDisconnectGate)
            transportE1.emit(
                TransportEvent.ConnectionEstablished(ConnectedPeer("ep-e1", "LINK-Temp-E1"), attemptToken = 505L, disposition = EstablishmentDisposition.MATCHED)
            )
            runCurrent()
            assertNull(controllerE1.state.value.connectedPeer)
            assertNull(vmE1.uiState.value.connectedPeer)
            assertNull(vmE1.uiState.value.pendingAuthentication)
            assertEquals(listOf("ep-e1" to null, "ep-e1" to 505L), transportE1.disconnectCalls)
            assertTrue(controllerE1.state.value.pendingCleanupPeerIds.contains("ep-e1"))

            secondDisconnectGate.complete(Unit)
            runCurrent()
            assertTrue(controllerE1.state.value.pendingCleanupPeerIds.contains("ep-e1"))
            transportE1.emit(TransportEvent.Disconnected("ep-e1", "disconnected", attemptToken = 505L))
            runCurrent()
            assertFalse(controllerE1.state.value.pendingCleanupPeerIds.contains("ep-e1"))

            // Case E2: Null attemptToken -> AMBIGUOUS_BLOCKED until close(), no disconnect sent.
            val transportE2 = TrackingFakeTransport()
            val controllerE2 = createController(transportE2)
            val vmE2 = PrototypeViewModel(sessionController = controllerE2)
            runCurrent()

            controllerE2.startDiscovery()
            runCurrent()
            controllerE2.connectToPeer(DiscoveredPeer("ep-e2", "LINK-Temp-E2"))
            runCurrent()
            controllerE2.disconnect()
            runCurrent()
            assertEquals(1, transportE2.disconnectCalls.size)

            transportE2.emit(
                TransportEvent.ConnectionEstablished(ConnectedPeer("ep-e2", "LINK-Temp-E2"), attemptToken = null, disposition = EstablishmentDisposition.MATCHED)
            )
            runCurrent()
            assertNull(controllerE2.state.value.connectedPeer)
            assertNull(vmE2.uiState.value.connectedPeer)
            assertNull(vmE2.uiState.value.pendingAuthentication)
            assertEquals(1, transportE2.disconnectCalls.size)
            assertTrue(controllerE2.state.value.errorMessage?.contains("AMBIGUOUS_BLOCKED") == true)
            assertTrue(vmE2.uiState.value.errorMessage?.contains("AMBIGUOUS_BLOCKED") == true)
            assertTrue(controllerE2.state.value.pendingCleanupPeerIds.contains("ep-e2"))

            transportE2.emit(TransportEvent.Disconnected("ep-e2", "disconnected", attemptToken = null))
            runCurrent()
            assertTrue(controllerE2.state.value.pendingCleanupPeerIds.contains("ep-e2"))

            controllerE2.close()
            runCurrent()
            assertTrue(controllerE2.state.value.isClosed)
            assertTrue(controllerE2.state.value.pendingCleanupPeerIds.isEmpty())
            controllerE1.close()
            runCurrent()
        }

    // Task 3.3I.9 Test G: Additional operation orderings — terminal before both ops,
    // old op fails after newer op succeeded, stale completion after new lifecycle, and close()
    // while both upgrade ops are pending.
    @Test
    fun upgradeLineage_terminalBeforeBoth_oldFailureAfterNewSuccess_andCloseDuringPendingOps() =
        runTest(dispatcher) {
            // G1: Terminal arrives BEFORE both ops; old disconnect completes, then new reject completes.
            val dcG1 = CompletableDeferred<Unit>()
            val rejG1 = CompletableDeferred<Result<Unit>>()
            val tG1 = TrackingFakeTransport(
                rejectGateProvider = { rejG1 },
                disconnectGateProvider = { dcG1 },
            )
            val cG1 = createController(tG1)
            runCurrent()
            cG1.startDiscovery()
            runCurrent()
            cG1.connectToPeer(DiscoveredPeer("ep-g1", "LINK-Temp-G1"))
            runCurrent()
            cG1.disconnect()
            runCurrent()
            tG1.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-g1", "LINK-Temp-G1", "6060", isIncoming = false, attemptToken = 606L)
                )
            )
            runCurrent()
            tG1.emit(TransportEvent.ConnectionRejected("ep-g1", "early terminal", attemptToken = 606L))
            runCurrent()
            assertTrue(cG1.state.value.pendingCleanupPeerIds.contains("ep-g1"))
            dcG1.complete(Unit)
            runCurrent()
            assertTrue(cG1.state.value.pendingCleanupPeerIds.contains("ep-g1"))
            rejG1.complete(Result.success(Unit))
            runCurrent()
            assertFalse(cG1.state.value.pendingCleanupPeerIds.contains("ep-g1"))

            // G2: New reject succeeds first, then old disconnect fails (no terminal yet) -> FAILED retained
            // even after terminal subsequently arrives; new lifecycle on another peer still unaffected.
            val dcG2 = CompletableDeferred<Unit>()
            val rejG2 = CompletableDeferred<Result<Unit>>()
            val tG2 = TrackingFakeTransport(
                rejectGateProvider = { rejG2 },
                disconnectGateProvider = { dcG2 },
                throwOnDisconnect = true,
            )
            val cG2 = createController(tG2)
            runCurrent()
            cG2.startDiscovery()
            runCurrent()
            cG2.connectToPeer(DiscoveredPeer("ep-g2", "LINK-Temp-G2"))
            runCurrent()
            cG2.disconnect()
            runCurrent()
            tG2.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-g2", "LINK-Temp-G2", "7070", isIncoming = false, attemptToken = 707L)
                )
            )
            runCurrent()
            rejG2.complete(Result.success(Unit))
            runCurrent()
            dcG2.complete(Unit)
            runCurrent()
            assertTrue(cG2.state.value.pendingCleanupPeerIds.contains("ep-g2"))
            assertTrue(cG2.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)
            tG2.emit(TransportEvent.ConnectionRejected("ep-g2", "late terminal", attemptToken = 707L))
            runCurrent()
            assertTrue(cG2.state.value.pendingCleanupPeerIds.contains("ep-g2"))

            // G3: close() while both PRE_INIT_DISCONNECT and LATE_INIT_REJECT are pending.
            val dcG3 = CompletableDeferred<Unit>()
            val rejG3 = CompletableDeferred<Result<Unit>>()
            val tG3 = TrackingFakeTransport(
                rejectGateProvider = { rejG3 },
                disconnectGateProvider = { dcG3 },
            )
            val cG3 = createController(tG3)
            runCurrent()
            cG3.startDiscovery()
            runCurrent()
            cG3.connectToPeer(DiscoveredPeer("ep-g3", "LINK-Temp-G3"))
            runCurrent()
            cG3.disconnect()
            runCurrent()
            tG3.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-g3", "LINK-Temp-G3", "8080", isIncoming = false, attemptToken = 808L)
                )
            )
            runCurrent()
            cG3.close()
            runCurrent()
            assertTrue(cG3.state.value.isClosed)
            assertTrue(cG3.state.value.pendingCleanupPeerIds.isEmpty())
            assertEquals(1, tG3.releaseCalls)
            dcG3.complete(Unit)
            rejG3.complete(Result.success(Unit))
            runCurrent()
            assertTrue(cG3.state.value.isClosed)
            assertEquals(1, tG3.releaseCalls)

            // G4: Stale duplicate/post-retirement lifecycle callbacks after G1 started a fresh attempt
            // MUST NOT touch the new attempt.
            tG1.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-g1", "LINK-Temp-G1-NEW", "9090", isIncoming = true, attemptToken = 607L)
                )
            )
            runCurrent()
            assertEquals("9090", cG1.state.value.pendingAuthentication?.authToken)
            tG1.emit(TransportEvent.ConnectionRejected("ep-g1", "stale dup", attemptToken = 606L))
            tG1.emit(TransportEvent.Disconnected("ep-g1", "stale dc", attemptToken = 606L))
            runCurrent()
            assertEquals("9090", cG1.state.value.pendingAuthentication?.authToken)
            assertTrue(cG1.state.value.pendingCleanupPeerIds.isEmpty())

            cG1.close()
            cG2.close()
            runCurrent()
        }

    // Task 3.3I.11 Finding A (Tests 1, 2 & 3): Quarantine takes priority over ConnectionEstablished
    // and acceptConnection propagates the exact expectedAttemptToken.
    @Test
    fun acceptConnection_propagatesToken_andQuarantineBlocksEstablishedEvenAfterLocalAccept() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        // Valid initiated attempt -> acceptConnection receives exact attemptToken.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-tok", "LINK-Temp-TOK", "1234", isIncoming = true, attemptToken = 42L)
            )
        )
        runCurrent()
        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertEquals(listOf("ep-tok" to 42L), transport.acceptCalls)

        // Start disconnect cleanup while ep-tok is in pending authentication -> calls rejectConnection and quarantines.
        controller.disconnect()
        runCurrent()
        assertEquals(listOf("ep-tok" to 42L), transport.rejectCalls)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-tok"))

        // Even if a ConnectionEstablished arrives during quarantine, it MUST NOT enter CONNECTED
        // and MUST schedule a tracked disconnectFromPeer().
        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-tok", "LINK-Temp-TOK"), attemptToken = 42L, disposition = EstablishmentDisposition.MATCHED)
        )
        runCurrent()
        assertNull(controller.state.value.connectedPeer)
        assertNull(vm.uiState.value.connectedPeer)
        assertNull(vm.uiState.value.pendingAuthentication)
        assertTrue(vm.uiState.value.screen != PrototypeScreen.CONNECTED)
        assertEquals(listOf("ep-tok" to 42L), transport.disconnectCalls)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-tok"))
        controller.close()
        runCurrent()
    }

    // Task 3.3I.11 Finding B (Tests 4 & 6): Stop Discovery cancels active outgoing request via
    // tracked pre-initiation cleanup while Stop Discovery itself completes immediately, and a late
    // ConnectionInitiated is upgraded and explicitly rejected without showing auth UI.
    @Test
    fun stopDiscoveryDuringOutgoingRequest_performsTrackedCancellationAndRejectsLateInitiation() = runTest(dispatcher) {
        val disconnectGate = CompletableDeferred<Unit>()
        val transport = TrackingFakeTransport(disconnectGateProvider = { disconnectGate })
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-sd", "LINK-Temp-SD"))
        runCurrent()
        assertEquals("ep-sd", controller.state.value.requestingPeerId)

        // Stop Discovery while outgoing request is active and disconnect RPC stays suspended.
        controller.stopDiscovery()
        runCurrent()
        assertEquals(1, transport.stopDiscoveryCalls)
        assertFalse(controller.state.value.isDiscovering)
        assertNull(controller.state.value.requestingPeerId)
        assertEquals(listOf("ep-sd" to null), transport.disconnectCalls)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-sd"))

        // Late ConnectionInitiated arrives -> MUST upgrade, reject explicitly, never show auth UI.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-sd", "LINK-Temp-SD", "1122", isIncoming = false, attemptToken = 71L)
            )
        )
        runCurrent()
        assertEquals(listOf("ep-sd" to 71L), transport.rejectCalls)
        assertNull(controller.state.value.pendingAuthentication)
        assertNull(vm.uiState.value.pendingAuthentication)
        assertTrue(vm.uiState.value.screen != PrototypeScreen.AUTHENTICATION)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-sd"))

        // Old disconnect finishes -> still awaiting terminal ConnectionRejected.
        disconnectGate.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-sd"))

        transport.emit(TransportEvent.ConnectionRejected("ep-sd", "rejected", attemptToken = 71L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-sd"))
        controller.close()
        runCurrent()
    }

    // Task 3.3I.11 Finding B (Tests 5 & 6): PeerLost cancels active outgoing request via tracked
    // pre-initiation cleanup, retains PRE_INITIATION_DRAIN_UNPROVEN, and rejects late initiation.
    @Test
    fun peerLostDuringOutgoingRequest_performsTrackedCancellationAndRejectsLateInitiation() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        val peer = DiscoveredPeer("ep-pl", "LINK-Temp-PL")
        transport.emit(TransportEvent.PeerFound(peer))
        runCurrent()
        controller.connectToPeer(peer)
        runCurrent()

        transport.emit(TransportEvent.PeerLost("ep-pl"))
        runCurrent()
        assertNull(controller.state.value.requestingPeerId)
        assertEquals(listOf("ep-pl" to null), transport.disconnectCalls)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-pl"))
        assertTrue(controller.state.value.sessionLog.any { it.message.contains("PRE_INITIATION_DRAIN_UNPROVEN") })

        // Late initiation after PeerLost cancellation upgrades and rejects without auth UI.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-pl", "LINK-Temp-PL", "3344", isIncoming = false, attemptToken = 81L)
            )
        )
        runCurrent()
        assertEquals(listOf("ep-pl" to 81L), transport.rejectCalls)
        assertNull(controller.state.value.pendingAuthentication)
        assertNull(vm.uiState.value.pendingAuthentication)
        assertTrue(vm.uiState.value.screen != PrototypeScreen.AUTHENTICATION)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-pl"))

        transport.emit(TransportEvent.ConnectionRejected("ep-pl", "rejected", attemptToken = 81L))
        runCurrent()
        assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-pl"))
        controller.close()
        runCurrent()
    }

    // Task 3.3I.11 Finding C (Tests 7 & 8): Controller disconnect() invokes disconnectFromPeer
    // for an AMBIGUOUS_BLOCKED endpoint while keeping ambiguous quarantine active.
    @Test
    fun disconnectForAmbiguousEndpoint_invokesTeardownAndKeepsBlocked() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-amb-c", "LINK-Temp-AC", "5566", isIncoming = true, attemptToken = 10L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-amb-c", "LINK-Temp-AC2", "7788", isIncoming = true, attemptToken = 11L)
            )
        )
        runCurrent()
        assertTrue(controller.state.value.errorMessage?.contains("AMBIGUOUS_BLOCKED") == true)
        assertTrue(transport.disconnectCalls.isEmpty())

        // User requests disconnect -> MUST invoke disconnectFromPeer(ep-amb-c, expectedAttemptToken=null).
        controller.disconnect()
        runCurrent()
        assertEquals(listOf("ep-amb-c" to null), transport.disconnectCalls)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-c"))

        // Even after terminal callbacks, endpoint stays quarantined and reuse stays blocked.
        transport.emit(TransportEvent.Disconnected("ep-amb-c", "disconnected", attemptToken = 10L))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-c"))
        controller.connectToPeer(DiscoveredPeer("ep-amb-c", "LINK-Temp-AC"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)
        controller.close()
        runCurrent()
    }

    // Task 3.3I.11 Finding D (Test 9): Overlapping cleanup operations preserve failed & pending
    // lineage records so a newer successful disconnect cannot overwrite an earlier failed reject.
    @Test
    fun overlappingCleanupOperations_preserveFailedAndPendingLineageRecords() = runTest(dispatcher) {
        val rejectGate = CompletableDeferred<Result<Unit>>()
        val transport = TrackingFakeTransport(rejectGateProvider = { rejectGate })
        val controller = createController(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-lin", "LINK-Temp-LIN", "9900", isIncoming = true, attemptToken = 33L)
            )
        )
        runCurrent()
        controller.rejectPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        rejectGate.complete(Result.failure(IllegalStateException("initial reject failed")))
        runCurrent()
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-lin"))
        assertTrue(controller.state.value.errorMessage?.contains("cleanup failed", ignoreCase = true) == true)

        // Late ConnectionEstablished triggers a second (successful) disconnect in the same lineage.
        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-lin", "LINK-Temp-LIN"), attemptToken = 33L, disposition = EstablishmentDisposition.MATCHED)
        )
        runCurrent()
        transport.emit(TransportEvent.Disconnected("ep-lin", "disconnected", attemptToken = 33L))
        runCurrent()

        // Earlier failed reject op MUST NOT have been erased -> FAILED quarantine remains!
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-lin"))
        controller.connectToPeer(DiscoveredPeer("ep-lin", "LINK-Temp-LIN"))
        runCurrent()
        assertEquals(0, transport.requestConnectionCalls)
        controller.close()
        runCurrent()
    }

    // Task 3.3I.11 Finding E (Test 10): Untagged terminal callbacks must NOT clear an active
    // OUTGOING_REQUEST or enable a duplicate requestConnection().
    @Test
    fun untaggedTerminalCallbacksDuringOutgoingRequest_doNotClearAttemptOrPermitSecondRequest() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        runCurrent()

        controller.startDiscovery()
        runCurrent()
        controller.connectToPeer(DiscoveredPeer("ep-out", "LINK-Temp-OUT"))
        runCurrent()
        assertEquals("ep-out", controller.state.value.requestingPeerId)
        assertEquals(1, transport.requestConnectionCalls)

        transport.emit(TransportEvent.ConnectionRejected("ep-out", "untagged reject", attemptToken = null))
        transport.emit(TransportEvent.ConnectionFailed("ep-out", "untagged fail", attemptToken = null))
        transport.emit(TransportEvent.Disconnected("ep-out", "untagged disconnect", attemptToken = null))
        runCurrent()

        assertEquals("ep-out", controller.state.value.requestingPeerId)
        controller.connectToPeer(DiscoveredPeer("ep-out", "LINK-Temp-OUT"))
        runCurrent()
        assertEquals(1, transport.requestConnectionCalls)
        controller.close()
        runCurrent()
    }

    // Task 3.3I.12 Finding A (Tests 1, 2, 3, 4 & 5): Prompt-bound Accept and Reject refuse stale
    // prompts, peer ID mismatches, token mismatches, and null tokens without touching newer attempt.
    @Test
    fun promptBoundConsent_refusesStaleAcceptAndReject_andMismatchedOrNullTokens() = runTest(dispatcher) {
        val transport = TrackingFakeTransport()
        val controller = createController(transport)
        val vm = PrototypeViewModel(sessionController = controller)
        runCurrent()

        // Attempt A displayed, then times out and is replaced by Attempt B.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-pa", "LINK-Temp-A", "1111", isIncoming = true, attemptToken = 10L)
            )
        )
        runCurrent()
        val promptA = vm.uiState.value.pendingAuthentication!!
        assertEquals(10L, promptA.attemptToken)

        advanceTimeBy(10_001L)
        runCurrent()
        transport.emit(TransportEvent.ConnectionRejected("ep-pa", "timeout", attemptToken = 10L))
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-pa", "LINK-Temp-B", "2222", isIncoming = true, attemptToken = 20L)
            )
        )
        runCurrent()
        assertEquals("2222", vm.uiState.value.pendingAuthentication?.authToken)

        // 1. Old Accept(A) cannot authorize Attempt B.
        vm.acceptPendingAuthentication(promptA.peerId, promptA.attemptToken)
        // 2. Old Reject(A) cannot reject Attempt B.
        vm.rejectPendingAuthentication(promptA.peerId, promptA.attemptToken)
        // 3. Peer ID mismatch refused.
        vm.acceptPendingAuthentication("ep-other", 20L)
        vm.rejectPendingAuthentication("ep-other", 20L)
        // 4. Token mismatch refused.
        vm.acceptPendingAuthentication("ep-pa", 99L)
        vm.rejectPendingAuthentication("ep-pa", 99L)
        // 5. Null token refused.
        vm.acceptPendingAuthentication("ep-pa", null)
        vm.rejectPendingAuthentication("ep-pa", null)
        runCurrent()

        assertFalse(controller.state.value.localAcceptedAuth)
        assertTrue(transport.acceptedPeers.isEmpty())
        assertEquals(listOf("ep-pa"), transport.rejectedPeers)
        assertEquals("2222", vm.uiState.value.pendingAuthentication?.authToken)
        assertEquals(20L, vm.uiState.value.pendingAuthentication?.attemptToken)

        // Exact matching prompt B succeeds cleanly.
        vm.acceptPendingAuthentication("ep-pa", 20L)
        runCurrent()
        assertTrue(controller.state.value.localAcceptedAuth)
        assertEquals(listOf("ep-pa" to 20L), transport.acceptCalls)
        controller.close()
        runCurrent()
    }

    // Task 3.3I.12 Finding B (Tests 7 & 8): Late acceptConnection success OR failure arriving after
    // cancellation began never enters CONNECTED and retains quarantine.
    @Test
    fun acceptCompletesAfterCancellationBegan_neverEntersConnectedAndRetainsQuarantine() = runTest(dispatcher) {
        // Case A: accept succeeds after cancel began.
        val acceptGateS = CompletableDeferred<Result<Unit>>()
        val transportS = TrackingFakeTransport(acceptGateProvider = { acceptGateS })
        val controllerS = createController(transportS)
        val vmS = PrototypeViewModel(sessionController = controllerS)
        runCurrent()

        transportS.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-lat-s", "LINK-Temp-LS", "3333", isIncoming = true, attemptToken = 30L)
            )
        )
        runCurrent()
        controllerS.acceptPendingAuthentication("ep-lat-s", 30L)
        runCurrent()
        assertTrue(controllerS.state.value.localAcceptedAuth)

        // User disconnects while accept RPC is still in flight.
        controllerS.disconnect()
        runCurrent()
        assertTrue(controllerS.state.value.pendingCleanupPeerIds.contains("ep-lat-s"))

        // Accept RPC now succeeds late -> MUST NOT enter CONNECTED or clear quarantine!
        acceptGateS.complete(Result.success(Unit))
        runCurrent()
        assertNull(controllerS.state.value.connectedPeer)
        assertNull(vmS.uiState.value.connectedPeer)
        assertTrue(controllerS.state.value.pendingCleanupPeerIds.contains("ep-lat-s"))
        assertTrue(
            controllerS.state.value.sessionLog.any { it.message.contains("Late acceptConnection succeeded", ignoreCase = true) }
        )

        // Even a late ConnectionEstablished cannot enter CONNECTED.
        transportS.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-lat-s", "LINK-Temp-LS"), attemptToken = 30L, disposition = EstablishmentDisposition.MATCHED)
        )
        runCurrent()
        assertNull(controllerS.state.value.connectedPeer)
        assertTrue(vmS.uiState.value.screen != PrototypeScreen.CONNECTED)

        // Case B: accept fails after cancel began -> quarantine remains intact.
        val acceptGateF = CompletableDeferred<Result<Unit>>()
        val transportF = TrackingFakeTransport(acceptGateProvider = { acceptGateF })
        val controllerF = createController(transportF)
        runCurrent()

        transportF.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-lat-f", "LINK-Temp-LF", "4444", isIncoming = true, attemptToken = 40L)
            )
        )
        runCurrent()
        controllerF.acceptPendingAuthentication("ep-lat-f", 40L)
        runCurrent()
        controllerF.disconnect()
        runCurrent()
        acceptGateF.complete(Result.failure(IllegalStateException("late accept failed")))
        runCurrent()
        assertTrue(controllerF.state.value.pendingCleanupPeerIds.contains("ep-lat-f"))
        assertNull(controllerF.state.value.connectedPeer)

        controllerS.close()
        controllerF.close()
        runCurrent()
    }

    // Task 3.3I.12 Finding C (Tests 11, 12 & 13): End-to-end integration test driving the REAL
    // EndpointLifecycleRegistry + resolveInitiationEvents() + executeDisconnectWithRegistry() into
    // SessionController for BOTH existing non-zero token and unknown/token-zero ambiguity cases.
    @Test
    fun realAdapterAmbiguity_existingTokenAndZeroToken_blockReuseAndDisconnectViaRegistry() = runTest(dispatcher) {
        val registry = EndpointLifecycleRegistry()
        var realDisconnectCalls = mutableListOf<String>()
        val backingTransport = object : LocalTransport {
            override val transportLabel: String = "Registry-Backed Fake Transport"
            private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
            override val events: Flow<TransportEvent> = _events
            override val isEventCollectorReady: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
            suspend fun emitAll(list: List<TransportEvent>) { list.forEach { _events.emit(it) } }
            suspend fun emit(event: TransportEvent) = _events.emit(event)
            override fun observedAttemptToken(peerId: String): Long? = registry.observedToken(peerId)
            override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
            override suspend fun startAdvertising(localDisplayName: String, serviceId: String) = Result.success(Unit)
            override suspend fun stopAdvertising() = Unit
            override suspend fun startDiscovery(serviceId: String) = Result.success(Unit)
            override suspend fun stopDiscovery() = Unit
            override suspend fun requestConnection(localDisplayName: String, peerId: String) = Result.success(Unit)
            override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
            override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
            override suspend fun sendBytes(peerId: String, bytes: ByteArray) = Result.success(1L)
            override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) {
                executeDisconnectWithRegistry(
                    registry = registry,
                    peerId = peerId,
                    expectedAttemptToken = expectedAttemptToken,
                    invokeDisconnect = { realDisconnectCalls.add(peerId) },
                )
            }
            override fun release() { registry.clear() }
        }

        val controller = SessionController(
            transport = backingTransport,
            serviceId = "dev.projectlink.test",
            localDisplayName = "LINK-Temp-AMB",
            dispatcher = dispatcher,
        )
        runCurrent()

        // Case 1 (Test 11 & 13): CONNECTED + conflicting initiation -> LifecycleAmbiguous with existing token.
        val init1Events = resolveInitiationEvents(registry, "ep-real-1", "LINK-Temp-1", "5555", isIncoming = true)
        val token1 = (init1Events.last() as TransportEvent.ConnectionInitiated).authentication.attemptToken!!
        backingTransport.emitAll(init1Events)
        runCurrent()
        controller.acceptPendingAuthentication("ep-real-1", token1)
        runCurrent()
        assertEquals(EndpointLifecycleRegistry.ConnectedDecision.Matched(token1), registry.onConnected("ep-real-1"))
        backingTransport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-real-1", "LINK-Temp-1"), token1, disposition = EstablishmentDisposition.MATCHED))
        runCurrent()
        assertEquals("ep-real-1", controller.state.value.connectedPeer?.peerId)

        // Real adapter detects conflict and emits LifecycleAmbiguous carrying existing token1 FIRST.
        val conflictEvents = resolveInitiationEvents(registry, "ep-real-1", "LINK-Temp-1B", "6666", isIncoming = true)
        assertTrue(conflictEvents.first() is TransportEvent.LifecycleAmbiguous)
        assertEquals(token1, (conflictEvents.first() as TransportEvent.LifecycleAmbiguous).attemptToken)
        backingTransport.emitAll(conflictEvents)
        runCurrent()

        assertNull(controller.state.value.connectedPeer)
        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-real-1"))
        assertTrue(controller.state.value.errorMessage?.contains("AMBIGUOUS_BLOCKED") == true)

        // User-requested disconnect invokes the REAL executeDisconnectWithRegistry teardown path.
        controller.disconnect()
        runCurrent()
        assertEquals(listOf("ep-real-1"), realDisconnectCalls)
        assertTrue(registry.isAmbiguous("ep-real-1"))
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-real-1"))

        // Case 2 (Test 12 & 13): CANCELLING with token == 0L + terminalObserved -> LifecycleAmbiguous(token=null).
        realDisconnectCalls.clear()
        assertTrue(registry.beginCancellation("ep-real-0") is EndpointLifecycleRegistry.CancellationStart.Armed)
        assertNull(registry.onTerminal("ep-real-0"))
        val zeroEvents = resolveInitiationEvents(registry, "ep-real-0", "LINK-Temp-0", "7777", isIncoming = false)
        assertTrue(zeroEvents.first() is TransportEvent.LifecycleAmbiguous)
        assertNull((zeroEvents.first() as TransportEvent.LifecycleAmbiguous).attemptToken)
        backingTransport.emitAll(zeroEvents)
        runCurrent()

        assertNull(controller.state.value.pendingAuthentication)
        assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-real-0"))
        assertTrue(registry.isAmbiguous("ep-real-0"))

        // User disconnect calls real teardown for BOTH ambiguous endpoints while keeping both blocked.
        controller.disconnect()
        runCurrent()
        assertTrue(realDisconnectCalls.contains("ep-real-0"))
        assertTrue(registry.isAmbiguous("ep-real-0"))
        assertTrue(registry.checkRequestAllowed("ep-real-0").isFailure)

        controller.close()
        runCurrent()
    }

    // Task 3.3I.13 Finding A (Tests 1, 2, 4 & 5): Ambiguous endpoint IDs appear on HOME and
    // DISCOVERY screens; disconnecting one ambiguous endpoint targets only that peer, keeps
    // AMBIGUOUS_BLOCKED after RPC success, and never clears the other ambiguous endpoint.
    @Test
    fun ambiguousEndpoints_exposedOnHomeAndDiscovery_andIndependentTeardownRetainsQuarantine() =
        runTest(dispatcher) {
            val transport = TrackingFakeTransport()
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            transport.emit(
                TransportEvent.LifecycleAmbiguous("ep-amb-a", 10L, "conflict A")
            )
            transport.emit(
                TransportEvent.LifecycleAmbiguous("ep-amb-b", null, "conflict B")
            )
            runCurrent()

            assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
            assertEquals(setOf("ep-amb-a", "ep-amb-b"), vm.uiState.value.ambiguousPeerIds)

            // Switch to DISCOVERY screen: ambiguousPeerIds remain visible for teardown.
            vm.startDiscovery()
            runCurrent()
            assertEquals(PrototypeScreen.DISCOVERY, vm.uiState.value.screen)
            assertEquals(setOf("ep-amb-a", "ep-amb-b"), vm.uiState.value.ambiguousPeerIds)

            // Teardown ONLY ep-amb-a -> invokes disconnectFromPeer(ep-amb-a, null), keeps BOTH blocked.
            vm.disconnectAmbiguousEndpoint("ep-amb-a")
            runCurrent()
            assertEquals(listOf("ep-amb-a" to null), transport.disconnectCalls)
            assertEquals(setOf("ep-amb-a", "ep-amb-b"), vm.uiState.value.ambiguousPeerIds)
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-a"))
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-amb-b"))

            // Reuse remains blocked.
            controller.connectToPeer(DiscoveredPeer("ep-amb-a", "LINK-Temp-A"))
            runCurrent()
            assertEquals(0, transport.requestConnectionCalls)

            controller.close()
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.isEmpty())
        }

    // Task 3.3I.13 Finding A (Test 3): Ambiguous endpoint teardown while another peer is connected
    // disconnects ONLY the ambiguous endpoint and leaves the healthy connected session intact.
    @Test
    fun ambiguousEndpointTeardown_whileAnotherPeerConnected_leavesConnectedSessionIntact() =
        runTest(dispatcher) {
            val transport = TrackingFakeTransport()
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            connectPeer(transport, controller, peerId = "ep-live", displayName = "LINK-Temp-LIVE", token = "1234", attemptToken = 1L)
            transport.emit(TransportEvent.LifecycleAmbiguous("ep-rogue", 99L, "stale conflict"))
            runCurrent()

            assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)
            assertEquals("ep-live", vm.uiState.value.connectedPeer?.peerId)
            assertEquals(setOf("ep-rogue"), vm.uiState.value.ambiguousPeerIds)

            // Explicit teardown targets ep-rogue ONLY — ep-live stays connected!
            vm.disconnectAmbiguousEndpoint("ep-rogue")
            runCurrent()
            assertEquals(listOf("ep-rogue" to null), transport.disconnectCalls)
            assertEquals("ep-live", vm.uiState.value.connectedPeer?.peerId)
            assertEquals(setOf("ep-rogue"), vm.uiState.value.ambiguousPeerIds)

            // Healthy session can still send PING cleanly.
            vm.sendPing()
            runCurrent()
            assertEquals(1L, vm.uiState.value.lastPingSequence)

            controller.close()
            runCurrent()
        }

    // Task 3.3I.13 Finding B (Tests 6, 7 & 8): CANCELLED_OR_AMBIGUOUS and UNTRACKED establishment
    // events NEVER enter CONNECTED even when local acceptance occurred, and distinguish known
    // cancellation token from genuinely unknown/untracked lifecycle.
    @Test
    fun nonMatchedEstablishmentDispositions_neverEnterConnected_andScheduleTeardown() =
        runTest(dispatcher) {
            val transport = TrackingFakeTransport()
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            // 1. CANCELLED_OR_AMBIGUOUS with known non-zero token -> tracked disconnect, NOT permanently ambiguous.
            transport.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-coa", "LINK-Temp-COA", "1111", isIncoming = true, attemptToken = 10L)
                )
            )
            runCurrent()
            controller.acceptPendingAuthentication("ep-coa", 10L)
            runCurrent()
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-coa", "LINK-Temp-COA"),
                    attemptToken = 10L,
                    disposition = EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS,
                )
            )
            runCurrent()
            assertNull(vm.uiState.value.connectedPeer)
            assertTrue(vm.uiState.value.screen != PrototypeScreen.CONNECTED)
            assertEquals(listOf("ep-coa" to 10L), transport.disconnectCalls)
            assertTrue(controller.state.value.pendingCleanupPeerIds.contains("ep-coa"))
            assertFalse(vm.uiState.value.ambiguousPeerIds.contains("ep-coa"))

            // Matching Disconnected clears known cancellation cleanly.
            transport.emit(TransportEvent.Disconnected("ep-coa", "disconnected", attemptToken = 10L))
            runCurrent()
            assertFalse(controller.state.value.pendingCleanupPeerIds.contains("ep-coa"))

            // 2. UNTRACKED -> never enters CONNECTED, marked AMBIGUOUS_BLOCKED, teardown scheduled.
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-ut", "LINK-Temp-UT"),
                    attemptToken = null,
                    disposition = EstablishmentDisposition.UNTRACKED,
                )
            )
            runCurrent()
            assertNull(vm.uiState.value.connectedPeer)
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-ut"))
            assertEquals(listOf("ep-coa" to 10L, "ep-ut" to null), transport.disconnectCalls)

            // Even Disconnected does NOT clear AMBIGUOUS_BLOCKED.
            transport.emit(TransportEvent.Disconnected("ep-ut", "disconnected", attemptToken = null))
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-ut"))

            controller.close()
            runCurrent()
        }

    // Task 3.3I.13 Finding C (Tests 9 & 10): REQUESTING + untagged terminal + delayed initiation
    // immediately fails closed into AMBIGUOUS_BLOCKED and never exposes an authentication prompt.
    @Test
    fun taintedRequestingLifecycle_immediatelyMarksAmbiguousAndNeverShowsAuthPrompt() =
        runTest(dispatcher) {
            val registry = EndpointLifecycleRegistry()
            val transport = object : LocalTransport {
                override val transportLabel: String = "Registry-Backed Request Transport"
                private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
                override val events: Flow<TransportEvent> = _events
                override val isEventCollectorReady: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
                suspend fun emitAll(list: List<TransportEvent>) { list.forEach { _events.emit(it) } }
                override fun observedAttemptToken(peerId: String): Long? = registry.observedToken(peerId)
                override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
                override suspend fun startAdvertising(localDisplayName: String, serviceId: String) = Result.success(Unit)
                override suspend fun stopAdvertising() = Unit
                override suspend fun startDiscovery(serviceId: String) = Result.success(Unit)
                override suspend fun stopDiscovery() = Unit
                override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> {
                    val res = registry.tryReserveRequest(peerId)
                    return if (res is EndpointLifecycleRegistry.RequestReservation.Reserved) {
                        Result.success(Unit)
                    } else {
                        Result.failure(IllegalStateException("blocked"))
                    }
                }
                override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
                override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
                override suspend fun sendBytes(peerId: String, bytes: ByteArray) = Result.success(1L)
                override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) = Unit
                override fun release() { registry.clear() }
            }
            val controller = SessionController(
                transport = transport,
                serviceId = "dev.projectlink.test",
                localDisplayName = "LINK-Temp-TAINT",
                dispatcher = dispatcher,
            )
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            controller.startDiscovery()
            runCurrent()
            controller.connectToPeer(DiscoveredPeer("ep-taint", "LINK-Temp-TN"))
            runCurrent()
            assertEquals("ep-taint", vm.uiState.value.requestingPeerId)

            // Untagged terminal arrives while REQUESTING -> emits LifecycleAmbiguous immediately.
            val termEvents = resolveTerminalEvents(registry, "ep-taint") { token ->
                TransportEvent.ConnectionFailed("ep-taint", "untagged fail", attemptToken = token)
            }
            transport.emitAll(termEvents)
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-taint"))
            assertNull(vm.uiState.value.pendingAuthentication)
            assertNull(vm.uiState.value.requestingPeerId)

            // Delayed initiation arrives -> emits ONLY LifecycleAmbiguous, NO auth prompt!
            val initEvents = resolveInitiationEvents(registry, "ep-taint", "LINK-Temp-TN", "8888", isIncoming = false)
            assertEquals(1, initEvents.size)
            assertTrue(initEvents[0] is TransportEvent.LifecycleAmbiguous)
            transport.emitAll(initEvents)
            runCurrent()
            assertNull(vm.uiState.value.pendingAuthentication)
            assertTrue(vm.uiState.value.screen != PrototypeScreen.AUTHENTICATION)
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-taint"))
            assertTrue(registry.isAmbiguous("ep-taint"))

            controller.close()
            runCurrent()
        }

    // Finalization / Task 3.3I.14 Tests 1, 3 & 9: Ambiguity arriving FIRST, followed by late
    // ConnectionEstablished (both UNTRACKED and CANCELLED_OR_AMBIGUOUS), schedules teardown with
    // expectedAttemptToken = null, never enters CONNECTED or restores auth prompt, and stays ambiguous.
    @Test
    fun ambiguousFirst_thenLateEstablished_schedulesDisconnectForBothDispositions() =
        runTest(dispatcher) {
            val transport = TrackingFakeTransport()
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            // Case A: UNTRACKED late establishment after LifecycleAmbiguous.
            transport.emit(TransportEvent.LifecycleAmbiguous("ep-af-u", 12L, "conflicting initiation"))
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-af-u"))
            assertTrue(transport.disconnectCalls.isEmpty())

            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-af-u", "LINK-Temp-U"),
                    attemptToken = null,
                    disposition = EstablishmentDisposition.UNTRACKED,
                )
            )
            runCurrent()
            assertEquals(listOf("ep-af-u" to null), transport.disconnectCalls)
            assertNull(vm.uiState.value.connectedPeer)
            assertNull(vm.uiState.value.pendingAuthentication)
            assertTrue(vm.uiState.value.screen != PrototypeScreen.CONNECTED)
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-af-u"))

            // Case B: CANCELLED_OR_AMBIGUOUS late establishment after LifecycleAmbiguous.
            transport.emit(TransportEvent.LifecycleAmbiguous("ep-af-c", 22L, "conflicting initiation"))
            runCurrent()
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-af-c", "LINK-Temp-C"),
                    attemptToken = 22L,
                    disposition = EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS,
                )
            )
            runCurrent()
            assertEquals(listOf("ep-af-u" to null, "ep-af-c" to null), transport.disconnectCalls)
            assertNull(vm.uiState.value.connectedPeer)
            assertNull(vm.uiState.value.pendingAuthentication)
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-af-c"))

            controller.close()
            runCurrent()
        }

    // Finalization / Task 3.3I.14 Test 2: Tainted REQUESTING -> untagged terminal -> delayed
    // initiation -> late ConnectionEstablished schedules teardown via real adapter helpers and
    // never exposes an auth prompt or leaves AMBIGUOUS_BLOCKED.
    @Test
    fun taintedRequesting_thenDelayedInitiationAndLateEstablished_schedulesTeardownAndStaysAmbiguous() =
        runTest(dispatcher) {
            val registry = EndpointLifecycleRegistry()
            val realDisconnectCalls = mutableListOf<Pair<String, Long?>>()
            val transport = object : LocalTransport {
                override val transportLabel: String = "Registry-Backed Tainted Late-Established Transport"
                private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
                override val events: Flow<TransportEvent> = _events
                override val isEventCollectorReady: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
                suspend fun emitAll(list: List<TransportEvent>) { list.forEach { _events.emit(it) } }
                suspend fun emit(event: TransportEvent) = _events.emit(event)
                override fun observedAttemptToken(peerId: String): Long? = registry.observedToken(peerId)
                override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
                override suspend fun startAdvertising(localDisplayName: String, serviceId: String) = Result.success(Unit)
                override suspend fun stopAdvertising() = Unit
                override suspend fun startDiscovery(serviceId: String) = Result.success(Unit)
                override suspend fun stopDiscovery() = Unit
                override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> {
                    val res = registry.tryReserveRequest(peerId)
                    return if (res is EndpointLifecycleRegistry.RequestReservation.Reserved) {
                        Result.success(Unit)
                    } else {
                        Result.failure(IllegalStateException("blocked"))
                    }
                }
                override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
                override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
                override suspend fun sendBytes(peerId: String, bytes: ByteArray) = Result.success(1L)
                override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) {
                    realDisconnectCalls.add(peerId to expectedAttemptToken)
                    executeDisconnectWithRegistry(
                        registry = registry,
                        peerId = peerId,
                        expectedAttemptToken = expectedAttemptToken,
                        invokeDisconnect = {},
                    )
                }
                override fun release() { registry.clear() }
            }
            val controller = SessionController(
                transport = transport,
                serviceId = "dev.projectlink.test",
                localDisplayName = "LINK-Temp-TL",
                dispatcher = dispatcher,
            )
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            controller.startDiscovery()
            runCurrent()
            controller.connectToPeer(DiscoveredPeer("ep-tl", "LINK-Temp-TL"))
            runCurrent()

            // Untagged terminal taints REQUESTING -> immediate LifecycleAmbiguous.
            transport.emitAll(
                resolveTerminalEvents(registry, "ep-tl") { token ->
                    TransportEvent.ConnectionFailed("ep-tl", "untagged fail", attemptToken = token)
                }
            )
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-tl"))

            // Delayed initiation -> transitions to AMBIGUOUS_BLOCKED with NO auth prompt.
            val initEvents = resolveInitiationEvents(registry, "ep-tl", "LINK-Temp-TL", "8888", isIncoming = false)
            assertEquals(1, initEvents.size)
            assertTrue(initEvents[0] is TransportEvent.LifecycleAmbiguous)
            transport.emitAll(initEvents)
            runCurrent()
            assertNull(vm.uiState.value.pendingAuthentication)

            // Late STATUS_OK arrives -> MUST schedule explicit teardown with null token and stay ambiguous.
            val estEvent = resolveConnectionEstablishedEvent(registry, "ep-tl", "LINK-Temp-TL")
            assertEquals(EstablishmentDisposition.UNTRACKED, estEvent.disposition)
            transport.emit(estEvent)
            runCurrent()

            assertEquals(listOf("ep-tl" to null), realDisconnectCalls)
            assertNull(vm.uiState.value.connectedPeer)
            assertNull(vm.uiState.value.pendingAuthentication)
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-tl"))
            assertTrue(registry.isAmbiguous("ep-tl"))
            assertTrue(registry.checkRequestAllowed("ep-tl").isFailure)

            controller.close()
            runCurrent()
        }

    // Finalization / Task 3.3I.14 Tests 4 & 5: Duplicate late callbacks while teardown is in flight
    // do not launch concurrent duplicate disconnects; once the first settles, a subsequent late
    // establishment can schedule a fresh teardown operation.
    @Test
    fun ambiguousLateEstablished_deduplicatesInFlightTeardown_andAllowsRetryAfterSettlement() =
        runTest(dispatcher) {
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            val gates = ArrayDeque(listOf(gate1, gate2))
            val transport = TrackingFakeTransport(disconnectGateProvider = { gates.removeFirstOrNull() })
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            transport.emit(TransportEvent.LifecycleAmbiguous("ep-dup-amb", 50L, "conflict"))
            runCurrent()

            // First late establishment launches disconnect #1 (suspended on gate1).
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-dup-amb", "LINK-Temp-DA"),
                    attemptToken = 50L,
                    disposition = EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS,
                )
            )
            runCurrent()
            assertEquals(1, transport.disconnectCalls.size)

            // Duplicate late establishment AND explicit UI tap while #1 is in flight -> NO duplicate RPC!
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-dup-amb", "LINK-Temp-DA"),
                    attemptToken = null,
                    disposition = EstablishmentDisposition.UNTRACKED,
                )
            )
            vm.disconnectAmbiguousEndpoint("ep-dup-amb")
            runCurrent()
            assertEquals(1, transport.disconnectCalls.size)

            // Settle disconnect #1 -> stays AMBIGUOUS_BLOCKED.
            gate1.complete(Unit)
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-dup-amb"))

            // Subsequent late establishment AFTER #1 settled -> schedules disconnect #2!
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-dup-amb", "LINK-Temp-DA"),
                    attemptToken = null,
                    disposition = EstablishmentDisposition.UNTRACKED,
                )
            )
            runCurrent()
            assertEquals(2, transport.disconnectCalls.size)
            assertEquals(listOf("ep-dup-amb" to null, "ep-dup-amb" to null), transport.disconnectCalls)

            gate2.complete(Unit)
            runCurrent()
            assertTrue(vm.uiState.value.ambiguousPeerIds.contains("ep-dup-amb"))
            controller.close()
            runCurrent()
        }

    // Finalization / Task 3.3I.14 Tests 6 & 7 + Reverse Ordering: Failed ambiguous teardown retains
    // quarantine and logs failure visibly; retry succeeds and neither RPC success nor Disconnected
    // clears AMBIGUOUS_BLOCKED. Reverse ordering (late established first, LifecycleAmbiguous second)
    // preserves pending teardown without launching a duplicate RPC.
    @Test
    fun ambiguousTeardownFailure_retainsQuarantineAndAllowsRetry_andReverseOrderPreservesPendingOp() =
        runTest(dispatcher) {
            // Part 1: Fail first disconnect, retry via UI, verify success + Disconnected keep ambiguity.
            val failTransport = TrackingFakeTransport(throwOnDisconnect = true)
            val controller1 = createController(failTransport)
            val vm1 = PrototypeViewModel(sessionController = controller1)
            runCurrent()

            failTransport.emit(TransportEvent.LifecycleAmbiguous("ep-fr", 60L, "conflict"))
            runCurrent()
            failTransport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-fr", "LINK-Temp-FR"),
                    attemptToken = null,
                    disposition = EstablishmentDisposition.UNTRACKED,
                )
            )
            runCurrent()
            assertEquals(1, failTransport.disconnectCalls.size)
            assertTrue(vm1.uiState.value.ambiguousPeerIds.contains("ep-fr"))
            assertTrue(controller1.state.value.sessionLog.any { it.isError && it.message.contains("Teardown failed", ignoreCase = true) })

            // Explicit UI retry runs cleanly (disconnect #2) and keeps AMBIGUOUS_BLOCKED.
            vm1.disconnectAmbiguousEndpoint("ep-fr")
            runCurrent()
            assertEquals(2, failTransport.disconnectCalls.size)
            assertTrue(vm1.uiState.value.ambiguousPeerIds.contains("ep-fr"))

            // Later Disconnected does NOT clear AMBIGUOUS_BLOCKED.
            failTransport.emit(TransportEvent.Disconnected("ep-fr", "disconnected", attemptToken = 60L))
            runCurrent()
            assertTrue(vm1.uiState.value.ambiguousPeerIds.contains("ep-fr"))

            // Part 2: Reverse order — late ConnectionEstablished BEFORE LifecycleAmbiguous.
            val dcGate = CompletableDeferred<Unit>()
            val revTransport = TrackingFakeTransport(disconnectGateProvider = { dcGate })
            val controller2 = createController(revTransport)
            val vm2 = PrototypeViewModel(sessionController = controller2)
            runCurrent()

            revTransport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-rev", "LINK-Temp-REV"),
                    attemptToken = 70L,
                    disposition = EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS,
                )
            )
            runCurrent()
            assertEquals(listOf("ep-rev" to 70L), revTransport.disconnectCalls)

            revTransport.emit(TransportEvent.LifecycleAmbiguous("ep-rev", 70L, "late conflict"))
            runCurrent()
            assertTrue(vm2.uiState.value.ambiguousPeerIds.contains("ep-rev"))
            // Pending disconnect op is preserved; no duplicate RPC started.
            vm2.disconnectAmbiguousEndpoint("ep-rev")
            runCurrent()
            assertEquals(1, revTransport.disconnectCalls.size)

            dcGate.complete(Unit)
            runCurrent()
            assertTrue(vm2.uiState.value.ambiguousPeerIds.contains("ep-rev"))

            controller1.close()
            controller2.close()
            runCurrent()
        }

    // Finalization / Task 3.3I.14 Test 8: Late ConnectionEstablished for an ambiguous endpoint while
    // another peer is healthy & connected schedules teardown ONLY for the ambiguous endpoint.
    @Test
    fun ambiguousLateEstablished_whileAnotherPeerConnected_leavesHealthySessionIntact() =
        runTest(dispatcher) {
            val transport = TrackingFakeTransport()
            val controller = createController(transport)
            val vm = PrototypeViewModel(sessionController = controller)
            runCurrent()

            connectPeer(transport, controller, peerId = "ep-healthy", displayName = "LINK-Temp-OK", token = "1234", attemptToken = 1L)
            transport.emit(TransportEvent.LifecycleAmbiguous("ep-bad", 99L, "conflict"))
            runCurrent()
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    peer = ConnectedPeer("ep-bad", "LINK-Temp-BAD"),
                    attemptToken = 99L,
                    disposition = EstablishmentDisposition.CANCELLED_OR_AMBIGUOUS,
                )
            )
            runCurrent()

            assertEquals(listOf("ep-bad" to null), transport.disconnectCalls)
            assertEquals("ep-healthy", vm.uiState.value.connectedPeer?.peerId)
            assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)
            assertEquals(setOf("ep-bad"), vm.uiState.value.ambiguousPeerIds)
            vm.sendPing()
            runCurrent()
            assertEquals(1L, vm.uiState.value.lastPingSequence)

            controller.close()
            runCurrent()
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
        controller.acceptPendingAuthentication(controller.state.value.pendingAuthentication!!.peerId, controller.state.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer(peerId, displayName),
                attemptToken = attemptToken,
                disposition = EstablishmentDisposition.MATCHED,
            )
        )
        runCurrent()
        assertEquals(peerId, controller.state.value.connectedPeer?.peerId)
    }

    private class TrackingFakeTransport(
        extraBufferCapacity: Int = 32,
        initialCollectorReady: Boolean = true,
        private val startAdvertisingGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val stopAdvertisingGateProvider: (() -> CompletableDeferred<Unit>?)? = null,
        private val startDiscoveryGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val requestGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val acceptGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val rejectGateProvider: (() -> CompletableDeferred<Result<Unit>>?)? = null,
        private val disconnectGateProvider: (() -> CompletableDeferred<Unit>?)? = null,
        private val throwCancellationOnAccept: Boolean = false,
        private val throwOnDisconnect: Boolean = false,
    ) : LocalTransport {
        override val transportLabel: String = "Tracking Fake Transport"
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = extraBufferCapacity)
        private val _controlOverflowError = MutableStateFlow<String?>(null)
        override val controlOverflowError: StateFlow<String?> = _controlOverflowError.asStateFlow()
        private val _isEventCollectorReady = MutableStateFlow(initialCollectorReady)
        override val isEventCollectorReady: StateFlow<Boolean> = _isEventCollectorReady.asStateFlow()
        private val observedTokens = mutableMapOf<String, Long>()

        override fun observedAttemptToken(peerId: String): Long? = observedTokens[peerId]
        fun setObservedAttemptToken(peerId: String, token: Long) {
            observedTokens[peerId] = token
        }
        fun clearObservedAttemptToken(peerId: String) {
            observedTokens.remove(peerId)
        }
        fun setCollectorReady(ready: Boolean) {
            _isEventCollectorReady.value = ready
        }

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
        val acceptCalls = mutableListOf<Pair<String, Long?>>()
        val rejectedPeers = mutableListOf<String>()
        val disconnectedPeers = mutableListOf<String>()
        val rejectCalls = mutableListOf<Pair<String, Long?>>()
        val disconnectCalls = mutableListOf<Pair<String, Long?>>()
        val sentPayloads = mutableListOf<ByteArray>()

        suspend fun emit(event: TransportEvent) = _events.emit(event)
        fun tryEmit(event: TransportEvent): Boolean = _events.tryEmit(event)
        fun triggerControlOverflow(message: String) {
            _controlOverflowError.value = message
        }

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
        override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?): Result<Unit> {
            if (throwCancellationOnAccept) throw CancellationException("transport cancelled")
            acceptedPeers.add(peerId)
            acceptCalls.add(peerId to expectedAttemptToken)
            val gate = acceptGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?): Result<Unit> {
            rejectedPeers.add(peerId)
            rejectCalls.add(peerId to expectedAttemptToken)
            val gate = rejectGateProvider?.invoke()
            return gate?.await() ?: Result.success(Unit)
        }
        override suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long> {
            sentPayloads.add(bytes)
            return Result.success(sentPayloads.size.toLong())
        }
        override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) {
            disconnectedPeers.add(peerId)
            disconnectCalls.add(peerId to expectedAttemptToken)
            disconnectGateProvider?.invoke()?.await()
            if (throwOnDisconnect) throw IllegalStateException("disconnect RPC failed")
        }
        override fun release() {
            releaseCalls++
        }
    }
}
