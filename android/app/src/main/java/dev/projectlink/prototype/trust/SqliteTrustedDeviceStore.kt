package dev.projectlink.prototype.trust

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.projectlink.prototype.identity.IdentityFingerprint
import dev.projectlink.prototype.identity.KeySecurityLevel
import java.io.File

/**
 * `SQLiteOpenHelper`-backed [TrustedDeviceStore] stored strictly under `context.getNoBackupFilesDir()`
 * (credential-protected storage, NOT device-protected storage) with WAL enabled.
 *
 * Security rules enforced:
 * - Zero `INSERT OR REPLACE` statements anywhere; uses `CONFLICT_IGNORE` + explicit checks in transactions.
 * - Never overwrites ACTIVE or REVOKED records via new pairing inserts.
 * - Never deletes REVOKED tombstones via Forget/rename/deletePending operations.
 * - Always derives `device_id` locally from `SHA-256(public_key_spki_der)`.
 * - Retains `pairing_hash` across ACTIVE and REVOKED states.
 * - Intentionally omits PENDING-to-ACTIVE promotion/reconciliation in Task 3.3B-2.
 */
class SqliteTrustedDeviceStore private constructor(
    context: Context,
    private val dbFile: File,
) : SQLiteOpenHelper(
    context.applicationContext,
    dbFile.absolutePath,
    null,
    TrustedDeviceSchema.DATABASE_VERSION,
), TrustedDeviceStore {

    constructor(context: Context) : this(
        context = context.applicationContext,
        dbFile = ensureParentDir(TrustedDeviceSchema.resolveDatabaseFile(context.applicationContext.noBackupFilesDir)),
    )

    private val writeLock = Any()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(TrustedDeviceSchema.CREATE_LOCAL_IDENTITY_TABLE_SQL)
        db.execSQL(TrustedDeviceSchema.CREATE_TRUSTED_PEERS_TABLE_SQL)
        db.execSQL(TrustedDeviceSchema.CREATE_STATUS_INDEX_SQL)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Explicit fail-safe migration policy: never drop tables or erase REVOKED tombstones.
        if (oldVersion != newVersion) {
            throw IllegalStateException(
                "Unsupported trusted-device schema migration from v$oldVersion to v$newVersion."
            )
        }
    }

    /** Returns the resolved main DB file path inside `no_backup/`. */
    fun databaseFile(): File = dbFile

    override fun getLocalIdentityMetadata(): LocalIdentityMetadata? {
        return readableDatabase.query(
            TrustedDeviceSchema.TABLE_LOCAL_IDENTITY,
            null,
            null,
            null,
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.toLocalIdentityMetadata()
        }
    }

    override fun saveInitialLocalIdentityMetadata(metadata: LocalIdentityMetadata): Result<Unit> {
        val validated = TrustRecordValidator.validateLocalIdentity(metadata).getOrElse {
            return Result.failure(it)
        }

        return synchronized(writeLock) {
            runCatching {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val existing = db.query(
                        TrustedDeviceSchema.TABLE_LOCAL_IDENTITY,
                        arrayOf(TrustedDeviceSchema.COL_LOCAL_FINGERPRINT),
                        null,
                        null,
                        null,
                        null,
                        null,
                        "1",
                    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

                    if (existing != null) {
                        throw IllegalStateException(
                            "Local identity metadata already exists; refusing silent overwrite."
                        )
                    }

                    val values = ContentValues().apply {
                        put(TrustedDeviceSchema.COL_LOCAL_DEVICE_ID, validated.deviceId)
                        put(TrustedDeviceSchema.COL_LOCAL_KEYSTORE_ALIAS, validated.keystoreAlias)
                        put(TrustedDeviceSchema.COL_LOCAL_SPKI_DER, validated.publicKeySpkiDer.copyOf())
                        put(TrustedDeviceSchema.COL_LOCAL_FINGERPRINT, validated.publicKeyFingerprint)
                        put(TrustedDeviceSchema.COL_LOCAL_SECURITY_LEVEL, validated.securityLevel.name)
                        put(TrustedDeviceSchema.COL_LOCAL_DISPLAY_NAME, validated.displayName)
                        put(TrustedDeviceSchema.COL_LOCAL_CREATED_AT, validated.createdAtEpochMs)
                    }

                    val rowId = db.insertWithOnConflict(
                        TrustedDeviceSchema.TABLE_LOCAL_IDENTITY,
                        null,
                        values,
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                    if (rowId == -1L) {
                        throw IllegalStateException("Local identity metadata insert conflicted.")
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }
    }

    override fun getByFingerprint(fingerprintHex: String): TrustedDeviceRecord? {
        if (!IdentityFingerprint.isValidFingerprintHex(fingerprintHex)) return null
        return readableDatabase.query(
            TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
            null,
            "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
            arrayOf(fingerprintHex),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.toTrustedDeviceRecord()
        }
    }

    override fun getByDeviceId(deviceId: String): TrustedDeviceRecord? {
        return readableDatabase.query(
            TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
            null,
            "${TrustedDeviceSchema.COL_PEER_DEVICE_ID} = ?",
            arrayOf(deviceId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.toTrustedDeviceRecord()
        }
    }

    override fun listByStatus(status: TrustStatus): List<TrustedDeviceRecord> {
        return readableDatabase.query(
            TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
            null,
            "${TrustedDeviceSchema.COL_PEER_STATUS} = ?",
            arrayOf(status.dbValue),
            null,
            null,
            "${TrustedDeviceSchema.COL_PEER_CREATED_AT} DESC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(cursor.toTrustedDeviceRecord())
                }
            }
        }
    }

    override fun listAll(): List<TrustedDeviceRecord> {
        return readableDatabase.query(
            TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
            null,
            null,
            null,
            null,
            null,
            "${TrustedDeviceSchema.COL_PEER_CREATED_AT} DESC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(cursor.toTrustedDeviceRecord())
                }
            }
        }
    }

    override fun insertPendingPeer(request: NewPendingPeerRequest): TrustStoreWriteResult {
        val record = TrustRecordValidator.buildPendingRecord(request).getOrElse { ex ->
            return TrustStoreWriteResult.ValidationError(ex.message ?: "Invalid pending peer record.")
        }

        return synchronized(writeLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val existingStatus = queryStatus(db, record.publicKeyFingerprint)
                    if (existingStatus != null) {
                        return conflictResultForExisting(existingStatus, record.publicKeyFingerprint)
                    }

                    val values = ContentValues().apply {
                        put(TrustedDeviceSchema.COL_PEER_FINGERPRINT, record.publicKeyFingerprint)
                        put(TrustedDeviceSchema.COL_PEER_DEVICE_ID, record.deviceId)
                        put(TrustedDeviceSchema.COL_PEER_SPKI_DER, record.publicKeySpkiDer.copyOf())
                        put(TrustedDeviceSchema.COL_PEER_DISPLAY_LABEL, record.displayLabel)
                        put(TrustedDeviceSchema.COL_PEER_PLATFORM, record.platform)
                        put(TrustedDeviceSchema.COL_PEER_PROTOCOL_VERSION, record.pairingProtocolVersion)
                        put(TrustedDeviceSchema.COL_PEER_PAIRING_HASH, record.pairingHash.copyOf())
                        put(TrustedDeviceSchema.COL_PEER_STATUS, TrustStatus.PENDING.dbValue)
                        put(TrustedDeviceSchema.COL_PEER_CREATED_AT, record.createdAtEpochMs)
                        putNull(TrustedDeviceSchema.COL_PEER_LAST_SEEN_AT)
                        putNull(TrustedDeviceSchema.COL_PEER_REVOKED_AT)
                        putNull(TrustedDeviceSchema.COL_PEER_REVOKED_REASON)
                        put(TrustedDeviceSchema.COL_PEER_CAPABILITIES_JSON, "{}")
                    }

                    val rowId = db.insertWithOnConflict(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        null,
                        values,
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                    if (rowId == -1L) {
                        val racedStatus = queryStatus(db, record.publicKeyFingerprint)
                            ?: return TrustStoreWriteResult.DatabaseError("Insert conflict without existing row.")
                        return conflictResultForExisting(racedStatus, record.publicKeyFingerprint)
                    }

                    db.setTransactionSuccessful()
                    TrustStoreWriteResult.Success(record)
                } finally {
                    db.endTransaction()
                }
            } catch (ex: Exception) {
                TrustStoreWriteResult.DatabaseError("Failed to insert pending peer: ${ex.message}", ex)
            }
        }
    }

    override fun revokePeer(
        fingerprintHex: String,
        reason: RevocationReason,
        revokedAtEpochMs: Long,
    ): TrustStoreWriteResult {
        if (!IdentityFingerprint.isValidFingerprintHex(fingerprintHex)) {
            return TrustStoreWriteResult.ValidationError("Invalid fingerprint hex.")
        }
        if (revokedAtEpochMs < 0L) {
            return TrustStoreWriteResult.ValidationError("revokedAtEpochMs must be non-negative.")
        }

        return synchronized(writeLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val existing = db.query(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        null,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
                        arrayOf(fingerprintHex),
                        null,
                        null,
                        null,
                        "1",
                    ).use { c -> if (c.moveToFirst()) c.toTrustedDeviceRecord() else null }
                        ?: return TrustStoreWriteResult.NotFound(fingerprintHex)

                    if (existing.status == TrustStatus.REVOKED) {
                        return TrustStoreWriteResult.ConflictRevokedExists(fingerprintHex)
                    }

                    val values = ContentValues().apply {
                        put(TrustedDeviceSchema.COL_PEER_STATUS, TrustStatus.REVOKED.dbValue)
                        put(TrustedDeviceSchema.COL_PEER_REVOKED_AT, revokedAtEpochMs)
                        put(TrustedDeviceSchema.COL_PEER_REVOKED_REASON, reason.dbValue)
                        put(TrustedDeviceSchema.COL_PEER_CAPABILITIES_JSON, "{}")
                    }
                    val updatedRows = db.update(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        values,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ? AND ${TrustedDeviceSchema.COL_PEER_STATUS} != ?",
                        arrayOf(fingerprintHex, TrustStatus.REVOKED.dbValue),
                    )
                    if (updatedRows != 1) {
                        return TrustStoreWriteResult.DatabaseError(
                            "Expected 1 row updated during revocation, got $updatedRows."
                        )
                    }
                    db.setTransactionSuccessful()
                    TrustStoreWriteResult.Success(
                        existing.copy(
                            status = TrustStatus.REVOKED,
                            revokedAtEpochMs = revokedAtEpochMs,
                            revokedReason = reason,
                            capabilities = emptySet(),
                        )
                    )
                } finally {
                    db.endTransaction()
                }
            } catch (ex: Exception) {
                TrustStoreWriteResult.DatabaseError("Failed to revoke peer: ${ex.message}", ex)
            }
        }
    }

    override fun renameDisplayLabel(fingerprintHex: String, newLabel: String): TrustStoreWriteResult {
        if (!IdentityFingerprint.isValidFingerprintHex(fingerprintHex)) {
            return TrustStoreWriteResult.ValidationError("Invalid fingerprint hex.")
        }
        val safeLabel = SafeDisplayLabel.sanitize(newLabel)
        return updateLabelOnly(fingerprintHex, safeLabel)
    }

    override fun forgetDisplayLabel(fingerprintHex: String): TrustStoreWriteResult {
        if (!IdentityFingerprint.isValidFingerprintHex(fingerprintHex)) {
            return TrustStoreWriteResult.ValidationError("Invalid fingerprint hex.")
        }
        // Clears only the human-readable display label; NEVER deletes a REVOKED tombstone or alters status.
        return updateLabelOnly(fingerprintHex, SafeDisplayLabel.FALLBACK_LABEL)
    }

    override fun deletePendingPeer(fingerprintHex: String): TrustStoreWriteResult {
        if (!IdentityFingerprint.isValidFingerprintHex(fingerprintHex)) {
            return TrustStoreWriteResult.ValidationError("Invalid fingerprint hex.")
        }

        return synchronized(writeLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val existing = db.query(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        null,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
                        arrayOf(fingerprintHex),
                        null,
                        null,
                        null,
                        "1",
                    ).use { c -> if (c.moveToFirst()) c.toTrustedDeviceRecord() else null }
                        ?: return TrustStoreWriteResult.NotFound(fingerprintHex)

                    when (existing.status) {
                        TrustStatus.ACTIVE -> return TrustStoreWriteResult.OperationBlocked(
                            "Cannot delete an ACTIVE record directly; revoke it to preserve a tombstone."
                        )
                        TrustStatus.REVOKED -> return TrustStoreWriteResult.OperationBlocked(
                            "Cannot delete a REVOKED tombstone through ordinary operations."
                        )
                        TrustStatus.PENDING -> {
                            val deletedRows = db.delete(
                                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                                "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ? AND ${TrustedDeviceSchema.COL_PEER_STATUS} = ?",
                                arrayOf(fingerprintHex, TrustStatus.PENDING.dbValue),
                            )
                            if (deletedRows != 1) {
                                return TrustStoreWriteResult.DatabaseError(
                                    "Expected 1 PENDING row deleted, got $deletedRows."
                                )
                            }
                            db.setTransactionSuccessful()
                            TrustStoreWriteResult.Success(existing)
                        }
                    }
                } finally {
                    db.endTransaction()
                }
            } catch (ex: Exception) {
                TrustStoreWriteResult.DatabaseError("Failed to delete pending peer: ${ex.message}", ex)
            }
        }
    }

    override fun updateLastSeen(fingerprintHex: String, epochMs: Long): TrustStoreWriteResult {
        if (!IdentityFingerprint.isValidFingerprintHex(fingerprintHex)) {
            return TrustStoreWriteResult.ValidationError("Invalid fingerprint hex.")
        }
        if (epochMs < 0L) {
            return TrustStoreWriteResult.ValidationError("epochMs must be non-negative.")
        }

        return synchronized(writeLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val existing = db.query(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        null,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
                        arrayOf(fingerprintHex),
                        null,
                        null,
                        null,
                        "1",
                    ).use { c -> if (c.moveToFirst()) c.toTrustedDeviceRecord() else null }
                        ?: return TrustStoreWriteResult.NotFound(fingerprintHex)

                    if (existing.status != TrustStatus.ACTIVE) {
                        return TrustStoreWriteResult.OperationBlocked(
                            "Cannot update last_seen for non-ACTIVE status ${existing.status}."
                        )
                    }

                    val values = ContentValues().apply {
                        put(TrustedDeviceSchema.COL_PEER_LAST_SEEN_AT, epochMs)
                    }
                    val updatedRows = db.update(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        values,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ? AND ${TrustedDeviceSchema.COL_PEER_STATUS} = ?",
                        arrayOf(fingerprintHex, TrustStatus.ACTIVE.dbValue),
                    )
                    if (updatedRows != 1) {
                        return TrustStoreWriteResult.DatabaseError(
                            "Expected 1 row updated for last_seen, got $updatedRows."
                        )
                    }
                    db.setTransactionSuccessful()
                    TrustStoreWriteResult.Success(existing.copy(lastSeenAtEpochMs = epochMs))
                } finally {
                    db.endTransaction()
                }
            } catch (ex: Exception) {
                TrustStoreWriteResult.DatabaseError("Failed to update last_seen: ${ex.message}", ex)
            }
        }
    }

    private fun updateLabelOnly(fingerprintHex: String, safeLabel: String): TrustStoreWriteResult {
        return synchronized(writeLock) {
            try {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val existing = db.query(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        null,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
                        arrayOf(fingerprintHex),
                        null,
                        null,
                        null,
                        "1",
                    ).use { c -> if (c.moveToFirst()) c.toTrustedDeviceRecord() else null }
                        ?: return TrustStoreWriteResult.NotFound(fingerprintHex)

                    val values = ContentValues().apply {
                        put(TrustedDeviceSchema.COL_PEER_DISPLAY_LABEL, safeLabel)
                    }
                    val updatedRows = db.update(
                        TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                        values,
                        "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
                        arrayOf(fingerprintHex),
                    )
                    if (updatedRows != 1) {
                        return TrustStoreWriteResult.DatabaseError(
                            "Expected 1 row updated for label, got $updatedRows."
                        )
                    }
                    db.setTransactionSuccessful()
                    TrustStoreWriteResult.Success(existing.copy(displayLabel = safeLabel))
                } finally {
                    db.endTransaction()
                }
            } catch (ex: Exception) {
                TrustStoreWriteResult.DatabaseError("Failed to update display label: ${ex.message}", ex)
            }
        }
    }

    private fun queryStatus(db: SQLiteDatabase, fingerprintHex: String): TrustStatus? {
        return db.query(
            TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
            arrayOf(TrustedDeviceSchema.COL_PEER_STATUS),
            "${TrustedDeviceSchema.COL_PEER_FINGERPRINT} = ?",
            arrayOf(fingerprintHex),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) TrustStatus.fromDbValue(cursor.getString(0)) else null
        }
    }

    private fun conflictResultForExisting(
        status: TrustStatus,
        fingerprintHex: String,
    ): TrustStoreWriteResult {
        return when (status) {
            TrustStatus.PENDING -> TrustStoreWriteResult.ConflictPendingExists(fingerprintHex)
            TrustStatus.ACTIVE -> TrustStoreWriteResult.ConflictActiveExists(fingerprintHex)
            TrustStatus.REVOKED -> TrustStoreWriteResult.ConflictRevokedExists(fingerprintHex)
        }
    }

    private fun Cursor.toLocalIdentityMetadata(): LocalIdentityMetadata {
        val levelName = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_SECURITY_LEVEL))
        val level = KeySecurityLevel.entries.firstOrNull { it.name == levelName } ?: KeySecurityLevel.UNKNOWN
        return LocalIdentityMetadata(
            deviceId = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_DEVICE_ID)),
            keystoreAlias = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_KEYSTORE_ALIAS)),
            publicKeySpkiDer = getBlob(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_SPKI_DER)),
            publicKeyFingerprint = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_FINGERPRINT)),
            securityLevel = level,
            displayName = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_DISPLAY_NAME)),
            createdAtEpochMs = getLong(getColumnIndexOrThrow(TrustedDeviceSchema.COL_LOCAL_CREATED_AT)),
        )
    }

    private fun Cursor.toTrustedDeviceRecord(): TrustedDeviceRecord {
        val status = TrustStatus.fromDbValue(
            getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_STATUS))
        )
        val capsJson = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_CAPABILITIES_JSON))
        val lastSeenIdx = getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_LAST_SEEN_AT)
        val revokedAtIdx = getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_REVOKED_AT)
        val revokedReasonIdx = getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_REVOKED_REASON)

        return TrustedDeviceRecord(
            publicKeyFingerprint = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_FINGERPRINT)),
            deviceId = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_DEVICE_ID)),
            publicKeySpkiDer = getBlob(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_SPKI_DER)),
            displayLabel = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_DISPLAY_LABEL)),
            platform = getString(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_PLATFORM)),
            pairingProtocolVersion = getInt(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_PROTOCOL_VERSION)),
            pairingHash = getBlob(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_PAIRING_HASH)),
            status = status,
            createdAtEpochMs = getLong(getColumnIndexOrThrow(TrustedDeviceSchema.COL_PEER_CREATED_AT)),
            lastSeenAtEpochMs = if (isNull(lastSeenIdx)) null else getLong(lastSeenIdx),
            revokedAtEpochMs = if (isNull(revokedAtIdx)) null else getLong(revokedAtIdx),
            revokedReason = if (isNull(revokedReasonIdx)) null else RevocationReason.fromDbValue(getString(revokedReasonIdx)),
            capabilities = CapabilityCodec.decodeStrict(status, capsJson),
        )
    }

    companion object {
        private fun ensureParentDir(dbFile: File): File {
            val parent = dbFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            return dbFile
        }

        /**
         * Test-only factory creating an isolated SQLite database strictly inside
         * `context.noBackupFilesDir/project_link_trust/` without touching the production DB.
         */
        internal fun createForTesting(context: Context, testDbFileName: String): SqliteTrustedDeviceStore {
            require(testDbFileName.endsWith(".db")) { "Test DB filename must end with .db." }
            require(testDbFileName != TrustedDeviceSchema.DATABASE_NAME) {
                "Test DB must not collide with the production database filename."
            }
            require(!testDbFileName.contains('/') && !testDbFileName.contains('\\') && !testDbFileName.contains("..")) {
                "Test DB filename must not contain path separators or traversal sequences."
            }
            val root = context.applicationContext.noBackupFilesDir.canonicalFile
            val candidate = File(File(root, TrustedDeviceSchema.NO_BACKUP_SUBDIR), testDbFileName).canonicalFile
            val prefix = if (root.path.endsWith(File.separator)) root.path else root.path + File.separator
            require(candidate.path.startsWith(prefix)) { "Test DB path escaped noBackupFilesDir." }
            return SqliteTrustedDeviceStore(
                context = context.applicationContext,
                dbFile = ensureParentDir(candidate),
            )
        }
    }
}
