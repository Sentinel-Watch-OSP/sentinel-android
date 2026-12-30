package com.samourai.sentinel.core.access

import com.samourai.sentinel.ui.settings.PIN_ENABLED_SUMMARY
import com.samourai.sentinel.ui.settings.pinEnabledSummary
import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AesGcm
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

/**
 * #790: the keystore seal around the PIN wrap must not fail open silently.
 *
 * Policy under test: when the keystore cannot seal, the wrap is stored with
 * `"sealed": false` (durable, read back by [PinMaterialStore.isWrapUnsealed]
 * and shown as a warning), unlock keeps working, and the next successful
 * unlock with a working keystore seals it. A sealed wrap is never rewritten
 * unsealed, and a sealed wrap whose key is gone never opens through a
 * fallback.
 *
 * Runs the real [PinVault], [AtRestSealers.probe] and Argon2id wrap on
 * the JVM. The keystore is modelled by [SwitchableSealer]: an AES-GCM key
 * that can be made to fail, replaced (invalidated) or restored.
 */
class PinWrapSealTest {

    private val access = AccessFactory.getInstance(null)

    private class SimulatedProcessDeath : Error("simulated process death")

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

    // deviceDefault / probe

    @Test
    fun deviceDefaultWithoutAKeystoreIsUnavailableNotAPassThrough() {
        // Plain JVM has no AndroidKeyStore provider: the real absent case.
        val sealer = AtRestSealers.deviceDefault("synthetic_test_alias")
        assertFalse(sealer.seals)
        assertNotSame(NoAtRestSealer, sealer)
        assertTrue(sealer is UnavailableAtRestSealer)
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

    @Test
    fun probeReportsKeystoreExceptionsAsUnavailable() {
        val absent = AtRestSealers.probe { throw KeyStoreException("synthetic") }
        assertEquals("KeyStoreException", (absent as UnavailableAtRestSealer).reason)
        val provider = AtRestSealers.probe { failingOn(seal = true).also { it.failure = ProviderException("synthetic") } }
        assertEquals("ProviderException", (provider as UnavailableAtRestSealer).reason)
        val runtime = AtRestSealers.probe { throw NullPointerException("vendor keystore bug") }
        assertFalse(runtime.seals)
        val mismatch = AtRestSealers.probe {
            object : AtRestSealer {
                override val seals = true
                override fun seal(plain: ByteArray) = plain.copyOf()
                override fun open(sealed: ByteArray) = byteArrayOf(0)
            }
        }
        assertEquals("RoundTripMismatch", (mismatch as UnavailableAtRestSealer).reason)
        val working = SwitchableSealer()
        assertSame(working, AtRestSealers.probe { working })
    }

    @Test
    fun probeDoesNotSwallowErrorsOrCancellation() {
        try {
            AtRestSealers.probe { throw StackOverflowError() }
            fail("an Error was treated as a missing keystore")
        } catch (e: StackOverflowError) {
            // expected
        }
        try {
            AtRestSealers.probe { throw OutOfMemoryError() }
            fail("an Error was treated as a missing keystore")
        } catch (e: OutOfMemoryError) {
            // expected
        }
        try {
            AtRestSealers.probe { throw CancellationException("cancelled") }
            fail("cancellation was treated as a missing keystore")
        } catch (e: CancellationException) {
            // expected
        }
    }

    // Keystore absent

    @Test
    fun keystoreAbsentAtEnableStoresAFlaggedUnsealedWrapAndStillUnlocks() {
        val store = MemoryPinMaterialStore()
        val absent = AtRestSealers.probe { throw KeyStoreException("synthetic") }
        PinVault(store, access, absent, MemorySealMarker()).enable(PIN)

        assertFalse(sealedField(store))
        assertTrue(store.isWrapUnsealed())
        assertFalse(store.isWrapSealed())
        assertEquals(WARNING, pinEnabledSummary(store, WARNING))

        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, MemorySealMarker()).unlock(PIN))
        assertTrue("still flagged while the keystore is absent", store.isWrapUnsealed())
        clearAccess()
        assertEquals(UnlockResult.WrongPin, PinVault(store, access, absent, MemorySealMarker()).unlock("97531"))
    }

    @Test
    fun legacyMigrationWithKeystoreAbsentDoesNotLockTheUserOut() {
        val store = MemoryPinMaterialStore()
        val digest = MessageDigest.getInstance("SHA-256")
        store.pinHash = Hash(digest.digest(PIN.toByteArray(Charsets.UTF_8))).toString()
        store.pinEnabled = true
        val absent = UnavailableAtRestSealer("KeyStoreException")

        assertEquals(UnlockResult.Success, PinVault(store, access, absent, MemorySealMarker()).unlock(PIN))
        assertTrue(store.isWrapUnsealed())
        assertTrue(store.pinHash.isNullOrBlank())
        assertTrue(access.dataKey != null)
    }

    // Temporary failure, process death, restore

    @Test
    fun temporaryFailureThenRestoredIsSealedOnTheNextUnlock() {
        val store = MemoryPinMaterialStore()
        val keystore = SwitchableSealer()
        keystore.failing = true
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        val firstKey = access.dataKey!!.copyOf()
        assertTrue(store.isWrapUnsealed())
        val before = JSONObject(store.pinKeyMaterial!!)

        // Process death: nothing in memory survives. Only the stored wrap does.
        clearAccess()
        keystore.failing = false
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
        assertTrue(access.dataKey!!.contentEquals(firstKey))
        assertTrue(store.isWrapSealed())
        assertFalse(store.isWrapUnsealed())
        assertEquals(PIN_ENABLED_SUMMARY, pinEnabledSummary(store, WARNING))
        val after = JSONObject(store.pinKeyMaterial!!)
        for (field in listOf("v", "kdf", "salt", "memoryKiB", "iterations", "parallelism")) {
            assertEquals("$field unchanged by the re-seal", before.get(field).toString(), after.get(field).toString())
        }
        assertFalse(before.getString("wrap") == after.getString("wrap"))

        // It really is sealed now: it opens only with this keystore key.
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
        clearAccess()
        assertTrue(PinVault(store, access, SwitchableSealer(), MemorySealMarker()).unlock(PIN) is UnlockResult.Unavailable)
        clearAccess()
        assertTrue(PinVault(store, access, UnavailableAtRestSealer("x"), MemorySealMarker()).unlock(PIN) is UnlockResult.Unavailable)
        firstKey.fill(0)
    }

    @Test
    fun resealThatFailsKeepsUnlockWorkingAndRetriesLater() {
        val store = MemoryPinMaterialStore()
        PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).enable(PIN)
        val unsealed = store.pinKeyMaterial

        val keystore = SwitchableSealer()
        keystore.failOpen = true
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
        assertEquals("a reseal that did not verify is not written", unsealed, store.pinKeyMaterial)
        assertTrue(store.isWrapUnsealed())

        keystore.failOpen = false
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
        assertTrue(store.isWrapSealed())
    }

    @Test
    fun processDeathWhileSavingTheResealKeepsAnOpenableWrap() {
        val inner = MemoryPinMaterialStore()
        PinVault(inner, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).enable(PIN)
        val unsealed = inner.pinKeyMaterial
        val dying = object : PinMaterialStore by inner {
            var die = true
            override var pinKeyMaterial: String?
                get() = inner.pinKeyMaterial
                set(value) {
                    if (die) throw SimulatedProcessDeath()
                    inner.pinKeyMaterial = value
                }
        }
        val keystore = SwitchableSealer()
        clearAccess()
        try {
            PinVault(dying, access, keystore, MemorySealMarker()).unlock(PIN)
            fail("the simulated death did not happen")
        } catch (e: SimulatedProcessDeath) {
            // expected: not caught as an ordinary failure
        }
        assertEquals(unsealed, inner.pinKeyMaterial)

        dying.die = false
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(dying, access, keystore, MemorySealMarker()).unlock(PIN))
        assertTrue(inner.isWrapSealed())
    }

    @Test
    fun verifyNeverReseals() {
        val store = MemoryPinMaterialStore()
        PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).enable(PIN)
        val unsealed = store.pinKeyMaterial
        assertEquals(UnlockResult.Success, PinVault(store, access, SwitchableSealer(), MemorySealMarker()).verify(PIN))
        assertEquals(unsealed, store.pinKeyMaterial)
    }

    // Invalidated key, downgrade

    @Test
    fun invalidatedKeystoreKeyFailsClosedWithoutFallback() {
        val store = MemoryPinMaterialStore()
        val keystore = SwitchableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapSealed())
        val sealed = store.pinKeyMaterial

        keystore.invalidate()
        clearAccess()
        assertTrue(PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN) is UnlockResult.Unavailable)
        assertTrue(access.dataKey == null)
        assertEquals(sealed, store.pinKeyMaterial)

        clearAccess()
        assertTrue(PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).unlock(PIN) is UnlockResult.Unavailable)
        assertEquals(sealed, store.pinKeyMaterial)
        assertFalse(store.isWrapUnsealed())
    }

    @Test
    fun pinChangeRefusesToReplaceASealedWrapWithAnUnsealedOne() {
        val store = MemoryPinMaterialStore()
        val keystore = SwitchableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        val sealed = store.pinKeyMaterial

        keystore.failing = true
        try {
            PinVault(store, access, keystore, MemorySealMarker()).enable("97531")
            fail("a sealed wrap was downgraded")
        } catch (e: SealUnavailableException) {
            // expected
        }
        assertEquals(sealed, store.pinKeyMaterial)
        assertTrue(store.isWrapSealed())

        keystore.failing = false
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
        PinVault(store, access, keystore, MemorySealMarker()).enable("97531")
        assertTrue(store.isWrapSealed())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock("97531"))
    }

    @Test
    fun pinChangeOnAnUnsealedWrapSealsWhenTheKeystoreWorks() {
        val store = MemoryPinMaterialStore()
        PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapUnsealed())
        val keystore = SwitchableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable("97531")
        assertTrue(store.isWrapSealed())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock("97531"))
    }

    // Repeat unlocks of a sealed wrap, enable over an unsealed wrap, seal check

    /** A second seal over a sealed wrap would make every later unlock a wrong PIN. */
    @Test
    fun sealedWrapUnlocksRepeatedlyWithoutBeingRewritten() {
        val store = MemoryPinMaterialStore()
        val keystore = SwitchableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapSealed())
        val sealed = store.pinKeyMaterial
        repeat(3) {
            clearAccess()
            assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
            assertTrue(access.dataKey != null)
            assertEquals(sealed, store.pinKeyMaterial)
        }
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).verify(PIN))
    }

    @Test
    fun enableWhileLockedOverAnUnsealedWrapSealsIt() {
        val store = MemoryPinMaterialStore()
        PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapUnsealed())
        val salt = JSONObject(store.pinKeyMaterial!!).getString("salt")

        clearAccess()
        val keystore = SwitchableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapSealed())
        assertEquals(salt, JSONObject(store.pinKeyMaterial!!).getString("salt"))
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
    }

    @Test
    fun aSealThatDoesNotRoundTripAtEnableIsStoredAsUnsealed() {
        val store = MemoryPinMaterialStore()
        val garbling = object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = plain.reversedArray() + byteArrayOf(1)
            override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
        }
        PinVault(store, access, garbling, MemorySealMarker()).enable(PIN)
        assertFalse(sealedField(store))
        assertTrue(store.isWrapUnsealed())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, garbling, MemorySealMarker()).unlock(PIN))
        assertTrue(store.isWrapUnsealed())
    }

    @Test
    fun noPinAndDamagedMaterialAreNotReportedAsUnsealed() {
        val store = MemoryPinMaterialStore()
        assertFalse(store.isWrapUnsealed())
        assertEquals(PIN_ENABLED_SUMMARY, pinEnabledSummary(store, WARNING))
        store.pinKeyMaterial = "{not json"
        assertFalse(store.isWrapUnsealed())
        assertFalse(store.isWrapSealed())
    }

    // Helpers

    private fun sealedField(store: PinMaterialStore): Boolean =
        JSONObject(store.pinKeyMaterial!!).getBoolean("sealed")

    private fun failingOn(seal: Boolean): SwitchableSealer = SwitchableSealer().also {
        it.failing = seal
    }

    /** Keystore stand-in: AES-GCM under a random key that can fail or be replaced. */
    private class SwitchableSealer : AtRestSealer {
        private var key = newKey()
        var failing = false
        var failOpen = false
        var failure: Exception = ProviderException("synthetic keystore failure")
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray {
            if (failing) throw failure
            return AesGcm.encrypt(key, plain)
        }
        override fun open(sealed: ByteArray): ByteArray {
            if (failing || failOpen) throw failure
            return AesGcm.decrypt(key, sealed)
        }
        fun invalidate() {
            key = newKey()
        }
        private fun newKey() = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    companion object {
        private const val PIN = "13579"
        private const val WARNING = "synthetic unsealed warning"
    }
}
