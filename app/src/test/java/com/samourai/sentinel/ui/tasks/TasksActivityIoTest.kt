package com.samourai.sentinel.ui.tasks

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/** Export and Import in the Tasks menu, end to end through the picked file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TasksActivityIoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val activities = LiveActivities()
    private lateinit var app: Application
    private lateinit var store: TaskStore

    private val idA = "7b0f2c9e-3d41-4a8e-9f6a-2c1d5e8b7a10"
    private val idB = "c2a91e04-58b7-4d3f-a1e6-90b4f7d2c385"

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

    private fun launch(): TasksActivity =
        activities.track(Robolectric.buildActivity(TasksActivity::class.java)).setup().get()

    private fun snackbarText(activity: TasksActivity): String? =
        activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()

    /** Background IO finishes on another thread: idle the main looper until the message shows. */
    private fun awaitMessage(activity: TasksActivity): String {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            snackbarText(activity)?.let { return it }
            Thread.sleep(20)
        }
        error("no message shown")
    }

    private fun item(id: String, title: String) = TaskItem(id, title, false, 1_000L, null, Priority.MEDIUM)

    private fun menu(activity: TasksActivity, id: Int) {
        val toolbar = activity.findViewById<androidx.appcompat.widget.Toolbar>(R.id.tasksToolbar)
        assertTrue(toolbar.menu.performIdentifierAction(id, 0))
    }

    @Test
    fun `the overflow menu lists Import tasks, Export tasks and Clear completed`() {
        val activity = launch()
        val toolbar = activity.findViewById<androidx.appcompat.widget.Toolbar>(R.id.tasksToolbar)
        val titles = (0 until toolbar.menu.size()).map { toolbar.menu.getItem(it).title.toString() }
        assertEquals(listOf("Import tasks", "Export tasks", "Clear completed"), titles)
    }

    @Test
    fun `Export tasks opens the create-document picker with the dated name`() {
        val activity = launch()
        menu(activity, R.id.tasksExport)
        val request = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.action)
        assertEquals("application/json", request.type)
        assertEquals("tasks-export-${TaskDays.today()}.json", request.getStringExtra(Intent.EXTRA_TITLE))
    }

    @Test
    fun `Import tasks opens the open-document picker`() {
        val activity = launch()
        menu(activity, R.id.tasksImport)
        val request = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.action)
        assertEquals(
            listOf("application/json", "text/plain"),
            request.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)!!.toList(),
        )
    }

    @Test
    fun `export writes the file and says how many tasks`() {
        store.save(listOf(item(idA, "Call dentist"), item(idB, "Buy milk")))
        val activity = launch()
        val target = File(tmp.root, "out.json")
        activity.exportTo(Uri.fromFile(target))
        assertEquals("Exported 2 tasks", awaitMessage(activity))
        assertEquals(listOf(idA, idB), TaskExchange.parse(target.readText())!!.map { it.id })
        assertTrue(target.readText().contains("\"exported\""))
    }

    @Test
    fun `export of one task reads naturally`() {
        store.save(listOf(item(idA, "Call dentist")))
        val activity = launch()
        activity.exportTo(Uri.fromFile(File(tmp.root, "one.json")))
        assertEquals("Exported 1 task", awaitMessage(activity))
    }

    @Test
    fun `export truncates a longer existing file`() {
        store.save(listOf(item(idA, "Call dentist")))
        val target = File(tmp.root, "old.json").apply { writeText("x".repeat(50_000)) }
        val activity = launch()
        activity.exportTo(Uri.fromFile(target))
        awaitMessage(activity)
        assertNotNull(TaskExchange.parse(target.readText()))
    }

    @Test
    fun `import merges new tasks, skips known ones and saves the list`() {
        store.save(listOf(item(idA, "Mine")))
        val activity = launch()
        val source = File(tmp.root, "in.json").apply {
            writeText(TaskExchange.export(listOf(item(idA, "Theirs"), item(idB, "Buy milk")), 0L))
        }
        activity.importFrom(Uri.fromFile(source))
        assertEquals("Imported 1 task. Skipped 1 that was already on the list.", awaitMessage(activity))
        TasksActivity.awaitWrites()
        val saved = store.load()
        assertEquals(listOf(idA, idB), saved.map { it.id })
        assertEquals("Mine", saved.first().title)
    }

    @Test
    fun `import of several tasks says so`() {
        val activity = launch()
        val source = File(tmp.root, "in.json").apply {
            writeText(TaskExchange.export(listOf(item(idA, "A"), item(idB, "B")), 0L))
        }
        activity.importFrom(Uri.fromFile(source))
        assertEquals("Imported 2 tasks. Skipped 0 that were already on the list.", awaitMessage(activity))
    }

    @Test
    fun `a rejected file says so and leaves the list and the saved file alone`() {
        store.save(listOf(item(idA, "Keep")))
        val activity = launch()
        val source = File(tmp.root, "bad.json").apply { writeText("""{"version":2,"tasks":[]}""") }
        activity.importFrom(Uri.fromFile(source))
        assertEquals("Couldn't import this file", awaitMessage(activity))
        TasksActivity.awaitWrites()
        assertEquals(listOf(idA), store.load().map { it.id })
    }

    @Test
    fun `an unreadable file is rejected`() {
        val activity = launch()
        activity.importFrom(Uri.fromFile(File(tmp.root, "missing.json")))
        assertEquals("Couldn't import this file", awaitMessage(activity))
    }

    @Test
    fun `an oversized file is rejected`() {
        val activity = launch()
        val source = File(tmp.root, "big.json").apply {
            writeText("{\"version\":1,\"tasks\":[]," + "\"pad\":\"" + "x".repeat(TaskExchange.MAX_BYTES) + "\"}")
        }
        activity.importFrom(Uri.fromFile(source))
        assertEquals("Couldn't import this file", awaitMessage(activity))
    }

    @Test
    fun `an export that cannot be written says so`() {
        val activity = launch()
        activity.exportTo(Uri.fromFile(File(tmp.root, "no/such/dir/out.json")))
        assertEquals("Couldn't export tasks", awaitMessage(activity))
    }

    @Test
    fun `no message or string around the file names the app`() {
        val activity = launch()
        val strings = listOf(
            activity.getString(R.string.tasks_import),
            activity.getString(R.string.tasks_export),
            activity.getString(R.string.tasks_import_failed),
            activity.getString(R.string.tasks_export_failed),
            activity.resources.getQuantityString(R.plurals.tasks_exported, 3, 3),
            activity.resources.getQuantityString(R.plurals.tasks_imported, 3, 3),
            activity.resources.getQuantityString(R.plurals.tasks_import_skipped, 3, 3),
        ).joinToString(" ").lowercase()
        for (word in listOf("sentinel", "samourai", "wallet", app.packageName.lowercase())) {
            assertFalse(word, word in strings)
        }
    }
}
