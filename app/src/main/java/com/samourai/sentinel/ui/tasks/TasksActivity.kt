package com.samourai.sentinel.ui.tasks

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.samourai.sentinel.R
import com.samourai.sentinel.databinding.ActivityTasksBinding
import com.samourai.sentinel.ui.TasksEntryActivity
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The to-do app behind the Tasks icon. It runs in its own task, posts no
 * notifications, needs no permissions and makes no network calls. Five
 * taps on the title hand off to the PIN pad ([TasksEntryActivity]).
 */
class TasksActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTasksBinding
    private lateinit var store: TaskStore
    private lateinit var book: TaskBook
    private lateinit var adapter: TaskAdapter
    private var view = TaskView.TODAY

    private val exportLauncher = registerForActivityResult(TaskExchange.CreateFile()) { uri ->
        if (uri != null) exportTo(uri)
    }
    private val importLauncher = registerForActivityResult(TaskExchange.OpenFile()) { uri ->
        if (uri != null) importFrom(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The rest of the app is forced dark; this screen follows the system.
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        super.onCreate(savedInstanceState)
        binding = ActivityTasksBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = TaskStore.forApp(this)
        // The list is a small local file; reading it here keeps the first
        // frame complete and leaves no window for an edit to race a load.
        book = TaskBook(store.load())
        view = savedInstanceState?.getString(STATE_VIEW)
            ?.let { name -> TaskView.values().firstOrNull { it.name == name } }
            ?: TaskView.TODAY

        ViewCompat.setAccessibilityHeading(binding.tasksTitle, true)
        binding.tasksTitle.onLaunch = { openSentinel() }
        binding.tasksToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.tasksClearCompleted -> {
                    clearCompleted()
                    true
                }
                R.id.tasksExport -> {
                    exportLauncher.launch(TaskExchange.fileName(today()))
                    true
                }
                R.id.tasksImport -> {
                    importLauncher.launch(Unit)
                    true
                }
                else -> false
            }
        }

        adapter = TaskAdapter(
            onOpen = { showSheet(TaskSheet.forEdit(it, today())) },
            onToggle = { item ->
                book.setDone(item.id, !item.done)
                changed()
            },
            detailFor = { detailFor(it) },
        )
        binding.tasksList.layoutManager = LinearLayoutManager(this)
        binding.tasksList.adapter = adapter
        ItemTouchHelper(SwipeToDelete()).attachToRecyclerView(binding.tasksList)

        binding.tasksAddField.clipToOutline = true
        binding.tasksAddField.setOnClickListener {
            showSheet(TaskSheet.forNew(TaskBook.defaultDue(view, today()), today()))
        }

        binding.tasksNav.selectedItemId = navIdFor(view)
        binding.tasksNav.setOnItemSelectedListener { item ->
            view = viewForNav(item.itemId) ?: return@setOnItemSelectedListener false
            render()
            true
        }

        supportFragmentManager.setFragmentResultListener(TaskSheet.REQUEST_KEY, this) { _, result ->
            onSheetResult(result)
        }
        render()
    }

    override fun onPause() {
        super.onPause()
        binding.tasksTitle.resetGesture()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_VIEW, view.name)
    }

    /**
     * The hand-off. Sentinel starts in a fresh task (or a cleared one), so
     * the gesture always lands on the PIN pad, or straight in when no PIN
     * is set. The Tasks task is removed with it, so no Tasks card is left
     * in Recents beside the Sentinel one. Device testing on API 24, 30 and
     * 34 showed that removing the task does not stop Tor or end the
     * process. The list is not touched.
     */
    private fun openSentinel() {
        startActivity(
            Intent(this, TasksEntryActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        closeTask()
    }

    /** Removes the Tasks task on the hand-off. Tests replace it to record the call. */
    internal var closeTask: () -> Unit = { finishAndRemoveTask() }

    private fun showSheet(sheet: TaskSheet) {
        if (supportFragmentManager.findFragmentByTag(TaskSheet.TAG) != null) return
        sheet.show(supportFragmentManager, TaskSheet.TAG)
    }

    private fun onSheetResult(result: Bundle) {
        val id = result.getString(TaskSheet.ARG_ID)
        when (result.getString(TaskSheet.RESULT_ACTION)) {
            TaskSheet.ACTION_DELETE -> if (id != null) deleteWithUndo(id)
            TaskSheet.ACTION_SAVE -> {
                val title = result.getString(TaskSheet.ARG_TITLE) ?: return
                val due = result.getString(TaskSheet.ARG_DUE)
                val priority = Priority.fromWire(result.getString(TaskSheet.ARG_PRIORITY)) ?: Priority.MEDIUM
                if (id == null) {
                    book.add(
                        TaskItem(
                            id = TaskItem.newId(),
                            title = title,
                            done = false,
                            created = nowSeconds(),
                            due = due,
                            priority = priority,
                        )
                    )
                } else {
                    book.edit(id, title, due, priority)
                }
                changed()
            }
        }
    }

    private fun deleteWithUndo(id: String) {
        book.delete(id) ?: return
        changed()
        Snackbar.make(binding.tasksRoot, R.string.tasks_deleted, UNDO_MILLIS)
            .setAnchorView(binding.tasksNav)
            .setAction(R.string.tasks_undo) {
                if (book.undoDelete()) changed()
            }
            .show()
    }

    private fun clearCompleted() {
        val cleared = book.clearCompleted()
        if (cleared == 0) return
        changed()
        Snackbar.make(binding.tasksRoot, getString(R.string.tasks_cleared, cleared), Snackbar.LENGTH_SHORT)
            .setAnchorView(binding.tasksNav)
            .show()
    }

    /** Writes the list to the file the user picked. The list is read on the main thread, written off it. */
    internal fun exportTo(uri: Uri) {
        val snapshot = book.all
        val text = TaskExchange.export(snapshot, System.currentTimeMillis())
        lifecycleScope.launch {
            val written = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    } != null
                } catch (e: Exception) {
                    false
                }
            }
            if (written) {
                showMessage(resources.getQuantityString(R.plurals.tasks_exported, snapshot.size, snapshot.size))
            } else {
                showMessage(getString(R.string.tasks_export_failed))
            }
        }
    }

    /** Reads and checks the picked file off the main thread, then merges it into the list. */
    internal fun importFrom(uri: Uri) {
        lifecycleScope.launch {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { TaskExchange.read(it) }
                        ?.let { TaskExchange.parse(it) }
                } catch (e: Exception) {
                    null
                }
            }
            if (parsed == null) {
                showMessage(getString(R.string.tasks_import_failed))
                return@launch
            }
            val result = book.merge(parsed)
            if (result.added > 0) changed()
            showMessage(
                resources.getQuantityString(R.plurals.tasks_imported, result.added, result.added) + " " +
                    resources.getQuantityString(R.plurals.tasks_import_skipped, result.skipped, result.skipped)
            )
        }
    }

    private fun showMessage(text: String) {
        Snackbar.make(binding.tasksRoot, text, Snackbar.LENGTH_LONG)
            .setAnchorView(binding.tasksNav)
            .show()
    }

    private fun changed() {
        render()
        persist(store, book.all)
    }

    private fun render() {
        val today = today()
        val items = book.inView(view, today)
        adapter.submitList(items)
        binding.tasksViewName.setText(nameFor(view))
        val date = when (view) {
            TaskView.TODAY -> shortDate(today)
            TaskView.TOMORROW -> shortDate(TaskDays.plus(today, 1))
            else -> null
        }
        binding.tasksViewDate.text = date
        binding.tasksViewDate.visibility = if (date == null) View.GONE else View.VISIBLE
        val progress = TaskBook.progress(items)
        if (progress == null) {
            binding.tasksProgressText.visibility = View.GONE
            binding.tasksProgress.visibility = View.GONE
        } else {
            val (done, total) = progress
            binding.tasksProgressText.text = getString(R.string.tasks_progress, done, total)
            binding.tasksProgressText.visibility = View.VISIBLE
            binding.tasksProgress.visibility = View.VISIBLE
            binding.tasksProgress.setProgressCompat(done * 100 / total, false)
        }
        binding.tasksEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    /** Second line of a card: the due date when overdue, or in Upcoming. */
    private fun detailFor(item: TaskItem): String? {
        val due = item.due ?: return null
        val today = today()
        return when {
            TaskBook.isOverdue(item, today) -> getString(R.string.tasks_overdue, shortDate(due))
            view == TaskView.UPCOMING -> shortDate(due)
            else -> null
        }
    }

    private fun shortDate(day: String): String {
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEMMMd")
        return java.text.SimpleDateFormat(pattern, Locale.getDefault()).format(TaskDays.toCalendar(day).time)
    }

    private inner class SwipeToDelete : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val id = adapter.idAt(viewHolder.bindingAdapterPosition)
            if (id == null) {
                render()
                return
            }
            deleteWithUndo(id)
        }
    }

    companion object {
        private const val STATE_VIEW = "view"
        const val UNDO_MILLIS = 5_000

        /** One writer thread, so saves land in order and outlive the screen. */
        private val writer = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "tasks-writer").apply { isDaemon = true }
        }

        internal fun persist(store: TaskStore, snapshot: List<TaskItem>) {
            writer.execute {
                try {
                    store.save(snapshot)
                } catch (e: Exception) {
                    // The previous file stays intact (AtomicFile); the next edit retries.
                }
            }
        }

        /** Waits up to 10 seconds for queued saves (tests, and Erase before it deletes the list). */
        internal fun awaitWrites() {
            try {
                writer.submit {}.get(10, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                // Best effort: the caller goes on.
            }
        }

        fun today(): String = TaskDays.today()

        private fun nowSeconds(): Long = System.currentTimeMillis() / 1000 * 1000

        fun nameFor(view: TaskView): Int = when (view) {
            TaskView.TODAY -> R.string.tasks_view_today
            TaskView.TOMORROW -> R.string.tasks_view_tomorrow
            TaskView.UPCOMING -> R.string.tasks_view_upcoming
            TaskView.BACKLOG -> R.string.tasks_view_backlog
        }

        fun navIdFor(view: TaskView): Int = when (view) {
            TaskView.TODAY -> R.id.navToday
            TaskView.TOMORROW -> R.id.navTomorrow
            TaskView.UPCOMING -> R.id.navUpcoming
            TaskView.BACKLOG -> R.id.navBacklog
        }

        fun viewForNav(id: Int): TaskView? = when (id) {
            R.id.navToday -> TaskView.TODAY
            R.id.navTomorrow -> TaskView.TOMORROW
            R.id.navUpcoming -> TaskView.UPCOMING
            R.id.navBacklog -> TaskView.BACKLOG
            else -> null
        }
    }
}
