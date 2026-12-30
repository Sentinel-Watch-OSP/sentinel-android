package com.samourai.sentinel.ui.tasks

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/** The version 1 file: what export writes, and everything import accepts or rejects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskExchangeTest {

    private val created = TaskStore.parseInstant("2026-11-26T02:10:00Z")!!
    private val idA = "7b0f2c9e-3d41-4a8e-9f6a-2c1d5e8b7a10"
    private val idB = "c2a91e04-58b7-4d3f-a1e6-90b4f7d2c385"

    private val sample = listOf(
        TaskItem(idA, "Call dentist", false, created, "2026-11-26", Priority.HIGH),
        TaskItem(idB, "Buy milk", true, created + 5_000, null, Priority.LOW),
    )

    private fun task(
        id: String = idA,
        title: Any? = "Call dentist",
        done: Any? = false,
        createdAt: Any? = "2026-11-26T02:10:00Z",
        extra: JSONObject.() -> Unit = {},
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("done", done)
        put("created", createdAt)
        extra()
    }

    private fun file(vararg tasks: JSONObject, version: Any? = 1): String =
        JSONObject().put("version", version).put("tasks", JSONArray().apply { tasks.forEach { put(it) } }).toString()

    private fun uuid(i: Int) = String.format("00000000-0000-4000-8000-%012d", i)

    // --- export ---

    @Test
    fun `export writes version, exported and tasks, and nothing else`() {
        val text = TaskExchange.export(sample, TaskStore.parseInstant("2026-11-27T06:13:00Z")!!)
        val root = JSONObject(text)
        assertEquals(listOf("version", "exported", "tasks"), root.keys().asSequence().toList())
        assertEquals(1, root.getInt("version"))
        assertEquals("2026-11-27T06:13:00Z", root.getString("exported"))
        val first = root.getJSONArray("tasks").getJSONObject(0)
        assertEquals(
            setOf("id", "title", "done", "created", "due", "priority"),
            first.keys().asSequence().toSet(),
        )
        assertTrue(root.getJSONArray("tasks").getJSONObject(1).isNull("due"))
    }

    @Test
    fun `the suggested name is tasks-export with the local date`() {
        assertEquals("tasks-export-2026-12-05.json", TaskExchange.fileName("2026-12-05"))
    }

    @Test
    fun `an exported file holds nothing that names the app`() {
        val text = TaskExchange.export(sample, created)
        val context = ApplicationProvider.getApplicationContext<Application>()
        val haystack = (text + TaskExchange.fileName("2026-12-05") + TaskExchange.MIME_JSON).lowercase()
        for (word in listOf("sentinel", "samourai", context.packageName.lowercase(), "wallet", "version_name")) {
            assertFalse(word, word in haystack)
        }
        assertEquals("application/json", TaskExchange.MIME_JSON)
    }

    @Test
    fun `unknown fields are ignored on import and never written back`() {
        val text = file(task { put("color", "red"); put("sentinel", true) }).let {
            JSONObject(it).put("note", "x").put("app", "y").toString()
        }
        val parsed = TaskExchange.parse(text)!!
        assertEquals(1, parsed.size)
        val again = TaskExchange.export(parsed, created)
        for (word in listOf("color", "red", "sentinel", "note", "\"app\"")) {
            assertFalse(word, word in again)
        }
    }

    // --- round trip and merge ---

    @Test
    fun `export then import gives the same tasks`() {
        val parsed = TaskExchange.parse(TaskExchange.export(sample, created))
        assertEquals(sample, parsed)
    }

    @Test
    fun `the spec example imports as written`() {
        val text = """
            {"version":1,"exported":"2026-11-27T06:13:00Z","tasks":[
              {"id":"$idA","title":"Call dentist","done":false,
               "created":"2026-11-26T02:10:00Z","due":"2026-11-26","priority":"high"},
              {"id":"$idB","title":"Buy milk","done":true,
               "created":"2026-11-25T09:30:00Z","due":null,"priority":"medium"}
            ]}
        """.trimIndent()
        val parsed = TaskExchange.parse(text)!!
        assertEquals(listOf(idA, idB), parsed.map { it.id })
        assertEquals(Priority.HIGH, parsed[0].priority)
        assertNull(parsed[1].due)
        assertTrue(parsed[1].done)
    }

    @Test
    fun `merge adds new ids, skips existing ones and the existing task wins`() {
        val existing = TaskItem(idA, "My own title", true, 1L, null, Priority.LOW)
        val book = TaskBook(listOf(existing))
        val result = book.merge(sample)
        assertEquals(TaskBook.MergeResult(added = 1, skipped = 1), result)
        assertEquals(existing, book.find(idA))
        assertEquals(sample[1], book.find(idB))
        assertEquals(2, book.all.size)
    }

    @Test
    fun `merge never deletes or edits anything already on the list`() {
        val others = listOf(
            TaskItem(uuid(1), "One", false, 1L, "2026-12-01", Priority.HIGH),
            TaskItem(uuid(2), "Two", true, 2L, null, Priority.MEDIUM),
        )
        val book = TaskBook(others)
        book.merge(emptyList())
        book.merge(sample)
        assertEquals(others, book.all.take(2))
    }

    @Test
    fun `importing the same file twice adds nothing the second time`() {
        val book = TaskBook()
        val tasks = TaskExchange.parse(TaskExchange.export(sample, created))!!
        assertEquals(TaskBook.MergeResult(2, 0), book.merge(tasks))
        assertEquals(TaskBook.MergeResult(0, 2), book.merge(tasks))
        assertEquals(2, book.all.size)
    }

    @Test
    fun `two tasks with the same title and different ids are both kept`() {
        val text = file(task(id = idA, title = "Same"), task(id = idB, title = "Same"))
        val parsed = TaskExchange.parse(text)!!
        val book = TaskBook(listOf(TaskItem(uuid(9), "Same", false, 0L, null, Priority.MEDIUM)))
        assertEquals(TaskBook.MergeResult(2, 0), book.merge(parsed))
        assertEquals(3, book.all.count { it.title == "Same" })
    }

    // --- fields ---

    @Test
    fun `a title with line breaks becomes one line`() {
        val parsed = TaskExchange.parse(file(task(title = "Call\ndentist\r\ntomorrow")))!!
        assertEquals("Call dentist tomorrow", parsed.single().title)
    }

    @Test
    fun `a title is trimmed and may be 200 characters`() {
        assertEquals("x".repeat(200), TaskExchange.parse(file(task(title = "  " + "x".repeat(200) + " ")))!!.single().title)
    }

    @Test
    fun `a missing priority is medium and a missing due is none`() {
        val parsed = TaskExchange.parse(file(task()))!!.single()
        assertEquals(Priority.MEDIUM, parsed.priority)
        assertNull(parsed.due)
    }

    @Test
    fun `due may be null and exported is ignored`() {
        val text = JSONObject(file(task { put("due", JSONObject.NULL) })).put("exported", "not a date").toString()
        assertNotNull(TaskExchange.parse(text))
    }

    // --- rejection: every case rejects the whole file ---

    private fun assertRejected(text: String) = assertNull(text.take(120), TaskExchange.parse(text))

    @Test
    fun `invalid JSON is rejected`() {
        assertRejected("")
        assertRejected("{not json")
        assertRejected("[]")
        assertRejected("""{"version":1,"tasks":[]} trailing""")
        assertRejected("""{"version":1,"tasks":[],}""")
    }

    @Test
    fun `a deeply nested file is rejected without crashing`() {
        assertRejected("{\"version\":1,\"tasks\":" + "[".repeat(5_000) + "]".repeat(5_000) + "}")
    }

    @Test
    fun `a version other than 1 is rejected`() {
        assertRejected(file(task(), version = 2))
        assertRejected(file(task(), version = 0))
        assertRejected(file(task(), version = "1"))
        assertRejected(file(task(), version = 1.5))
        assertRejected("""{"tasks":[]}""")
    }

    @Test
    fun `tasks must be an array`() {
        assertRejected("""{"version":1}""")
        assertRejected("""{"version":1,"tasks":{}}""")
        assertRejected("""{"version":1,"tasks":"x"}""")
    }

    @Test
    fun `2000 tasks are accepted and 2001 are rejected`() {
        val ok = file(*Array(2_000) { task(id = uuid(it)) })
        assertEquals(2_000, TaskExchange.parse(ok)!!.size)
        assertRejected(file(*Array(2_001) { task(id = uuid(it)) }))
    }

    @Test
    fun `a file over 1 MB is rejected`() {
        val pad = "x".repeat(TaskExchange.MAX_BYTES)
        assertRejected(JSONObject(file(task())).put("pad", pad).toString())
        assertNull(TaskExchange.read(ByteArrayInputStream(ByteArray(TaskExchange.MAX_BYTES + 1) { '0'.code.toByte() })))
        assertNotNull(TaskExchange.read(ByteArrayInputStream(ByteArray(TaskExchange.MAX_BYTES) { ' '.code.toByte() })))
    }

    @Test
    fun `a file that is not UTF-8 is rejected`() {
        assertNull(TaskExchange.read(ByteArrayInputStream(byteArrayOf(0x7b, 0xC3.toByte(), 0x28, 0x7d))))
    }

    @Test
    fun `a missing required field rejects the file`() {
        for (field in listOf("id", "title", "done", "created")) {
            val broken = task().apply { remove(field) }
            assertRejected(file(task(id = idB), broken))
        }
    }

    @Test
    fun `a value of the wrong type or format rejects the file`() {
        assertRejected(file(task().put("id", 5)))
        assertRejected(file(task(id = "not-a-uuid")))
        assertRejected(file(task(id = idA.dropLast(1))))
        assertRejected(file(task(title = 5)))
        assertRejected(file(task(title = JSONObject.NULL)))
        assertRejected(file(task(title = "")))
        assertRejected(file(task(title = " \n ")))
        assertRejected(file(task(title = "x".repeat(201))))
        assertRejected(file(task(done = "false")))
        assertRejected(file(task(done = 0)))
        assertRejected(file(task(createdAt = 1_700_000_000)))
        assertRejected(file(task(createdAt = "2026-11-26")))
        assertRejected(file(task(createdAt = "2026-11-26T02:10:00")))
        assertRejected(file(task(createdAt = "2026-11-26T02:10:00+00:00")))
        assertRejected(file(task(createdAt = "2026-13-26T02:10:00Z")))
        assertRejected(file(task { put("due", 20261126) }))
        assertRejected(file(task { put("due", "tomorrow") }))
        assertRejected(file(task { put("due", "2026-11-26T00:00:00Z") }))
        assertRejected(file(task { put("due", "2026-02-30") }))
        assertRejected(file(task { put("priority", "urgent") }))
        assertRejected(file(task { put("priority", "HIGH") }))
        assertRejected(file(task { put("priority", 1) }))
    }

    @Test
    fun `a task that is not an object rejects the file`() {
        assertRejected("""{"version":1,"tasks":["x"]}""")
        assertRejected("""{"version":1,"tasks":[null]}""")
    }

    @Test
    fun `one bad task rejects the whole file`() {
        val book = TaskBook(listOf(TaskItem(uuid(1), "Keep", false, 1L, null, Priority.MEDIUM)))
        val before = book.all
        val parsed = TaskExchange.parse(file(task(id = idA), task(id = idB, title = "")))
        assertNull(parsed)
        assertEquals(before, book.all)
    }

    @Test
    fun `the same id twice in one file rejects the file`() {
        assertRejected(file(task(id = idA), task(id = idA, title = "Other")))
    }

    // --- pickers ---

    @Test
    fun `export asks for a JSON document with the dated name`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = TaskExchange.CreateFile().createIntent(context, "tasks-export-2026-12-05.json")
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("application/json", intent.type)
        assertTrue(intent.categories.contains(Intent.CATEGORY_OPENABLE))
        assertEquals("tasks-export-2026-12-05.json", intent.getStringExtra(Intent.EXTRA_TITLE))
        assertNull(intent.component)
        assertNull(intent.`package`)
    }

    @Test
    fun `import opens a document of type JSON or plain text`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = TaskExchange.OpenFile().createIntent(context, Unit)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertTrue(intent.categories.contains(Intent.CATEGORY_OPENABLE))
        assertArrayEquals(
            arrayOf("application/json", "text/plain"),
            intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES),
        )
        assertNull(intent.component)
    }

    @Test
    fun `a cancelled picker gives no file`() {
        val uri = Uri.parse("content://documents/x")
        val result = Intent().setData(uri)
        assertEquals(uri, TaskExchange.CreateFile().parseResult(Activity.RESULT_OK, result))
        assertNull(TaskExchange.CreateFile().parseResult(Activity.RESULT_CANCELED, result))
        assertNull(TaskExchange.OpenFile().parseResult(Activity.RESULT_CANCELED, null))
    }
}
