package com.samourai.sentinel.ui.tasks

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The list file: its own app-private file in the version 1 task format, written atomically. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val created = TaskStore.parseInstant("2026-11-26T02:10:00Z")!!

    private val sample = listOf(
        TaskItem("7b0f2c9e-3d41-4a8e-9f6a-2c1d5e8b7a10", "Call dentist", false, created, "2026-11-26", Priority.HIGH),
        TaskItem("c2a91e04-58b7-4d3f-a1e6-90b4f7d2c385", "Buy milk", true, created + 1000, null, Priority.MEDIUM),
    )

    @Test
    fun `a missing file is an empty list`() {
        assertTrue(TaskStore(File(tmp.root, "tasks.json")).load().isEmpty())
    }

    @Test
    fun `save and load round trip`() {
        val store = TaskStore(File(tmp.root, "tasks.json"))
        store.save(sample)
        assertEquals(sample, store.load())
        assertTrue(store.hasItems())
    }

    @Test
    fun `the file uses the version 1 task format`() {
        val file = File(tmp.root, "tasks.json")
        TaskStore(file).save(sample)
        val root = JSONObject(file.readText())
        assertEquals(1, root.getInt("version"))
        assertEquals(setOf("version", "tasks"), root.keys().asSequence().toSet())
        val first = root.getJSONArray("tasks").getJSONObject(0)
        assertEquals(
            setOf("id", "title", "done", "created", "due", "priority"),
            first.keys().asSequence().toSet(),
        )
        assertEquals("7b0f2c9e-3d41-4a8e-9f6a-2c1d5e8b7a10", first.getString("id"))
        assertEquals("Call dentist", first.getString("title"))
        assertFalse(first.getBoolean("done"))
        assertEquals("2026-11-26T02:10:00Z", first.getString("created"))
        assertEquals("2026-11-26", first.getString("due"))
        assertEquals("high", first.getString("priority"))
        val second = root.getJSONArray("tasks").getJSONObject(1)
        assertTrue(second.isNull("due"))
        assertEquals("medium", second.getString("priority"))
    }

    @Test
    fun `the spec example reads as written, and a missing priority is medium`() {
        val text = """
            {"version":1,"exported":"2026-11-27T06:13:00Z","tasks":[
              {"id":"7b0f2c9e-3d41-4a8e-9f6a-2c1d5e8b7a10","title":"Call dentist","done":false,
               "created":"2026-11-26T02:10:00Z","due":"2026-11-26","priority":"high"},
              {"id":"c2a91e04-58b7-4d3f-a1e6-90b4f7d2c385","title":"Buy milk","done":true,
               "created":"2026-11-25T09:30:00Z","due":null}
            ]}
        """.trimIndent()
        val items = TaskStore.decode(text)
        assertEquals(2, items.size)
        assertEquals(Priority.HIGH, items[0].priority)
        assertEquals(Priority.MEDIUM, items[1].priority)
        assertNull(items[1].due)
        assertTrue(items[1].done)
    }

    @Test
    fun `another version or a corrupt file reads as empty`() {
        assertTrue(TaskStore.decode("""{"version":2,"tasks":[]}""").isEmpty())
        val file = File(tmp.root, "tasks.json")
        file.writeText("{not json")
        assertTrue(TaskStore(file).load().isEmpty())
    }

    @Test
    fun `a deeply nested file reads as empty instead of crashing`() {
        val file = File(tmp.root, "tasks.json")
        file.writeText("{\"version\":1,\"tasks\":" + "[".repeat(5_000) + "]".repeat(5_000) + "}")
        assertTrue(TaskStore(file).load().isEmpty())
    }

    @Test
    fun `malformed tasks and repeated ids are dropped`() {
        val text = """
            {"version":1,"tasks":[
              {"id":"a","title":"ok","done":false,"created":"2026-11-26T02:10:00Z"},
              {"id":"a","title":"repeat","done":false,"created":"2026-11-26T02:10:00Z"},
              {"id":"b","title":"   ","done":false,"created":"2026-11-26T02:10:00Z"},
              {"id":"c","title":"no done","created":"2026-11-26T02:10:00Z"},
              {"id":"d","title":"bad due","done":false,"created":"2026-11-26T02:10:00Z","due":"tomorrow"},
              {"id":"e","title":"bad created","done":false,"created":"2026-11-26 02:10"},
              {"id":"f","title":"bad priority","done":false,"created":"2026-11-26T02:10:00Z","priority":"urgent"}
            ]}
        """.trimIndent()
        assertEquals(listOf("a"), TaskStore.decode(text).map { it.id })
    }

    @Test
    fun `instants are ISO 8601 UTC with a trailing Z`() {
        assertEquals("2026-11-26T02:10:00Z", TaskStore.formatInstant(created))
        assertEquals(created + 123, TaskStore.parseInstant("2026-11-26T02:10:00.123Z"))
        assertNull(TaskStore.parseInstant("2026-11-26T02:10:00+00:00"))
        assertNull(TaskStore.parseInstant("2026-11-26T02:10:00"))
    }

    @Test
    fun `a save replaces the file whole and leaves no temporary file`() {
        val file = File(tmp.root, "tasks.json")
        val store = TaskStore(file)
        store.save(sample)
        store.save(sample.take(1))
        assertEquals(1, store.load().size)
        assertEquals(listOf("tasks.json"), tmp.root.list()!!.toList())
    }

    @Test
    fun `delete removes the list`() {
        val file = File(tmp.root, "tasks.json")
        val store = TaskStore(file)
        store.save(sample)
        store.delete()
        assertFalse(file.exists())
        assertFalse(store.hasItems())
    }

    @Test
    fun `the file holds nothing that names the wallet`() {
        val file = File(tmp.root, "tasks.json")
        TaskStore(file).save(sample)
        val text = file.readText().lowercase()
        for (word in listOf("sentinel", "samourai", "wallet", "xpub")) {
            assertFalse(word, word in text)
        }
    }
}
