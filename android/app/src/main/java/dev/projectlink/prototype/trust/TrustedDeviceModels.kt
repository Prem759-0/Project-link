package dev.projectlink.prototype.trust

import dev.projectlink.prototype.identity.IdentityFingerprint
import dev.projectlink.prototype.identity.KeySecurityLevel

enum class TrustStatus(val dbValue: String) {
    PENDING("PENDING"),
    ACTIVE("ACTIVE"),
    REVOKED("REVOKED");

    companion object {
        fun fromDbValue(raw: String): TrustStatus {
            return entries.firstOrNull { it.dbValue == raw }
                ?: throw IllegalArgumentException("Unknown trust status: $raw")
        }
    }
}

/**
 * Approved device capabilities in the current milestone.
 * Only [PING_PONG] is permitted on ACTIVE records today.
 */
enum class DeviceCapability(val key: String) {
    PING_PONG("ping_pong");

    companion object {
        fun fromKey(raw: String): DeviceCapability? = entries.firstOrNull { it.key == raw }
    }
}

enum class RevocationReason(val dbValue: String) {
    USER_REMOVED("USER_REMOVED"),
    LOST_DEVICE("LOST_DEVICE"),
    KEY_MISMATCH("KEY_MISMATCH");

    companion object {
        fun fromDbValue(raw: String): RevocationReason {
            return entries.firstOrNull { it.dbValue == raw }
                ?: throw IllegalArgumentException("Unknown revocation reason: $raw")
        }
    }
}

/**
 * Sanitizes untrusted or user-edited peer display labels before storage or rendering.
 * Never used as an identity credential.
 */
object SafeDisplayLabel {
    const val MAX_LENGTH: Int = 40
    const val FALLBACK_LABEL: String = "Unnamed Device"

    private val BIDI_AND_FORMAT_CHARS: Set<Int> = setOf(
        0x200E, // LRM
        0x200F, // RLM
        0x202A, // LRE
        0x202B, // RLE
        0x202C, // PDF
        0x202D, // LRO
        0x202E, // RLO
        0x2066, // LRI
        0x2067, // RLI
        0x2068, // FSI
        0x2069, // PDI
        0xFEFF, // BOM / ZWNBSP
    )

    fun sanitize(raw: String): String {
        val builder = StringBuilder(raw.length.coerceAtMost(MAX_LENGTH))
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            val isControl = Character.isISOControl(cp) || cp == 0
            val isBidi = cp in BIDI_AND_FORMAT_CHARS
            if (isControl) {
                builder.append(' ')
            } else if (!isBidi) {
                builder.appendCodePoint(cp)
            }
            i += charCount
        }
        val collapsed = builder.toString().trim().replace(Regex("\\s+"), " ")
        if (collapsed.isEmpty()) return FALLBACK_LABEL
        return if (collapsed.length <= MAX_LENGTH) collapsed else collapsed.take(MAX_LENGTH).trimEnd()
    }
}

/**
 * Canonical, zero-dependency capability serializer (`{}` or `{"ping_pong":true}`).
 * Enforces the strict storage invariants:
 * - PENDING and REVOKED records MUST have zero permissions (`emptySet()`).
 * - ACTIVE records may carry only currently approved capabilities ([DeviceCapability.PING_PONG]).
 */
object CapabilityCodec {
    private val APPROVED_KEYS: Set<String> = setOf(DeviceCapability.PING_PONG.key)

    fun enforceForStatus(
        status: TrustStatus,
        requested: Set<DeviceCapability>,
    ): Set<DeviceCapability> {
        return when (status) {
            TrustStatus.PENDING, TrustStatus.REVOKED -> emptySet()
            TrustStatus.ACTIVE -> requested.filter { it.key in APPROVED_KEYS }.toSet()
        }
    }

    fun encode(capabilities: Set<DeviceCapability>): String {
        if (capabilities.isEmpty()) return "{}"
        val entries = capabilities
            .map { it.key }
            .sorted()
            .joinToString(",") { key -> "\"$key\":true" }
        return "{$entries}"
    }

    fun decodeStrict(status: TrustStatus, json: String): Set<DeviceCapability> {
        if (status == TrustStatus.PENDING || status == TrustStatus.REVOKED) {
            require(json.trim() == "{}") {
                "Records with status $status must not persist capabilities (found '$json')."
            }
            return emptySet()
        }

        val trimmed = json.trim()
        if (trimmed == "{}") return emptySet()
        require(trimmed.startsWith("{") && trimmed.endsWith("}")) {
            "Malformed capabilities JSON: '$json'."
        }

        val inner = trimmed.substring(1, trimmed.length - 1).trim()
        if (inner.isEmpty()) return emptySet()

        val result = mutableSetOf<DeviceCapability>()
        for (pair in inner.split(",")) {
            val kv = pair.split(":")
            require(kv.size == 2) { "Malformed capability entry: '$pair'." }
            val key = kv[0].trim().removeSurrounding("\"")
            val value = kv[1].trim()
            require(value == "true") { "Only boolean true capabilities are allowed: '$pair'." }
            val cap = DeviceCapability.fromKey(key)
                ?: throw IllegalArgumentException("Unapproved capability '$key' rejected.")
            result.add(cap)
        }
        return result
    }
}

