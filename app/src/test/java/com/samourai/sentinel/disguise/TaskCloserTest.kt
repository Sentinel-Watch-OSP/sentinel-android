package com.samourai.sentinel.disguise

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask

/**
 * Closing Sentinel must take the whole task, not just the screen the call
 * is made from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TaskCloserTest {

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    @Test
    fun `it asks the system to remove the app's tasks and finishes the screen`() {
        val activity = activity()
        val seen = mutableListOf<Context>()
        TaskCloser.closeWholeTask(activity) { seen += it }
        assertEquals(1, seen.size)
        assertSame(activity, seen[0])
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `the screen still finishes when removing the tasks throws`() {
        val activity = activity()
        TaskCloser.closeWholeTask(activity) { throw SecurityException("denied") }
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `the default remover runs without error`() {
        val activity = activity()
        TaskCloser.removeAppTasks(ApplicationProvider.getApplicationContext<Application>())
        assertFalse(activity.isFinishing)
        TaskCloser.closeWholeTask(activity)
        assertTrue(activity.isFinishing)
    }

    /** Records which finish calls the closer makes. */
    class RecordingActivity : Activity() {
        val calls = mutableListOf<String>()
        override fun finishAffinity() {
            calls += "finishAffinity"
            super.finishAffinity()
        }
        override fun finishAndRemoveTask() {
            calls += "finishAndRemoveTask"
            super.finishAndRemoveTask()
        }
    }

    @Test
    fun `the default remover finishes and removes every app task`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val sentinelTask = ShadowAppTask.newInstance()
        val tasksTask = ShadowAppTask.newInstance()
        shadowOf(manager).setAppTasks(listOf(sentinelTask, tasksTask))

        TaskCloser.removeAppTasks(app)

        assertTrue(shadowOf(sentinelTask).isFinishedAndRemoved)
        assertTrue(shadowOf(tasksTask).isFinishedAndRemoved)
    }

    @Test
    fun `closing removes the app tasks, then finishes the affinity and removes this task`() {
        val activity = Robolectric.buildActivity(RecordingActivity::class.java).setup().get()
        val manager = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val appTask = ShadowAppTask.newInstance()
        shadowOf(manager).setAppTasks(listOf(appTask))

        TaskCloser.closeWholeTask(activity)

        assertTrue(shadowOf(appTask).isFinishedAndRemoved)
        assertEquals(listOf("finishAffinity", "finishAndRemoveTask"), activity.calls)
        assertTrue(activity.isFinishing)
    }
}
