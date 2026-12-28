package dev.projectlink.prototype.identity

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Real Android Keystore implementation of [IdentityKeyBackend].
 *
 * Security notes:
 * - Generates a non-exportable P-256 (`secp256r1`) EC key pair in `"AndroidKeyStore"`.
 * - Attempts StrongBox only when supported (API 28+ with `FEATURE_STRONGBOX_KEYSTORE`);
 *   falls back to standard TEE/Keystore on `StrongBoxUnavailableException`.
 * - Reports actual key protection tier honestly via `KeyInfo.getSecurityLevel()` (API 31+)
 *   or `KeyInfo.isInsideSecureHardware()` (API 26-30 -> [KeySecurityLevel.HARDWARE_BACKED_UNKNOWN]
 *   when true, because API 26-30 cannot prove TEE vs StrongBox).
 * - Never persists private keys outside Android Keystore.
 */
class AndroidKeystoreBackend(
    context: Context,
) : IdentityKeyBackend {

    private val appContext: Context = context.applicationContext

    override val supportsStrongBox: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    override fun loadExisting(alias: String): LoadedKeyPair? {
        val keyStore = openKeyStore()
        val contains = try {
            keyStore.containsAlias(alias)
        } catch (ex: Exception) {
            throw IdentityBackendException.TemporarilyUnavailable(
                "Unable to query Android Keystore alias '$alias'.",
                ex,
            )
        }
        if (!contains) return null

        val entry = try {
            keyStore.getEntry(alias, null)
        } catch (ex: KeyPermanentlyInvalidatedException) {
            throw IdentityBackendException.KeyInvalidated(
                "Identity key '$alias' was permanently invalidated by Android.",
                ex,
            )
        } catch (ex: ProviderException) {
            throw IdentityBackendException.TemporarilyUnavailable(
                "Android Keystore provider error loading '$alias'.",
                ex,
            )
        } catch (ex: Exception) {
            throw IdentityBackendException.Unrecoverable(
                "Failed to load identity key entry '$alias'.",
                ex,
            )
        } ?: return null

        val privateKeyEntry = entry as? KeyStore.PrivateKeyEntry
            ?: throw IdentityBackendException.Unrecoverable(
                "Keystore entry '$alias' is not a PrivateKeyEntry."
            )

        val spkiDer = privateKeyEntry.certificate?.publicKey?.encoded
            ?: throw IdentityBackendException.Unrecoverable(
                "Keystore entry '$alias' has no public key SPKI encoding."
            )

        val level = inspectSecurityLevel(privateKeyEntry.privateKey)
        return LoadedKeyPair(
            alias = alias,
            publicKeySpkiDer = spkiDer,
            privateKey = privateKeyEntry.privateKey,
            securityLevel = level,
        )
    }

    override fun generateP256KeyPair(alias: String, useStrongBox: Boolean): LoadedKeyPair {
        val keyPairGenerator = try {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE_PROVIDER)
        } catch (ex: Exception) {
            throw IdentityBackendException.Unrecoverable(
                "EC KeyPairGenerator unavailable in AndroidKeyStore.",
                ex,
            )
        }

        val specBuilder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec(IdentityFingerprint.P256_CURVE_NAME))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)

        if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            specBuilder.setIsStrongBoxBacked(true)
        }

        val keyPair = try {
            keyPairGenerator.initialize(specBuilder.build())
            keyPairGenerator.generateKeyPair()
        } catch (ex: Exception) {
            if (useStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isStrongBoxFailure(ex)) {
                throw IdentityBackendException.StrongBoxUnavailable(
                    "StrongBox could not generate P-256 identity key; falling back to TEE/Keystore.",
                    ex,
                )
            }
            if (ex is ProviderException) {
                throw IdentityBackendException.TemporarilyUnavailable(
                    "Android Keystore provider failed while generating key.",
                    ex,
                )
            }
            throw IdentityBackendException.Unrecoverable(
                "Failed to generate P-256 identity key in Android Keystore.",
                ex,
            )
        }

        val spkiDer = keyPair.public.encoded
            ?: throw IdentityBackendException.Unrecoverable(
                "Generated public key returned null SPKI encoding."
            )

        val level = inspectSecurityLevel(keyPair.private)
        return LoadedKeyPair(
            alias = alias,
            publicKeySpkiDer = spkiDer,
            privateKey = keyPair.private,
            securityLevel = level,
        )
    }

    override fun deleteKey(alias: String) {
        val keyStore = openKeyStore()
        try {
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        } catch (ex: ProviderException) {
            throw IdentityBackendException.TemporarilyUnavailable(
                "Android Keystore provider error deleting '$alias'.",
                ex,
            )
        } catch (ex: Exception) {
            throw IdentityBackendException.Unrecoverable(
                "Failed to delete identity key '$alias'.",
                ex,
            )
        }
    }

    override fun signSha256WithEcdsa(privateKey: PrivateKey, data: ByteArray): ByteArray {
        return try {
            Signature.getInstance(IdentityFingerprint.SIGNATURE_ALGORITHM).run {
                initSign(privateKey)
                update(data)
                sign()
            }
        } catch (ex: KeyPermanentlyInvalidatedException) {
            throw IdentityBackendException.KeyInvalidated(
                "Identity key was permanently invalidated before signing.",
                ex,
            )
        } catch (ex: ProviderException) {
            throw IdentityBackendException.TemporarilyUnavailable(
                "Android Keystore provider error while signing.",
                ex,
            )
        } catch (ex: Exception) {
            throw IdentityBackendException.Unrecoverable(
                "ECDSA signing failed.",
                ex,
            )
        }
    }

    private fun openKeyStore(): KeyStore {
        return try {
            KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        } catch (ex: Exception) {
            throw IdentityBackendException.TemporarilyUnavailable(
                "Unable to open Android Keystore.",
                ex,
            )
        }
    }

    private fun inspectSecurityLevel(privateKey: PrivateKey): KeySecurityLevel {
        return try {
            val factory = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE_PROVIDER)
            val keyInfo = factory.getKeySpec(privateKey, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (keyInfo.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeySecurityLevel.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> KeySecurityLevel.TEE
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> KeySecurityLevel.SOFTWARE
                    else -> KeySecurityLevel.UNKNOWN
                }
            } else {
                // Pre-API-31 isInsideSecureHardware() does not distinguish StrongBox vs TEE.
                @Suppress("DEPRECATION")
                if (keyInfo.isInsideSecureHardware) {
                    KeySecurityLevel.HARDWARE_BACKED_UNKNOWN
                } else {
                    KeySecurityLevel.SOFTWARE
                }
            }
        } catch (_: Exception) {
            KeySecurityLevel.UNKNOWN
        }
    }

    private fun isStrongBoxFailure(ex: Exception): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (ex is StrongBoxUnavailableException || ex.cause is StrongBoxUnavailableException)
    }

    companion object {
        const val ANDROID_KEYSTORE_PROVIDER: String = "AndroidKeyStore"
    }
}

/** Convenience factory for production Android code (Task 3.3B-1 foundation only; not wired to UI yet). */
fun createAndroidDeviceIdentityProvider(
    context: Context,
    alias: String = IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS,
): DeviceIdentityProvider {
    return DefaultDeviceIdentityProvider(
        backend = AndroidKeystoreBackend(context),
        alias = alias,
    )
}