/**
 * Local device public metadata persisted alongside the trusted-peer table.
 * NEVER stores private key bytes.
 */
data class LocalIdentityMetadata(
    val deviceId: String,
    val keystoreAlias: String,
    val publicKeySpkiDer: ByteArray,
    val publicKeyFingerprint: String,
    val securityLevel: KeySecurityLevel,
    val displayName: String,
    val createdAtEpochMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LocalIdentityMetadata) return false
        return deviceId == other.deviceId &&
            keystoreAlias == other.keystoreAlias &&
            publicKeySpkiDer.contentEquals(other.publicKeySpkiDer) &&
            publicKeyFingerprint == other.publicKeyFingerprint &&
            securityLevel == other.securityLevel &&
            displayName == other.displayName &&
            createdAtEpochMs == other.createdAtEpochMs
    }

    override fun hashCode(): Int {
        var result = deviceId.hashCode()
        result = 31 * result + keystoreAlias.hashCode()
        result = 31 * result + publicKeySpkiDer.contentHashCode()
        result = 31 * result + publicKeyFingerprint.hashCode()
        result = 31 * result + securityLevel.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + createdAtEpochMs.hashCode()
        return result
    }
}

/**
 * Row model for `trusted_peers`.
 *
 * Security invariants:
 * - [deviceId] is ALWAYS derived locally from [publicKeyFingerprint] (`dev_<64 lowercase hex>`).
 * - [pairingHash] is 32 bytes (SHA-256 transcript digest) and retained after ACTIVE/REVOKED.
 * - [capabilities] is always empty for PENDING and REVOKED records.
 */
data class TrustedDeviceRecord(
    val publicKeyFingerprint: String,
    val deviceId: String,
    val publicKeySpkiDer: ByteArray,
    val displayLabel: String,
    val platform: String,
    val pairingProtocolVersion: Int,
    val pairingHash: ByteArray,
    val status: TrustStatus,
    val createdAtEpochMs: Long,
    val lastSeenAtEpochMs: Long?,
    val revokedAtEpochMs: Long?,
    val revokedReason: RevocationReason?,
    val capabilities: Set<DeviceCapability>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrustedDeviceRecord) return false
        return publicKeyFingerprint == other.publicKeyFingerprint &&
            deviceId == other.deviceId &&
            publicKeySpkiDer.contentEquals(other.publicKeySpkiDer) &&
            displayLabel == other.displayLabel &&
            platform == other.platform &&
            pairingProtocolVersion == other.pairingProtocolVersion &&
            pairingHash.contentEquals(other.pairingHash) &&
            status == other.status &&
            createdAtEpochMs == other.createdAtEpochMs &&
            lastSeenAtEpochMs == other.lastSeenAtEpochMs &&
            revokedAtEpochMs == other.revokedAtEpochMs &&
            revokedReason == other.revokedReason &&
            capabilities == other.capabilities
    }

    override fun hashCode(): Int {
        var result = publicKeyFingerprint.hashCode()
        result = 31 * result + deviceId.hashCode()
        result = 31 * result + publicKeySpkiDer.contentHashCode()
        result = 31 * result + displayLabel.hashCode()
        result = 31 * result + platform.hashCode()
        result = 31 * result + pairingProtocolVersion
        result = 31 * result + pairingHash.contentHashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + createdAtEpochMs.hashCode()
        result = 31 * result + (lastSeenAtEpochMs?.hashCode() ?: 0)
        result = 31 * result + (revokedAtEpochMs?.hashCode() ?: 0)
        result = 31 * result + (revokedReason?.hashCode() ?: 0)
        result = 31 * result + capabilities.hashCode()
        return result
    }
}

/**
 * Input request for storing a new PENDING peer record.
 * Deliberately omits `deviceId` (always derived locally from validated SPKI) and
 * omits `capabilities` (PENDING records always carry zero permissions).
 */
data class NewPendingPeerRequest(
    val publicKeySpkiDer: ByteArray,
    val displayLabel: String,
    val platform: String,
    val pairingProtocolVersion: Int,
    val pairingHash: ByteArray,
    val createdAtEpochMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NewPendingPeerRequest) return false
        return publicKeySpkiDer.contentEquals(other.publicKeySpkiDer) &&
            displayLabel == other.displayLabel &&
            platform == other.platform &&
            pairingProtocolVersion == other.pairingProtocolVersion &&
            pairingHash.contentEquals(other.pairingHash) &&
            createdAtEpochMs == other.createdAtEpochMs
    }

    override fun hashCode(): Int {
        var result = publicKeySpkiDer.contentHashCode()
        result = 31 * result + displayLabel.hashCode()
        result = 31 * result + platform.hashCode()
        result = 31 * result + pairingProtocolVersion
        result = 31 * result + pairingHash.contentHashCode()
        result = 31 * result + createdAtEpochMs.hashCode()
        return result
    }
}

