package dev.projectlink.prototype.identity

import dev.projectlink.prototype.protocol.PingPongProtocol
import dev.projectlink.prototype.protocol.PrototypeMessage
import dev.projectlink.prototype.state.PrototypeScreen
import dev.projectlink.prototype.state.PrototypeViewModel
import dev.projectlink.prototype.state.SessionController
import dev.projectlink.prototype.transport.ConnectedPeer
import dev.projectlink.prototype.transport.EstablishmentDisposition
import dev.projectlink.prototype.transport.LocalTransport
import dev.projectlink.prototype.transport.PendingAuthentication
import dev.projectlink.prototype.transport.TransportAvailability
import dev.projectlink.prototype.transport.TransportEvent
import dev.projectlink.prototype.trust.LocalIdentityMetadata
import dev.projectlink.prototype.trust.NewPendingPeerRequest
import dev.projectlink.prototype.trust.RevocationReason
import dev.projectlink.prototype.trust.TrustStoreWriteResult
import dev.projectlink.prototype.trust.TrustStatus
import dev.projectlink.prototype.trust.TrustedDeviceRecord
import dev.projectlink.prototype.trust.TrustedDeviceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

@OptIn(ExperimentalCoroutinesApi::class)
class LocalIdentityBootstrapTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // 1 & 2 & 10: First-install identity creation, metadata persistence, no trusted peers created.
    @Test
    fun firstInstall_createsIdentityPersistsPublicMetadataAndCreatesNoTrustedPeers() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val provider = DefaultDeviceIdentityProvider(backend)
        val store = FakeTrustedDeviceStore()
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = provider,
            trustStore = store,
            ioDispatcher = testDispatcher,
            clockMs = { 12_345L },
        )

        val result = bootstrap.bootstrap()

        assertTrue("Expected Ready, got $result", result is LocalIdentityBootstrapResult.Ready)
        val ready = result as LocalIdentityBootstrapResult.Ready
        assertTrue(ready.wasNewlyCreated)
        assertEquals(KeySecurityLevel.TEE, ready.securityLevel)
        assertEquals(1, backend.generateCalls)

        val saved = store.getLocalIdentityMetadata()
        assertNotNull(saved)
        assertEquals(LocalIdentityBootstrap.shortenDeviceId(saved!!.deviceId), ready.shortDeviceId)
        assertEquals(IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS, saved.keystoreAlias)
        assertEquals(12_345L, saved.createdAtEpochMs)
        assertTrue(IdentityFingerprint.validateP256SpkiDer(saved.publicKeySpkiDer).isSuccess)
        assertEquals(0, store.listAll().size)
    }

    // 3: Reopening the app reuses the same identity without regenerating.
    @Test
    fun subsequentLaunch_reusesSameIdentityAndMetadata() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore()
        val firstBootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
            clockMs = { 100L },
        )
        val first = firstBootstrap.bootstrap() as LocalIdentityBootstrapResult.Ready
        val firstMetadata = store.getLocalIdentityMetadata()!!

        // Simulate app restart with fresh provider/bootstrap wrappers over the same Keystore & DB.
        val secondBootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
            clockMs = { 999L },
        )
        val second = secondBootstrap.bootstrap()

        assertTrue("Expected Ready, got $second", second is LocalIdentityBootstrapResult.Ready)
        val reused = second as LocalIdentityBootstrapResult.Ready
        assertFalse(reused.wasNewlyCreated)
        assertEquals(first.shortDeviceId, reused.shortDeviceId)
        assertEquals(1, backend.generateCalls)
        assertEquals(firstMetadata, store.getLocalIdentityMetadata())
        assertEquals(0, store.listAll().size)
    }

    // 4: Two independently created identities differ.
    @Test
    fun twoIndependentInstallations_produceDistinctIdentities() = runTest(testDispatcher) {
        val storeA = FakeTrustedDeviceStore()
        val storeB = FakeTrustedDeviceStore()
        val bootstrapA = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(FakeIdentityKeyBackend()),
            trustStore = storeA,
            ioDispatcher = testDispatcher,
        )
        val bootstrapB = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(FakeIdentityKeyBackend()),
            trustStore = storeB,
            ioDispatcher = testDispatcher,
        )

        val a = bootstrapA.bootstrap() as LocalIdentityBootstrapResult.Ready
        val b = bootstrapB.bootstrap() as LocalIdentityBootstrapResult.Ready
        val metaA = storeA.getLocalIdentityMetadata()!!
        val metaB = storeB.getLocalIdentityMetadata()!!

        assertNotEquals(metaA.deviceId, metaB.deviceId)
        assertNotEquals(metaA.publicKeyFingerprint, metaB.publicKeyFingerprint)
        assertNotEquals(a.shortDeviceId, b.shortDeviceId)
    }

    // 5: Missing key with existing metadata fails closed (no regeneration, no overwrite).
    @Test
    fun missingKeyWithPersistedMetadata_failsClosedWithoutRegenerating() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore()
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
        )
        assertTrue(bootstrap.bootstrap() is LocalIdentityBootstrapResult.Ready)
        val originalMeta = store.getLocalIdentityMetadata()!!

        // Simulate key wiped/missing while DB metadata remains.
        backend.stored.clear()

        val result = bootstrap.bootstrap()
        assertTrue(
            "Expected KeyMissingOrInvalidated, got $result",
            result is LocalIdentityBootstrapResult.KeyMissingOrInvalidated,
        )
        assertEquals(1, backend.generateCalls)
        assertEquals(originalMeta, store.getLocalIdentityMetadata())
        assertTrue(result.toUiState() is LocalIdentityUiState.Error)
    }

    // 6: Invalidated key fails closed.
    @Test
    fun invalidatedKey_failsClosedWithoutRegenerating() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore()
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
        )
        assertTrue(bootstrap.bootstrap() is LocalIdentityBootstrapResult.Ready)
        val originalMeta = store.getLocalIdentityMetadata()!!

        backend.loadError = IdentityBackendException.KeyInvalidated("Biometric/OS key invalidated.")

        val result = bootstrap.bootstrap()
        assertTrue(
            "Expected KeyMissingOrInvalidated, got $result",
            result is LocalIdentityBootstrapResult.KeyMissingOrInvalidated,
        )
        assertEquals(1, backend.generateCalls)
        assertEquals(originalMeta, store.getLocalIdentityMetadata())
    }

    // 7a: Metadata/key mismatch (different Keystore key under same alias) fails closed.
    @Test
    fun metadataKeyMismatch_failsClosedWithoutOverwriting() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore()
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
        )
        assertTrue(bootstrap.bootstrap() is LocalIdentityBootstrapResult.Ready)
        val originalMeta = store.getLocalIdentityMetadata()!!

        // Swap in a different P-256 key under the same alias.
        val otherPair = newP256KeyPair()
        backend.stored[IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS] = LoadedKeyPair(
            alias = IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS,
            publicKeySpkiDer = otherPair.public.encoded,
            privateKey = otherPair.private,
            securityLevel = KeySecurityLevel.TEE,
        )

        val result = bootstrap.bootstrap()
        assertTrue(
            "Expected MetadataMismatch, got $result",
            result is LocalIdentityBootstrapResult.MetadataMismatch,
        )
        assertEquals(originalMeta, store.getLocalIdentityMetadata())
        assertEquals(1, backend.generateCalls)
    }

    // 7b: Metadata alias mismatch fails closed.
    @Test
    fun metadataAliasMismatch_failsClosed() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore()
        val initialBootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend, alias = "alias.one"),
            trustStore = store,
            ioDispatcher = testDispatcher,
        )
        assertTrue(initialBootstrap.bootstrap() is LocalIdentityBootstrapResult.Ready)
        val saved = store.getLocalIdentityMetadata()!!
        store.rawOverrideLocalMetadata(saved.copy(keystoreAlias = "alias.two"))

        val result = initialBootstrap.bootstrap()
        assertTrue(
            "Expected MetadataMismatch, got $result",
            result is LocalIdentityBootstrapResult.MetadataMismatch,
        )
    }

    // 8a: Database read error fails closed without generating any key.
    @Test
    fun databaseReadFailure_failsClosedWithoutGeneratingKey() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore(throwOnRead = IllegalStateException("disk full"))
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
        )

        val result = bootstrap.bootstrap()
        assertTrue("Expected DatabaseError, got $result", result is LocalIdentityBootstrapResult.DatabaseError)
        assertEquals(0, backend.generateCalls)
    }

    // 8b: Database write error fails closed and does not report Ready.
    @Test
    fun databaseWriteFailure_failsClosedAndDoesNotReportReady() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val store = FakeTrustedDeviceStore(failOnSave = IllegalStateException("readonly db"))
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStore = store,
            ioDispatcher = testDispatcher,
        )

        val result = bootstrap.bootstrap()
        assertTrue("Expected DatabaseError, got $result", result is LocalIdentityBootstrapResult.DatabaseError)
        assertNull(store.getLocalIdentityMetadata())
        assertTrue(result.toUiState() is LocalIdentityUiState.Error)
    }

    // 8c: Database open failure fails closed cleanly.
    @Test
    fun databaseOpenFailure_failsClosedWithoutTouchingKeystore() = runTest(testDispatcher) {
        val backend = FakeIdentityKeyBackend()
        val bootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend),
            trustStoreProvider = { throw IllegalStateException("storage unavailable") },
            ioDispatcher = testDispatcher,
        )

        val result = bootstrap.bootstrap()
        assertTrue("Expected DatabaseError, got $result", result is LocalIdentityBootstrapResult.DatabaseError)
        assertEquals(0, backend.generateCalls)
    }

    // 9 & 10: ViewModel integration preserves PING/PONG and creates zero trusted peers.
    @Test
    fun viewModelWithIdentityBootstrap_exposesReadyIdentityPreservesPingPongAndCreatesNoPeers() =
        runTest(testDispatcher) {
            val backend = FakeIdentityKeyBackend()
            val store = FakeTrustedDeviceStore()
            val bootstrap = LocalIdentityBootstrap(
                identityProvider = DefaultDeviceIdentityProvider(backend),
                trustStore = store,
                ioDispatcher = testDispatcher,
            )
            val transport = MinimalFakeTransport()
            val controller = SessionController(
                transport = transport,
                serviceId = "dev.projectlink.test",
                localDisplayName = "LINK-Temp-TEST",
                connectionTimeoutMs = 10_000L,
                clockMs = { 5_000L },
                dispatcher = testDispatcher,
            )
            val vm = PrototypeViewModel(
                sessionController = controller,
                identityBootstrap = bootstrap,
            )
            runCurrent()

            val idState = vm.uiState.value.localIdentityState
            assertTrue("Expected Ready UI state, got $idState", idState is LocalIdentityUiState.Ready)
            assertTrue((idState as LocalIdentityUiState.Ready).wasNewlyCreated)
            assertTrue(idState.shortDeviceId.startsWith("dev_"))
            assertTrue(idState.shortDeviceId.contains("…"))

            // Temporary Nearby session still requires mutual confirmation and exchanges PING/PONG.
            transport.emit(
                TransportEvent.ConnectionInitiated(
                    PendingAuthentication("ep-1", "LINK-Temp-PEER", "7442", isIncoming = true, attemptToken = 1L)
                )
            )
            runCurrent()
            assertEquals(PrototypeScreen.AUTHENTICATION, vm.uiState.value.screen)
            vm.acceptPendingAuthentication("ep-1", 1L)
            runCurrent()
            transport.emit(
                TransportEvent.ConnectionEstablished(
                    ConnectedPeer("ep-1", "LINK-Temp-PEER"),
                    attemptToken = 1L,
                    disposition = EstablishmentDisposition.MATCHED,
                )
            )
            runCurrent()
            assertEquals(PrototypeScreen.CONNECTED, vm.uiState.value.screen)

            vm.sendPing()
            runCurrent()
            assertEquals(1L, vm.uiState.value.lastPingSequence)
            val decoded = PingPongProtocol.decode(transport.sentPayloads.last()).getOrThrow()
            assertTrue(decoded is PrototypeMessage.Ping)

            // Confirm zero trusted peers were created automatically.
            assertEquals(0, store.listAll().size)
        }

    private fun newP256KeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private class FakeIdentityKeyBackend : IdentityKeyBackend {
        override val supportsStrongBox: Boolean = false
        val stored = mutableMapOf<String, LoadedKeyPair>()
        var generateCalls = 0
        var loadError: IdentityBackendException? = null

        override fun loadExisting(alias: String): LoadedKeyPair? {
            loadError?.let { throw it }
            return stored[alias]
        }

        override fun generateP256KeyPair(alias: String, useStrongBox: Boolean): LoadedKeyPair {
            generateCalls++
            val kp = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val loaded = LoadedKeyPair(
                alias = alias,
                publicKeySpkiDer = kp.public.encoded,
                privateKey = kp.private,
                securityLevel = KeySecurityLevel.TEE,
            )
            stored[alias] = loaded
            return loaded
        }

        override fun deleteKey(alias: String) {
            stored.remove(alias)
        }

        override fun signSha256WithEcdsa(privateKey: PrivateKey, data: ByteArray): ByteArray {
            return Signature.getInstance(IdentityFingerprint.SIGNATURE_ALGORITHM).run {
                initSign(privateKey)
                update(data)
                sign()
            }
        }
    }

    private class FakeTrustedDeviceStore(
        private val throwOnRead: Throwable? = null,
        private val failOnSave: Throwable? = null,
    ) : TrustedDeviceStore {
        private var localMetadata: LocalIdentityMetadata? = null
        private val peers = mutableMapOf<String, TrustedDeviceRecord>()

        fun rawOverrideLocalMetadata(metadata: LocalIdentityMetadata) {
            localMetadata = metadata
        }

        override fun getLocalIdentityMetadata(): LocalIdentityMetadata? {
            throwOnRead?.let { throw it }
            return localMetadata
        }

        override fun saveInitialLocalIdentityMetadata(metadata: LocalIdentityMetadata): Result<Unit> {
            failOnSave?.let { return Result.failure(it) }
            if (localMetadata != null) {
                return Result.failure(IllegalStateException("Local identity already exists."))
            }
            localMetadata = metadata
            return Result.success(Unit)
        }

        override fun getByFingerprint(fingerprintHex: String): TrustedDeviceRecord? = peers[fingerprintHex]
        override fun getByDeviceId(deviceId: String): TrustedDeviceRecord? =
            peers.values.firstOrNull { it.deviceId == deviceId }
        override fun listByStatus(status: TrustStatus): List<TrustedDeviceRecord> =
            peers.values.filter { it.status == status }
        override fun listAll(): List<TrustedDeviceRecord> = peers.values.toList()
        override fun insertPendingPeer(request: NewPendingPeerRequest): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Not used in bootstrap test.")
        override fun revokePeer(
            fingerprintHex: String,
            reason: RevocationReason,
            revokedAtEpochMs: Long,
        ): TrustStoreWriteResult = TrustStoreWriteResult.OperationBlocked("Not used in bootstrap test.")
        override fun renameDisplayLabel(fingerprintHex: String, newLabel: String): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Not used in bootstrap test.")
        override fun forgetDisplayLabel(fingerprintHex: String): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Not used in bootstrap test.")
        override fun deletePendingPeer(fingerprintHex: String): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Not used in bootstrap test.")
        override fun updateLastSeen(fingerprintHex: String, epochMs: Long): TrustStoreWriteResult =
            TrustStoreWriteResult.OperationBlocked("Not used in bootstrap test.")
        override fun close() = Unit
    }

    private class MinimalFakeTransport : LocalTransport {
        override val transportLabel: String = "Fake"
        private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 16)
        override val events: Flow<TransportEvent> = _events
        override val isEventCollectorReady: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()
        val sentPayloads = mutableListOf<ByteArray>()

        suspend fun emit(event: TransportEvent) = _events.emit(event)
        override fun checkAvailability(): TransportAvailability = TransportAvailability.Available
        override suspend fun startAdvertising(localDisplayName: String, serviceId: String) = Result.success(Unit)
        override suspend fun stopAdvertising() = Unit
        override suspend fun startDiscovery(serviceId: String) = Result.success(Unit)
        override suspend fun stopDiscovery() = Unit
        override suspend fun requestConnection(localDisplayName: String, peerId: String) = Result.success(Unit)
        override suspend fun acceptConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
        override suspend fun rejectConnection(peerId: String, expectedAttemptToken: Long?) = Result.success(Unit)
        override suspend fun sendBytes(peerId: String, bytes: ByteArray): Result<Long> {
            sentPayloads.add(bytes)
            return Result.success(sentPayloads.size.toLong())
        }
        override suspend fun disconnectFromPeer(peerId: String, expectedAttemptToken: Long?) = Unit
        override fun release() = Unit
    }
}
