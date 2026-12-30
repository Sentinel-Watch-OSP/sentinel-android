package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AesGcm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * #790 follow-up findings on the seal work, with synthetic values only:
 *
 * - a planted legacy verifier must not run the legacy migration over
 *   current-format payloads whose PIN data is gone (it would mint a new
 *   data key and destroy the real wrap);
 * - a marker that cannot be read is not "not set";
 * - a linkage or assertion error from the keystore after a good probe is
 *   mapped like the probe maps it, and process-level errors are not.
 */
class PinRefusalHardeningTest {

    private val access = AccessFactory.getInstance(null)
    private val dirs = ArrayList<File>()

    @Before
    fun reset() {
        AccessFactory.setClockForTest { 0L }
        clearAccess()
    }

    @After
    fun cleanup() {
        clearAccess()
        AccessFactory.setClockForTest(null)
        dirs.forEach { it.deleteRecursively() }
    }

    // L1: legacy verifier over lost PIN data

    /** Regression for the legacy-migration PoC: blank wrap, planted legacy hash, current payloads. */
    @Test
    fun aPlantedLegacyVerifierOverCurrentPayloadsIsRefusedAndChangesNothing() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        val marker = MemorySealMarker()
        PinVault(store, access, GcmSealer(), marker).enable(PIN)
        records[0].writeToFile(PLAIN)
        assertTrue(PayloadCipher.isModern(records[0].file.readText()))
        assertTrue(marker.isSet())

        // The PIN data is blanked and a legacy verifier for a known PIN is planted.
        clearAccess()
        store.pinKeyMaterial = ""
        store.pinHash = legacyHash(OTHER_PIN)
        val fileBefore = records[0].file.readText()

