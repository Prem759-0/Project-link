package dev.projectlink.prototype.identity

import java.security.PrivateKey
import java.security.Signature

/**
 * Exception hierarchy used by [IdentityKeyBackend] to distinguish lifecycle failures cleanly.
 * Callers must NEVER auto-regenerate a key on any of these exceptions.
 */
sealed class IdentityBackendException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    class KeyInvalidated(message: String, cause: Throwable? = null) :
        IdentityBackendException(message, cause)

    class StrongBoxUnavailable(message: String, cause: Throwable? = null) :
        IdentityBackendException(message, cause)

    class TemporarilyUnavailable(message: String, cause: Throwable? = null) :
        IdentityBackendException(message, cause)

    class Unrecoverable(message: String, cause: Throwable? = null) :
        IdentityBackendException(message, cause)
}

/**
 * Loaded key handle from [IdentityKeyBackend].
 * Note: [privateKey] stays opaque inside the Keystore provider (`encoded == null` on Android).
 */
data class LoadedKeyPair(
    val alias: String,
    val publicKeySpkiDer: ByteArray,
    val privateKey: PrivateKey,
    val securityLevel: KeySecurityLevel,
)

/**
 * Abstraction over Android Keystore so all identity lifecycle and fallback logic
 * is unit-testable on the JVM without requiring instrumentation or Robolectric.
 */
interface IdentityKeyBackend {
    val supportsStrongBox: Boolean

    @Throws(IdentityBackendException::class)
    fun loadExisting(alias: String): LoadedKeyPair?

    @Throws(IdentityBackendException::class)
    fun generateP256KeyPair(alias: String, useStrongBox: Boolean): LoadedKeyPair

    @Throws(IdentityBackendException::class)
    fun deleteKey(alias: String)

    @Throws(IdentityBackendException::class)
    fun signSha256WithEcdsa(privateKey: PrivateKey, data: ByteArray): ByteArray
}

/**
 * Persistent device identity contract (Task 3.3B-1).
 *
 * Security guarantees:
 * - Uses P-256 (`secp256r1`) ECDSA (`SHA256withECDSA`).
 * - Exports only DER-encoded X.509 SubjectPublicKeyInfo (`spki_der`).
 * - Never auto-replaces an invalidated, missing (when DB record exists), or unavailable key.
 * - Does not persist private keys anywhere outside the platform keystore.
 */
interface DeviceIdentityProvider {
    /** Read-only lookup of the existing key; never generates a key. */
    fun getExistingIdentity(): IdentityStatus

    /**
     * Loads the existing identity if present.
     *
     * Generates an initial P-256 identity **only** when no key exists AND
     * [hasPersistedIdentityRecord] is `false` (normal first installation).
     * Never silently generates a replacement key on missing-with-record, invalidated,
     * transient, or unrecoverable errors.
     */
    fun getOrCreateInitialIdentity(hasPersistedIdentityRecord: Boolean): IdentityStatus

    /** Signs [data] with the device's P-256 private key using `SHA256withECDSA` (ASN.1 DER). */
    fun sign(data: ByteArray): Result<ByteArray>

    /** Verifies an ASN.1 DER `SHA256withECDSA` signature against a validated P-256 SPKI DER key. */
    fun verify(spkiDer: ByteArray, data: ByteArray, signatureDer: ByteArray): Boolean

    /**
     * Intentional reset flow ONLY — must be invoked solely after explicit user confirmation
     * warning that existing trusted peers will treat this device as a brand-new identity.
     */
    fun resetIdentityAfterExplicitUserConfirmation(): IdentityStatus
}

/**
 * Default [DeviceIdentityProvider] backed by an [IdentityKeyBackend].
 */
