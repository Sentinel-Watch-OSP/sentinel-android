package com.samourai.sentinel.core.access

import android.app.Application
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #791 review follow-up: the wrong-PIN wait runs on the monotonic clock and
 * the boot count, so wall-clock changes and reboots cannot bypass or stretch it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PinAttemptThrottleMonotonicTest {

    private var elapsed = 1_000_000L
    private var boot = 7
    private var wall = 1_766_600_000_000L
    private val store = MemoryPinAttemptStore()

    private fun throttle() = PinAttemptThrottle(store, { elapsed }, { boot }, { wall })

    @Before
    fun setUp() {
        PinAttemptThrottle.setBootCountForTest { boot }
    }

    @After
    fun tearDown() {
        PinAttemptThrottle.setBootCountForTest(null)
    }

    private fun lockFor(attempts: Int, throttle: PinAttemptThrottle) {
        repeat(attempts) { throttle.recordFailure() }
    }

    @Test
    fun stateIsStoredAsAttemptsBootCountAndElapsedDeadline() {
        val t = throttle()
        lockFor(4, t)
        assertEquals("4:7:" + (elapsed + 5_000L), store.pinAttemptState)
    }

    @Test
    fun backwardWallClockJumpHasNoEffectAndTheWaitStillExpires() {
        val t = throttle()
        lockFor(4, t)
        assertEquals(5_000L, t.remainingLockoutMs())

        // Wall clock moves back one hour; monotonic time does not move.
        wall -= 3_600_000L
        assertEquals(5_000L, t.remainingLockoutMs())

        elapsed += 2_000L
        assertEquals(3_000L, t.remainingLockoutMs())
        elapsed += 3_000L
        assertEquals(0L, t.remainingLockoutMs())
        assertFalse(t.isLocked())
    }

    @Test
    fun backwardWallClockJumpOnTheLongestWaitExpiresAfterFiveMinutes() {
        val t = throttle()
        lockFor(10, t)
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.remainingLockoutMs())
        wall -= 3_600_000L
        elapsed += PinAttemptThrottle.MAX_DELAY_MS
        assertEquals(0L, t.remainingLockoutMs())
        elapsed += 1_800_000L
        assertFalse(t.isLocked())
    }

    @Test
    fun forwardWallClockJumpDoesNotBypassTheWait() {
        val t = throttle()
        lockFor(10, t)
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.remainingLockoutMs())

        // Attacker moves Date and time forward by an hour.
        wall += 3_600_000L
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.remainingLockoutMs())
        assertTrue(t.isLocked())

        elapsed += 299_000L
        wall += 3_600_000L
        assertEquals(1_000L, t.remainingLockoutMs())
        elapsed += 1_000L
        assertEquals(0L, t.remainingLockoutMs())
    }

    @Test
    fun productionClockIsTheMonotonicClockAndStoresTheDeviceBootCount() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.pinAttemptState = ""
        PinAttemptThrottle.setBootCountForTest(null)
        val t = PinAttemptThrottle(PrefsPinAttemptStore(prefs))
        try {
            lockFor(10, t)
            val parts = prefs.pinAttemptState!!.split(":")
            assertEquals(3, parts.size)
            assertEquals("10", parts[0])
            assertEquals(PinAttemptThrottle.deviceBootCount().toString(), parts[1])
            val until = parts[2].toLong()
            // The deadline is on the since-boot clock, not the epoch wall clock.
            assertTrue(until <= SystemClock.elapsedRealtime() + PinAttemptThrottle.MAX_DELAY_MS)
            assertTrue(until < 1_000_000_000_000L)

            val before = t.remainingLockoutMs()
            assertTrue(before > 290_000L)
            ShadowSystemClock.advanceBy(Duration.ofMillis(1_000L))
            val after = t.remainingLockoutMs()
            assertTrue(after in 289_000L..299_000L)
        } finally {
            prefs.pinAttemptState = ""
        }
    }

    @Test
    fun bootCountChangeReanchorsTheWaitAndNeverClearsOrShortensIt() {
        val t = throttle()
        lockFor(10, t)
        elapsed += 100_000L
        assertEquals(200_000L, t.remainingLockoutMs())

        // Reboot: boot count goes up and the monotonic clock restarts.
        boot = 8
        elapsed = 20_000L
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.remainingLockoutMs())
        assertEquals("10:8:" + (elapsed + PinAttemptThrottle.MAX_DELAY_MS), store.pinAttemptState)

        elapsed += 299_000L
        assertEquals(1_000L, t.remainingLockoutMs())
        elapsed += 1_000L
        assertEquals(0L, t.remainingLockoutMs())
    }

    @Test
    fun rebootThatLeavesElapsedPastTheOldDeadlineStillKeepsTheWait() {
        val t = throttle()
        lockFor(4, t)
        // Device had only been up a short time; after reboot it has been up longer.
        boot = 9
        elapsed += 3_600_000L
        assertEquals(5_000L, t.remainingLockoutMs())
        assertTrue(t.isLocked())
    }

    @Test
    fun rebootKeepsTheCountSoTheNextWrongPinEscalates() {
        val t = throttle()
        lockFor(4, t)
        boot = 8
        elapsed = 5_000L
        assertEquals(5_000L, t.remainingLockoutMs())
        elapsed += 5_000L
        assertEquals(0L, t.remainingLockoutMs())
        assertEquals(10_000L, t.recordFailure())
    }

    @Test
    fun deadlineFurtherAheadThanTheMaximumIsReanchored() {
        // Damaged or pre-reboot value with the same boot count.
        store.pinAttemptState = "10:7:" + (elapsed + 86_400_000L)
        val t = throttle()
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.remainingLockoutMs())
        elapsed += PinAttemptThrottle.MAX_DELAY_MS
        assertEquals(0L, t.remainingLockoutMs())
    }

    @Test
    fun legacyTwoFieldValueStillInTheFutureIsReanchoredToTheMonotonicClock() {
        store.pinAttemptState = "4:" + (wall + 2_000L)
        val t = throttle()
        assertEquals(5_000L, t.remainingLockoutMs())
        assertEquals("4:7:" + (elapsed + 5_000L), store.pinAttemptState)
        wall += 3_600_000L
        assertEquals(5_000L, t.remainingLockoutMs())
        elapsed += 5_000L
        assertEquals(0L, t.remainingLockoutMs())
    }

    @Test
    fun legacyTwoFieldValueAlreadyExpiredStaysExpired() {
        store.pinAttemptState = "6:" + (wall - 1L)
        val t = throttle()
        assertEquals(0L, t.remainingLockoutMs())
        assertEquals("6:7:0", store.pinAttemptState)
        // The count survives, so the next wrong PIN escalates from six.
        assertEquals(40_000L, t.recordFailure())
    }

    @Test
    fun attemptsSaturateAtIntMaxValue() {
        store.pinAttemptState = Int.MAX_VALUE.toString() + ":7:0"
        val t = throttle()
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.recordFailure())
        assertTrue(store.pinAttemptState.startsWith(Int.MAX_VALUE.toString() + ":7:"))
        elapsed += PinAttemptThrottle.MAX_DELAY_MS
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, t.recordFailure())
        assertTrue(store.pinAttemptState.startsWith(Int.MAX_VALUE.toString() + ":7:"))
    }

    @Test
    fun concurrentFailuresAreNotLost() {
        val prefsStore = MemoryPinAttemptStore()
        val threads = 8
        val perThread = 200
        val start = CountDownLatch(1)
        val failures = AtomicInteger()
        val workers = (1..threads).map {
            Thread {
                val t = PinAttemptThrottle(prefsStore, { elapsed }, { boot }, { wall })
                start.await()
                repeat(perThread) {
                    try {
                        t.recordFailure()
                    } catch (e: Throwable) {
                        failures.incrementAndGet()
                    }
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        assertEquals(0, failures.get())
        assertTrue(prefsStore.pinAttemptState.startsWith((threads * perThread).toString() + ":"))
    }
}
