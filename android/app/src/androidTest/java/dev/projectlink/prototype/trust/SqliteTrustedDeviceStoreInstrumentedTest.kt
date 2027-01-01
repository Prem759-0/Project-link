package dev.projectlink.prototype.trust

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.projectlink.prototype.identity.IdentityFingerprint
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

/**
 * Instrumentation test exercising the REAL Android `SQLiteOpenHelper` implementation
 * in an isolated temporary database strictly inside credential-protected `noBackupFilesDir`.
 *
 * Safety: Never touches or deletes the production database file (`project_link_trust.db`).
 */
@RunWith(AndroidJUnit4::class)
class SqliteTrustedDeviceStoreInstrumentedTest {

    private lateinit var context: Context
    private lateinit var testDbFileName: String
    private lateinit var store: SqliteTrustedDeviceStore

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testDbFileName = "test_trust_${UUID.randomUUID()}.db"
        store = SqliteTrustedDeviceStore.createForTesting(context, testDbFileName)
    }

    @After
    fun tearDown() {
        val dbFile = store.databaseFile()
        store.close()
        listOf(dbFile, File(dbFile.path + "-wal"), File(dbFile.path + "-shm")).forEach { f ->
            if (f.exists()) f.delete()
        }
    }

    private fun newP256Spki(): ByteArray = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair().public.encoded

    private fun hash(b: Byte): ByteArray = ByteArray(32) { b }

    @Test
    fun realSqlite_schemaConstraintsConflictsTombstonesAndNoBackupPath() {
        // 1. Real schema creation & 12. DB + WAL/SHM inside noBackupFilesDir
        val noBackupCanonical = context.noBackupFilesDir.canonicalPath
        val dbFile = store.databaseFile()
        assertTrue(dbFile.canonicalPath.startsWith(noBackupCanonical))
        assertTrue(dbFile.canonicalPath.contains(TrustedDeviceSchema.NO_BACKUP_SUBDIR))
        assertTrue(store.listAll().isEmpty())
        assertTrue(dbFile.exists())

        // 2. Insert PENDING record
        val spkiPending = newP256Spki()
        val fpPending = IdentityFingerprint.sha256Hex(spkiPending)
        val insertPending = store.insertPendingPeer(
            NewPendingPeerRequest(
                publicKeySpkiDer = spkiPending,
                displayLabel = "Pending\u202E Phone\n",
                platform = "Android",
                pairingProtocolVersion = 1,
                pairingHash = hash(0x11),
                createdAtEpochMs = 1_000L,
            )
        )
        assertTrue(insertPending is TrustStoreWriteResult.Success)
        val storedPending = store.getByFingerprint(fpPending)!!
        assertEquals("dev_$fpPending", storedPending.deviceId)
        assertEquals(TrustStatus.PENDING, storedPending.status)
        assertEquals(emptySet<DeviceCapability>(), storedPending.capabilities)
        assertEquals("Pending Phone", storedPending.displayLabel)
        assertNull(storedPending.revokedAtEpochMs)
        assertNull(storedPending.revokedReason)

        // Confirm WAL mode is active and sidecar paths reside inside noBackupFilesDir
        val walFile = File(dbFile.path + "-wal")
        val shmFile = File(dbFile.path + "-shm")
        assertTrue(walFile.canonicalPath.startsWith(noBackupCanonical))
        assertTrue(shmFile.canonicalPath.startsWith(noBackupCanonical))
        val journalMode = store.writableDatabase.rawQuery("PRAGMA journal_mode;", null).use { c ->
            if (c.moveToFirst()) c.getString(0).lowercase() else ""
        }
        assertEquals("wal", journalMode)
        assertTrue("Expected WAL file to exist inside no_backup/", walFile.exists())
        assertTrue("Expected SHM file to exist inside no_backup/", shmFile.exists())

        // 3. Duplicate fingerprint conflict (must NOT overwrite)
        val dup = store.insertPendingPeer(
            NewPendingPeerRequest(spkiPending, "Spoofed", "android", 1, hash(0x22), 2_000L)
        )
        assertTrue(dup is TrustStoreWriteResult.ConflictPendingExists)
        assertTrue(store.getByFingerprint(fpPending)!!.pairingHash.contentEquals(hash(0x11)))

        // 4. Insert raw ACTIVE row to test overwrite prevention (no promotion method exists in prod)
        val spkiActive = newP256Spki()
        val fpActive = IdentityFingerprint.sha256Hex(spkiActive)
        val db = store.writableDatabase
        db.insertOrThrow(
            TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
            null,
            peerValues(
                spki = spkiActive,
                fp = fpActive,
                pairingHash = hash(0x33),
                status = "ACTIVE",
                capabilitiesJson = "{\"ping_pong\":true}",
                revokedAt = null,
                revokedReason = null,
            ),
        )
        val overwriteActive = store.insertPendingPeer(
            NewPendingPeerRequest(spkiActive, "Evil", "android", 1, hash(0x44), 3_000L)
        )
        assertTrue(overwriteActive is TrustStoreWriteResult.ConflictActiveExists)
        assertTrue(store.getByFingerprint(fpActive)!!.pairingHash.contentEquals(hash(0x33)))

        // 9. Revoke ACTIVE retains pairing_hash and clears capabilities
        val revoked = store.revokePeer(fpActive, RevocationReason.LOST_DEVICE, 4_000L)
        assertTrue(revoked is TrustStoreWriteResult.Success)
        val tombstone = store.getByFingerprint(fpActive)!!
        assertEquals(TrustStatus.REVOKED, tombstone.status)
        assertEquals(emptySet<DeviceCapability>(), tombstone.capabilities)
        assertEquals(4_000L, tombstone.revokedAtEpochMs)
        assertEquals(RevocationReason.LOST_DEVICE, tombstone.revokedReason)
        assertTrue(tombstone.pairingHash.contentEquals(hash(0x33)))

        // 5. Attempt to overwrite REVOKED fails
        val overwriteRevoked = store.insertPendingPeer(
            NewPendingPeerRequest(spkiActive, "Re-pair", "android", 1, hash(0x55), 5_000L)
        )
        assertTrue(overwriteRevoked is TrustStoreWriteResult.ConflictRevokedExists)

        // 10. Forget, rename, and deletePending cannot erase REVOKED tombstone
        assertTrue(store.forgetDisplayLabel(fpActive) is TrustStoreWriteResult.Success)
        assertTrue(store.renameDisplayLabel(fpActive, "Old Lost Phone") is TrustStoreWriteResult.Success)
        assertTrue(store.deletePendingPeer(fpActive) is TrustStoreWriteResult.OperationBlocked)
        assertNotNull(store.getByFingerprint(fpActive))
        assertEquals(TrustStatus.REVOKED, store.getByFingerprint(fpActive)!!.status)
        assertEquals(emptySet<DeviceCapability>(), store.getByFingerprint(fpActive)!!.capabilities)

        // 6. SQLite rejects non-empty capabilities on PENDING
        val spkiBad = newP256Spki()
        val fpBad = IdentityFingerprint.sha256Hex(spkiBad)
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "PENDING", "{\"ping_pong\":true}", null, null),
            )
        }

        // 7. SQLite rejects unapproved capability on ACTIVE
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "ACTIVE", "{\"file_transfer\":true}", null, null),
            )
        }

        // 8a. SQLite rejects REVOKED with null revocation metadata
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "REVOKED", "{}", null, null),
            )
        }

        // 8b. SQLite rejects PENDING with non-null revocation metadata
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "PENDING", "{}", 100L, "USER_REMOVED"),
            )
        }

        // 8c. SQLite rejects ACTIVE with non-null revocation metadata
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "ACTIVE", "{\"ping_pong\":true}", 100L, "USER_REMOVED"),
            )
        }

        // 11. Invalid rows rejected by SQLite CHECK constraints directly
        // 11a. Mismatched device_id
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "PENDING", "{}", null, null).apply {
                    put(TrustedDeviceSchema.COL_PEER_DEVICE_ID, "dev_wrong")
                },
            )
        }
        // 11b. Wrong pairing_hash length
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, ByteArray(16) { 0x01 }, "PENDING", "{}", null, null),
            )
        }
        // 11c. Uppercase fingerprint hex
        assertConstraintFails {
            val upper = fpBad.uppercase()
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, upper, hash(0x66), "PENDING", "{}", null, null),
            )
        }
        // 11d. Non-empty capability on REVOKED
        assertConstraintFails {
            db.insertOrThrow(
                TrustedDeviceSchema.TABLE_TRUSTED_PEERS,
                null,
                peerValues(spkiBad, fpBad, hash(0x66), "REVOKED", "{\"ping_pong\":true}", 999L, "LOST_DEVICE"),
            )
        }
    }

    private fun peerValues(
        spki: ByteArray,
        fp: String,
        pairingHash: ByteArray,
        status: String,
        capabilitiesJson: String,
        revokedAt: Long?,
        revokedReason: String?,
    ): ContentValues = ContentValues().apply {
        put(TrustedDeviceSchema.COL_PEER_FINGERPRINT, fp)
        put(TrustedDeviceSchema.COL_PEER_DEVICE_ID, "dev_$fp")
        put(TrustedDeviceSchema.COL_PEER_SPKI_DER, spki)
        put(TrustedDeviceSchema.COL_PEER_DISPLAY_LABEL, "Test Device")
        put(TrustedDeviceSchema.COL_PEER_PLATFORM, "android")
        put(TrustedDeviceSchema.COL_PEER_PROTOCOL_VERSION, 1)
        put(TrustedDeviceSchema.COL_PEER_PAIRING_HASH, pairingHash)
        put(TrustedDeviceSchema.COL_PEER_STATUS, status)
        put(TrustedDeviceSchema.COL_PEER_CREATED_AT, 1_000L)
        putNull(TrustedDeviceSchema.COL_PEER_LAST_SEEN_AT)
        if (revokedAt != null) put(TrustedDeviceSchema.COL_PEER_REVOKED_AT, revokedAt)
        else putNull(TrustedDeviceSchema.COL_PEER_REVOKED_AT)
        if (revokedReason != null) put(TrustedDeviceSchema.COL_PEER_REVOKED_REASON, revokedReason)
        else putNull(TrustedDeviceSchema.COL_PEER_REVOKED_REASON)
        put(TrustedDeviceSchema.COL_PEER_CAPABILITIES_JSON, capabilitiesJson)
    }

    private fun assertConstraintFails(block: () -> Unit) {
        try {
            block()
            fail("Expected SQLiteConstraintException")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }
    }
}
