package dev.projectlink.prototype.trust

/**
 * Storage contract for Task 3.3B-2 trusted-device metadata.
 *
 * Mandatory exclusions in this task:
 * - Intentionally provides NO `promotePendingToActive()` or reconciliation method.
 * - Never uses `INSERT OR REPLACE`.
 * - Never overwrites ACTIVE or REVOKED records via a new pairing insert.
 * - Never deletes or clears a REVOKED tombstone via ordinary Forget/rename operations.
 */
interface TrustedDeviceStore {
    // Local identity metadata (public key metadata only — NEVER private keys).
    fun getLocalIdentityMetadata(): LocalIdentityMetadata?
    fun saveInitialLocalIdentityMetadata(metadata: LocalIdentityMetadata): Result<Unit>

    // Peer queries.
    fun getByFingerprint(fingerprintHex: String): TrustedDeviceRecord?
    fun getByDeviceId(deviceId: String): TrustedDeviceRecord?
    fun listByStatus(status: TrustStatus): List<TrustedDeviceRecord>
    fun listAll(): List<TrustedDeviceRecord>

    // Conflict-safe PENDING insert (zero permissions; rejects existing PENDING/ACTIVE/REVOKED).
    fun insertPendingPeer(request: NewPendingPeerRequest): TrustStoreWriteResult

    // Revocation transitions PENDING or ACTIVE -> REVOKED, clears capabilities, retains pairing_hash & tombstone.
    fun revokePeer(
        fingerprintHex: String,
        reason: RevocationReason,
        revokedAtEpochMs: Long,
    ): TrustStoreWriteResult

    // Label edits touch ONLY display_label; never delete tombstones or change status.
    fun renameDisplayLabel(fingerprintHex: String, newLabel: String): TrustStoreWriteResult
    fun forgetDisplayLabel(fingerprintHex: String): TrustStoreWriteResult

    // Removes ONLY incomplete PENDING rows. Blocks deletion of ACTIVE or REVOKED records.
    fun deletePendingPeer(fingerprintHex: String): TrustStoreWriteResult

    // Updates last_seen_at_epoch_ms ONLY on ACTIVE rows.
    fun updateLastSeen(fingerprintHex: String, epochMs: Long): TrustStoreWriteResult

    fun close()
}
