package com.samourai.sentinel.disguise

import android.app.Activity
import android.app.Application
import android.os.Build
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.tasks.TasksActivity
import com.samourai.sentinel.ui.views.screenshotsBlocked
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Hide as Tasks in one process: Tor is held back on a cold Tasks launch
 * and starts on the first Sentinel screen, and Sentinel's screens show
 * in Recents as Tasks with no thumbnail.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HiddenSessionTest {

    private var torStarts = 0

    private fun startup(hidden: Boolean, torOn: Boolean = true) =
        HiddenStartup(hiddenAtStart = hidden, torEnabled = { torOn }, startTor = { torStarts++ })

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun taskLabel(activity: Activity): String? {
        val field = Activity::class.java.getDeclaredField("mTaskDescription")
        field.isAccessible = true
        return (field.get(activity) as android.app.ActivityManager.TaskDescription).label
    }

    // ---- Tor ----

    @Test
    fun `not hidden, Tor starts at launch as before`() {
        val s = startup(hidden = false)
        s.onProcessStart()
        assertEquals(1, torStarts)
        assertFalse(s.torDeferred)
        s.onSentinelEntered()
        assertEquals("no second start", 1, torStarts)
    }

    @Test
    fun `hidden, a cold launch does not start Tor`() {
        val s = startup(hidden = true)
        s.onProcessStart()
        assertEquals(0, torStarts)
        assertTrue(s.torDeferred)
    }

    @Test
    fun `hidden, the first Sentinel screen starts Tor once`() {
        val s = startup(hidden = true)
        s.onProcessStart()
        s.onSentinelEntered()
        s.onSentinelEntered()
        assertEquals(1, torStarts)
        assertFalse(s.torDeferred)
    }

    @Test
    fun `Tor turned off is never started`() {
        val hidden = startup(hidden = true, torOn = false)
        hidden.onProcessStart()
        hidden.onSentinelEntered()
        startup(hidden = false, torOn = false).onProcessStart()
        assertEquals(0, torStarts)
    }

    @Test
    fun `opening the Tasks screen does not start Tor, the PIN pad does`() {
        val s = startup(hidden = true)
        s.onProcessStart()
        val applied = mutableListOf<Pair<String, Boolean>>()
        val callbacks = HiddenActivityCallbacks(
            isHidden = { true },
            startup = s,
            applyRecents = { a, hidden -> applied += a.javaClass.simpleName to hidden },
        )
        val tasks = Robolectric.buildActivity(TasksActivity::class.java).get()
        callbacks.onActivityCreated(tasks, null)
        callbacks.onActivityResumed(tasks)
        assertEquals(0, torStarts)
        assertTrue("the Tasks screen keeps its own label and icon", applied.isEmpty())

        val sentinelScreen = activity()
        callbacks.onActivityCreated(sentinelScreen, null)
        callbacks.onActivityResumed(sentinelScreen)
        assertEquals(1, torStarts)
        assertEquals(listOf("Activity" to true, "Activity" to true), applied)
    }

    // ---- Recents ----

    @Test
    fun `hidden, a Sentinel screen is secure, has no Recents screenshot and is labelled Tasks`() {
        val a = activity()
        val screenshots = mutableListOf<Boolean>()
        HiddenRecents.apply(a, hidden = true, sdkInt = 34) { _, enabled -> screenshots += enabled }
        assertTrue(a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        assertEquals(listOf(false), screenshots)
        assertEquals(a.getString(R.string.tasks_app_name), taskLabel(a))
    }

    @Test
    fun `below API 33 FLAG_SECURE alone blocks the thumbnail`() {
        val a = activity()
        val screenshots = mutableListOf<Boolean>()
        HiddenRecents.apply(a, hidden = true, sdkInt = 30) { _, enabled -> screenshots += enabled }
        assertTrue(a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        assertTrue(screenshots.isEmpty())
    }

    @Test
    fun `not hidden, nothing is changed`() {
        val a = activity()
        val screenshots = mutableListOf<Boolean>()
        HiddenRecents.apply(a, hidden = false, sdkInt = 34) { _, enabled -> screenshots += enabled }
        assertFalse(a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        assertTrue(screenshots.isEmpty())
        assertNull(taskLabel(a))
    }

    @Test
    fun `the neutral task description says Tasks on every API level`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (sdk in listOf(Build.VERSION_CODES.N, Build.VERSION_CODES.O_MR1, Build.VERSION_CODES.P, 34)) {
            assertEquals("Tasks", HiddenRecents.neutralTaskDescription(app, sdk).label)
        }
    }

    @Test
    fun `screenshots are blocked by Disable Screenshots or by Hide as Tasks`() {
        assertFalse(screenshotsBlocked(null, null))
        assertFalse(screenshotsBlocked(false, false))
        assertTrue(screenshotsBlocked(true, false))
        assertTrue(screenshotsBlocked(false, true))
    }
}
