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

    private class TrackingFakeTransport : LocalTransport {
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
            return Result.success(Unit)
        }
        override suspend fun stopAdvertising() = Unit
        override suspend fun startDiscovery(serviceId: String): Result<Unit> {
            startDiscoveryCalls++
            return Result.success(Unit)
        }
        override suspend fun stopDiscovery() = Unit
        override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> {
            requestConnectionCalls++
            return Result.success(Unit)
        }
        override suspend fun acceptConnection(peerId: String): Result<Unit> {
            acceptedPeers.add(peerId)
            return Result.success(Unit)
        }
        override suspend fun rejectConnection(peerId: String): Result<Unit> {
            rejectedPeers.add(peerId)
            return Result.success(Unit)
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
