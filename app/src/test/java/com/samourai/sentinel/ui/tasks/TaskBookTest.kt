package com.samourai.sentinel.ui.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskBookTest {

    private val today = "2026-12-05"

    private fun task(
        id: String,
        due: String? = null,
        done: Boolean = false,
        priority: Priority = Priority.MEDIUM,
        created: Long = 0L,
        title: String = "Task $id",
    ) = TaskItem(id, title, done, created, due, priority)

    @Test
    fun `views filter by due date, with overdue tasks in Today`() {
        val book = TaskBook(
            listOf(
                task("today", due = today),
                task("overdue", due = "2026-12-01"),
                task("overdue-done", due = "2026-11-30", done = true),
                task("tomorrow", due = "2026-12-06"),
                task("upcoming", due = "2026-12-07"),
                task("far", due = "2027-03-01"),
                task("backlog", due = null),
            )
        )
        fun ids(view: TaskView) = book.inView(view, today).map { it.id }.toSet()
        assertEquals(setOf("today", "overdue", "overdue-done"), ids(TaskView.TODAY))
        assertEquals(setOf("tomorrow"), ids(TaskView.TOMORROW))
        assertEquals(setOf("upcoming", "far"), ids(TaskView.UPCOMING))
        assertEquals(setOf("backlog"), ids(TaskView.BACKLOG))
    }

    @Test
    fun `only open tasks before today are overdue`() {
        assertTrue(TaskBook.isOverdue(task("a", due = "2026-12-04"), today))
        assertFalse(TaskBook.isOverdue(task("b", due = "2026-12-04", done = true), today))
        assertFalse(TaskBook.isOverdue(task("c", due = today), today))
        assertFalse(TaskBook.isOverdue(task("d", due = null), today))
    }

    @Test
    fun `tomorrow crosses month and year ends`() {
        assertEquals(TaskView.TOMORROW, TaskBook.viewOf(task("a", due = "2027-01-01"), "2026-12-31"))
        assertEquals(TaskView.TOMORROW, TaskBook.viewOf(task("b", due = "2028-02-29"), "2028-02-28"))
        assertEquals(TaskView.UPCOMING, TaskBook.viewOf(task("c", due = "2028-03-01"), "2028-02-28"))
    }

    @Test
    fun `sort puts open tasks first, then priority, then oldest, completed last`() {
        val book = TaskBook(
            listOf(
                task("done-high", due = today, done = true, priority = Priority.HIGH, created = 1),
                task("low-old", due = today, priority = Priority.LOW, created = 1),
                task("high-new", due = today, priority = Priority.HIGH, created = 9),
                task("high-old", due = today, priority = Priority.HIGH, created = 2),
                task("medium", due = today, priority = Priority.MEDIUM, created = 5),
                task("done-low", due = today, done = true, priority = Priority.LOW, created = 0),
            )
        )
        assertEquals(
            listOf("high-old", "high-new", "medium", "low-old", "done-high", "done-low"),
            book.inView(TaskView.TODAY, today).map { it.id },
        )
    }

    @Test
    fun `ties keep the order they were added in`() {
        val book = TaskBook(listOf(task("first", created = 5), task("second", created = 5)))
        assertEquals(listOf("first", "second"), book.inView(TaskView.BACKLOG, today).map { it.id })
    }

    @Test
    fun `add, edit, complete and delete`() {
        val book = TaskBook()
        book.add(task("a", due = today))
        assertEquals(1, book.inView(TaskView.TODAY, today).size)

        assertTrue(book.edit("a", "Renamed", null, Priority.HIGH))
        val edited = book.find("a")!!
        assertEquals("Renamed", edited.title)
        assertNull(edited.due)
        assertEquals(Priority.HIGH, edited.priority)
        assertEquals(TaskView.BACKLOG, TaskBook.viewOf(edited, today))

        assertTrue(book.setDone("a", true))
        assertTrue(book.find("a")!!.done)
        assertTrue(book.setDone("a", false))
        assertFalse(book.find("a")!!.done)

        assertEquals("a", book.delete("a")?.id)
        assertTrue(book.isEmpty)
        assertFalse(book.edit("a", "x", null, Priority.LOW))
        assertFalse(book.setDone("a", true))
        assertNull(book.delete("a"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ids are unique`() {
        val book = TaskBook(listOf(task("a")))
        book.add(task("a"))
    }

    @Test
    fun `undo puts a deleted task back in place, once`() {
        val book = TaskBook(listOf(task("a"), task("b"), task("c")))
        book.delete("b")
        assertEquals(listOf("a", "c"), book.all.map { it.id })
        assertTrue(book.undoDelete())
        assertEquals(listOf("a", "b", "c"), book.all.map { it.id })
        assertFalse(book.undoDelete())
    }

    @Test
    fun `undo with nothing deleted does nothing`() {
        val book = TaskBook(listOf(task("a")))
        assertFalse(book.undoDelete())
        assertEquals(1, book.all.size)
    }

    @Test
    fun `clear completed removes only done tasks and ends undo`() {
        val book = TaskBook(listOf(task("a", done = true), task("b"), task("c", done = true)))
        book.delete("b")
        assertEquals(2, book.clearCompleted())
        assertTrue(book.isEmpty)
        assertFalse(book.undoDelete())
    }

    @Test
    fun `progress counts done tasks in a view and is hidden when empty`() {
        assertNull(TaskBook.progress(emptyList()))
        assertEquals(1 to 3, TaskBook.progress(listOf(task("a", done = true), task("b"), task("c"))))
    }

    @Test
    fun `a new task defaults its due date to the current view`() {
        assertEquals(today, TaskBook.defaultDue(TaskView.TODAY, today))
        assertEquals("2026-12-06", TaskBook.defaultDue(TaskView.TOMORROW, today))
        assertEquals("2026-12-07", TaskBook.defaultDue(TaskView.UPCOMING, today))
        assertNull(TaskBook.defaultDue(TaskView.BACKLOG, today))
    }

    @Test
    fun `titles are one line, trimmed, and at most 200 characters`() {
        assertEquals("Call dentist", TaskItem.cleanTitle("  Call dentist  "))
        assertEquals("Buy milk and eggs", TaskItem.cleanTitle("Buy milk\nand eggs"))
        assertEquals("a b", TaskItem.cleanTitle("a\r\nb"))
        assertNull(TaskItem.cleanTitle("   \n "))
        assertEquals(200, TaskItem.cleanTitle("x".repeat(250))!!.length)
    }

    @Test
    fun `days are ISO dates in local time`() {
        assertTrue(TaskDays.isDay("2026-12-05"))
        assertFalse(TaskDays.isDay("2026-12-5"))
        assertFalse(TaskDays.isDay(null))
        assertEquals("2026-12-04", TaskDays.plus(today, -1))
        val cal = java.util.Calendar.getInstance().apply { clear(); set(2026, 11, 5, 23, 59) }
        assertEquals(today, TaskDays.today(cal.timeInMillis))
    }
}
