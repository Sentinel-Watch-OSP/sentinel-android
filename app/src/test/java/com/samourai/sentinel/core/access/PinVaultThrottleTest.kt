package com.samourai.sentinel.core.access

import com.samourai.sentinel.ui.utils.PREFS_OMITTED_FROM_BACKUP
import com.samourai.wallet.crypto.AesGcm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom

/**
 * #791: the vault's side of the wrong-PIN throttle. Synthetic values only.
 */
class PinVaultThrottleTest {

    private val access = AccessFactory.getInstance(null)
    private var now = 1_000_000L
    private val attemptStore = MemoryPinAttemptStore()
    private val throttle = PinAttemptThrottle(attemptStore, now = { now })

    @Before
    fun reset() {
        AccessFactory.setClockForTest { 0L }
        clearAccess()
        PinVault.beforePinDeriveForTest = null
    }

    @After
    fun cleanup() {
        PinVault.beforePinDeriveForTest = null
        clearAccess()
        AccessFactory.setClockForTest(null)
    }

    private fun vault(
        store: PinMaterialStore,
        sealer: AtRestSealer = NoAtRestSealer,
    ): PinVault = PinVault(store, access, sealer, MemorySealMarker(), throttle)

    private fun enabledStore(sealer: AtRestSealer = NoAtRestSealer): MemoryPinMaterialStore {
        val store = MemoryPinMaterialStore()
        vault(store, sealer).enable(PIN)
        clearAccess()
        return store
    }

    @Test
    fun `wrong pins count and the next attempt after the fourth is throttled`() {
        val store = enabledStore()
        repeat(4) { assertEquals(UnlockResult.WrongPin, vault(store).unlock(WRONG)) }

        val locked = vault(store).unlock(WRONG)
        assertTrue(locked is UnlockResult.Unavailable)
        locked as UnlockResult.Unavailable
        assertEquals(UnavailableReason.THROTTLED, locked.reason)
        assertEquals("Too many wrong attempts. Try again in 5 s.", locked.message)
    }

    @Test
    fun `a locked attempt does not open the wrap or derive a key`() {
        val sealer = CountingSealer()
        val store = enabledStore(sealer)
        repeat(4) { vault(store, sealer).unlock(WRONG) }
        sealer.opens = 0

        val locked = vault(store, sealer).unlock(PIN)
        assertTrue(locked is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.THROTTLED, (locked as UnlockResult.Unavailable).reason)
        assertEquals(0, sealer.opens)

        val gate = vault(store, sealer).verify(PIN)
        assertTrue(gate is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.THROTTLED, (gate as UnlockResult.Unavailable).reason)
        assertEquals(0, sealer.opens)
    }

    @Test
    fun `the correct pin is refused during the wait and works after it`() {
        val store = enabledStore()
        repeat(4) { vault(store).unlock(WRONG) }

        val during = vault(store).unlock(PIN)
        assertTrue(during is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.THROTTLED, (during as UnlockResult.Unavailable).reason)

        now += 5_000L
        assertEquals(UnlockResult.Success, vault(store).unlock(PIN))
        assertEquals("0:0:0", attemptStore.pinAttemptState)
    }

    @Test
    fun `a new vault on the same store keeps the lockout`() {
        val store = enabledStore()
        repeat(4) { vault(store).unlock(WRONG) }
        val reopenedThrottle = PinAttemptThrottle(attemptStore, now = { now })
        val reopened = PinVault(store, access, NoAtRestSealer, MemorySealMarker(), reopenedThrottle)
        val locked = reopened.unlock(PIN)
        assertTrue(locked is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.THROTTLED, (locked as UnlockResult.Unavailable).reason)
    }

    @Test
    fun `the settings gate shares the counter with unlock`() {
        val store = enabledStore()
        repeat(4) { assertEquals(UnlockResult.WrongPin, vault(store).verify(WRONG)) }
        val locked = vault(store).unlock(PIN)
        assertTrue(locked is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.THROTTLED, (locked as UnlockResult.Unavailable).reason)
    }

    @Test
    fun `a successful verify resets the count`() {
        val store = enabledStore()
        repeat(2) { vault(store).verify(WRONG) }
        assertEquals(UnlockResult.Success, vault(store).verify(PIN))
        assertEquals("0:0:0", attemptStore.pinAttemptState)
    }

    @Test
    fun `an unavailable attempt neither counts nor resets`() {
        val sealer = CountingSealer()
        val store = enabledStore(sealer)
        val good = vault(store, sealer)
        repeat(2) { good.unlock(WRONG) }
        assertEquals("2:0:0", attemptStore.pinAttemptState)

        val broken = PinVault(
            store, access, ThrowingSealer(openError = AssertionError("synthetic")),
            MemorySealMarker(), throttle,
        )
        val result = broken.unlock(PIN)
        assertTrue(result is UnlockResult.Unavailable)
        assertEquals(UnavailableReason.TRY_AGAIN, (result as UnlockResult.Unavailable).reason)
        assertEquals("2:0:0", attemptStore.pinAttemptState)

        // The third wrong attempt is still free, so the failed open did not count.
        assertEquals(UnlockResult.WrongPin, good.unlock(WRONG))
        assertEquals(0L, throttle.remainingLockoutMs())
    }

    @Test
    fun `enable resets the count`() {
        val store = enabledStore()
        repeat(2) { vault(store).unlock(WRONG) }
        assertEquals("2:0:0", attemptStore.pinAttemptState)

        vault(store).enable(PIN)

        assertEquals("0:0:0", attemptStore.pinAttemptState)
    }

    @Test
    fun `disable resets the count`() {
        val store = enabledStore()
        repeat(2) { vault(store).unlock(WRONG) }
        assertTrue(vault(store).disable(PIN, emptyList()))
        assertEquals("0:0:0", attemptStore.pinAttemptState)
    }

    @Test
    fun `the attempt state is omitted from backups`() {
        assertTrue("pinAttemptState" in PREFS_OMITTED_FROM_BACKUP)
    }

    private class CountingSealer : AtRestSealer {
        private val key = ByteArray(AesGcm.KEY_LEN).also { SecureRandom().nextBytes(it) }
        var opens = 0
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = AesGcm.encrypt(key, plain)
        override fun open(sealed: ByteArray): ByteArray {
            opens += 1
            return AesGcm.decrypt(key, sealed)
        }
    }

    private class ThrowingSealer(private val openError: Throwable) : AtRestSealer {
        override val seals: Boolean = true
        override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
        override fun open(sealed: ByteArray): ByteArray = throw openError
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private companion object {
        const val PIN = "24680"
        const val WRONG = "00000"
    }
}
