package com.samourai.sentinel.ui.tasks

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TasksTitleViewTest {

    private lateinit var view: TasksTitleView
    private var now = 0L
    private var assisted = false
    private var launches = 0

    @Before
    fun setUp() {
        view = TasksTitleView(ApplicationProvider.getApplicationContext<Application>())
        view.clock = { now }
        view.assistedInput = { assisted }
        view.onLaunch = { launches++ }
    }

    private fun tapAt(vararg times: Long) = times.forEach { now = it; view.performClick() }

    private fun accessibilityClickAt(vararg times: Long) = times.forEach {
        now = it
        assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
    }

    @Test
    fun `five taps inside three seconds launch once`() {
        tapAt(0, 400, 800, 1_200)
        assertEquals(0, launches)
        tapAt(1_600)
        assertEquals(1, launches)
    }

    @Test
    fun `four taps or a slow five do not launch`() {
        tapAt(0, 100, 200, 300)
        assertEquals(0, launches)
        view.resetGesture()
        tapAt(10_000, 11_000, 12_000, 12_500, 13_001)
        assertEquals(0, launches)
    }

    @Test
    fun `accessibility clicks count toward the same five taps`() {
        accessibilityClickAt(0, 300, 600, 900, 1_200)
        assertEquals(1, launches)
        // Mixed: touches and accessibility clicks share one count.
        tapAt(5_000, 5_100)
        accessibilityClickAt(5_200, 5_300)
        tapAt(5_400)
        assertEquals(2, launches)
    }

    @Test
    fun `with a screen reader or switch access on the window is ten seconds`() {
        assisted = true
        accessibilityClickAt(0, 2_000, 4_000, 6_000, 8_000)
        assertEquals(1, launches)
        assisted = false
        tapAt(20_000, 22_000, 24_000, 26_000, 28_000)
        assertEquals(1, launches)
    }

    @Test
    fun `reset drops a run in progress`() {
        tapAt(0, 100, 200, 300)
        view.resetGesture()
        tapAt(400)
        assertEquals(0, launches)
    }

    @Test
    fun `a tap gives no feedback`() {
        assertNull(view.background)
        assertFalse(view.isSoundEffectsEnabled)
        assertFalse(view.isHapticFeedbackEnabled)
        tapAt(0, 100)
        assertNull(view.background)
        assertNull(ShadowToast.getLatestToast())
    }
}
