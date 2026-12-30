package com.samourai.sentinel.ui.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchGestureTest {

    private val window = LaunchGesture.WINDOW_MILLIS

    private fun LaunchGesture.taps(vararg at: Long, windowMillis: Long = window): List<Boolean> =
        at.map { onTap(it, windowMillis) }

    @Test
    fun `the constants are five taps in three seconds, ten with assisted input`() {
        assertEquals(5, LaunchGesture.TAPS)
        assertEquals(3_000L, LaunchGesture.windowFor(assistedInput = false))
        assertEquals(10_000L, LaunchGesture.windowFor(assistedInput = true))
    }

    @Test
    fun `five taps inside three seconds match on the fifth`() {
        val results = LaunchGesture().taps(0, 300, 600, 900, 1_200)
        assertEquals(listOf(false, false, false, false, true), results)
    }

    @Test
    fun `the fifth tap may land exactly three seconds after the first`() {
        assertTrue(LaunchGesture().taps(0, 1_000, 2_000, 2_500, 3_000).last())
    }

    @Test
    fun `four taps do not match`() {
        assertTrue(LaunchGesture().taps(0, 100, 200, 300).none { it })
    }

    @Test
    fun `five taps spread over more than three seconds do not match`() {
        assertTrue(LaunchGesture().taps(0, 800, 1_600, 2_400, 3_001).none { it })
    }

    @Test
    fun `a slow run starts over from the latest tap`() {
        val g = LaunchGesture()
        assertTrue(g.taps(0, 1_000, 2_000, 3_500).none { it })
        // 3,500 started a new run: four more quick taps complete it.
        assertEquals(listOf(false, false, false, true), g.taps(3_700, 3_900, 4_100, 4_300))
    }

    @Test
    fun `reset on pause drops a run in progress`() {
        val g = LaunchGesture()
        g.taps(0, 100, 200, 300)
        g.reset()
        assertFalse(g.onTap(400, window))
        assertTrue(g.taps(500, 600, 700, 800).last())
    }

    @Test
    fun `a match resets the count`() {
        val g = LaunchGesture()
        assertTrue(g.taps(0, 100, 200, 300, 400).last())
        assertTrue(g.taps(500, 600, 700, 800).none { it })
        assertTrue(g.onTap(900, window))
    }

    @Test
    fun `assisted input allows ten seconds for the same five taps`() {
        val slow = longArrayOf(0, 2_000, 4_000, 6_000, 8_000)
        assertTrue(LaunchGesture().taps(*slow).none { it })
        assertTrue(LaunchGesture().taps(*slow, windowMillis = LaunchGesture.ASSISTED_WINDOW_MILLIS).last())
        val tooSlow = longArrayOf(0, 2_500, 5_000, 7_500, 10_001)
        assertTrue(
            LaunchGesture().taps(*tooSlow, windowMillis = LaunchGesture.ASSISTED_WINDOW_MILLIS).none { it }
        )
    }
}
