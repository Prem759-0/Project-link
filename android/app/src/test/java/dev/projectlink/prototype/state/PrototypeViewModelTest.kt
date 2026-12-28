package dev.projectlink.prototype.state

import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.DiscoveredPeer
import dev.projectlink.prototype.transport.LocalTransport
import dev.projectlink.prototype.transport.PendingAuthentication
import dev.projectlink.prototype.transport.TransportAvailability
import dev.projectlink.prototype.transport.TransportEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalCoroutinesApi::class)
class PrototypeViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private var fakeClock = 1_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fakeClock = 1_000L
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(transport: FakeTransport): PrototypeViewModel {
        return PrototypeViewModel(
            transport = transport,
            serviceId = "dev.projectlink.test",
            localDisplayName = "LINK-Temp-TEST",
            connectionTimeoutMs = 10_000L,
            clockMs = { fakeClock },
        )
    }

    @Test
    fun missingPlayServices_blocksAdvertisingAndShowsError() = runTest(dispatcher) {
        val transport = FakeTransport(
            availability = TransportAvailability.Unavailable(
                reason = "Google Play services unavailable.",
                resolutionHint = "Nearby Connections requires Play services.",
            )
        )
        val vm = createViewModel(transport)

        vm.startAdvertising()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isAdvertising)
        assertEquals(0, transport.startAdvertisingCalls)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun fullHappyPath_discoverAuthenticatePingPongDisconnectAndReconnect() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        vm.startDiscovery()
        runCurrent()
        assertEquals(PrototypeScreen.DISCOVERY, vm.uiState.value.screen)
        assertTrue(vm.uiState.value.isDiscovering)

        val peer = DiscoveredPeer(id = "ep-1", displayName = "LINK-Temp-ABCD")
        transport.emit(TransportEvent.PeerFound(peer))
        runCurrent()
        assertEquals(listOf(peer), vm.uiState.value.discoveredPeers)

        vm.connectToPeer(peer)
        runCurrent()
        assertEquals("ep-1", vm.uiState.value.requestingPeerId)

        // Nearby initiates authentication; VM must NOT auto-accept.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(
                    peerId = "ep-1",
                    unverifiedDisplayName = "LINK-Temp-ABCD",
                    authToken = "4829",
                    isIncoming = false,
                )
            )
        )
        runCurrent()
        assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)
        assertEquals("4829", vm.uiState.value.pendingAuthentication?.authToken)
        assertEquals(0, transport.acceptedPeers.size)

        // Local user explicitly accepts, waits for peer acceptance.
        vm.acceptPendingAuthentication()
        runCurrent()
        assertTrue(vm.uiState.value.localAcceptedAuth)
        assertEquals(listOf("ep-1"), transport.acceptedPeers)
        assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)

        // Both sides accepted -> ConnectionEstablished.
        transport.emit(
            TransportEvent.ConnectionEstablished(
                ConnectedPeer(peerId = "ep-1", unverifiedDisplayName = "LINK-Temp-ABCD")
            )
        )
        runCurrent()
        assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)

        // Send PING and receive PONG with RTT.
        vm.sendPing()
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPingSequence)
        val sentPing = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        assertEquals(1L, sentPing.sequence)

        fakeClock += 37L
        val pongBytes = PingPongProtocol.encode(
            PrototypeMessage.Pong(
                sequence = sentPing.sequence,
                echoedSentAtEpochMs = sentPing.sentAtEpochMs,
                respondedAtEpochMs = fakeClock,
            )
        )
        transport.emit(TransportEvent.BytesReceived(peerId = "ep-1", payloadId = 10L, bytes = pongBytes))
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPongSequence)
        assertEquals(37L, vm.uiState.value.lastPongRoundTripMs)

        // Incoming PING gets automatic PONG reply.
        val incomingPing = PingPongProtocol.encode(PrototypeMessage.Ping(sequence = 9L, sentAtEpochMs = 500L))
        transport.emit(TransportEvent.BytesReceived(peerId = "ep-1", payloadId = 11L, bytes = incomingPing))
        runCurrent()
        val reply = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Pong
        assertEquals(9L, reply.sequence)

        // Invalid payload is safely rejected with error.
        transport.emit(
            TransportEvent.BytesReceived(
                peerId = "ep-1",
                payloadId = 12L,
                bytes = "LINKPROTO|1|SHELL|whoami".toByteArray(StandardCharsets.UTF_8),
            )
        )
        runCurrent()
        assertNotNull(vm.uiState.value.errorMessage)

        // Disconnect clears temporary session and allows starting discovery again.
        vm.disconnect()
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertEquals(listOf("ep-1"), transport.disconnectedPeers)

        vm.startDiscovery()
        runCurrent()
        assertEquals(PrototypeScreen.DISCOVERY, vm.uiState.value.screen)
    }

    @Test
    fun localReject_callsRejectAndReturnsHome() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(
                    peerId = "ep-2",
                    unverifiedDisplayName = "LINK-Temp-WXYZ",
                    authToken = "1234",
                    isIncoming = true,
                )
            )
        )
        runCurrent()
        assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)

        vm.rejectPendingAuthentication()
        runCurrent()
        assertEquals(listOf("ep-2"), transport.rejectedPeers)
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.pendingAuthentication)
    }

    @Test
    fun authenticationTimeout_rejectsAndShowsTimeoutError() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication(
                    peerId = "ep-timeout",
                    unverifiedDisplayName = "LINK-Temp-SLOW",
                    authToken = "9999",
                    isIncoming = true,
                )
            )
        )
        runCurrent()
        assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)

        advanceTimeBy(10_001L)
        runCurrent()

        assertEquals(listOf("ep-timeout"), transport.rejectedPeers)
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertTrue(vm.uiState.value.errorMessage?.contains("timed out", ignoreCase = true) == true)
    }

    private class FakeTransport(
        private val availability: TransportAvailability = TransportAvailability.Available,
    ) : LocalTransport {
        override val transportLabel: String = "Fake Transport"
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
        override val events: Flow<TransportEvent> = _events

        var startAdvertisingCalls = 0
        val acceptedPeers = mutableListOf<String>()
        val rejectedPeers = mutableListOf<String>()
        val disconnectedPeers = mutableListOf<String>()
        val sentPayloads = mutableListOf<ByteArray>()

        suspend fun emit(event: TransportEvent) {
            _events.emit(event)
        }

        override fun checkAvailability(): TransportAvailability = availability

        override suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit> {
            startAdvertisingCalls++
            return Result.success(Unit)
        }

        override suspend fun stopAdvertising() = Unit

        override suspend fun startDiscovery(serviceId: String): Result<Unit> = Result.success(Unit)

        override suspend fun stopDiscovery() = Unit

        override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> =
            Result.success(Unit)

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

        override fun release() = Unit
    }
}