        for (guess in listOf(OTHER_PIN, "00000")) {
            val vault = PinVault(store, access, GcmSealer(), marker)
            assertMissing(vault.unlock(guess, records))
            assertMissing(vault.unlock(guess))
            assertMissing(vault.verify(guess))
        }
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
        assertEquals(legacyHash(OTHER_PIN), store.pinHash)
        assertTrue("the marker must be left alone", marker.isSet())
        assertNull(access.dataKey)
        assertEquals(fileBefore, records[0].file.readText())
    }

    @Test
    fun aPlantedLegacyVerifierAlsoCannotStartAFirstPinOverCurrentPayloads() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        PinVault(store, access, GcmSealer(), MemorySealMarker()).enable(PIN)
        records[0].writeToFile(PLAIN)
        clearAccess()
        store.pinKeyMaterial = ""
        store.pinHash = legacyHash(OTHER_PIN)

        assertThrows(Exception::class.java) {
            PinVault(store, access, GcmSealer(), MemorySealMarker()).enable(OTHER_PIN)
        }
        assertTrue(store.pinKeyMaterial.isNullOrBlank())
        assertNull(access.dataKey)
    }

    /** The legitimate upgrade: previous-format payloads and a legacy verifier still migrate. */
    @Test
    fun aRealLegacyInstallWithPreviousFormatPayloadsStillMigrates() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        store.pinHash = legacyHash(PIN)
        store.pinEnabled = true
        records[0].file.parentFile!!.mkdirs()
        records[0].file.writeText("U2FsdGVkX1synthetic-previous-format")
        assertTrue(store.hasEncryptedPayloads())
        assertFalse(store.hasModernPayloads())

        // The legacy payload cannot be decrypted here, so the rewrite is
        // incomplete, but the unlock itself (the migration) goes through.
        val result = PinVault(store, access, GcmSealer(), MemorySealMarker()).unlock(PIN, records)
        assertEquals(UnlockResult.Success, result)
        assertFalse(store.pinKeyMaterial.isNullOrBlank())
        assertTrue("verifier drops once the wrap is stored, even if a file stays behind", store.pinHash.isNullOrBlank())
        assertTrue(access.dataKey != null)
    }

    // L3: an unreadable marker is not "not set"

    @Test
    fun anUnreadableMarkerRefusesAnUnsealedWrapWhileTheKeystoreWorks() {
        val store = MemoryPinMaterialStore()
        val absent = UnavailableAtRestSealer("KeyStoreException")
        PinVault(store, access, absent, MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapUnsealed())
        val stored = store.pinKeyMaterial
        clearAccess()

        val result = PinVault(store, access, GcmSealer(), UnreadableMarker()).unlock(PIN)
        result as UnlockResult.Unavailable
        assertEquals(UnavailableReason.TRY_AGAIN, result.reason)
        assertNull(access.dataKey)
        // Not opened, and not resealed.
        assertEquals(stored, store.pinKeyMaterial)
        val checked = PinVault(store, access, GcmSealer(), UnreadableMarker()).verify(PIN)
        assertEquals(UnavailableReason.TRY_AGAIN, (checked as UnlockResult.Unavailable).reason)
        assertEquals(stored, store.pinKeyMaterial)
    }

    @Test
    fun anUnreadableMarkerStillOpensAnUnsealedWrapWhenTheKeystoreIsDownAltogether() {
        val store = MemoryPinMaterialStore()
        val absent = UnavailableAtRestSealer("KeyStoreException")
        PinVault(store, access, absent, UnreadableMarker()).enable(PIN)
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, UnreadableMarker()).unlock(PIN))
        assertTrue(store.isWrapUnsealed())
    }

    // L4: errors from the keystore after a good probe

    @Test
    fun aLinkageOrAssertionErrorWhileSealingStoresTheWrapUnsealedWithoutACrash() {
        for (error in mappedErrors()) {
            clearAccess()
            val store = MemoryPinMaterialStore()
            PinVault(store, access, ThrowingSealer(sealError = error), MemorySealMarker()).enable(PIN)
            assertTrue(store.isWrapUnsealed())
        }
    }

    @Test
    fun aLinkageOrAssertionErrorWhileOpeningIsUnavailableNotACrash() {
        val store = MemoryPinMaterialStore()
        val good = ThrowingSealer()
        PinVault(store, access, good, MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapSealed())
        val stored = store.pinKeyMaterial
        for (error in mappedErrors()) {
            clearAccess()
            val sealer = ThrowingSealer(openError = error)
            val result = PinVault(store, access, sealer, MemorySealMarker()).unlock(PIN)
            assertEquals(UnavailableReason.TRY_AGAIN, (result as UnlockResult.Unavailable).reason)
            val checked = PinVault(store, access, sealer, MemorySealMarker()).verify(PIN)
            assertEquals(UnavailableReason.TRY_AGAIN, (checked as UnlockResult.Unavailable).reason)
            assertNull(access.dataKey)
            assertEquals(stored, store.pinKeyMaterial)
        }
    }

    @Test
    fun aLinkageOrAssertionErrorWhileResealingLeavesTheWrapUnsealedAndUnlocks() {
        for (error in mappedErrors()) {
            clearAccess()
            val store = MemoryPinMaterialStore()
            val absent = UnavailableAtRestSealer("KeyStoreException")
            PinVault(store, access, absent, MemorySealMarker()).enable(PIN)
            clearAccess()
            val sealer = ThrowingSealer(sealError = error)
            assertEquals(UnlockResult.Success, PinVault(store, access, sealer, MemorySealMarker()).unlock(PIN))
            assertTrue(store.isWrapUnsealed())
        }
    }

    @Test
    fun processLevelErrorsAndCancellationAreNeverMappedAtSealOrOpenTime() {
        val unmapped = listOf<Throwable>(
            OutOfMemoryError("synthetic"),
            InternalError("synthetic"),
            StackOverflowError(),
            kotlin.coroutines.cancellation.CancellationException("synthetic"),
        )
        for (error in unmapped) {
            clearAccess()
            val sealing = MemoryPinMaterialStore()
            assertThrows(error.javaClass) {
                PinVault(sealing, access, ThrowingSealer(sealError = error), MemorySealMarker()).enable(PIN)
            }
            val store = MemoryPinMaterialStore()
            PinVault(store, access, ThrowingSealer(), MemorySealMarker()).enable(PIN)
            clearAccess()
            assertThrows(error.javaClass) {
                PinVault(store, access, ThrowingSealer(openError = error), MemorySealMarker()).unlock(PIN)
            }
        }
    }

    private fun mappedErrors(): List<Throwable> = listOf(
        UnsatisfiedLinkError("synthetic vendor keystore"),
        NoClassDefFoundError("synthetic/vendor/Keystore"),
        AssertionError("synthetic vendor assert"),
    )

    /** Seals and opens like a keystore, except for the error it is told to throw. */
    private class ThrowingSealer(
        private val sealError: Throwable? = null,
        private val openError: Throwable? = null,
    ) : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray {
            sealError?.let { throw it }
            return AesGcm.encrypt(key, plain)
        }
        override fun open(sealed: ByteArray): ByteArray {
            openError?.let { throw it }
            return AesGcm.decrypt(key, sealed)
        }
    }

    private class GcmSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray = AesGcm.decrypt(key, sealed)
    }

    private class UnreadableMarker : SealMarker {
        override fun isSet(): Boolean = throw SealUnavailableException()
        override fun set() = Unit
        override fun clear() = Unit
    }

    private fun assertMissing(result: UnlockResult) {
        assertTrue("expected Unavailable, got $result", result is UnlockResult.Unavailable)
        result as UnlockResult.Unavailable
        assertEquals(UnavailableReason.PIN_DATA_MISSING, result.reason)
        assertEquals(PinVault.PIN_DATA_MISSING, result.message)
    }

    private fun legacyHash(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return Hash(digest.digest(pin.toByteArray(StandardCharsets.UTF_8))).toString()
    }

    private fun tempDir(): File = Files.createTempDirectory("refusal").toFile().also { dirs.add(it) }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private companion object {
        const val PIN = "27182"
        const val OTHER_PIN = "11111"
        const val PLAIN = "{\"synthetic\":true}"
    }
}
