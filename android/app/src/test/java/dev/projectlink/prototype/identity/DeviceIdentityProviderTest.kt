package dev.projectlink.prototype.identity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class DeviceIdentityProviderTest {

    @Test
    fun firstInstall_generatesP256SpkiIdentityWithDerivedDeviceId() {
        val backend = FakeIdentityKeyBackend(supportsStrongBox = true, strongBoxWorks = true)
        val provider = DefaultDeviceIdentityProvider(backend)

        val status = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false)
        assertTrue(status is IdentityStatus.Available)
        val available = status as IdentityStatus.Available
        assertTrue(available.wasNewlyCreated)

        val id = available.identity
        assertEquals(KeySecurityLevel.STRONGBOX, id.securityLevel)
        assertEquals(IdentityFingerprint.DEFAULT_KEYSTORE_ALIAS, id.keystoreAlias)
        assertTrue(IdentityFingerprint.validateP256SpkiDer(id.publicKeySpkiDer).isSuccess)
        assertEquals(64, id.publicKeyFingerprintHex.length)
        assertTrue(IdentityFingerprint.isValidFingerprintHex(id.publicKeyFingerprintHex))
        assertEquals("dev_${id.publicKeyFingerprintHex}", id.deviceId)
        assertEquals(68, id.deviceId.length)

        // Private key handle mimics Android Keystore non-exportability.
        val stored = backend.loadExisting(id.keystoreAlias)!!
        assertNull(stored.privateKey.encoded)
    }

    @Test
    fun existingIdentity_isReusedWithStableFingerprintAndDeviceId() {
        val backend = FakeIdentityKeyBackend()
        val provider = DefaultDeviceIdentityProvider(backend)

        val first = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false) as IdentityStatus.Available
        val second = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = true) as IdentityStatus.Available

        assertFalse(second.wasNewlyCreated)
        assertEquals(first.identity.publicKeyFingerprintHex, second.identity.publicKeyFingerprintHex)
        assertEquals(first.identity.deviceId, second.identity.deviceId)
        assertTrue(first.identity.publicKeySpkiDer.contentEquals(second.identity.publicKeySpkiDer))
        assertEquals(1, backend.generateCalls)
    }

    @Test
    fun signAndVerify_roundTripsAndRejectsTampering() {
        val backend = FakeIdentityKeyBackend()
        val provider = DefaultDeviceIdentityProvider(backend)
        val id = (provider.getOrCreateInitialIdentity(false) as IdentityStatus.Available).identity

        val message = "Project LINK identity unit test payload".toByteArray(StandardCharsets.UTF_8)
        val sig = provider.sign(message).getOrThrow()

        assertTrue(provider.verify(id.publicKeySpkiDer, message, sig))
        assertFalse(provider.verify(id.publicKeySpkiDer, message + byteArrayOf(0x01), sig))

        // Different key must not verify signature.
        val otherProvider = DefaultDeviceIdentityProvider(FakeIdentityKeyBackend())
        val otherId = (otherProvider.getOrCreateInitialIdentity(false) as IdentityStatus.Available).identity
        assertFalse(provider.verify(otherId.publicKeySpkiDer, message, sig))
    }

    @Test
    fun validateP256SpkiDer_rejectsWrongCurvesAndNonEcKeys() {
        val p384 = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair().public.encoded
        assertTrue(IdentityFingerprint.validateP256SpkiDer(p384).isFailure)

        val rsa = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048)
        }.generateKeyPair().public.encoded
        assertTrue(IdentityFingerprint.validateP256SpkiDer(rsa).isFailure)

        assertTrue(IdentityFingerprint.validateP256SpkiDer(ByteArray(0)).isFailure)
        assertTrue(IdentityFingerprint.validateP256SpkiDer(byteArrayOf(0x01, 0x02, 0x03)).isFailure)
    }

    @Test
    fun validateP256SpkiDer_rejectsNonCanonicalTrailingBytesAndAlteredPoint() {
        val valid = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public as java.security.interfaces.ECPublicKey
        val spki = valid.encoded

        // Non-canonical encoding: extra trailing byte appended.
        assertTrue(IdentityFingerprint.validateP256SpkiDer(spki + byteArrayOf(0x00)).isFailure)

        // Valid curve params for point-on-curve verification.
        val stdParams = valid.params
        assertTrue(IdentityFingerprint.isValidPointOnCurve(valid.w, stdParams))

        // Point at infinity rejected.
        assertFalse(IdentityFingerprint.isValidPointOnCurve(java.security.spec.ECPoint.POINT_INFINITY, stdParams))

        // Off-curve point (y + 1 mod p) rejected.
        val p = (stdParams.curve.field as java.security.spec.ECFieldFp).p
        val offCurve = java.security.spec.ECPoint(valid.w.affineX, valid.w.affineY.add(java.math.BigInteger.ONE).mod(p))
        assertFalse(IdentityFingerprint.isValidPointOnCurve(offCurve, stdParams))
    }

    @Test
    fun isNistP256_rejectsSameFieldSizeAndOrderWhenOtherParametersDiffer() {
        val std = (KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair().public as java.security.interfaces.ECPublicKey).params
        val stdField = std.curve.field as java.security.spec.ECFieldFp

        assertTrue(IdentityFingerprint.isNistP256(std))

        // Altered field prime (same 256-bit field size and exact same order).
        val wrongPrimeCurve = java.security.spec.EllipticCurve(
            java.security.spec.ECFieldFp(stdField.p.subtract(java.math.BigInteger.ONE)),
            std.curve.a,
            std.curve.b,
        )
        assertFalse(
            IdentityFingerprint.isNistP256(
                java.security.spec.ECParameterSpec(wrongPrimeCurve, std.generator, std.order, std.cofactor)
            )
        )

        // Altered coefficient a (same field & order).
        val wrongACurve = java.security.spec.EllipticCurve(
            stdField,
            std.curve.a.add(java.math.BigInteger.ONE),
            std.curve.b,
        )
        assertFalse(
            IdentityFingerprint.isNistP256(
                java.security.spec.ECParameterSpec(wrongACurve, std.generator, std.order, std.cofactor)
            )
        )

        // Altered coefficient b (same field & order).
        val wrongBCurve = java.security.spec.EllipticCurve(
            stdField,
            std.curve.a,
            std.curve.b.add(java.math.BigInteger.ONE),
        )
        assertFalse(
            IdentityFingerprint.isNistP256(
                java.security.spec.ECParameterSpec(wrongBCurve, std.generator, std.order, std.cofactor)
            )
        )

        // Altered generator point (same field, curve, and order).
        val wrongGenerator = java.security.spec.ECPoint(
            std.generator.affineX.add(java.math.BigInteger.ONE),
            std.generator.affineY,
        )
        assertFalse(
            IdentityFingerprint.isNistP256(
                java.security.spec.ECParameterSpec(std.curve, wrongGenerator, std.order, std.cofactor)
            )
        )

        // Altered cofactor (same field, curve, generator, and order).
        assertFalse(
            IdentityFingerprint.isNistP256(
                java.security.spec.ECParameterSpec(std.curve, std.generator, std.order, 2)
            )
        )
    }

    @Test
    fun missingKeyWithPersistedRecord_doesNotAutoRegenerate() {
        val backend = FakeIdentityKeyBackend()
        val provider = DefaultDeviceIdentityProvider(backend)

        val status = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = true)
        assertTrue(status is IdentityStatus.KeyMissingOrInvalidated)
        assertEquals(0, backend.generateCalls)
    }

    @Test
    fun invalidatedKey_returnsExplicitErrorAndDoesNotAutoRegenerate() {
        val backend = FakeIdentityKeyBackend(
            loadFailure = IdentityBackendException.KeyInvalidated("Key permanently invalidated.")
        )
        val provider = DefaultDeviceIdentityProvider(backend)

        val status = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = true)
        assertTrue(status is IdentityStatus.KeyMissingOrInvalidated)
        assertEquals(0, backend.generateCalls)
    }

    @Test
    fun transientKeystoreFailure_doesNotAutoRegenerate() {
        val backend = FakeIdentityKeyBackend(
            loadFailure = IdentityBackendException.TemporarilyUnavailable("Keystore busy.")
        )
        val provider = DefaultDeviceIdentityProvider(backend)

        val status = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false)
        assertTrue(status is IdentityStatus.TemporarilyUnavailable)
        assertEquals(0, backend.generateCalls)
    }

    @Test
    fun strongBoxFailure_fallsBackToTeeCleanly() {
        val backend = FakeIdentityKeyBackend(supportsStrongBox = true, strongBoxWorks = false)
        val provider = DefaultDeviceIdentityProvider(backend)

        val status = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false)
        assertTrue(status is IdentityStatus.Available)
        val id = (status as IdentityStatus.Available).identity
        assertEquals(KeySecurityLevel.TEE, id.securityLevel)
        assertEquals(2, backend.generateCalls)
        assertEquals(0, backend.deleteCalls)
    }

    @Test
    fun hardwareBackedUnknown_isDistinctFromTeeAndStrongBox() {
        val values = KeySecurityLevel.entries.toSet()
        assertTrue(KeySecurityLevel.HARDWARE_BACKED_UNKNOWN in values)
        assertNotEquals(KeySecurityLevel.HARDWARE_BACKED_UNKNOWN, KeySecurityLevel.TEE)
        assertNotEquals(KeySecurityLevel.HARDWARE_BACKED_UNKNOWN, KeySecurityLevel.STRONGBOX)
    }

    @Test
    fun concurrentInitialization_generatesOnlyOneIdentityKey() {
        val backend = FakeIdentityKeyBackend()
        val provider = DefaultDeviceIdentityProvider(backend)
        val results = arrayOfNulls<IdentityStatus>(6)
        val startGate = java.util.concurrent.CountDownLatch(1)
        val threads = (0 until 6).map { idx ->
            Thread {
                startGate.await()
                results[idx] = provider.getOrCreateInitialIdentity(hasPersistedIdentityRecord = false)
            }.also { it.start() }
        }
        startGate.countDown()
        threads.forEach { it.join() }

        assertEquals(1, backend.generateCalls)
        val deviceIds = results.map { (it as IdentityStatus.Available).identity.deviceId }.toSet()
        assertEquals(1, deviceIds.size)
        assertEquals(0, backend.deleteCalls)
    }

    @Test
    fun explicitReset_generatesDistinctReplacementIdentity() {
        val backend = FakeIdentityKeyBackend()
        val provider = DefaultDeviceIdentityProvider(backend)

        val first = (provider.getOrCreateInitialIdentity(false) as IdentityStatus.Available).identity
        val reset = (provider.resetIdentityAfterExplicitUserConfirmation() as IdentityStatus.Available).identity

        assertNotEquals(first.publicKeyFingerprintHex, reset.publicKeyFingerprintHex)
        assertNotEquals(first.deviceId, reset.deviceId)
        assertEquals(1, backend.deleteCalls)
    }

    private class FakeIdentityKeyBackend(
        override val supportsStrongBox: Boolean = false,
        private val strongBoxWorks: Boolean = false,
        private val loadFailure: IdentityBackendException? = null,
    ) : IdentityKeyBackend {
        private val entries = mutableMapOf<String, Pair<LoadedKeyPair, PrivateKey>>()
        var generateCalls: Int = 0
        var deleteCalls: Int = 0

        override fun loadExisting(alias: String): LoadedKeyPair? {
            loadFailure?.let { throw it }
            return entries[alias]?.first
        }

        override fun generateP256KeyPair(alias: String, useStrongBox: Boolean): LoadedKeyPair {
            generateCalls++
            if (useStrongBox && !strongBoxWorks) {
                throw IdentityBackendException.StrongBoxUnavailable("Simulated StrongBox unavailable.")
            }
            val kp = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val nonExportableHandle = NonExportablePrivateKey(kp.private)
            val level = if (useStrongBox) KeySecurityLevel.STRONGBOX else KeySecurityLevel.TEE
            val loaded = LoadedKeyPair(
                alias = alias,
                publicKeySpkiDer = kp.public.encoded,
                privateKey = nonExportableHandle,
                securityLevel = level,
            )
            entries[alias] = loaded to kp.private
            return loaded
        }

        override fun deleteKey(alias: String) {
            deleteCalls++
            entries.remove(alias)
        }

        override fun signSha256WithEcdsa(privateKey: PrivateKey, data: ByteArray): ByteArray {
            val realKey = (privateKey as? NonExportablePrivateKey)?.delegate ?: privateKey
            return Signature.getInstance(IdentityFingerprint.SIGNATURE_ALGORITHM).run {
                initSign(realKey)
                update(data)
                sign()
            }
        }
    }

    private class NonExportablePrivateKey(val delegate: PrivateKey) : PrivateKey {
        override fun getAlgorithm(): String = delegate.algorithm
        override fun getFormat(): String? = null
        override fun getEncoded(): ByteArray? = null
    }
}
