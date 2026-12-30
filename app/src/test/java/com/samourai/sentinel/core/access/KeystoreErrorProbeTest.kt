package com.samourai.sentinel.core.access

import com.samourai.wallet.crypto.AesGcm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

/**
 * #790: a broken vendor keystore can throw an [Error] rather than an
 * exception: a missing native library or class, a failed static
 * initializer, or a vendor assert. The probe maps those to an
 * unavailable seal, which still refuses bytes, so the lock screen opens
 * instead of crash-looping. Errors that mean the process itself is in
 * trouble, and cancellation, still propagate.
 */
class KeystoreErrorProbeTest {

    private val access = AccessFactory.getInstance(null)

    @Before
    fun reset() {
        AccessFactory.setClockForTest { 0L }
        clearAccess()
    }

    @After
    fun cleanup() {
        clearAccess()
        AccessFactory.setClockForTest(null)
    }

    @Test
    fun vendorErrorsFromTheFactoryAreAnUnavailableSealNotACrash() {
        for (error in vendorErrors()) {
            val sealer = AtRestSealers.probe { throw error }
            assertUnavailable(sealer, error.javaClass.simpleName)
        }
    }

    @Test
    fun vendorErrorsDuringTheRoundTripAreAnUnavailableSeal() {
        for (error in vendorErrors()) {
            val onSeal = AtRestSealers.probe { throwingSealer(onSeal = error) }
            assertUnavailable(onSeal, error.javaClass.simpleName)
            val onOpen = AtRestSealers.probe { throwingSealer(onOpen = error) }
            assertUnavailable(onOpen, error.javaClass.simpleName)
        }
    }

    @Test
    fun processLevelErrorsAndCancellationStillPropagate() {
        val fatal = listOf<Throwable>(
            OutOfMemoryError("synthetic"),
            StackOverflowError("synthetic"),
            InternalError("synthetic"),
            CancellationException("synthetic"),
        )
        for (error in fatal) {
            try {
                AtRestSealers.probe { throw error }
                fail("${error.javaClass.simpleName} was treated as a missing keystore")
            } catch (t: Throwable) {
                assertSame(error, t)
            }
            try {
                AtRestSealers.probe { throwingSealer(onSeal = error) }
                fail("${error.javaClass.simpleName} was treated as a missing keystore")
            } catch (t: Throwable) {
                assertSame(error, t)
            }
        }
    }

    @Test
    fun theRoundTripUsesTheTesterAndReturnsTheFactorySealer() {
        val product = GcmSealer()
        val tester = GcmSealer()
        assertSame(product, AtRestSealers.probe({ product }, { tester }))
        assertEquals(1, tester.sealCalls)
        assertEquals(0, product.sealCalls)
        val broken = AtRestSealers.probe({ product }, { throw UnsatisfiedLinkError("synthetic") })
        assertUnavailable(broken, "UnsatisfiedLinkError")
    }

    @Test
    fun keystoreCallUsesTheSameMapping() {
        for (error in vendorErrors()) {
            assertEquals("fallback", AtRestSealers.keystoreCall("synthetic", "fallback") { throw error })
        }
        assertEquals("fallback", AtRestSealers.keystoreCall("synthetic", "fallback") { throw IllegalStateException() })
        assertEquals("value", AtRestSealers.keystoreCall("synthetic", "fallback") { "value" })
        for (error in listOf<Throwable>(OutOfMemoryError(), StackOverflowError(), CancellationException("c"))) {
            try {
                AtRestSealers.keystoreCall("synthetic", Unit) { throw error }
                fail("${error.javaClass.simpleName} was swallowed")
            } catch (t: Throwable) {
                assertSame(error, t)
            }
        }
    }

    /** A wrap stored unsealed needs no keystore: an Error in the probe must not block unlock. */
    @Test
    fun unsealedWrapStillUnlocksWhenTheKeystoreThrowsAnError() {
        val store = MemoryPinMaterialStore()
        PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapUnsealed())
        val stored = store.pinKeyMaterial
        for (error in vendorErrors()) {
            clearAccess()
            val vault = PinVault(store, access, AtRestSealers.probe { throw error }, MemorySealMarker())
            assertEquals(UnlockResult.Success, vault.unlock(PIN))
            assertTrue(store.isWrapUnsealed())
            assertEquals(stored, store.pinKeyMaterial)
        }
    }

    /** A sealed wrap with a broken keystore fails closed, without a crash and without a rewrite. */
    @Test
    fun sealedWrapIsUnavailableNotACrashWhenTheKeystoreThrowsAnError() {
        val store = MemoryPinMaterialStore()
        val marker = MemorySealMarker()
        PinVault(store, access, GcmSealer(), marker).enable(PIN)
        assertTrue(store.isWrapSealed())
        val stored = store.pinKeyMaterial
        for (error in vendorErrors()) {
            clearAccess()
            val result = PinVault(store, access, AtRestSealers.probe { throw error }, marker).unlock(PIN)
            assertTrue(result is UnlockResult.Unavailable)
            assertEquals(UnavailableReason.TRY_AGAIN, (result as UnlockResult.Unavailable).reason)
            assertTrue(access.dataKey == null)
            assertEquals(stored, store.pinKeyMaterial)
        }
    }

    @Test
    fun keystoreMarkerWithoutAKeystoreIsUnreadableAndWritesNeverThrow() {
        // Plain JVM: no AndroidKeyStore provider. A read says so instead of
        // answering "not set"; set and clear still never throw.
        val marker = KeystoreSealMarker("synthetic_marker_alias")
        assertThrows(SealUnavailableException::class.java) { marker.isSet() }
        marker.set()
        marker.clear()
        assertThrows(SealUnavailableException::class.java) { marker.isSet() }
    }

    private fun vendorErrors(): List<Throwable> = listOf(
        UnsatisfiedLinkError("synthetic vendor keystore"),
        NoClassDefFoundError("synthetic/vendor/Keystore"),
        ExceptionInInitializerError("synthetic vendor init"),
        AssertionError("synthetic vendor assert"),
    )

    private fun assertUnavailable(sealer: AtRestSealer, reason: String) {
        assertTrue(sealer is UnavailableAtRestSealer)
        assertEquals(reason, (sealer as UnavailableAtRestSealer).reason)
        assertFalse(sealer.seals)
        try {
            sealer.seal(byteArrayOf(1, 2, 3))
            fail("unavailable sealer passed bytes through")
        } catch (e: SealUnavailableException) {
            // expected
        }
        try {
            sealer.open(byteArrayOf(1, 2, 3))
            fail("unavailable sealer passed bytes through")
        } catch (e: SealUnavailableException) {
            // expected
        }
    }

    private fun throwingSealer(onSeal: Throwable? = null, onOpen: Throwable? = null): AtRestSealer =
        object : AtRestSealer {
            override val seals = true
            override fun seal(plain: ByteArray): ByteArray {
                onSeal?.let { throw it }
                return plain.copyOf()
            }
            override fun open(sealed: ByteArray): ByteArray {
                onOpen?.let { throw it }
                return sealed.copyOf()
            }
        }

    private class GcmSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        var sealCalls = 0
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray {
            sealCalls++
            return AesGcm.encrypt(key, plain)
        }
        override fun open(sealed: ByteArray): ByteArray = AesGcm.decrypt(key, sealed)
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    companion object {
        private const val PIN = "86420"
    }
}
