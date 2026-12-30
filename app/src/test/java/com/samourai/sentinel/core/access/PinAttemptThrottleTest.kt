package com.samourai.sentinel.core.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #791: the wrong-PIN counter and its wait schedule. Pure JVM, no Android.
 */
class PinAttemptThrottleTest {

    private var now = 1_000_000L
    private val store = MemoryPinAttemptStore()
    private val throttle = PinAttemptThrottle(store, now = { now })

    @Test
    fun `first three wrong attempts are free`() {
        repeat(PinAttemptThrottle.FREE_ATTEMPTS) {
            assertEquals(0L, throttle.recordFailure())
            assertEquals(0L, throttle.remainingLockoutMs())
            assertFalse(throttle.isLocked())
        }
        assertEquals("3:0:0", store.pinAttemptState)
    }

    @Test
    fun `fourth wrong attempt locks for five seconds and counts down`() {
        repeat(3) { throttle.recordFailure() }
        assertEquals(5_000L, throttle.recordFailure())
        assertEquals(5_000L, throttle.remainingLockoutMs())
        assertTrue(throttle.isLocked())

        now += 2_000L
        assertEquals(3_000L, throttle.remainingLockoutMs())

        now += 3_000L
        assertEquals(0L, throttle.remainingLockoutMs())
        assertFalse(throttle.isLocked())
    }

    @Test
    fun `delays escalate and cap at five minutes`() {
        repeat(3) { throttle.recordFailure() }
        val expectedSeconds = listOf(5, 10, 20, 40, 80, 160, 300, 300, 300)
        for (seconds in expectedSeconds) {
            assertEquals(seconds * 1_000L, throttle.recordFailure())
        }
    }

    @Test
    fun `a correct pin clears the count and the wait`() {
        repeat(4) { throttle.recordFailure() }
        assertTrue(throttle.isLocked())

        throttle.reset()

        assertEquals("0:0:0", store.pinAttemptState)
        assertEquals(0L, throttle.remainingLockoutMs())
        assertEquals(0L, throttle.recordFailure())
    }

    @Test
    fun `the lockout survives a new instance on the same store`() {
        repeat(4) { throttle.recordFailure() }
        val reopened = PinAttemptThrottle(store, now = { now })
        assertEquals(5_000L, reopened.remainingLockoutMs())
    }

    @Test
    fun `moving the clock back cannot shorten the wait or reset the count`() {
        repeat(4) { throttle.recordFailure() }
        now -= 3_600_000L

        // The injected clock stands for monotonic time, which the wall clock
        // cannot move; a deadline further ahead than the maximum is re-anchored
        // to the full wait for the stored count.
        assertEquals(5_000L, throttle.remainingLockoutMs())
        now += 5_000L
        assertEquals(0L, throttle.remainingLockoutMs())
        // The counter still remembers the failures: the next one escalates.
        assertEquals(10_000L, throttle.recordFailure())
    }

    @Test
    fun `malformed state is treated as no attempts`() {
        store.pinAttemptState = "garbage"
        assertEquals(0L, throttle.remainingLockoutMs())
        assertEquals(0L, throttle.recordFailure())
        assertEquals("1:0:0", store.pinAttemptState)
    }

    @Test
    fun `delayAfter exposes the schedule`() {
        assertEquals(0L, PinAttemptThrottle.delayAfter(0))
        assertEquals(0L, PinAttemptThrottle.delayAfter(3))
        assertEquals(5_000L, PinAttemptThrottle.delayAfter(4))
        assertEquals(PinAttemptThrottle.MAX_DELAY_MS, PinAttemptThrottle.delayAfter(50))
    }
}
