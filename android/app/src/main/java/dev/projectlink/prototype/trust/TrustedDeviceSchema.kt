package dev.projectlink.prototype.trust

import java.io.File

/**
 * SQLite schema and path constants for Task 3.3B-2.
 *
 * Security rules:
 * - Stored strictly inside Android's `getNoBackupFilesDir()` (credential-protected, never device-protected).
 * - WAL mode creates sidecars (`project_link_trust.db-wal` and `project_link_trust.db-shm`) in the same folder.
 * - `INSERT OR REPLACE` is STRICTLY PROHIBITED anywhere in this schema or repository.
 */
object TrustedDeviceSchema {
    const val NO_BACKUP_SUBDIR: String = "project_link_trust"
    const val DATABASE_NAME: String = "project_link_trust.db"
    const val DATABASE_VERSION: Int = 1

    const val TABLE_LOCAL_IDENTITY: String = "local_device_identity"
    const val TABLE_TRUSTED_PEERS: String = "trusted_peers"

    // Columns: local_device_identity
    const val COL_LOCAL_DEVICE_ID = "device_id"
    const val COL_LOCAL_KEYSTORE_ALIAS = "keystore_alias"
    const val COL_LOCAL_SPKI_DER = "public_key_spki_der"
    const val COL_LOCAL_FINGERPRINT = "public_key_fingerprint"
    const val COL_LOCAL_SECURITY_LEVEL = "key_security_level"
    const val COL_LOCAL_DISPLAY_NAME = "display_name"
    const val COL_LOCAL_CREATED_AT = "created_at_epoch_ms"

    // Columns: trusted_peers
    const val COL_PEER_FINGERPRINT = "public_key_fingerprint"
    const val COL_PEER_DEVICE_ID = "device_id"
    const val COL_PEER_SPKI_DER = "public_key_spki_der"
    const val COL_PEER_DISPLAY_LABEL = "display_label"
    const val COL_PEER_PLATFORM = "platform"
    const val COL_PEER_PROTOCOL_VERSION = "pairing_protocol_version"
    const val COL_PEER_PAIRING_HASH = "pairing_hash"
    const val COL_PEER_STATUS = "status"
    const val COL_PEER_CREATED_AT = "created_at_epoch_ms"
    const val COL_PEER_LAST_SEEN_AT = "last_seen_at_epoch_ms"
    const val COL_PEER_REVOKED_AT = "revoked_at_epoch_ms"
    const val COL_PEER_REVOKED_REASON = "revoked_reason"
    const val COL_PEER_CAPABILITIES_JSON = "capabilities_json"

    val CREATE_LOCAL_IDENTITY_TABLE_SQL: String = """
        CREATE TABLE $TABLE_LOCAL_IDENTITY (
            $COL_LOCAL_DEVICE_ID TEXT PRIMARY KEY NOT NULL CHECK ($COL_LOCAL_DEVICE_ID = 'dev_' || $COL_LOCAL_FINGERPRINT),
            $COL_LOCAL_KEYSTORE_ALIAS TEXT NOT NULL,
            $COL_LOCAL_SPKI_DER BLOB NOT NULL,
            $COL_LOCAL_FINGERPRINT TEXT NOT NULL UNIQUE CHECK (length($COL_LOCAL_FINGERPRINT) = 64 AND $COL_LOCAL_FINGERPRINT NOT GLOB '*[^0-9a-f]*'),
            $COL_LOCAL_SECURITY_LEVEL TEXT NOT NULL,
            $COL_LOCAL_DISPLAY_NAME TEXT NOT NULL,
            $COL_LOCAL_CREATED_AT INTEGER NOT NULL CHECK ($COL_LOCAL_CREATED_AT >= 0)
        )
    """.trimIndent()

    val CREATE_TRUSTED_PEERS_TABLE_SQL: String = """
        CREATE TABLE $TABLE_TRUSTED_PEERS (
            $COL_PEER_FINGERPRINT TEXT PRIMARY KEY NOT NULL CHECK (length($COL_PEER_FINGERPRINT) = 64 AND $COL_PEER_FINGERPRINT NOT GLOB '*[^0-9a-f]*'),
            $COL_PEER_DEVICE_ID TEXT NOT NULL UNIQUE CHECK ($COL_PEER_DEVICE_ID = 'dev_' || $COL_PEER_FINGERPRINT),
            $COL_PEER_SPKI_DER BLOB NOT NULL,
            $COL_PEER_DISPLAY_LABEL TEXT NOT NULL,
            $COL_PEER_PLATFORM TEXT NOT NULL,
            $COL_PEER_PROTOCOL_VERSION INTEGER NOT NULL CHECK ($COL_PEER_PROTOCOL_VERSION >= 1),
            $COL_PEER_PAIRING_HASH BLOB NOT NULL CHECK (length($COL_PEER_PAIRING_HASH) = 32),
            $COL_PEER_STATUS TEXT NOT NULL CHECK ($COL_PEER_STATUS IN ('PENDING', 'ACTIVE', 'REVOKED')),
            $COL_PEER_CREATED_AT INTEGER NOT NULL CHECK ($COL_PEER_CREATED_AT >= 0),
            $COL_PEER_LAST_SEEN_AT INTEGER,
            $COL_PEER_REVOKED_AT INTEGER,
            $COL_PEER_REVOKED_REASON TEXT,
            $COL_PEER_CAPABILITIES_JSON TEXT NOT NULL DEFAULT '{}' CHECK ($COL_PEER_CAPABILITIES_JSON IN ('{}', '{"ping_pong":true}')),
            CHECK ($COL_PEER_STATUS = 'ACTIVE' OR $COL_PEER_CAPABILITIES_JSON = '{}'),
            CHECK (
                ($COL_PEER_STATUS = 'REVOKED' AND $COL_PEER_REVOKED_AT IS NOT NULL AND $COL_PEER_REVOKED_REASON IS NOT NULL)
                OR ($COL_PEER_STATUS != 'REVOKED' AND $COL_PEER_REVOKED_AT IS NULL AND $COL_PEER_REVOKED_REASON IS NULL)
            )
        )
    """.trimIndent()

    val CREATE_STATUS_INDEX_SQL: String = """
        CREATE INDEX idx_trusted_peers_status ON $TABLE_TRUSTED_PEERS ($COL_PEER_STATUS)
    """.trimIndent()

    /** Computes the canonical database file path inside `noBackupFilesDir`, rejecting path escapes. */
    fun resolveDatabaseFile(noBackupFilesDir: File): File {
        val rootCanonical = noBackupFilesDir.canonicalFile
        val candidate = File(File(rootCanonical, NO_BACKUP_SUBDIR), DATABASE_NAME).canonicalFile
        val rootPrefix = if (rootCanonical.path.endsWith(File.separator)) {
            rootCanonical.path
        } else {
            rootCanonical.path + File.separator
        }
        require(candidate.path.startsWith(rootPrefix)) {
            "Resolved database path escaped noBackupFilesDir."
        }
        return candidate
    }

    /** Returns the main DB file plus SQLite WAL/SHM sidecar file paths in the same directory. */
    fun resolveDatabaseAndSidecarFiles(noBackupFilesDir: File): List<File> {
        val db = resolveDatabaseFile(noBackupFilesDir)
        return listOf(
            db,
            File(db.path + "-wal"),
            File(db.path + "-shm"),
        )
    }
}
