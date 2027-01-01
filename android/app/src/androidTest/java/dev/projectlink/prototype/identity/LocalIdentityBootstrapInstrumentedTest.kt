package dev.projectlink.prototype.identity

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.projectlink.prototype.trust.SqliteTrustedDeviceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.UUID

/**
 * End-to-end instrumentation test exercising [LocalIdentityBootstrap] against the
 * REAL Android Keystore and REAL `SQLiteOpenHelper` under `noBackupFilesDir`.
 *
 * Safety: Uses a dedicated test Keystore alias and an isolated temp DB filename.
 * NEVER touches the production alias or `project_link_trust.db`.
 */
@RunWith(AndroidJUnit4::class)
class LocalIdentityBootstrapInstrumentedTest {

    private lateinit var testDbName: String
    private lateinit var store: SqliteTrustedDeviceStore
    private lateinit var backend: AndroidKeystoreBackend

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        testDbName = "test_bootstrap_${UUID.randomUUID()}.db"
        store = SqliteTrustedDeviceStore.createForTesting(context, testDbName)
        backend = AndroidKeystoreBackend(context)
        deleteTestAliasOnly()
    }

    @After
    fun tearDown() {
        val dbFile = store.databaseFile()
        runCatching { store.close() }
        deleteTestAliasOnly()
        listOf(dbFile, File(dbFile.path + "-wal"), File(dbFile.path + "-shm")).forEach { file ->
            if (file.exists()) file.delete()
        }
    }

    @Test
    fun realBootstrap_firstInstallPersistsReusesAndFailsClosedIfKeyDeleted() = runBlocking {
        val provider = DefaultDeviceIdentityProvider(backend, alias = TEST_ALIAS)
        val firstBootstrap = LocalIdentityBootstrap(
            identityProvider = provider,
            trustStore = store,
            ioDispatcher = Dispatchers.IO,
        )

        // 1. First install creates identity, persists public metadata, creates zero peers.
        val firstResult = firstBootstrap.bootstrap()
        assertTrue("Expected Ready, got $firstResult", firstResult is LocalIdentityBootstrapResult.Ready)
        val first = firstResult as LocalIdentityBootstrapResult.Ready
        assertTrue(first.wasNewlyCreated)
        assertTrue(first.shortDeviceId.startsWith("dev_"))
        assertEquals(0, store.listAll().size)

        val persisted = store.getLocalIdentityMetadata()
        assertNotNull(persisted)
        assertEquals(TEST_ALIAS, persisted!!.keystoreAlias)
        assertTrue(IdentityFingerprint.validateP256SpkiDer(persisted.publicKeySpkiDer).isSuccess)

        // 2. Reopening reuses the exact same Keystore key & DB metadata.
        val secondBootstrap = LocalIdentityBootstrap(
            identityProvider = DefaultDeviceIdentityProvider(backend, alias = TEST_ALIAS),
            trustStore = store,
            ioDispatcher = Dispatchers.IO,
        )
        val secondResult = secondBootstrap.bootstrap()
        assertTrue("Expected Ready, got $secondResult", secondResult is LocalIdentityBootstrapResult.Ready)
        val second = secondResult as LocalIdentityBootstrapResult.Ready
        assertFalse(second.wasNewlyCreated)
        assertEquals(first.shortDeviceId, second.shortDeviceId)
        assertEquals(persisted, store.getLocalIdentityMetadata())
        assertEquals(0, store.listAll().size)

        // 3. Deleting ONLY test alias while DB metadata remains fails closed without regenerating.
        deleteTestAliasOnly()
        val afterDelete = secondBootstrap.bootstrap()
        assertTrue(
            "Expected KeyMissingOrInvalidated, got $afterDelete",
            afterDelete is LocalIdentityBootstrapResult.KeyMissingOrInvalidated,
        )
        assertEquals(persisted, store.getLocalIdentityMetadata())
    }

    private fun deleteTestAliasOnly() {
        require(TEST_ALIAS != IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS) {
            "Refusing to touch production keystore alias."
        }
        val ks = KeyStore.getInstance(AndroidKeystoreBackend.ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
        if (ks.containsAlias(TEST_ALIAS)) {
            ks.deleteEntry(TEST_ALIAS)
        }
    }

    companion object {
        private const val TEST_ALIAS = "dev.projectlink.identity.bootstrap.androidtest.v1"
    }
}
