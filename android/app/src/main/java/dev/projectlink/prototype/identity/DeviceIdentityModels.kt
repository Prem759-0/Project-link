package dev.projectlink.prototype.identity

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec

/**
 * Honest reporting of where a device's P-256 private key resides.
 */
enum class KeySecurityLevel {
    /** Dedicated StrongBox Secure Element chip (reported via API 31+ KeyInfo.getSecurityLevel()). */
    STRONGBOX,

    /** Trusted Execution Environment (reported via API 31+ KeyInfo.getSecurityLevel()). */
    TEE,

    /**
     * Hardware-backed key on Android 8.0-11 (API 26-30), where `isInsideSecureHardware()`
     * returns `true` but does NOT distinguish between StrongBox and TEE.
     */
    HARDWARE_BACKED_UNKNOWN,

    /** Software-backed key storage (no hardware isolation guarantee). */
    SOFTWARE,

    /** Security level could not be determined or Keystore metadata was unavailable. */
    UNKNOWN,
}

/**
 * Public metadata representing this installation's persistent device identity.
 * Never contains private key material.
 */
data class DeviceIdentity(
    val deviceId: String,
    val publicKeySpkiDer: ByteArray,
    val publicKeyFingerprintHex: String,
    val securityLevel: KeySecurityLevel,
    val keystoreAlias: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceIdentity) return false
        return deviceId == other.deviceId &&
            publicKeySpkiDer.contentEquals(other.publicKeySpkiDer) &&
            publicKeyFingerprintHex == other.publicKeyFingerprintHex &&
            securityLevel == other.securityLevel &&
            keystoreAlias == other.keystoreAlias
    }

    override fun hashCode(): Int {
        var result = deviceId.hashCode()
        result = 31 * result + publicKeySpkiDer.contentHashCode()
        result = 31 * result + publicKeyFingerprintHex.hashCode()
        result = 31 * result + securityLevel.hashCode()
        result = 31 * result + keystoreAlias.hashCode()
        return result
    }

    override fun toString(): String {
        return "DeviceIdentity(deviceId=$deviceId, securityLevel=$securityLevel, alias=$keystoreAlias)"
    }
}

/**
 * Explicit outcome of loading or initializing a device identity.
 *
 * Only [Available] indicates a usable identity. The error variants exist specifically
 * so callers never silently replace an invalidated, missing, or temporarily unavailable key.
 */
sealed interface IdentityStatus {
    data class Available(
        val identity: DeviceIdentity,
        val wasNewlyCreated: Boolean,
    ) : IdentityStatus

    /** Key is missing despite a persisted DB record, or permanently invalidated by the OS. */
    data class KeyMissingOrInvalidated(
        val alias: String,
        val reason: String,
        val cause: Throwable? = null,
    ) : IdentityStatus

    /** Keystore could not be reached temporarily (e.g., locked/busy/transient provider error). */
    data class TemporarilyUnavailable(
        val reason: String,
        val cause: Throwable? = null,
    ) : IdentityStatus

    /** Unexpected or unrecoverable failure; do NOT auto-generate a replacement identity. */
    data class UnrecoverableError(
        val reason: String,
        val cause: Throwable? = null,
    ) : IdentityStatus
}

/**
 * Shared identity fingerprint and SPKI validation helpers (Android & Windows compatible).
 */
object IdentityFingerprint {
    const val DEVICE_ID_PREFIX: String = "dev_"
    const val FINGERPRINT_HEX_LENGTH: Int = 64
    const val P256_CURVE_NAME: String = "secp256r1"
    const val SIGNATURE_ALGORITHM: String = "SHA256withECDSA"
    const val DEFAULT_KEYSTORE_ALIAS: String = "dev.projectlink.identity.device_key.v1"

    private const val P256_FIELD_BIT_LENGTH = 256
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /** Canonical SHA-256 fingerprint over DER-encoded X.509 SubjectPublicKeyInfo (64 lowercase hex chars). */
    fun sha256Hex(spkiDer: ByteArray): String {
        require(spkiDer.isNotEmpty()) { "SPKI DER bytes must not be empty." }
        val digest = MessageDigest.getInstance("SHA-256").digest(spkiDer)
        return bytesToLowerHex(digest)
    }

    /** Derives `dev_` + all 64 lowercase hexadecimal fingerprint characters. */
    fun deriveDeviceId(fingerprintHex: String): String {
        require(isValidFingerprintHex(fingerprintHex)) {
            "Fingerprint must be exactly $FINGERPRINT_HEX_LENGTH lowercase hex characters."
        }
        return DEVICE_ID_PREFIX + fingerprintHex
    }

    fun deriveDeviceIdFromSpki(spkiDer: ByteArray): String = deriveDeviceId(sha256Hex(spkiDer))

    fun isValidFingerprintHex(value: String): Boolean {
        return value.length == FINGERPRINT_HEX_LENGTH &&
            value.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /**
     * Validates that [spkiDer] is a canonical DER-encoded X.509 SubjectPublicKeyInfo
     * for an elliptic-curve public key on NIST P-256 (`secp256r1`).
     *
     * Rejects RSA, P-384, P-521, malformed encodings, and non-matching re-encodings.
     */
    fun validateP256SpkiDer(spkiDer: ByteArray): Result<ECPublicKey> {
        if (spkiDer.isEmpty()) {
            return Result.failure(IllegalArgumentException("SPKI DER bytes must not be empty."))
        }

        return runCatching {
            val keyFactory = KeyFactory.getInstance("EC")
            val parsed: PublicKey = keyFactory.generatePublic(X509EncodedKeySpec(spkiDer))
            val ecKey = parsed as? ECPublicKey
                ?: throw IllegalArgumentException("Public key is not an EC key.")

            val params: ECParameterSpec = ecKey.params
            if (!isNistP256(params)) {
                throw IllegalArgumentException(
                    "Unsupported EC curve (expected NIST P-256 / secp256r1)."
                )
            }

            // Ensure byte-level canonical SPKI encoding matches what JCA produces.
            val canonical = ecKey.encoded
                ?: throw IllegalArgumentException("Public key has no DER SPKI encoding.")
            if (!canonical.contentEquals(spkiDer)) {
                throw IllegalArgumentException("Non-canonical SPKI DER encoding rejected.")
            }

            ecKey
        }
    }

    /** Constant-time check comparing two equal-length byte arrays. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    private fun isNistP256(params: ECParameterSpec): Boolean {
        val fieldSize = params.curve.field.fieldSize
        if (fieldSize != P256_FIELD_BIT_LENGTH) return false
        // NIST P-256 (secp256r1) curve order n (FIPS 186-4 / SEC 2).
        val expectedOrder = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        val actualOrder = params.order.toString(16).lowercase().padStart(64, '0')
        return actualOrder == expectedOrder
    }

    internal fun bytesToLowerHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
