package dev.projectlink.prototype.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import dev.projectlink.prototype.identity.DefaultDeviceIdentityProvider
import dev.projectlink.prototype.identity.IdentityBackendException
import dev.projectlink.prototype.identity.IdentityKeyBackend
import dev.projectlink.prototype.identity.LoadedKeyPair
import dev.projectlink.prototype.identity.LocalIdentityBootstrap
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
import dev.projectlink.prototype.trust.LocalIdentityMetadata
import dev.projectlink.prototype.trust.NewPendingPeerRequest
import dev.projectlink.prototype.trust.RevocationReason
import dev.projectlink.prototype.trust.TrustStatus
import dev.projectlink.prototype.trust.TrustStoreWriteResult
import dev.projectlink.prototype.trust.TrustedDeviceRecord
import dev.projectlink.prototype.trust.TrustedDeviceStore
import java.security.PrivateKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    private var nextSessionIndex = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fakeClock = 1_000L
        nextSessionIndex = 0
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createController(transport: FakeTransport): SessionController {
        return SessionController(
            transport = transport,
            serviceId = "dev.projectlink.test",
            localDisplayName = "LINK-Temp-TEST",
            connectionTimeoutMs = 10_000L,
            clockMs = { fakeClock },
            sessionIdGenerator = {
                nextSessionIndex++
                nextSessionIndex.toString(16).padStart(16, '0')
            },
            dispatcher = dispatcher,
        )
    }

    private fun createViewModel(transport: FakeTransport): PrototypeViewModel {
        return PrototypeViewModel(sessionController = createController(transport))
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
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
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
                sessionId = sentPing.sessionId,
                sequence = sentPing.sequence,
                echoedSentAtEpochMs = sentPing.sentAtEpochMs,
                respondedAtEpochMs = fakeClock,
            )
        )
        transport.emit(TransportEvent.BytesReceived(peerId = "ep-1", payloadId = 10L, bytes = pongBytes))
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPongSequence)
        assertEquals(37L, vm.uiState.value.lastPongRoundTripMs)

        // Incoming PING gets automatic PONG reply echoing sessionId, sequence, and timestamp.
        val incomingSession = "abcdef0123456789"
        val incomingPing = PingPongProtocol.encode(
            PrototypeMessage.Ping(sessionId = incomingSession, sequence = 9L, sentAtEpochMs = 500L)
        )
        transport.emit(TransportEvent.BytesReceived(peerId = "ep-1", payloadId = 11L, bytes = incomingPing))
        runCurrent()
        val reply = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Pong
        assertEquals(incomingSession, reply.sessionId)
        assertEquals(9L, reply.sequence)
        assertEquals(500L, reply.echoedSentAtEpochMs)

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

        vm.rejectPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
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

    // Scenario 1: Peer disappears during discovery (and cancels active connection request timeout).
    @Test
    fun peerLostDuringDiscovery_removesPeerAndCancelsPendingRequestTimeout() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        vm.startDiscovery()
        runCurrent()
        val peer = DiscoveredPeer(id = "ep-vanish", displayName = "LINK-Temp-GONE")
        transport.emit(TransportEvent.PeerFound(peer))
        runCurrent()
        assertEquals(listOf(peer), vm.uiState.value.discoveredPeers)

        vm.connectToPeer(peer)
        runCurrent()
        assertEquals("ep-vanish", vm.uiState.value.requestingPeerId)

        transport.emit(TransportEvent.PeerLost("ep-vanish"))
        runCurrent()
        assertTrue(vm.uiState.value.discoveredPeers.isEmpty())
        assertNull(vm.uiState.value.requestingPeerId)
        assertTrue(vm.uiState.value.statusMessage.contains("disappeared", ignoreCase = true))

        // Advancing past timeout must NOT emit a second disconnect or timeout error.
        // Task 3.3I.11 Finding B: PeerLost itself performs tracked pre-initiation teardown once.
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(listOf("ep-vanish"), transport.disconnectedPeers)
        assertNull(vm.uiState.value.errorMessage)
    }

    // Scenario 2: Connection fails before acceptance (and stale failure does not tear down active session).
    @Test
    fun connectionFailsBeforeAcceptance_returnsCleanlyAndIgnoresStaleFailure() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        vm.startDiscovery()
        runCurrent()
        val peer = DiscoveredPeer(id = "ep-fail", displayName = "LINK-Temp-FAIL")
        transport.emit(TransportEvent.PeerFound(peer))
        runCurrent()
        vm.connectToPeer(peer)
        runCurrent()
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-fail", "LINK-Temp-FAIL", "2222", isIncoming = false)
            )
        )
        runCurrent()

        // Failure before local accept.
        transport.emit(TransportEvent.ConnectionFailed("ep-fail", "Radio link lost."))
        runCurrent()
        assertEquals(PrototypeScreen.DISCOVERY, vm.uiState.value.screen)
        assertNull(vm.uiState.value.pendingAuthentication)
        assertEquals("Radio link lost.", vm.uiState.value.errorMessage)

        // Start a new active session, then receive a stale failure from ep-fail.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-live", "LINK-Temp-LIVE", "3333", isIncoming = true)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-live", "LINK-Temp-LIVE")))
        runCurrent()
        assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)

        transport.emit(TransportEvent.ConnectionFailed("ep-fail", "Stale error"))
        runCurrent()
        assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)
        assertEquals("ep-live", vm.uiState.value.connectedPeer?.peerId)
    }

    // Scenario 4: Delayed ConnectionEstablished callback arriving after timeout must NOT enter CONNECTED.
    @Test
    fun delayedConnectionEstablishedAfterTimeout_isIgnoredAndDisconnected() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-late", "LINK-Temp-LATE", "5555", isIncoming = true)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()

        advanceTimeBy(10_001L)
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertEquals(listOf("ep-late"), transport.rejectedPeers)

        // Task 3.3I.9: While ep-late is quarantined awaiting terminal ConnectionRejected, a delayed
        // ConnectionEstablished must NOT be silently ignored — it must schedule a tracked
        // disconnectFromPeer() without entering CONNECTED, and upgrade cleanup to ESTABLISHED_DISCONNECT.
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-late", "LINK-Temp-LATE")))
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertEquals(listOf("ep-late"), transport.disconnectedPeers)

        // ConnectionRejected does NOT clear ESTABLISHED_DISCONNECT quarantine; Disconnected does.
        transport.emit(TransportEvent.ConnectionRejected("ep-late", "Connection timed out.", attemptToken = 1L))
        runCurrent()
        transport.emit(TransportEvent.Disconnected("ep-late", "Disconnected after timeout.", attemptToken = 1L))
        runCurrent()

        // Once quarantine clears, a still-later ConnectionEstablished is also disconnected.
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-late", "LINK-Temp-LATE")))
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertEquals(listOf("ep-late", "ep-late"), transport.disconnectedPeers)
    }

    // Scenario 4b: Unconfirmed ConnectionEstablished without local user accept must NOT enter CONNECTED.
    @Test
    fun connectionEstablishedWithoutLocalAccept_isRejectedAndDisconnected() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-no-consent", "LINK-Temp-NO", "6666", isIncoming = true)
            )
        )
        runCurrent()
        assertFalse(vm.uiState.value.localAcceptedAuth)

        transport.emit(
            TransportEvent.ConnectionEstablished(ConnectedPeer("ep-no-consent", "LINK-Temp-NO"))
        )
        runCurrent()
        assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertEquals(listOf("ep-no-consent"), transport.disconnectedPeers)
    }

    // Scenario 5: Duplicate and competing connection callbacks must not disrupt active confirmation or session.
    @Test
    fun duplicateAndCompetingConnectionCallbacks_preserveStateAndRejectCompetitor() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        val peerA = PendingAuthentication("ep-a", "LINK-Temp-AAAA", "1111", isIncoming = true)
        transport.emit(TransportEvent.ConnectionInitiated(peerA))
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertTrue(vm.uiState.value.localAcceptedAuth)

        // Duplicate initiation for same peer must keep localAcceptedAuth = true.
        transport.emit(TransportEvent.ConnectionInitiated(peerA))
        runCurrent()
        assertEquals("ep-a", vm.uiState.value.pendingAuthentication?.peerId)
        assertTrue(vm.uiState.value.localAcceptedAuth)
        assertTrue(transport.rejectedPeers.isEmpty())

        // Competing initiation from peer B must be rejected without hijacking pending auth.
        val peerB = PendingAuthentication("ep-b", "LINK-Temp-BBBB", "9999", isIncoming = true)
        transport.emit(TransportEvent.ConnectionInitiated(peerB))
        runCurrent()
        assertEquals("ep-a", vm.uiState.value.pendingAuthentication?.peerId)
        assertEquals(listOf("ep-b"), transport.rejectedPeers)

        // Establish peer A, then verify duplicate established and competing initiation are handled safely.
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-a", "LINK-Temp-AAAA")))
        runCurrent()
        assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)

        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-a", "LINK-Temp-AAAA")))
        runCurrent()
        assertEquals("ep-a", vm.uiState.value.connectedPeer?.peerId)
        assertTrue(transport.disconnectedPeers.isEmpty())

        // Confirm peer B's earlier competing rejection finished before testing another competing request.
        transport.emit(TransportEvent.ConnectionRejected("ep-b", "Rejected."))
        runCurrent()

        transport.emit(TransportEvent.ConnectionInitiated(peerB))
        runCurrent()
        assertEquals("ep-a", vm.uiState.value.connectedPeer?.peerId)
        assertEquals(listOf("ep-b", "ep-b"), transport.rejectedPeers)
    }

    // Scenario 6 & 7: Peer disconnect during active session, stale disconnect ignored, stale payload rejected.
    @Test
    fun activePeerDisconnect_staleEventsAndStalePayloads_areIsolatedSafely() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        // Establish session with ep-1 and send PING #1.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-1", "LINK-Temp-ONE", "1010", isIncoming = true)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-1", "LINK-Temp-ONE")))
        runCurrent()
        vm.sendPing()
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPingSequence)

        // Stale disconnect & transfer failure from unrelated old endpoint must be ignored.
        transport.emit(TransportEvent.Disconnected("ep-old", "Old disconnect"))
        transport.emit(
            TransportEvent.PayloadTransferProgress(
                peerId = "ep-old",
                payloadId = 77L,
                bytesTransferred = 0L,
                totalBytes = 10L,
                status = TransferStatus.FAILURE,
            )
        )
        runCurrent()
        assertEquals("ep-1", vm.uiState.value.connectedPeer?.peerId)
        assertNull(vm.uiState.value.errorMessage)

        // Active peer disconnects -> session clears and PING counter resets.
        transport.emit(TransportEvent.Disconnected("ep-1", "Peer left range."))
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertEquals(0L, vm.uiState.value.lastPingSequence)
        assertNull(vm.uiState.value.lastPongSequence)

        // Start session 2 with ep-2.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-2", "LINK-Temp-TWO", "2020", isIncoming = false)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-2", "LINK-Temp-TWO")))
        runCurrent()

        val sentCountBefore = transport.sentPayloads.size
        val stalePing = PingPongProtocol.encode(
            PrototypeMessage.Ping(sessionId = "0000000000000001", sequence = 1L, sentAtEpochMs = 100L)
        )
        transport.emit(TransportEvent.BytesReceived("ep-1", payloadId = 99L, bytes = stalePing))
        runCurrent()
        // Stale payload from ep-1 must be rejected and produce no PONG reply.
        assertEquals(sentCountBefore, transport.sentPayloads.size)
        assertNotNull(vm.uiState.value.errorMessage)
        assertEquals("ep-2", vm.uiState.value.connectedPeer?.peerId)
    }

    // Scenario 8: Disconnecting session 1 and starting session 2 resets sequence state and requires re-auth.
    @Test
    fun secondSessionAfterDisconnect_resetsSequenceCountersAndRequiresMutualAuth() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        // Session 1
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-s1", "LINK-Temp-S1", "4444", isIncoming = false)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-s1", "LINK-Temp-S1")))
        runCurrent()
        vm.sendPing()
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPingSequence)
        val sent1 = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        val pong1 = PingPongProtocol.encode(
            PrototypeMessage.Pong(sent1.sessionId, 1L, sent1.sentAtEpochMs, 1_010L)
        )
        transport.emit(TransportEvent.BytesReceived("ep-s1", 1L, pong1))
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPongSequence)

        vm.disconnect()
        runCurrent()
        assertEquals(0L, vm.uiState.value.lastPingSequence)
        assertNull(vm.uiState.value.lastPongSequence)
        assertNull(vm.uiState.value.lastPongRoundTripMs)

        // Nearby delivers terminal onDisconnected before ep-s1 may be reused.
        transport.emit(TransportEvent.Disconnected("ep-s1", "Disconnected."))
        runCurrent()

        // Session 2 on same endpoint ID starts fresh at PING #1 with no leaked RTT.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-s1", "LINK-Temp-S1", "7777", isIncoming = true)
            )
        )
        runCurrent()
        assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)
        assertFalse(vm.uiState.value.localAcceptedAuth)
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-s1", "LINK-Temp-S1")))
        runCurrent()

        // Delayed PONG #1 arriving before any PING #1 in session 2 must be ignored.
        transport.emit(TransportEvent.BytesReceived("ep-s1", 2L, pong1))
        runCurrent()
        assertNull(vm.uiState.value.lastPongSequence)
        assertNull(vm.uiState.value.lastPongRoundTripMs)

        vm.sendPing()
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPingSequence)
        val sent = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        assertEquals(1L, sent.sequence)
    }

    // Task 3.3E.1 Issue 1: Delayed PONG from Session 1 must NOT complete Session 2's pending PING #1
    // (even when sequence matches AND clockMs has not advanced!).
    @Test
    fun delayedPongFromSession1_doesNotCompleteSession2PendingPing1() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        // Session 1: connect and send PING #1 at fakeClock = 1_000L.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-SAME", "1212", isIncoming = false)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-same", "LINK-Temp-SAME")))
        runCurrent()
        vm.sendPing()
        runCurrent()
        val s1Ping = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        val s1Pong = PingPongProtocol.encode(
            PrototypeMessage.Pong(
                sessionId = s1Ping.sessionId,
                sequence = s1Ping.sequence,
                echoedSentAtEpochMs = s1Ping.sentAtEpochMs,
                respondedAtEpochMs = 1_005L,
            )
        )

        vm.disconnect()
        runCurrent()

        // Nearby delivers terminal onDisconnected before ep-same may be reused.
        transport.emit(TransportEvent.Disconnected("ep-same", "Disconnected."))
        runCurrent()

        // Session 2: reconnect on SAME endpoint ID and send PING #1 at SAME fakeClock = 1_000L.
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-same", "LINK-Temp-SAME", "3434", isIncoming = true)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-same", "LINK-Temp-SAME")))
        runCurrent()
        vm.sendPing()
        runCurrent()
        val s2Ping = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        assertEquals(1L, s2Ping.sequence)
        assertTrue(s1Ping.sessionId != s2Ping.sessionId)

        // Deliver delayed Session 1 PONG -> must NOT complete Session 2's pending PING #1!
        fakeClock = 1_050L
        transport.emit(TransportEvent.BytesReceived("ep-same", 50L, s1Pong))
        runCurrent()
        assertNull(vm.uiState.value.lastPongSequence)
        assertNull(vm.uiState.value.lastPongRoundTripMs)

        // Wrong echoedSentAtEpochMs with Session 2's sessionId -> must ALSO be ignored!
        val wrongTsPong = PingPongProtocol.encode(
            PrototypeMessage.Pong(
                sessionId = s2Ping.sessionId,
                sequence = s2Ping.sequence,
                echoedSentAtEpochMs = s2Ping.sentAtEpochMs + 1L,
                respondedAtEpochMs = 1_060L,
            )
        )
        transport.emit(TransportEvent.BytesReceived("ep-same", 51L, wrongTsPong))
        runCurrent()
        assertNull(vm.uiState.value.lastPongSequence)
        assertNull(vm.uiState.value.lastPongRoundTripMs)

        // Genuine matching Session 2 PONG -> MUST succeed and compute exact RTT!
        fakeClock = 1_080L
        val s2Pong = PingPongProtocol.encode(
            PrototypeMessage.Pong(
                sessionId = s2Ping.sessionId,
                sequence = s2Ping.sequence,
                echoedSentAtEpochMs = s2Ping.sentAtEpochMs,
                respondedAtEpochMs = 1_075L,
            )
        )
        transport.emit(TransportEvent.BytesReceived("ep-same", 52L, s2Pong))
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPongSequence)
        assertEquals(80L, vm.uiState.value.lastPongRoundTripMs)

        // Duplicate delivery of s2Pong -> must be ignored without corrupting state.
        fakeClock = 1_200L
        transport.emit(TransportEvent.BytesReceived("ep-same", 53L, s2Pong))
        runCurrent()
        assertEquals(80L, vm.uiState.value.lastPongRoundTripMs)
    }

    // Task 3.3E.1 Issue 2: Concurrent rapid sendPing() calls reserve distinct sequences safely,
    // and failure of one send must not corrupt the other.
    @Test
    fun concurrentSendPing_reservesDistinctSequencesAndIsolatesFailure() = runTest(dispatcher) {
        val gate1 = CompletableDeferred<Result<Long>>()
        val gate2 = CompletableDeferred<Result<Long>>()
        val sendGates = ArrayDeque(listOf(gate1, gate2))
        val transport = FakeTransport(sendGateProvider = { sendGates.removeFirstOrNull() })
        val vm = createViewModel(transport)
        runCurrent()

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-conc", "LINK-Temp-CONC", "5656", isIncoming = false)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer("ep-conc", "LINK-Temp-CONC")))
        runCurrent()

        // Fire two PINGs rapidly BEFORE either sendBytes() completes.
        fakeClock = 2_000L
        vm.sendPing()
        fakeClock = 2_010L
        vm.sendPing()
        runCurrent()

        assertEquals(2, transport.sentPayloads.size)
        val ping1 = PingPongProtocol.decode(transport.sentPayloads[0]).getOrThrow() as PrototypeMessage.Ping
        val ping2 = PingPongProtocol.decode(transport.sentPayloads[1]).getOrThrow() as PrototypeMessage.Ping
        assertEquals(1L, ping1.sequence)
        assertEquals(2L, ping2.sequence)
        assertEquals(2_000L, ping1.sentAtEpochMs)
        assertEquals(2_010L, ping2.sentAtEpochMs)

        // Fail PING #1 and succeed PING #2.
        gate1.complete(Result.failure(IllegalStateException("Transient send error")))
        gate2.complete(Result.success(2L))
        runCurrent()
        assertEquals(2L, vm.uiState.value.lastPingSequence)

        // PONG for PING #1 must now be ignored (its pending entry was removed on send failure).
        fakeClock = 2_050L
        val pong1 = PingPongProtocol.encode(
            PrototypeMessage.Pong(ping1.sessionId, 1L, ping1.sentAtEpochMs, 2_040L)
        )
        transport.emit(TransportEvent.BytesReceived("ep-conc", 10L, pong1))
        runCurrent()
        assertNull(vm.uiState.value.lastPongSequence)

        // PONG for PING #2 must match cleanly with exact RTT = 2050 - 2010 = 40 ms.
        val pong2 = PingPongProtocol.encode(
            PrototypeMessage.Pong(ping2.sessionId, 2L, ping2.sentAtEpochMs, 2_045L)
        )
        transport.emit(TransportEvent.BytesReceived("ep-conc", 11L, pong2))
        runCurrent()
        assertEquals(2L, vm.uiState.value.lastPongSequence)
        assertEquals(40L, vm.uiState.value.lastPongRoundTripMs)
    }

    // Task 3.3E.1 Issue 3: Competing incoming ConnectionInitiated during outgoing request to peer A
    // must reject peer B, preserve peer A's request, and NOT cancel/reset peer A's timeout.
    @Test
    fun competingIncomingDuringOutgoingRequest_preservesPeerAAndItsTimeout() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        vm.startDiscovery()
        runCurrent()
        val peerA = DiscoveredPeer(id = "ep-a", displayName = "LINK-Temp-AAAA")
        transport.emit(TransportEvent.PeerFound(peerA))
        runCurrent()

        vm.connectToPeer(peerA)
        runCurrent()
        assertEquals("ep-a", vm.uiState.value.requestingPeerId)

        // Advance halfway through the 10s timeout, then receive competing incoming request from peer B.
        advanceTimeBy(5_000L)
        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-b", "LINK-Temp-BBBB", "9999", isIncoming = true)
            )
        )
        runCurrent()

        // Peer B must be rejected; state remains DISCOVERY with requestingPeerId = ep-a.
        assertEquals(listOf("ep-b"), transport.rejectedPeers)
        assertEquals(PrototypeScreen.DISCOVERY, vm.uiState.value.screen)
        assertEquals("ep-a", vm.uiState.value.requestingPeerId)
        assertNull(vm.uiState.value.pendingAuthentication)

        // Advance remaining 5,001 ms -> peer A's ORIGINAL timeout must fire right on schedule.
        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals(listOf("ep-a"), transport.disconnectedPeers)
        assertNull(vm.uiState.value.requestingPeerId)
        assertTrue(vm.uiState.value.errorMessage?.contains("timed out", ignoreCase = true) == true)
    }

    // Scenario 9: Transport methods throwing exceptions are handled safely without crashing.
    @Test
    fun transportThrowingExceptions_updatesErrorStateWithoutCrashing() = runTest(dispatcher) {
        val transport = FakeTransport(throwOnAvailability = true, throwOnOperations = true)
        val vm = createViewModel(transport)
        runCurrent()

        assertTrue(vm.uiState.value.availability is TransportAvailability.Unavailable)

        transport.throwOnAvailability = false
        vm.refreshAvailability()
        runCurrent()
        assertTrue(vm.uiState.value.availability is TransportAvailability.Available)

        vm.startAdvertising()
        runCurrent()
        assertFalse(vm.uiState.value.isAdvertising)
        assertNotNull(vm.uiState.value.errorMessage)

        vm.startDiscovery()
        runCurrent()
        assertFalse(vm.uiState.value.isDiscovering)
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNotNull(vm.uiState.value.errorMessage)

        vm.connectToPeer(DiscoveredPeer("ep-throw", "LINK-Temp-ERR"))
        runCurrent()
        assertNull(vm.uiState.value.requestingPeerId)
        assertNotNull(vm.uiState.value.errorMessage)

        transport.emit(
            TransportEvent.ConnectionInitiated(
                PendingAuthentication("ep-throw", "LINK-Temp-ERR", "8888", isIncoming = true)
            )
        )
        runCurrent()
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.pendingAuthentication)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    // Task 3.3I.1: ViewModel clearing closes only UI-scoped identity resources and must NOT release
    // the SessionController or underlying transport.
    @Test
    fun viewModelCleanup_closesIdentityWithoutReleasingSessionController() = runTest(dispatcher) {
        val transport = FakeTransport(throwOnRelease = true)
        val controller = createController(transport)
        val store = CountingFakeStore()
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(NoOpThrowingBackend()),
            trustStore = store,
            ioDispatcher = dispatcher,
            ownsStore = true,
        )

        val viewModelStore = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return PrototypeViewModel(
                    sessionController = controller,
                    identityBootstrap = bootstrap,
                ) as T
            }
        }
        val vm = ViewModelProvider(viewModelStore, factory)[PrototypeViewModel::class.java]
        runCurrent()
        assertNotNull(vm.uiState.value.localIdentityState)

        viewModelStore.clear()
        assertEquals(1, store.closeCalls)
        assertEquals(0, transport.releaseCalls)
        assertFalse(controller.state.value.isClosed)

        // Future service owner closing the controller releases the transport safely (even if it throws).
        controller.close()
        runCurrent()
        assertTrue(controller.state.value.isClosed)
        assertEquals(1, transport.releaseCalls)
    }

    // Task 3.3I.1: Active session survives ViewModel clearing and remains available to a replacement UI observer.
    @Test
    fun clearedViewModel_activeSessionRemainsAvailableToReplacementViewModel() = runTest(dispatcher) {
        val transport = FakeTransport()
        val controller = createController(transport)

        val firstStore = ViewModelStore()
        val firstVm = ViewModelProvider(
            firstStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return PrototypeViewModel(sessionController = controller) as T
                }
            },
        )[PrototypeViewModel::class.java]
        runCurrent()

        connectPeer(transport, firstVm, peerId = "ep-survive", displayName = "LINK-Temp-SRV", token = "8181")
        firstVm.sendPing()
        runCurrent()
        val sentPing = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        assertEquals(1L, firstVm.uiState.value.lastPingSequence)

        // Destroy first ViewModel without disconnecting.
        firstStore.clear()
        assertEquals(0, transport.releaseCalls)
        assertTrue(transport.disconnectedPeers.isEmpty())
        assertFalse(controller.state.value.isClosed)
        assertEquals("ep-survive", controller.state.value.connectedPeer?.peerId)

        // Attach a replacement ViewModel observing the same SessionController.
        val secondStore = ViewModelStore()
        val secondVm = ViewModelProvider(
            secondStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return PrototypeViewModel(sessionController = controller) as T
                }
            },
        )[PrototypeViewModel::class.java]
        runCurrent()

        assertEquals(PrototypeScreen.CONNECTED, secondVm.uiState.value.screen)
        assertEquals("ep-survive", secondVm.uiState.value.connectedPeer?.peerId)
        assertEquals(1L, secondVm.uiState.value.lastPingSequence)

        // Receiving PONG after UI replacement completes the in-flight PING seamlessly.
        fakeClock += 22L
        transport.emit(
            TransportEvent.BytesReceived(
                peerId = "ep-survive",
                payloadId = 5L,
                bytes = PingPongProtocol.encode(
                    PrototypeMessage.Pong(sentPing.sessionId, sentPing.sequence, sentPing.sentAtEpochMs, fakeClock)
                ),
            )
        )
        runCurrent()
        assertEquals(1L, secondVm.uiState.value.lastPongSequence)
        assertEquals(22L, secondVm.uiState.value.lastPongRoundTripMs)

        // Explicit disconnect from the replacement UI tears down the active session.
        secondVm.disconnect()
        runCurrent()
        assertEquals(PrototypeScreen.HOME, secondVm.uiState.value.screen)
        assertNull(secondVm.uiState.value.connectedPeer)
        assertEquals(listOf("ep-survive"), transport.disconnectedPeers)

        secondStore.clear()
        controller.close()
        runCurrent()
    }

    @Test
    fun payloadFailureFollowedByDisconnect_clearsBannerAndPreservesLog() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        connectPeer(transport, vm, peerId = "ep-pf", displayName = "LINK-Temp-PF", token = "4141")
        vm.sendPing()
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPingSequence)

        transport.emit(
            TransportEvent.PayloadTransferProgress(
                peerId = "ep-pf",
                payloadId = 18L,
                bytesTransferred = 0L,
                totalBytes = 48L,
                status = TransferStatus.FAILURE,
            )
        )
        runCurrent()
        assertEquals("Payload transfer failure.", vm.uiState.value.errorMessage)
        assertTrue(
            vm.uiState.value.sessionLog.any { it.isError && it.message == "Payload #18 failure." }
        )

        transport.emit(TransportEvent.Disconnected("ep-pf", "Peer disconnected or left range."))
        runCurrent()

        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertNull(vm.uiState.value.errorMessage)
        assertEquals("Peer disconnected or left range.", vm.uiState.value.statusMessage)
        assertEquals(0L, vm.uiState.value.lastPingSequence)
        assertNull(vm.uiState.value.lastPongSequence)
        assertTrue(
            vm.uiState.value.sessionLog.any { it.isError && it.message == "Payload #18 failure." }
        )
        assertFalse(
            vm.uiState.value.sessionLog.any { !it.isError && it.message.contains("Payload #18") }
        )
    }

    @Test
    fun payloadCanceledFollowedByDisconnect_clearsBannerAndPreservesLog() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        connectPeer(transport, vm, peerId = "ep-pc", displayName = "LINK-Temp-PC", token = "4242")
        vm.sendPing()
        runCurrent()

        transport.emit(
            TransportEvent.PayloadTransferProgress(
                peerId = "ep-pc",
                payloadId = 22L,
                bytesTransferred = 12L,
                totalBytes = 48L,
                status = TransferStatus.CANCELED,
            )
        )
        runCurrent()
        assertEquals("Payload transfer canceled.", vm.uiState.value.errorMessage)

        transport.emit(TransportEvent.Disconnected("ep-pc", "Peer disconnected or left range."))
        runCurrent()

        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertNull(vm.uiState.value.errorMessage)
        assertEquals("Peer disconnected or left range.", vm.uiState.value.statusMessage)
        assertTrue(
            vm.uiState.value.sessionLog.any { it.isError && it.message == "Payload #22 canceled." }
        )
    }

    @Test
    fun normalDisconnectWithoutError_showsDisconnectedStatusAndNoError() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        connectPeer(transport, vm, peerId = "ep-ok", displayName = "LINK-Temp-OK", token = "4343")
        vm.sendPing()
        runCurrent()
        val sent = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        fakeClock += 15L
        transport.emit(
            TransportEvent.BytesReceived(
                peerId = "ep-ok",
                payloadId = 1L,
                bytes = PingPongProtocol.encode(
                    PrototypeMessage.Pong(sent.sessionId, sent.sequence, sent.sentAtEpochMs, fakeClock)
                ),
            )
        )
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPongSequence)
        assertNull(vm.uiState.value.errorMessage)

        transport.emit(TransportEvent.Disconnected("ep-ok", "Peer disconnected or left range."))
        runCurrent()

        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertNull(vm.uiState.value.errorMessage)
        assertEquals("Peer disconnected or left range.", vm.uiState.value.statusMessage)
        assertEquals(0L, vm.uiState.value.lastPingSequence)
        assertNull(vm.uiState.value.lastPongSequence)
    }

    @Test
    fun freshSessionAfterPayloadFailureAndDisconnect_exchangesPingPongCleanly() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        // Session 1 ends after a payload failure.
        connectPeer(transport, vm, peerId = "ep-re", displayName = "LINK-Temp-RE", token = "4444")
        vm.sendPing()
        runCurrent()
        transport.emit(
            TransportEvent.PayloadTransferProgress(
                peerId = "ep-re",
                payloadId = 30L,
                bytesTransferred = 0L,
                totalBytes = 48L,
                status = TransferStatus.FAILURE,
            )
        )
        runCurrent()
        transport.emit(TransportEvent.Disconnected("ep-re", "Peer disconnected or left range."))
        runCurrent()
        assertNull(vm.uiState.value.errorMessage)

        // Session 2 connects fresh and completes PING #1 / PONG #1.
        connectPeer(transport, vm, peerId = "ep-re", displayName = "LINK-Temp-RE", token = "4545")
        assertNull(vm.uiState.value.errorMessage)
        vm.sendPing()
        runCurrent()
        val ping2 = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow() as PrototypeMessage.Ping
        assertEquals(1L, ping2.sequence)
        fakeClock += 25L
        transport.emit(
            TransportEvent.BytesReceived(
                peerId = "ep-re",
                payloadId = 31L,
                bytes = PingPongProtocol.encode(
                    PrototypeMessage.Pong(ping2.sessionId, ping2.sequence, ping2.sentAtEpochMs, fakeClock)
                ),
            )
        )
        runCurrent()
        assertEquals(1L, vm.uiState.value.lastPongSequence)
        assertEquals(25L, vm.uiState.value.lastPongRoundTripMs)
        assertNull(vm.uiState.value.errorMessage)
        assertTrue(
            vm.uiState.value.sessionLog.any { it.isError && it.message == "Payload #30 failure." }
        )
    }

    @Test
    fun unrelatedImportantError_isNotClearedByDisconnect() = runTest(dispatcher) {
        val transport = FakeTransport()
        val vm = createViewModel(transport)
        runCurrent()

        connectPeer(transport, vm, peerId = "ep-imp", displayName = "LINK-Temp-IMP", token = "4646")
        transport.emit(
            TransportEvent.PayloadTransferProgress(
                peerId = "ep-imp",
                payloadId = 40L,
                bytesTransferred = 0L,
                totalBytes = 48L,
                status = TransferStatus.FAILURE,
            )
        )
        runCurrent()
        assertEquals("Payload transfer failure.", vm.uiState.value.errorMessage)

        transport.emit(TransportEvent.ErrorOccurred("Nearby service error."))
        runCurrent()
        assertEquals("Nearby service error.", vm.uiState.value.errorMessage)

        transport.emit(TransportEvent.Disconnected("ep-imp", "Peer disconnected or left range."))
        runCurrent()
        assertEquals(PrototypeScreen.HOME, vm.uiState.value.screen)
        assertNull(vm.uiState.value.connectedPeer)
        assertEquals("Nearby service error.", vm.uiState.value.errorMessage)

        // Same preservation guarantee for PermissionStatus.Denied.
        connectPeer(transport, vm, peerId = "ep-perm", displayName = "LINK-Temp-PRM", token = "4747")
        vm.updatePermissionStatus(PermissionStatus.Denied("Nearby permission missing."))
        runCurrent()
        transport.emit(TransportEvent.Disconnected("ep-perm", "Peer disconnected or left range."))
        runCurrent()
        assertEquals("Nearby permission missing.", vm.uiState.value.errorMessage)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.connectPeer(
        transport: FakeTransport,
        vm: PrototypeViewModel,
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
        vm.acceptPendingAuthentication(vm.uiState.value.pendingAuthentication!!.peerId, vm.uiState.value.pendingAuthentication!!.attemptToken)
        runCurrent()
        transport.emit(TransportEvent.ConnectionEstablished(ConnectedPeer(peerId, displayName)))
        runCurrent()
        assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)
    }

    private class FakeTransport(
        private val availability: TransportAvailability = TransportAvailability.Available,
        var throwOnAvailability: Boolean = false,
        var throwOnOperations: Boolean = false,
        var throwOnRelease: Boolean = false,
        private val sendGateProvider: (() -> CompletableDeferred<Result<Long>>?)? = null,
    ) : LocalTransport {
        override val transportLabel: String = "Fake Transport"
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 32)
        override val events: Flow<TransportEvent> = _events
        override val isEventCollectorReady: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

        var startAdvertisingCalls = 0
        var releaseCalls = 0
        val acceptedPeers = mutableListOf<String>()
        val rejectedPeers = mutableListOf<String>()
        val disconnectedPeers = mutableListOf<String>()
        val sentPayloads = mutableListOf<ByteArray>()
        private var nextAttemptToken = 1L
        private val activeTokensByPeer = mutableMapOf<String, Long>()

        suspend fun emit(event: TransportEvent) {
            val tagged = when (event) {
                is TransportEvent.ConnectionInitiated -> {
                    val auth = event.authentication
                    if (auth.attemptToken != null) {
                        activeTokensByPeer[auth.peerId] = auth.attemptToken
                        event
                    } else {
                        val token = activeTokensByPeer.getOrPut(auth.peerId) { nextAttemptToken++ }
                        event.copy(authentication = auth.copy(attemptToken = token))
                    }
                }
                is TransportEvent.ConnectionEstablished -> {
                    val resolvedToken = event.attemptToken ?: activeTokensByPeer[event.peer.peerId]
                    val resolvedDisposition = if (resolvedToken != null) {
                        EstablishmentDisposition.MATCHED
                    } else {
                        event.disposition
                    }
                    event.copy(attemptToken = resolvedToken, disposition = resolvedDisposition)
                }
                is TransportEvent.ConnectionRejected -> {
                    val token = event.attemptToken ?: activeTokensByPeer.remove(event.peerId)
                    event.copy(attemptToken = token)
                }
                is TransportEvent.ConnectionFailed -> {
                    val token = event.attemptToken ?: activeTokensByPeer.remove(event.peerId)
                    event.copy(attemptToken = token)
                }
                is TransportEvent.Disconnected -> {
                    val token = event.attemptToken ?: activeTokensByPeer.remove(event.peerId)
                    event.copy(attemptToken = token)
                }
                else -> event
            }
            _events.emit(tagged)
        }

        override fun checkAvailability(): TransportAvailability {
            if (throwOnAvailability) throw IllegalStateException("Availability boom")
            return availability
        }

        override suspend fun startAdvertising(localDisplayName: String, serviceId: String): Result<Unit> {
            startAdvertisingCalls++
            if (throwOnOperations) throw IllegalStateException("Advertise boom")
            return Result.success(Unit)
        }

        override suspend fun stopAdvertising() {
            if (throwOnOperations) throw IllegalStateException("Stop advertise boom")
        }

        override suspend fun startDiscovery(serviceId: String): Result<Unit> {
            if (throwOnOperations) throw IllegalStateException("Discover boom")
            return Result.success(Unit)
        }

        override suspend fun stopDiscovery() {
            if (throwOnOperations) throw IllegalStateException("Stop discover boom")
        }

        override suspend fun requestConnection(localDisplayName: String, peerId: String): Result<Unit> {
            if (throwOnOperations) throw IllegalStateException("Request boom")
            return Result.success(Unit)
        }

        override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?): Result<Unit> {
            if (throwOnOperations) throw IllegalStateException("Accept boom")
            acceptedPeers.add(peerId)
            return Result.success(Unit)
        }

        override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?): Result<Unit> {
            if (throwOnOperations) throw IllegalStateException("Reject boom")
            rejectedPeers.add(peerId)
            return Result.success(Unit)
        }

        override suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long> {
            if (throwOnOperations) throw IllegalStateException("Send boom")
            sentPayloads.add(bytes)
            val gate = sendGateProvider?.invoke()
            return if (gate != null) {
                gate.await()
            } else {
                Result.success(sentPayloads.size.toLong())
            }
        }

        override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) {
            if (throwOnOperations) throw IllegalStateException("Disconnect boom")
            disconnectedPeers.add(peerId)
        }

        override fun release() {
            releaseCalls++
            if (throwOnRelease) throw IllegalStateException("Release boom")
        }
    }

    private class CountingFakeStore : TrustedDeviceStore {
        var closeCalls = 0
        override fun getLocalIdentityMetadata(): LocalIdentityMetadata? = null
        override fun saveInitialLocalIdentityMetadata(metadata: LocalIdentityMetadata): Result<Unit> =
            Result.failure(IllegalStateException("Unused"))
        override fun getByFingerprint(fingerprintHex: String): TrustedDeviceRecord? = null
        override fun getByDeviceId(deviceId: String): TrustedDeviceRecord? = null
        override fun listByStatus(status: TrustStatus): List<TrustedDeviceRecord> = emptyList()
        override fun listAll(): List<TrustedDeviceRecord> = emptyList()
        override fun insertPendingPeer(request: NewPendingPeerRequest): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Unused")
        override fun revokePeer(
            fingerprintHex: String,
            reason: RevocationReason,
            revokedAtEpochMs: Long,
        ): TrustStoreWriteResult = TrustStoreWriteResult.OperationBlocked("Unused")
        override fun renameDisplayLabel(fingerprintHex: String, newLabel: String): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Unused")
        override fun forgetDisplayLabel(fingerprintHex: String): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Unused")
        override fun deletePendingPeer(fingerprintHex: String): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Unused")
        override fun updateLastSeen(fingerprintHex: String, epochMs: Long): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Unused")
        override fun close() {
            closeCalls++
        }
    }

    private class NoOpThrowingBackend : IdentityKeyBackend {
        override val supportsStrongBox: Boolean = false
        override fun loadExisting(alias: String): LoadedKeyPair? =
            throw IdentityBackendException.TemporarilyUnavailable("Simulated keystore busy")
        override fun generateP256KeyPair(alias: String, useStrongBox: Boolean): LoadedKeyPair =
            throw IdentityBackendException.TemporarilyUnavailable("Simulated keystore busy")
        override fun deleteKey(alias: String) = Unit
        override fun signSha256WithEcdsa(privateKey: PrivateKey, data: ByteArray): ByteArray =
            throw IdentityBackendException.TemporarilyUnavailable("Unused")
    }
}
