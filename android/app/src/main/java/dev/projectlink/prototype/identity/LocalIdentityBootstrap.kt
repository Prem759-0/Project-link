package dev.projectlink.prototype.identity

import android.content.Context
import dev.projectlink.prototype.trust.LocalIdentityMetadata
import dev.projectlink.prototype.trust.SqliteTrustedDeviceStore
import dev.projectlink.prototype.trust.TrustRecordValidator
import dev.projectlink.prototype.trust.TrustedDeviceStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * UI-safe projection of this installation's persistent local LINK identity.
 *
 * Intentionally excludes private key material, full SPKI bytes, raw secrets,
 * and pairing credentials.
 */
sealed interface LocalIdentityUiState {
    data object Loading : LocalIdentityUiState

    data class Ready(
        val shortDeviceId: String,
        val securityLevel: KeySecurityLevel,
        val wasNewlyCreated: Boolean,
    ) : LocalIdentityUiState

    data class Error(
        val title: String,
        val detail: String,
    ) : LocalIdentityUiState
}

/**
 * Detailed outcome returned by [LocalIdentityBootstrap.bootstrap].
 */
sealed interface LocalIdentityBootstrapResult {
    data class Ready(
        val shortDeviceId: String,
        val securityLevel: KeySecurityLevel,
        val wasNewlyCreated: Boolean,
    ) : LocalIdentityBootstrapResult

    data class KeyMissingOrInvalidated(
        val reason: String,
    ) : LocalIdentityBootstrapResult

    data class TemporarilyUnavailable(
        val reason: String,
    ) : LocalIdentityBootstrapResult

    data class MetadataMismatch(
        val reason: String,
    ) : LocalIdentityBootstrapResult

    data class DatabaseError(
        val reason: String,
    ) : LocalIdentityBootstrapResult

    data class UnrecoverableError(
        val reason: String,
    ) : LocalIdentityBootstrapResult

    fun toUiState(): LocalIdentityUiState = when (this) {
        is Ready -> LocalIdentityUiState.Ready(
            shortDeviceId = shortDeviceId,
            securityLevel = securityLevel,
            wasNewlyCreated = wasNewlyCreated,
        )

        is KeyMissingOrInvalidated -> LocalIdentityUiState.Error(
            title = "Identity Key Missing or Invalidated",
            detail = reason,
        )

        is TemporarilyUnavailable -> LocalIdentityUiState.Error(
            title = "Identity Temporarily Unavailable",
            detail = reason,
        )

        is MetadataMismatch -> LocalIdentityUiState.Error(
            title = "Identity Metadata Mismatch",
            detail = reason,
        )

        is DatabaseError -> LocalIdentityUiState.Error(
            title = "Identity Storage Error",
            detail = reason,
        )

        is UnrecoverableError -> LocalIdentityUiState.Error(
            title = "Identity Initialization Failed",
            detail = reason,
        )
    }
}

/**
 * Bootstraps this device's own persistent P-256 LINK identity using the existing
 * [DeviceIdentityProvider] and [TrustedDeviceStore] foundations (Task 3.3C).
 *
 * Security guarantees:
 * - Runs all Keystore and SQLite operations off the Android main thread via [ioDispatcher].
 * - Stores ONLY public identity metadata in SQLite (never private key material).
 * - Never creates, modifies, or deletes trusted-peer rows or `REVOKED` tombstones.
 * - Fails closed on missing/invalidated keys, transient Keystore errors, database errors,
 *   or any inconsistency between persisted metadata and the loaded Keystore key.
 * - Never silently regenerates or overwrites an existing identity.
 */
