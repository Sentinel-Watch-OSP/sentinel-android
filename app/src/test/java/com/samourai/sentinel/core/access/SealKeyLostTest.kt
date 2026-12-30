package com.samourai.sentinel.core.access

import com.samourai.wallet.crypto.AesGcm
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * #790: a keystore key that is gone must not be replaced by a fresh key
 * on open, which can never open the stored value and leaves "Try again"
 * forever. Opening reports [SealKeyLostException], and unlock returns a
 * distinct result that points to a backup restore. Transient keystore
 * failures still say "Try again".
 *
 * [AndroidKeystoreSealer.openSealed] is the open path of the real sealer,
 * run here with a software AES key because the JVM has no AndroidKeyStore.
 */
class SealKeyLostTest {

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
    fun openWithNoKeyIsKeyLostAndCreatesNothing() {
        val key = softKey()
        val sealed = sealWith(key, PLAIN)
        try {
            AndroidKeystoreSealer.openSealed(null, sealed)
            fail("opened without a key")
        } catch (e: SealKeyLostException) {
            // expected
        }
    }

    @Test
    fun aTagThatDoesNotVerifyIsDamagedNotLostKey() {
        // A different key and a flipped bit look the same to the cipher:
        // the key is there, the value does not verify. Neither is reported
        // as a lost key, which would point straight at a backup restore.
        val key = softKey()
        val sealed = sealWith(key, PLAIN)
        val flipped = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        for ((openKey, blob) in listOf(softKey() to sealed, key to flipped)) {
            try {
                AndroidKeystoreSealer.openSealed(openKey, blob)
                fail("opened a value that does not verify")
            } catch (e: SealDamagedException) {
                // expected
            }
        }
    }

    @Test
    fun unlockAndVerifyReportADamagedSealWithNeutralWordingAndChangeNothing() {
        val store = MemoryPinMaterialStore()
        val keystore = LosableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        val stored = store.pinKeyMaterial
        keystore.damaged = true
        clearAccess()
        val result = PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN)
        result as UnlockResult.Unavailable
        assertEquals(UnavailableReason.SEAL_DAMAGED, result.reason)
        assertEquals(PinVault.SEAL_DAMAGED, result.message)
        assertTrue(result.message.contains("keystore"))
        assertTrue(result.message.contains("may be damaged"))
        assertTrue(result.message.contains("restart"))
        // No blame on the keystore alone, and no "lost".
        assertFalse(result.message.contains("lost"))
        assertFalse(result.message.contains("\u2014"))
        assertTrue(access.dataKey == null)
        assertEquals(stored, store.pinKeyMaterial)
        val checked = PinVault(store, access, keystore, MemorySealMarker()).verify(PIN)
        assertEquals(UnavailableReason.SEAL_DAMAGED, (checked as UnlockResult.Unavailable).reason)
        assertEquals(stored, store.pinKeyMaterial)
    }

    @Test
    fun openWithTheRightKeyStillWorksAndAShortBlobIsNotKeyLoss() {
        val key = softKey()
        assertArrayEquals(PLAIN, AndroidKeystoreSealer.openSealed(key, sealWith(key, PLAIN)))
        try {
            AndroidKeystoreSealer.openSealed(key, ByteArray(8))
            fail("a short blob opened")
        } catch (e: IllegalArgumentException) {
            // expected: damaged input, not a lost key
        }
    }

    @Test
    fun unlockAndVerifyReportALostKeyDistinctlyAndChangeNothing() {
        val store = MemoryPinMaterialStore()
        val keystore = LosableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        assertTrue(store.isWrapSealed())
        val stored = store.pinKeyMaterial

        keystore.lost = true
        clearAccess()
        val result = PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN)
        assertTrue(result is UnlockResult.Unavailable)
        result as UnlockResult.Unavailable
        assertEquals(UnavailableReason.SEAL_KEY_LOST, result.reason)
        assertEquals(PinVault.SEAL_KEY_LOST, result.message)
        assertTrue(result.message.contains("keystore"))
        assertTrue(result.message.contains("Restore from a backup"))
        assertTrue(access.dataKey == null)
        assertEquals(stored, store.pinKeyMaterial)

        val checked = PinVault(store, access, keystore, MemorySealMarker()).verify(PIN)
        assertEquals(UnavailableReason.SEAL_KEY_LOST, (checked as UnlockResult.Unavailable).reason)
        assertEquals(stored, store.pinKeyMaterial)
    }

    @Test
    fun aTransientKeystoreFailureStillSaysTryAgain() {
        val store = MemoryPinMaterialStore()
        val keystore = LosableSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        keystore.transient = true
        clearAccess()
        val result = PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN)
        assertEquals(UnavailableReason.TRY_AGAIN, (result as UnlockResult.Unavailable).reason)
        keystore.transient = false
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, MemorySealMarker()).unlock(PIN))
    }

    /** Keystore stand-in whose key can be lost (open reports it) or fail for a moment. */
    private class LosableSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        var lost = false
        var transient = false
        var damaged = false
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray {
            if (transient) throw ProviderException("synthetic transient failure")
            if (lost) throw SealKeyLostException()
            if (damaged) throw SealDamagedException()
            return AesGcm.decrypt(key, sealed)
        }
    }

    private fun softKey(): SecretKey =
        SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")

    private fun sealWith(key: SecretKey, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    companion object {
        private const val PIN = "31415"
        private val PLAIN = byteArrayOf(4, 8, 15, 16, 23, 42)
    }
}