sealed interface TrustStoreWriteResult {
    data class Success(val record: TrustedDeviceRecord) : TrustStoreWriteResult
    data class ConflictPendingExists(val fingerprint: String) : TrustStoreWriteResult
    data class ConflictActiveExists(val fingerprint: String) : TrustStoreWriteResult
    data class ConflictRevokedExists(val fingerprint: String) : TrustStoreWriteResult
    data class NotFound(val fingerprint: String) : TrustStoreWriteResult
    data class OperationBlocked(val reason: String) : TrustStoreWriteResult
    data class ValidationError(val reason: String) : TrustStoreWriteResult
    data class DatabaseError(val reason: String, val cause: Throwable? = null) : TrustStoreWriteResult
}

/**
 * Pure validation helper enforcing SPKI, fingerprint, pairing hash, label, and capability invariants.
 */
object TrustRecordValidator {
    const val PAIRING_HASH_LENGTH_BYTES: Int = 32

    fun buildPendingRecord(request: NewPendingPeerRequest): Result<TrustedDeviceRecord> {
        return runCatching {
            IdentityFingerprint.validateP256SpkiDer(request.publicKeySpkiDer).getOrThrow()
            require(request.pairingHash.size == PAIRING_HASH_LENGTH_BYTES) {
                "pairing_hash must be exactly $PAIRING_HASH_LENGTH_BYTES bytes."
            }
            require(request.pairingProtocolVersion >= 1) {
                "pairingProtocolVersion must be >= 1."
            }
            require(request.platform.isNotBlank() && request.platform.length <= 24) {
                "platform must be non-blank and <= 24 characters."
            }
            require(request.createdAtEpochMs >= 0L) {
                "createdAtEpochMs must be non-negative."
            }

            val fingerprint = IdentityFingerprint.sha256Hex(request.publicKeySpkiDer)
            val deviceId = IdentityFingerprint.deriveDeviceId(fingerprint)

            TrustedDeviceRecord(
                publicKeyFingerprint = fingerprint,
                deviceId = deviceId,
                publicKeySpkiDer = request.publicKeySpkiDer.copyOf(),
                displayLabel = SafeDisplayLabel.sanitize(request.displayLabel),
                platform = request.platform.trim().lowercase(),
                pairingProtocolVersion = request.pairingProtocolVersion,
                pairingHash = request.pairingHash.copyOf(),
                status = TrustStatus.PENDING,
                createdAtEpochMs = request.createdAtEpochMs,
                lastSeenAtEpochMs = null,
                revokedAtEpochMs = null,
                revokedReason = null,
                capabilities = emptySet(),
            )
        }
    }

    fun validateLocalIdentity(metadata: LocalIdentityMetadata): Result<LocalIdentityMetadata> {
        return runCatching {
            IdentityFingerprint.validateP256SpkiDer(metadata.publicKeySpkiDer).getOrThrow()
            val expectedFingerprint = IdentityFingerprint.sha256Hex(metadata.publicKeySpkiDer)
            require(metadata.publicKeyFingerprint == expectedFingerprint) {
                "local publicKeyFingerprint does not match SHA-256(publicKeySpkiDer)."
            }
            val expectedDeviceId = IdentityFingerprint.deriveDeviceId(expectedFingerprint)
            require(metadata.deviceId == expectedDeviceId) {
                "local deviceId does not match derived dev_<fingerprint>."
            }
            require(metadata.keystoreAlias.isNotBlank()) {
                "keystoreAlias must not be blank."
            }
            metadata.copy(
                publicKeySpkiDer = metadata.publicKeySpkiDer.copyOf(),
                displayName = SafeDisplayLabel.sanitize(metadata.displayName),
            )
        }
    }

    fun validatePersistedRecord(record: TrustedDeviceRecord): Result<Unit> {
        return runCatching {
            IdentityFingerprint.validateP256SpkiDer(record.publicKeySpkiDer).getOrThrow()
            val expectedFingerprint = IdentityFingerprint.sha256Hex(record.publicKeySpkiDer)
            require(record.publicKeyFingerprint == expectedFingerprint) {
                "Stored fingerprint mismatch."
            }
            require(record.deviceId == IdentityFingerprint.deriveDeviceId(expectedFingerprint)) {
                "Stored device_id mismatch."
            }
            require(record.pairingHash.size == PAIRING_HASH_LENGTH_BYTES) {
                "pairing_hash must be $PAIRING_HASH_LENGTH_BYTES bytes."
            }
            when (record.status) {
                TrustStatus.PENDING, TrustStatus.REVOKED -> require(record.capabilities.isEmpty()) {
                    "${record.status} record must have zero capabilities."
                }
                TrustStatus.ACTIVE -> require(
                    record.capabilities.all { it == DeviceCapability.PING_PONG }
                ) {
                    "ACTIVE record contains unapproved capabilities."
                }
            }
            if (record.status == TrustStatus.REVOKED) {
                require(record.revokedAtEpochMs != null && record.revokedReason != null) {
                    "REVOKED record must carry revoked_at_epoch_ms and revoked_reason."
                }
            } else {
                require(record.revokedAtEpochMs == null && record.revokedReason == null) {
                    "${record.status} record must not carry revocation metadata."
                }
            }
        }
    }
}