class LocalIdentityBootstrap(
    private val identityProvider: DeviceIdentityProvider,
    private val trustStoreProvider: () -> TrustedDeviceStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val localDisplayName: String = DEFAULT_LOCAL_DISPLAY_NAME,
    private val ownsStore: Boolean = false,
) {
    /** Convenience constructor for tests and callers holding an already-created [TrustedDeviceStore]. */
    constructor(
        identityProvider: DeviceIdentityProvider,
        trustStore: TrustedDeviceStore,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = System::currentTimeMillis,
        localDisplayName: String = DEFAULT_LOCAL_DISPLAY_NAME,
        ownsStore: Boolean = false,
    ) : this(
        identityProvider = identityProvider,
        trustStoreProvider = { trustStore },
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        localDisplayName = localDisplayName,
        ownsStore = ownsStore,
    )

    private val lock = Any()
    private var cachedStore: TrustedDeviceStore? = null

    suspend fun bootstrap(): LocalIdentityBootstrapResult = withContext(ioDispatcher) {
        synchronized(lock) {
            bootstrapBlocking()
        }
    }

    fun close() {
        synchronized(lock) {
            if (ownsStore) {
                runCatching { cachedStore?.close() }
                cachedStore = null
            }
        }
    }

    private fun bootstrapBlocking(): LocalIdentityBootstrapResult {
        val store = try {
            resolveStore()
        } catch (ex: Exception) {
            return LocalIdentityBootstrapResult.DatabaseError(
                reason = "Could not open local identity storage: ${ex.message ?: "unknown error"}. " +
                    "No new identity was generated.",
            )
        }

        val persisted = try {
            store.getLocalIdentityMetadata()
        } catch (ex: Exception) {
            return LocalIdentityBootstrapResult.DatabaseError(
                reason = "Could not read local identity storage: ${ex.message ?: "unknown error"}. " +
                    "No new identity was generated.",
            )
        }

        if (persisted == null) {
            return handleFirstInstall(store)
        }

        return handleExistingInstallation(persisted)
    }

    private fun handleFirstInstall(store: TrustedDeviceStore): LocalIdentityBootstrapResult {
        val status = identityProvider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false)
        return when (status) {
            is IdentityStatus.Available -> {
                val identity = status.identity
                val metadata = LocalIdentityMetadata(
                    deviceId = identity.deviceId,
                    keystoreAlias = identity.keystoreAlias,
                    publicKeySpkiDer = identity.publicKeySpkiDer.copyOf(),
                    publicKeyFingerprint = identity.publicKeyFingerprintHex,
                    securityLevel = identity.securityLevel,
                    displayName = localDisplayName,
                    createdAtEpochMs = clockMs().coerceAtLeast(0L),
                )

                val saveResult = try {
                    store.saveInitialLocalIdentityMetadata(metadata)
                } catch (ex: Exception) {
                    Result.failure(ex)
                }

                saveResult.fold(
                    onSuccess = {
                        LocalIdentityBootstrapResult.Ready(
                            shortDeviceId = shortenDeviceId(identity.deviceId),
                            securityLevel = identity.securityLevel,
                            wasNewlyCreated = status.wasNewlyCreated,
                        )
                    },
                    onFailure = { error ->
                        LocalIdentityBootstrapResult.DatabaseError(
                            reason = "Could not persist local identity metadata: ${error.message ?: "unknown error"}. " +
                                "Existing keystore key was not replaced.",
                        )
                    },
                )
            }

            is IdentityStatus.KeyMissingOrInvalidated -> LocalIdentityBootstrapResult.KeyMissingOrInvalidated(
                reason = status.reason,
            )

            is IdentityStatus.TemporarilyUnavailable -> LocalIdentityBootstrapResult.TemporarilyUnavailable(
                reason = status.reason,
            )

            is IdentityStatus.UnrecoverableError -> LocalIdentityBootstrapResult.UnrecoverableError(
                reason = status.reason,
            )
        }
    }

    private fun handleExistingInstallation(persisted: LocalIdentityMetadata): LocalIdentityBootstrapResult {
        val validation = TrustRecordValidator.validateLocalIdentity(persisted)
        if (validation.isFailure) {
            return LocalIdentityBootstrapResult.MetadataMismatch(
                reason = "Persisted local identity metadata is invalid: " +
                    "${validation.exceptionOrNull()?.message ?: "integrity check failed"}. " +
                    "Existing metadata was not overwritten.",
            )
        }

        val status = identityProvider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = true)
        return when (status) {
            is IdentityStatus.Available -> {
                val identity = status.identity
                if (status.wasNewlyCreated) {
                    return LocalIdentityBootstrapResult.MetadataMismatch(
                        reason = "Unexpected new key reported while persisted metadata exists. " +
                            "Refusing to overwrite identity metadata.",
                    )
                }

                val mismatchReason = verifyConsistency(persisted, identity)
                if (mismatchReason != null) {
                    return LocalIdentityBootstrapResult.MetadataMismatch(reason = mismatchReason)
                }

                LocalIdentityBootstrapResult.Ready(
                    shortDeviceId = shortenDeviceId(identity.deviceId),
                    securityLevel = identity.securityLevel,
                    wasNewlyCreated = false,
                )
            }

            is IdentityStatus.KeyMissingOrInvalidated -> LocalIdentityBootstrapResult.KeyMissingOrInvalidated(
                reason = status.reason,
            )

            is IdentityStatus.TemporarilyUnavailable -> LocalIdentityBootstrapResult.TemporarilyUnavailable(
                reason = status.reason,
            )

            is IdentityStatus.UnrecoverableError -> LocalIdentityBootstrapResult.UnrecoverableError(
                reason = status.reason,
            )
        }
    }

    private fun verifyConsistency(
        persisted: LocalIdentityMetadata,
        loaded: DeviceIdentity,
    ): String? {
        if (loaded.deviceId != persisted.deviceId) {
            return "Loaded device ID does not match persisted identity metadata. Existing metadata was not overwritten."
        }
        if (loaded.publicKeyFingerprintHex != persisted.publicKeyFingerprint) {
            return "Loaded public key fingerprint does not match persisted metadata. Existing metadata was not overwritten."
        }
        if (!loaded.publicKeySpkiDer.contentEquals(persisted.publicKeySpkiDer)) {
            return "Loaded public key does not match persisted metadata. Existing metadata was not overwritten."
        }
        if (loaded.keystoreAlias != persisted.keystoreAlias) {
            return "Loaded keystore alias does not match persisted metadata. Existing metadata was not overwritten."
        }
        return null
    }

    private fun resolveStore(): TrustedDeviceStore {
        cachedStore?.let { return it }
        val created = trustStoreProvider()
        cachedStore = created
        return created
    }

    companion object {
        const val DEFAULT_LOCAL_DISPLAY_NAME: String = "This Android Device"

        /**
         * Formats `dev_<64 hex>` into a short non-secret identifier for UI display,
         * e.g. `dev_a1b2c3d4…e5f6`. Never displays full SPKI bytes or key material.
         */
        fun shortenDeviceId(deviceId: String): String {
            val prefix = IdentityFingerprint.DEVICE_ID_PREFIX
            if (!deviceId.startsWith(prefix)) {
                return if (deviceId.length <= 16) deviceId else "${deviceId.take(12)}…"
            }
            val hex = deviceId.removePrefix(prefix)
            if (hex.length <= 12) return deviceId
            return "$prefix${hex.take(8)}…${hex.takeLast(4)}"
        }

        /**
         * Production Android factory wiring the real Keystore provider and `SQLiteOpenHelper`
         * store (instantiated lazily on the IO dispatcher so startup never blocks the main thread).
         */
        fun createAndroid(context: Context): LocalIdentityBootstrap {
            val appContext = context.applicationContext
            return LocalIdentityBootstrap(
                identityProvider = createAndroidDeviceIdentityProvider(appContext),
                trustStoreProvider = { SqliteTrustedDeviceStore(appContext) },
                ioDispatcher = Dispatchers.IO,
                ownsStore = true,
            )
        }
    }
}
