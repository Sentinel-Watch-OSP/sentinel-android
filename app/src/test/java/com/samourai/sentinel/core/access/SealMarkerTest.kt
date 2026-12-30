package com.samourai.sentinel.core.access

import com.samourai.sentinel.util.Hash
import com.samourai.wallet.crypto.AesGcm
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * #790: the `"sealed"` field is plain data next to the wrap. Once a wrap
 * has been sealed, a keystore marker records it, and a copy of an earlier
 * unsealed wrap written back with `"sealed": false` is refused instead of
 * opening (and is not resealed). Legitimate unsealed wraps (a first PIN or
 * a migration without a keystore, after PIN removal) still open.
 */
class SealMarkerTest {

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
    fun aCapturedUnsealedWrapWrittenBackIsRefusedAfterTheReseal() {
        val store = MemoryPinMaterialStore()
        val marker = MemorySealMarker()
        PinVault(store, access, UnavailableAtRestSealer("KeyStoreException"), marker).enable(PIN)
        assertTrue(store.isWrapUnsealed())
        assertFalse(marker.isSet())
        val captured = store.pinKeyMaterial!!
        val dek = access.dataKey!!.copyOf()

        clearAccess()
        val keystore = GcmSealer()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, marker).unlock(PIN))
        assertTrue(store.isWrapSealed())
        assertTrue(marker.isSet())
        assertArrayEquals(dek, access.dataKey)

        // Written back: refused, no data key, and not resealed or rewritten.
        store.pinKeyMaterial = captured
        clearAccess()
        val result = PinVault(store, access, keystore, marker).unlock(PIN)
        assertTrue(result is UnlockResult.Unavailable)
        result as UnlockResult.Unavailable
        assertEquals(UnavailableReason.SEAL_REMOVED, result.reason)
        assertEquals(PinVault.SEAL_REMOVED, result.message)
        assertTrue(access.dataKey == null)
        assertEquals(captured, store.pinKeyMaterial)

        val checked = PinVault(store, access, keystore, marker).verify(PIN)
        assertEquals(UnavailableReason.SEAL_REMOVED, (checked as UnlockResult.Unavailable).reason)
        assertEquals(captured, store.pinKeyMaterial)
    }

    @Test
    fun theFirstSealedWrapSetsTheMarker() {
        val store = MemoryPinMaterialStore()
        val marker = MemorySealMarker()
        PinVault(store, access, GcmSealer(), marker).enable(PIN)
        assertTrue(store.isWrapSealed())
        assertTrue(marker.isSet())
    }

    @Test
    fun unlockingASealedWrapRepairsAMissingMarker() {
        val store = MemoryPinMaterialStore()
        val keystore = GcmSealer()
        PinVault(store, access, keystore, MemorySealMarker()).enable(PIN)
        // Process death between storing the sealed wrap and setting the marker.
        val marker = MemorySealMarker()
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, marker).unlock(PIN))
        assertTrue(marker.isSet())
    }

    @Test
    fun removingThePinClearsTheMarkerSoALaterUnsealedPinStillOpens() {
        val store = MemoryPinMaterialStore()
        val marker = MemorySealMarker()
        val keystore = GcmSealer()
        PinVault(store, access, keystore, marker).enable(PIN)
        assertTrue(marker.isSet())
        assertTrue(PinVault(store, access, keystore, marker).disable(PIN, emptyList()))
        assertFalse(marker.isSet())

        clearAccess()
        val absent = UnavailableAtRestSealer("KeyStoreException")
        PinVault(store, access, absent, marker).enable(OTHER_PIN)
        assertTrue(store.isWrapUnsealed())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, marker).unlock(OTHER_PIN))
    }

    @Test
    fun aFirstPinClearsAMarkerLeftFromAnEarlierPin() {
        val store = MemoryPinMaterialStore()
        val marker = MemorySealMarker().also { it.set() }
        val absent = UnavailableAtRestSealer("KeyStoreException")
        PinVault(store, access, absent, marker).enable(PIN)
        assertFalse(marker.isSet())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, marker).unlock(PIN))
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, marker).unlock(PIN))
    }

    @Test
    fun legacyMigrationWithoutAKeystoreClearsAStaleMarkerAndKeepsUnlocking() {
        val store = MemoryPinMaterialStore()
        store.pinHash = legacyHash(PIN)
        store.pinEnabled = true
        val marker = MemorySealMarker().also { it.set() }
        val absent = UnavailableAtRestSealer("KeyStoreException")
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, marker).unlock(PIN))
        assertTrue(store.isWrapUnsealed())
        assertFalse(marker.isSet())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, absent, marker).unlock(PIN))
    }

    @Test
    fun aPinChangeOnASealedWrapKeepsTheMarker() {
        val store = MemoryPinMaterialStore()
        val marker = MemorySealMarker()
        val keystore = GcmSealer()
        PinVault(store, access, keystore, marker).enable(PIN)
        PinVault(store, access, keystore, marker).enable(OTHER_PIN)
        assertTrue(store.isWrapSealed())
        assertTrue(marker.isSet())
        clearAccess()
        assertEquals(UnlockResult.Success, PinVault(store, access, keystore, marker).unlock(OTHER_PIN))
        assertEquals("sealed", true, JSONObject(store.pinKeyMaterial!!).getBoolean("sealed"))
    }

    private fun legacyHash(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return Hash(digest.digest(pin.toByteArray(StandardCharsets.UTF_8))).toString()
    }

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
        private const val PIN = "24680"
        private const val OTHER_PIN = "97531"
    }
}
