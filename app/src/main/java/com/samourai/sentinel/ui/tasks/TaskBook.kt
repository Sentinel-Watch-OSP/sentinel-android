package com.samourai.sentinel.ui.tasks

/**
 * The to-do list and its rules, with no Android dependency: which view a
 * task belongs to, the order inside a view, the done count, and the edits
 * the screen makes. Persistence is the caller's job ([TaskStore]).
 */
class TaskBook(initial: List<TaskItem> = emptyList()) {

    private val items = initial.toMutableList()

    /** The last swipe-deleted task and where it was, for Undo. */
    private var lastDeleted: Pair<Int, TaskItem>? = null

    val all: List<TaskItem> get() = items.toList()

    val isEmpty: Boolean get() = items.isEmpty()

    fun find(id: String): TaskItem? = items.firstOrNull { it.id == id }

    fun add(item: TaskItem) {
        require(find(item.id) == null) { "duplicate id" }
        items.add(item)
    }

    /** Replaces title, due date and priority. Returns false when the id is gone. */
    fun edit(id: String, title: String, due: String?, priority: Priority): Boolean {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return false
        items[index] = items[index].copy(title = title, due = due, priority = priority)
        return true
    }

    fun setDone(id: String, done: Boolean): Boolean {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return false
        items[index] = items[index].copy(done = done)
        return true
    }

    fun delete(id: String): TaskItem? {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return null
        val removed = items.removeAt(index)
        lastDeleted = index to removed
        return removed
    }

    /** Puts the last deleted task back. False when there is nothing to undo. */
    fun undoDelete(): Boolean {
        val (index, item) = lastDeleted ?: return false
        lastDeleted = null
        if (find(item.id) != null) return false
        items.add(index.coerceAtMost(items.size), item)
        return true
    }

    fun clearCompleted(): Int {
        val before = items.size
        items.removeAll { it.done }
        lastDeleted = null
        return before - items.size
    }

    data class MergeResult(val added: Int, val skipped: Int)

    /**
     * Import. A task is added when its id is not already on the list. A
     * task whose id is already here is skipped and the existing one wins:
     * nothing on the list is replaced, edited or deleted. Tasks with the
     * same title and different ids are both kept.
     */
    fun merge(imported: List<TaskItem>): MergeResult {
        val known = items.mapTo(HashSet()) { it.id }
        var added = 0
        for (item in imported) {
            if (known.add(item.id)) {
                items.add(item)
                added++
            }
        }
        return MergeResult(added, imported.size - added)
    }

    fun inView(view: TaskView, today: String): List<TaskItem> =
        sorted(items.filter { viewOf(it, today) == view })

    companion object {
        /**
         * Today holds tasks due today and every task due before today, so
         * an overdue task shows until it is done, and a finished one stays
         * struck through until Clear completed. Tomorrow is the next day,
         * Upcoming anything later, Backlog no due date.
         */
        fun viewOf(item: TaskItem, today: String): TaskView {
            val due = item.due ?: return TaskView.BACKLOG
            val tomorrow = TaskDays.plus(today, 1)
            return when {
                due <= today -> TaskView.TODAY
                due == tomorrow -> TaskView.TOMORROW
                else -> TaskView.UPCOMING
            }
        }

        fun isOverdue(item: TaskItem, today: String): Boolean =
            !item.done && item.due != null && item.due < today

        /**
         * Open tasks first, then priority high to low, then oldest first.
         * Completed tasks last. The sort is stable, so ties keep list order.
         */
        val ORDER: Comparator<TaskItem> = compareBy<TaskItem> { it.done }
            .thenBy { it.priority.rank }
            .thenBy { it.created }

        fun sorted(list: List<TaskItem>): List<TaskItem> = list.sortedWith(ORDER)

        /** The due date a new task gets from the view it is added in. */
        fun defaultDue(view: TaskView, today: String): String? = when (view) {
            TaskView.TODAY -> today
            TaskView.TOMORROW -> TaskDays.plus(today, 1)
            TaskView.UPCOMING -> TaskDays.plus(today, 2)
            TaskView.BACKLOG -> null
        }

        /** "N of M done", or null for an empty view (the row is hidden). */
        fun progress(list: List<TaskItem>): Pair<Int, Int>? =
            if (list.isEmpty()) null else list.count { it.done } to list.size
    }
}
