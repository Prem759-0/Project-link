package dev.projectlink.prototype.trust

import dev.projectlink.prototype.identity.IdentityFingerprint
import dev.projectlink.prototype.identity.KeySecurityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class TrustedDeviceStoreTest {

    private fun newP256Spki(): ByteArray = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair().public.encoded

    private fun sampleHash(fill: Byte = 0x5A): ByteArray = ByteArray(32) { fill }

    @Test
    fun schema_forbidsInsertOrReplaceAndIncludesRequiredConstraints() {
        val allSql = listOf(
            TrustedDeviceSchema.CREATE_LOCAL_IDENTITY_TABLE_SQL,
            TrustedDeviceSchema.CREATE_TRUSTED_PEERS_TABLE_SQL,
            TrustedDeviceSchema.CREATE_STATUS_INDEX_SQL,
        ).joinToString("\n").uppercase()

        assertFalse(allSql.contains("INSERT OR REPLACE"))
        assertTrue(allSql.contains("REPLACE") == false)
        assertTrue(allSql.contains("STATUS IN ('PENDING', 'ACTIVE', 'REVOKED')"))
        assertTrue(allSql.contains("LENGTH(PUBLIC_KEY_FINGERPRINT) = 64"))
        assertTrue(allSql.contains("NOT GLOB '*[^0-9A-F]*'"))
        assertTrue(allSql.contains("= 'DEV_' || PUBLIC_KEY_FINGERPRINT"))
        assertTrue(allSql.contains("LENGTH(PAIRING_HASH) = 32"))
        assertTrue(allSql.contains("UNIQUE"))
        assertTrue(allSql.contains("PAIRING_HASH BLOB NOT NULL"))
        assertTrue(allSql.contains("CAPABILITIES_JSON TEXT NOT NULL DEFAULT '{}' CHECK (CAPABILITIES_JSON IN ('{}', '{\"PING_PONG\":TRUE}'))"))
        assertTrue(allSql.contains("STATUS = 'REVOKED' AND REVOKED_AT_EPOCH_MS IS NOT NULL AND REVOKED_REASON IS NOT NULL"))
        assertTrue(allSql.contains("STATUS != 'REVOKED' AND REVOKED_AT_EPOCH_MS IS NULL AND REVOKED_REASON IS NULL"))
    }

    @Test
    fun sourceImplementation_neverUsesInsertOrReplaceOrPromoteMethod() {
        val sourceFile = findProjectFile(
            "android/app/src/main/java/dev/projectlink/prototype/trust/SqliteTrustedDeviceStore.kt"
        )
        val text = sourceFile.readText()
        val codeOnly = stripComments(text)
        assertFalse(codeOnly.contains("INSERT OR REPLACE", ignoreCase = true))
        assertFalse(codeOnly.contains("CONFLICT_REPLACE"))
        assertFalse(codeOnly.contains("db.replace("))
        assertFalse(codeOnly.contains("db.replaceOrThrow("))
        assertTrue(codeOnly.contains("CONFLICT_IGNORE"))
        assertTrue(codeOnly.contains("noBackupFilesDir"))
        assertTrue(codeOnly.contains("enableWriteAheadLogging()"))
        assertFalse(codeOnly.contains("createDeviceProtectedStorageContext"))

        val interfaceCode = stripComments(
            findProjectFile(
                "android/app/src/main/java/dev/projectlink/prototype/trust/TrustedDeviceStore.kt"
            ).readText()
        )
        assertFalse(interfaceCode.contains("promotePendingToActive"))
        assertFalse(interfaceCode.contains("reconcile"))
    }

    private fun stripComments(source: String): String {
        val withoutBlock = source.replace(Regex("(?s)/\\*.*?\\*/"), "")
        return withoutBlock.lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
    }

    @Test
    fun databasePaths_liveUnderNoBackupFilesDirWithWalAndShmSidecars() {
        val noBackupRoot = File(System.getProperty("java.io.tmpdir"), "pl_test_no_backup")
        val files = TrustedDeviceSchema.resolveDatabaseAndSidecarFiles(noBackupRoot)
        assertEquals(3, files.size)
        assertTrue(files[0].path.startsWith(noBackupRoot.canonicalPath))
        assertTrue(files[0].path.endsWith("project_link_trust${File.separator}project_link_trust.db"))
        assertTrue(files[1].path.endsWith("project_link_trust.db-wal"))
        assertTrue(files[2].path.endsWith("project_link_trust.db-shm"))
    }

    @Test
    fun safeDisplayLabel_stripsControlAndBidiCharsAndEnforcesMaxLength() {
        val malicious = "My\u202EPhone\n\r\u0000\t   Name   "
        assertEquals("MyPhone Name", SafeDisplayLabel.sanitize(malicious))

        val tooLong = "A".repeat(80)
        assertEquals(SafeDisplayLabel.MAX_LENGTH, SafeDisplayLabel.sanitize(tooLong).length)

        assertEquals(SafeDisplayLabel.FALLBACK_LABEL, SafeDisplayLabel.sanitize("\u202E \n\t "))
    }

    @Test
    fun capabilityCodec_enforcesZeroPermissionsForPendingAndRevokedAndPingPongOnlyForActive() {
        assertEquals(emptySet<DeviceCapability>(), CapabilityCodec.enforceForStatus(TrustStatus.PENDING, setOf(DeviceCapability.PING_PONG)))
        assertEquals(emptySet<DeviceCapability>(), CapabilityCodec.enforceForStatus(TrustStatus.REVOKED, setOf(DeviceCapability.PING_PONG)))
        assertEquals(setOf(DeviceCapability.PING_PONG), CapabilityCodec.enforceForStatus(TrustStatus.ACTIVE, setOf(DeviceCapability.PING_PONG)))

        assertEquals("{}", CapabilityCodec.encode(emptySet()))
        assertEquals("{\"ping_pong\":true}", CapabilityCodec.encode(setOf(DeviceCapability.PING_PONG)))

        assertEquals(emptySet<DeviceCapability>(), CapabilityCodec.decodeStrict(TrustStatus.PENDING, "{}"))
        assertEquals(emptySet<DeviceCapability>(), CapabilityCodec.decodeStrict(TrustStatus.REVOKED, "{}"))
        assertEquals(setOf(DeviceCapability.PING_PONG), CapabilityCodec.decodeStrict(TrustStatus.ACTIVE, "{\"ping_pong\":true}"))

        assertThrowsIllegal {
            CapabilityCodec.decodeStrict(TrustStatus.PENDING, "{\"ping_pong\":true}")
        }
        assertThrowsIllegal {
            CapabilityCodec.decodeStrict(TrustStatus.REVOKED, "{\"ping_pong\":true}")
        }
        assertThrowsIllegal {
            CapabilityCodec.decodeStrict(TrustStatus.ACTIVE, "{\"file_transfer\":true}")
        }
    }

    @Test
    fun pendingInsert_derivesDeviceIdLocallyAndRejectsDuplicateOrActiveOrRevokedOverwrites() {
        val store = InMemoryTrustedDeviceStore()
        val spki = newP256Spki()
        val expectedFp = IdentityFingerprint.sha256Hex(spki)
        val expectedId = "dev_$expectedFp"

        val inserted = store.insertPendingPeer(
            NewPendingPeerRequest(
                publicKeySpkiDer = spki,
                displayLabel = "Pixel\u202E Test",
                platform = "Android",
                pairingProtocolVersion = 1,
                pairingHash = sampleHash(0x11),
                createdAtEpochMs = 1_000L,
            )
        )
        assertTrue(inserted is TrustStoreWriteResult.Success)
        val record = (inserted as TrustStoreWriteResult.Success).record
        assertEquals(expectedFp, record.publicKeyFingerprint)
        assertEquals(expectedId, record.deviceId)
        assertEquals(TrustStatus.PENDING, record.status)
        assertEquals(emptySet<DeviceCapability>(), record.capabilities)
        assertEquals("Pixel Test", record.displayLabel)
        assertEquals("android", record.platform)

        // Duplicate PENDING must conflict (never replace).
        val dup = store.insertPendingPeer(
            NewPendingPeerRequest(spki, "Spoofed", "android", 1, sampleHash(0x22), 2_000L)
        )
        assertTrue(dup is TrustStoreWriteResult.ConflictPendingExists)
        assertTrue(store.getByFingerprint(expectedFp)!!.pairingHash.contentEquals(sampleHash(0x11)))

        // Seed an ACTIVE row directly in the test double to verify overwrite protection & pairing_hash retention.
        val activeSpki = newP256Spki()
        val activeFp = IdentityFingerprint.sha256Hex(activeSpki)
        store.seedActiveForTest(activeSpki, sampleHash(0x33))
        val activeStored = store.getByFingerprint(activeFp)!!
        assertEquals(TrustStatus.ACTIVE, activeStored.status)
        assertTrue(activeStored.pairingHash.contentEquals(sampleHash(0x33)))
        assertEquals(setOf(DeviceCapability.PING_PONG), activeStored.capabilities)

        val overwriteActive = store.insertPendingPeer(
            NewPendingPeerRequest(activeSpki, "Evil", "android", 1, sampleHash(0x44), 3_000L)
        )
        assertTrue(overwriteActive is TrustStoreWriteResult.ConflictActiveExists)
        assertEquals(TrustStatus.ACTIVE, store.getByFingerprint(activeFp)!!.status)
        assertTrue(store.getByFingerprint(activeFp)!!.pairingHash.contentEquals(sampleHash(0x33)))

        // Revoke keeps pairing_hash, strips capabilities, blocks Forget/delete/overwrite.
        val revoked = store.revokePeer(activeFp, RevocationReason.LOST_DEVICE, 4_000L)
        assertTrue(revoked is TrustStoreWriteResult.Success)
        val tombstone = store.getByFingerprint(activeFp)!!
        assertEquals(TrustStatus.REVOKED, tombstone.status)
        assertEquals(emptySet<DeviceCapability>(), tombstone.capabilities)
        assertEquals(RevocationReason.LOST_DEVICE, tombstone.revokedReason)
        assertEquals(4_000L, tombstone.revokedAtEpochMs)
        assertTrue(tombstone.pairingHash.contentEquals(sampleHash(0x33)))

        assertTrue(store.forgetDisplayLabel(activeFp) is TrustStoreWriteResult.Success)
        assertNotNull(store.getByFingerprint(activeFp))
        assertEquals(TrustStatus.REVOKED, store.getByFingerprint(activeFp)!!.status)

        assertTrue(store.deletePendingPeer(activeFp) is TrustStoreWriteResult.OperationBlocked)
        assertTrue(
            store.insertPendingPeer(
                NewPendingPeerRequest(activeSpki, "Re-pair", "android", 1, sampleHash(0x55), 5_000L)
            ) is TrustStoreWriteResult.ConflictRevokedExists
        )

        // PENDING deletion works cleanly.
        assertTrue(store.deletePendingPeer(expectedFp) is TrustStoreWriteResult.Success)
        assertNull(store.getByFingerprint(expectedFp))
    }

    @Test
    fun localIdentityMetadata_validatesFingerprintAndBlocksSilentOverwrite() {
        val store = InMemoryTrustedDeviceStore()
        val spki = newP256Spki()
        val fp = IdentityFingerprint.sha256Hex(spki)
        val meta = LocalIdentityMetadata(
            deviceId = "dev_$fp",
            keystoreAlias = IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS,
            publicKeySpkiDer = spki,
            publicKeyFingerprint = fp,
            securityLevel = KeySecurityLevel.TEE,
            displayName = "My Phone",
            createdAtEpochMs = 100L,
        )
        assertTrue(store.saveInitialLocalIdentityMetadata(meta).isSuccess)
        assertTrue(store.saveInitialLocalIdentityMetadata(meta).isFailure)
        assertTrue(
            TrustRecordValidator.validateLocalIdentity(meta.copy(deviceId = "dev_wrong")).isFailure
        )
    }

    private fun assertThrowsIllegal(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }

    private fun findProjectFile(relativeFromRepoRoot: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(6) {
            if (dir != null) {
                val candidate = File(dir, relativeFromRepoRoot)
                if (candidate.exists()) return candidate
                dir = dir!!.parentFile
            }
        }
        throw IllegalStateException("Could not locate $relativeFromRepoRoot from ${System.getProperty("user.dir")}")
    }

    /**
     * Test-only in-memory store verifying contract/model invariants ONLY.
     * Does NOT replace runtime testing of the real Android SQLiteOpenHelper implementation.
     */
    private class InMemoryTrustedDeviceStore : TrustedDeviceStore {
        private var localIdentity: LocalIdentityMetadata? = null
        private val peers = mutableMapOf<String, TrustedDeviceRecord>()

        fun seedActiveForTest(spki: ByteArray, pairingHash: ByteArray) {
            val pending = TrustRecordValidator.buildPendingRecord(
                NewPendingPeerRequest(spki, "Active Peer", "android", 1, pairingHash, 1_500L)
            ).getOrThrow()
            peers[pending.publicKeyFingerprint] = pending.copy(
                status = TrustStatus.ACTIVE,
                capabilities = setOf(DeviceCapability.PING_PONG),
            )
        }

        override fun getLocalIdentityMetadata(): LocalIdentityMetadata? = localIdentity

        override fun saveInitialLocalIdentityMetadata(metadata: LocalIdentityMetadata): Result<Unit> {
            val validated = TrustRecordValidator.validateLocalIdentity(metadata).getOrElse {
                return Result.failure(it)
            }
            if (localIdentity != null) {
                return Result.failure(IllegalStateException("Local identity metadata already exists."))
            }
            localIdentity = validated
            return Result.success(Unit)
        }

        override fun getByFingerprint(fingerprintHex: String): TrustedDeviceRecord? = peers[fingerprintHex]

        override fun getByDeviceId(deviceId: String): TrustedDeviceRecord? =
            peers.values.firstOrNull { it.deviceId == deviceId }

        override fun listByStatus(status: TrustStatus): List<TrustedDeviceRecord> =
            peers.values.filter { it.status == status }

        override fun listAll(): List<TrustedDeviceRecord> = peers.values.toList()

        override fun insertPendingPeer(request: NewPendingPeerRequest): TrustStoreWriteResult {
            val record = TrustRecordValidator.buildPendingRecord(request).getOrElse {
                return TrustStoreWriteResult.ValidationError(it.message ?: "Invalid record")
            }
            val existing = peers[record.publicKeyFingerprint]
            if (existing != null) {
                return when (existing.status) {
                    TrustStatus.PENDING -> TrustStoreWriteResult.ConflictPendingExists(record.publicKeyFingerprint)
                    TrustStatus.ACTIVE -> TrustStoreWriteResult.ConflictActiveExists(record.publicKeyFingerprint)
                    TrustStatus.REVOKED -> TrustStoreWriteResult.ConflictRevokedExists(record.publicKeyFingerprint)
                }
            }
            peers[record.publicKeyFingerprint] = record
            return TrustStoreWriteResult.Success(record)
        }

        override fun revokePeer(
            fingerprintHex: String,
            reason: RevocationReason,
            revokedAtEpochMs: Long,
        ): TrustStoreWriteResult {
            val existing = peers[fingerprintHex] ?: return TrustStoreWriteResult.NotFound(fingerprintHex)
            if (existing.status == TrustStatus.REVOKED) {
                return TrustStoreWriteResult.ConflictRevokedExists(fingerprintHex)
            }
            val updated = existing.copy(
                status = TrustStatus.REVOKED,
                revokedAtEpochMs = revokedAtEpochMs,
                revokedReason = reason,
                capabilities = emptySet(),
            )
            peers[fingerprintHex] = updated
            return TrustStoreWriteResult.Success(updated)
        }

        override fun renameDisplayLabel(fingerprintHex: String, newLabel: String): TrustStoreWriteResult {
            val existing = peers[fingerprintHex] ?: return TrustStoreWriteResult.NotFound(fingerprintHex)
            val updated = existing.copy(displayLabel = SafeDisplayLabel.sanitize(newLabel))
            peers[fingerprintHex] = updated
            return TrustStoreWriteResult.Success(updated)
        }

        override fun forgetDisplayLabel(fingerprintHex: String): TrustStoreWriteResult =
            renameDisplayLabel(fingerprintHex, SafeDisplayLabel.FALLBACK_LABEL)

        override fun deletePendingPeer(fingerprintHex: String): TrustStoreWriteResult {
            val existing = peers[fingerprintHex] ?: return TrustStoreWriteResult.NotFound(fingerprintHex)
            if (existing.status != TrustStatus.PENDING) {
                return TrustStoreWriteResult.OperationBlocked("Cannot delete ${existing.status} record.")
            }
            peers.remove(fingerprintHex)
            return TrustStoreWriteResult.Success(existing)
        }

        override fun updateLastSeen(fingerprintHex: String, epochMs: Long): TrustStoreWriteResult {
            val existing = peers[fingerprintHex] ?: return TrustStoreWriteResult.NotFound(fingerprintHex)
            if (existing.status != TrustStatus.ACTIVE) {
                return TrustStoreWriteResult.OperationBlocked("Cannot update last_seen for ${existing.status}.")
            }
            val updated = existing.copy(lastSeenAtEpochMs = epochMs)
            peers[fingerprintHex] = updated
            return TrustStoreWriteResult.Success(updated)
        }

        override fun close() = Unit
    }
}
