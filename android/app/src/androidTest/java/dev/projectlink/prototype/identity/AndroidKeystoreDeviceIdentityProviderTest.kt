package dev.projectlink.prototype.identity

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.StandardCharsets
import java.security.KeyStore

/**
 * Instrumentation test exercising the REAL Android Keystore implementation.
 *
 * Safety: Uses a dedicated test alias and NEVER touches or deletes the production alias.
 */
@RunWith(AndroidJUnit4::class)
class AndroidKeystoreDeviceIdentityProviderTest {

    private lateinit var backend: AndroidKeystoreBackend
    private lateinit var provider: DeviceIdentityProvider

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        backend = AndroidKeystoreBackend(context)
        provider = DefaultDeviceIdentityProvider(backend, alias = TEST_ALIAS)
        deleteTestAliasOnly()
    }

    @After
    fun tearDown() {
        deleteTestAliasOnly()
    }

    @Test
    fun realAndroidKeystore_lifecycleSignVerifyAndNonExportable() {
        // 1. Initial generation
        val firstStatus = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false)
        assertTrue("Expected Available, got $firstStatus", firstStatus is IdentityStatus.Available)
        val first = firstStatus as IdentityStatus.Available
        assertTrue(first.wasNewlyCreated)
        val id = first.identity

        // 2 & 3. Valid canonical P-256 SPKI DER
        assertEquals(TEST_ALIAS, id.keystoreAlias)
        assertTrue(IdentityFingerprint.validateP256SpkiDer(id.publicKeySpkiDer).isSuccess)

        // 4. SHA-256 fingerprint & derived device_id
        assertEquals(64, id.publicKeyFingerprintHex.length)
        assertTrue(IdentityFingerprint.isValidFingerprintHex(id.publicKeyFingerprintHex))
        assertEquals("dev_${id.publicKeyFingerprintHex}", id.deviceId)

        // 5. ECDSA SHA-256 sign & verify (plus tamper rejection)
        val payload = "Project LINK real Keystore runtime test".toByteArray(StandardCharsets.UTF_8)
        val signature = provider.sign(payload).getOrThrow()
        assertTrue(provider.verify(id.publicKeySpkiDer, payload, signature))
        assertFalse(provider.verify(id.publicKeySpkiDer, payload + byteArrayOf(0x42), signature))

        // 6. Private key material must not be exportable
        val loaded = backend.loadExisting(TEST_ALIAS)!!
        assertNull("Android Keystore private key must not expose encoded bytes", loaded.privateKey.encoded)

        // 7. Honest security level reported (must be one of the defined levels)
        Log.i(TAG, "Reported Android Keystore securityLevel=${id.securityLevel}")
        assertTrue(id.securityLevel in KeySecurityLevel.entries)

        // 8. Normal second load reuses exact same identity
        val secondStatus = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = true)
        assertTrue(secondStatus is IdentityStatus.Available)
        val second = secondStatus as IdentityStatus.Available
        assertFalse(second.wasNewlyCreated)
        assertEquals(id.deviceId, second.identity.deviceId)
        assertEquals(id.publicKeyFingerprintHex, second.identity.publicKeyFingerprintHex)
        assertTrue(id.publicKeySpkiDer.contentEquals(second.identity.publicKeySpkiDer))

        // 9. Cleanup deletes ONLY test alias
        deleteTestAliasOnly()
        val afterDelete = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = true)
        assertTrue(afterDelete is IdentityStatus.KeyMissingOrInvalidated)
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
        private const val TEST_ALIAS = "dev.projectlink.identity.device_key.androidtest.v1"
        private const val TAG = "KeystoreRuntimeTest"
    }
}
