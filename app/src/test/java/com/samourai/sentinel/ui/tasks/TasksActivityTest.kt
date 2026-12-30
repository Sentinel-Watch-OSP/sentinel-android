package com.samourai.sentinel.ui.tasks

import android.app.Application
import android.content.Intent
import android.view.View
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.bundleOf
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.TasksEntryActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/** The Tasks screen: the hand-off on five title taps, and edits reaching the list file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TasksActivityTest {

    private val activities = LiveActivities()
    private lateinit var app: Application
    private lateinit var store: TaskStore
    private var now = 0L

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        store = TaskStore.forApp(app)
        store.delete()
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            TasksActivity.awaitWrites()
            store.delete()
        }
    }

    private fun launch(): ActivityController<TasksActivity> {
        val controller = activities.track(Robolectric.buildActivity(TasksActivity::class.java)).setup()
        title(controller.get()).clock = { now }
        title(controller.get()).assistedInput = { false }
        return controller
    }

    private fun title(activity: TasksActivity): TasksTitleView = activity.findViewById(R.id.tasksTitle)

    private fun tap(activity: TasksActivity, vararg times: Long) =
        times.forEach { now = it; title(activity).performClick() }

    @Test
    fun `five taps hand off to the neutral entry in a fresh task and close this one`() {
        store.save(listOf(TaskItem("a", "Call dentist", false, 0L, null, Priority.MEDIUM)))
        val activity = launch().get()
        tap(activity, 0, 200, 400, 600, 800)

        val started = shadowOf(activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(TasksEntryActivity::class.java.name, started.component?.className)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        assertEquals(flags, started.flags and flags)
        assertTrue(activity.isFinishing)
        // No visible trace of the gesture, and the list is untouched.
        assertNull(ShadowToast.getLatestToast())
        TasksActivity.awaitWrites()
        assertEquals(listOf("a"), store.load().map { it.id })
    }

    @Test
    fun `four taps do not hand off`() {
        val activity = launch().get()
        tap(activity, 0, 200, 400, 600)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `five taps over more than three seconds do not hand off`() {
        val activity = launch().get()
        tap(activity, 0, 800, 1_600, 2_400, 3_200)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `pausing the screen resets the count`() {
        val controller = launch()
        val activity = controller.get()
        tap(activity, 0, 100, 200, 300)
        controller.pause().resume()
        tap(activity, 400)
        assertNull(shadowOf(activity).nextStartedActivity)
        tap(activity, 500, 600, 700, 800)
        assertNotNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun `the hand-off removes the Tasks task rather than only finishing the screen`() {
        val activity = launch().get()
        var removed = 0
        activity.closeTask = { removed++ }
        tap(activity, 0, 200, 400, 600, 800)

        assertEquals(1, removed)
        assertNotNull(shadowOf(activity).nextStartedActivity)
        assertFalse("only the task removal may end the screen", activity.isFinishing)
    }

    @Test
    fun `the screen follows the system light or dark setting`() {
        val activity = launch().get()
        assertEquals(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM, activity.delegate.localNightMode)
    }

    @Test
    fun `adding and editing through the sheet saves the list file`() {
        val controller = launch()
        val activity = controller.get()
        activity.supportFragmentManager.setFragmentResult(
            TaskSheet.REQUEST_KEY,
            bundleOf(
                TaskSheet.RESULT_ACTION to TaskSheet.ACTION_SAVE,
                TaskSheet.ARG_TITLE to "Buy milk",
                TaskSheet.ARG_DUE to null,
                TaskSheet.ARG_PRIORITY to "low",
            )
        )
        ShadowLooper.idleMainLooper()
        TasksActivity.awaitWrites()
        val saved = store.load().single()
        assertEquals("Buy milk", saved.title)
        assertEquals(Priority.LOW, saved.priority)
        assertNull(saved.due)

        activity.supportFragmentManager.setFragmentResult(
            TaskSheet.REQUEST_KEY,
            bundleOf(
                TaskSheet.RESULT_ACTION to TaskSheet.ACTION_SAVE,
                TaskSheet.ARG_ID to saved.id,
                TaskSheet.ARG_TITLE to "Buy oat milk",
                TaskSheet.ARG_DUE to TaskDays.today(),
                TaskSheet.ARG_PRIORITY to "high",
            )
        )
        ShadowLooper.idleMainLooper()
        TasksActivity.awaitWrites()
        val edited = store.load().single()
        assertEquals(saved.id, edited.id)
        assertEquals("Buy oat milk", edited.title)
        assertEquals(Priority.HIGH, edited.priority)

        // Today shows it with "0 of 1 done".
        val progress = activity.findViewById<android.widget.TextView>(R.id.tasksProgressText)
        assertEquals(View.VISIBLE, progress.visibility)
        assertEquals("0 of 1 done", progress.text.toString())

        activity.supportFragmentManager.setFragmentResult(
            TaskSheet.REQUEST_KEY,
            bundleOf(TaskSheet.RESULT_ACTION to TaskSheet.ACTION_DELETE, TaskSheet.ARG_ID to saved.id)
        )
        ShadowLooper.idleMainLooper()
        TasksActivity.awaitWrites()
        assertTrue(store.load().isEmpty())
        assertEquals(View.GONE, progress.visibility)
    }

    @Test
    fun `the list is read back on the next start`() {
        store.save(
            listOf(
                TaskItem("a", "Old", false, 0L, null, Priority.MEDIUM),
                TaskItem("b", "Today", false, 0L, TaskDays.today(), Priority.HIGH),
            )
        )
        val activity = launch().get()
        val progress = activity.findViewById<android.widget.TextView>(R.id.tasksProgressText)
        assertEquals("0 of 1 done", progress.text.toString())
    }
}
