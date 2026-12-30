package com.samourai.sentinel.core.access

import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.PayloadReadException
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.wallet.crypto.AesGcm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom

/**
 * #790 tripwire: clearing the PIN data from the preferences (corruption,
 * or a write to app data) used to turn the PIN off: `isPinConfigured`
 * went false, `verify` answered NotConfigured for any PIN, the lock
 * screen and the Export and Erase gates were skipped, and the next write
 * stored plaintext over the encrypted files.
 *
 * With encrypted payloads on disk, the missing PIN data is now its own
 * result: unlock and verify refuse with a message that names the layer,
 * no data key is installed, and this process refuses plaintext writes.
 */
class PinDataTripwireTest {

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

    @Test
    fun clearedPinDataWithEncryptedPayloadsIsNotNoPin() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        PinVault(store, access, GcmSealer(), MemorySealMarker()).enable(PIN)
        records[0].writeToFile(PLAIN)
        val encrypted = records[0].file.readText()
        assertTrue(PayloadCipher.isModern(encrypted))

        clearAccess()
        store.pinKeyMaterial = ""
        assertFalse(store.isPinConfigured())
        assertTrue(store.hasEncryptedPayloads())

        for (guess in listOf(PIN, "99999")) {
            assertMissing(PinVault(store, access, GcmSealer(), MemorySealMarker()).verify(guess))
            assertMissing(PinVault(store, access, GcmSealer(), MemorySealMarker()).unlock(guess, records))
            assertTrue(access.dataKey == null)
        }

        // This process now refuses to write plaintext over the encrypted file.
        assertTrue(access.isPinProtected)
        try {
            records[0].writeToFile("""{"collections":[]}""")
            fail("plaintext was written over an encrypted payload")
        } catch (e: PayloadReadException) {
            // expected
        }
        assertEquals(encrypted, records[0].file.readText())
    }

    @Test
    fun unlockAlsoChecksTheRecordsItWasGiven() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore()
        PinVault(store, access, GcmSealer(), MemorySealMarker()).enable(PIN)
        records[1].writeToFile(PLAIN)
        clearAccess()
        store.pinKeyMaterial = ""
        // The store itself sees no files; the records passed to unlock do.
        assertFalse(store.hasEncryptedPayloads())
        assertMissing(PinVault(store, access, GcmSealer(), MemorySealMarker()).unlock("12345", records))
        assertEquals(UnlockResult.NotConfigured, PinVault(store, access, GcmSealer(), MemorySealMarker()).unlock("12345"))
    }

    @Test
    fun previousFormatPayloadsAlsoTripIt() {
        val records = appWalletPayloads(tempDir())
        records[2].file.parentFile!!.mkdirs()
        records[2].file.writeText("U2FsdGVkX1+syntheticPreviousFormatBytes==")
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        assertTrue(store.hasEncryptedPayloads())
        assertMissing(PinVault(store, access, GcmSealer(), MemorySealMarker()).verify(PIN))
    }

    @Test
    fun plaintextOrNoPayloadsStayNoPin() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        assertEquals(UnlockResult.NotConfigured, PinVault(store, access, GcmSealer(), MemorySealMarker()).verify(PIN))
        records[0].writeToFile(PLAIN)
        records[3].file.writeText("")
        assertFalse(PayloadCipher.isModern(records[0].file.readText()))
        assertFalse(store.hasEncryptedPayloads())
        assertEquals(UnlockResult.NotConfigured, PinVault(store, access, GcmSealer(), MemorySealMarker()).verify(PIN))
        assertEquals(UnlockResult.NotConfigured, PinVault(store, access, GcmSealer(), MemorySealMarker()).unlock(PIN, records))
        assertFalse(access.isPinProtected)
    }

    @Test
    fun removingThePinLeavesNothingThatTripsIt() {
        val records = appWalletPayloads(tempDir())
        val store = MemoryPinMaterialStore().also { it.payloads = records }
        val keystore = GcmSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        records[0].writeToFile(PLAIN)
        assertTrue(PinVault(store, access, keystore, MemorySealMarker()).disable(PIN, records))
        assertFalse(store.isPinConfigured())
        assertFalse(store.hasEncryptedPayloads())
        assertEquals(UnlockResult.NotConfigured, PinVault(store, access, keystore, MemorySealMarker()).verify(PIN))
    }

    private fun assertMissing(result: UnlockResult) {
        assertTrue("expected Unavailable, got $result", result is UnlockResult.Unavailable)
        result as UnlockResult.Unavailable
        assertEquals(UnavailableReason.PIN_DATA_MISSING, result.reason)
        assertEquals(PinVault.PIN_DATA_MISSING, result.message)
        assertTrue(result.message.contains("app settings"))
        assertTrue(result.message.contains("Restore from a backup"))
    }

    private fun tempDir(): File = Files.createTempDirectory("tripwire").toFile().also { dirs.add(it) }

    private class GcmSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray = AesGcm.decrypt(key, sealed)
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    companion object {
        private const val PIN = "55555"
        private const val PLAIN = """{"collections":[{"id":"synthetic-wallet"}]}"""
    }
}