class DefaultDeviceIdentityProvider(
    private val backend: IdentityKeyBackend,
    private val alias: String = IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS,
) : DeviceIdentityProvider {

    private val lock = Any()

    override fun getExistingIdentity(): IdentityStatus = synchronized(lock) {
        return try {
            val loaded = backend.loadExisting(alias)
                ?: return IdentityStatus.KeyMissingOrInvalidated(
                    alias = alias,
                    reason = "No identity key found in keystore for alias '$alias'.",
                )
            buildAvailableStatus(loaded, wasNewlyCreated = false)
        } catch (ex: IdentityBackendException.KeyInvalidated) {
            IdentityStatus.KeyMissingOrInvalidated(alias, ex.message ?: "Key invalidated.", ex)
        } catch (ex: IdentityBackendException.TemporarilyUnavailable) {
            IdentityStatus.TemporarilyUnavailable(ex.message ?: "Keystore temporarily unavailable.", ex)
        } catch (ex: IdentityBackendException) {
            IdentityStatus.UnrecoverableError(ex.message ?: "Keystore error.", ex)
        } catch (ex: Exception) {
            IdentityStatus.UnrecoverableError("Unexpected identity load error: ${ex.message}", ex)
        }
    }

    override fun getOrCreateInitialIdentity(hasPersistedIdentityRecord: Boolean): IdentityStatus =
        synchronized(lock) {
            val loaded = try {
                backend.loadExisting(alias)
            } catch (ex: IdentityBackendException.KeyInvalidated) {
                return IdentityStatus.KeyMissingOrInvalidated(
                    alias = alias,
                    reason = ex.message ?: "Existing identity key was permanently invalidated.",
                    cause = ex,
                )
            } catch (ex: IdentityBackendException.TemporarilyUnavailable) {
                return IdentityStatus.TemporarilyUnavailable(
                    reason = ex.message ?: "Keystore is temporarily unavailable; identity not replaced.",
                    cause = ex,
                )
            } catch (ex: IdentityBackendException) {
                return IdentityStatus.UnrecoverableError(
                    reason = ex.message ?: "Keystore error while loading identity; identity not replaced.",
                    cause = ex,
                )
            } catch (ex: Exception) {
                return IdentityStatus.UnrecoverableError(
                    reason = "Unexpected error while loading identity: ${ex.message}",
                    cause = ex,
                )
            }

            if (loaded != null) {
                return buildAvailableStatus(loaded, wasNewlyCreated = false)
            }

            if (hasPersistedIdentityRecord) {
                return IdentityStatus.KeyMissingOrInvalidated(
                    alias = alias,
                    reason = "Persisted identity metadata exists, but the keystore key is missing. " +
                        "Automatic replacement is blocked; explicit user reset is required.",
                )
            }

            return generateInitialKeyWithFallback()
        }

    override fun sign(data: ByteArray): Result<ByteArray> = synchronized(lock) {
        val loaded = try {
            backend.loadExisting(alias)
                ?: return Result.failure(
                    IllegalStateException("Cannot sign: identity key '$alias' is missing.")
                )
        } catch (ex: Exception) {
            return Result.failure(ex)
        }

        return runCatching {
            backend.signSha256WithEcdsa(loaded.privateKey, data)
        }
    }

    override fun verify(spkiDer: ByteArray, data: ByteArray, signatureDer: ByteArray): Boolean {
        if (signatureDer.isEmpty()) return false
        val publicKey = IdentityFingerprint.validateP256SpkiDer(spkiDer).getOrNull() ?: return false
        return try {
            Signature.getInstance(IdentityFingerprint.SIGNATURE_ALGORITHM).run {
                initVerify(publicKey)
                update(data)
                verify(signatureDer)
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun resetIdentityAfterExplicitUserConfirmation(): IdentityStatus = synchronized(lock) {
        return try {
            backend.deleteKey(alias)
            generateInitialKeyWithFallback()
        } catch (ex: IdentityBackendException.TemporarilyUnavailable) {
            IdentityStatus.TemporarilyUnavailable(
                reason = ex.message ?: "Keystore temporarily unavailable during explicit reset.",
                cause = ex,
            )
        } catch (ex: IdentityBackendException) {
            IdentityStatus.UnrecoverableError(
                reason = ex.message ?: "Failed to reset identity key.",
                cause = ex,
            )
        } catch (ex: Exception) {
            IdentityStatus.UnrecoverableError(
                reason = "Unexpected error during explicit identity reset: ${ex.message}",
                cause = ex,
            )
        }
    }

    private fun generateInitialKeyWithFallback(): IdentityStatus {
        return try {
            val generated = if (backend.supportsStrongBox) {
                try {
                    backend.generateP256KeyPair(alias, useStrongBox = true)
                } catch (_: IdentityBackendException.StrongBoxUnavailable) {
                    // Documented fallback: attempt standard TEE / Keystore if StrongBox rejects generation.
                    backend.generateP256KeyPair(alias, useStrongBox = false)
                }
            } else {
                backend.generateP256KeyPair(alias, useStrongBox = false)
            }
            buildAvailableStatus(generated, wasNewlyCreated = true)
        } catch (ex: IdentityBackendException.TemporarilyUnavailable) {
            IdentityStatus.TemporarilyUnavailable(
                reason = ex.message ?: "Keystore temporarily unavailable during initial key generation.",
                cause = ex,
            )
        } catch (ex: IdentityBackendException) {
            IdentityStatus.UnrecoverableError(
                reason = ex.message ?: "Failed to generate initial identity key.",
                cause = ex,
            )
        } catch (ex: Exception) {
            IdentityStatus.UnrecoverableError(
                reason = "Unexpected error generating initial identity key: ${ex.message}",
                cause = ex,
            )
        }
    }

    private fun buildAvailableStatus(
        loaded: LoadedKeyPair,
        wasNewlyCreated: Boolean,
    ): IdentityStatus {
        val validation = IdentityFingerprint.validateP256SpkiDer(loaded.publicKeySpkiDer)
        if (validation.isFailure) {
            return IdentityStatus.UnrecoverableError(
                reason = "Loaded key is not a valid canonical P-256 SPKI key.",
                cause = validation.exceptionOrNull(),
            )
        }

        val fingerprintHex = IdentityFingerprint.sha256Hex(loaded.publicKeySpkiDer)
        val deviceId = IdentityFingerprint.deriveDeviceId(fingerprintHex)
        return IdentityStatus.Available(
            identity = DeviceIdentity(
                deviceId = deviceId,
                publicKeySpkiDer = loaded.publicKeySpkiDer.copyOf(),
                publicKeyFingerprintHex = fingerprintHex,
                securityLevel = loaded.securityLevel,
                keystoreAlias = loaded.alias,
            ),
            wasNewlyCreated = wasNewlyCreated,
        )
    }
}
