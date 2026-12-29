package com.samourai.sentinel.ui.tasks

import android.content.Context
import android.util.AtomicFile
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The to-do list on disk: one app-private file, separate from the wallet
 * prefs, the payload files and the Sentinel backup. Written whole through
 * [AtomicFile], so a crash mid-write leaves the previous list.
 *
 * The file uses the version 1 task format (`version`, `tasks`, and per
 * task `id`, `title`, `done`, `created`, `due`, `priority`).
 */
class TaskStore(private val file: File) {

    private val atomic = AtomicFile(file)

    /** The stored list, or an empty one when there is no file or it can't be read. */
    @Synchronized
    fun load(): List<TaskItem> {
        if (!file.exists() && !File(file.path + BACKUP_SUFFIX).exists()) return emptyList()
        return try {
            decode(String(atomic.readFully(), Charsets.UTF_8))
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun save(items: List<TaskItem>) {
        file.parentFile?.mkdirs()
        val bytes = encode(items).toByteArray(Charsets.UTF_8)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }

    /** True when there is at least one task stored. */
    fun hasItems(): Boolean = load().isNotEmpty()

    @Synchronized
    fun delete() {
        atomic.delete()
    }

    companion object {
        const val VERSION = 1
        const val FILE_NAME = "tasks.json"

        // Android AtomicFile: .bak on older releases, .new from Android 11.
        internal const val BACKUP_SUFFIX = ".bak"
        internal const val NEW_SUFFIX = ".new"
        internal val ATOMIC_SUFFIXES = listOf(BACKUP_SUFFIX, NEW_SUFFIX)

        fun forApp(context: Context): TaskStore =
            TaskStore(File(context.applicationContext.filesDir, FILE_NAME))

        /** [exportedAt] (epoch milliseconds) adds the `exported` field of an export file. */
        fun encode(items: List<TaskItem>, exportedAt: Long? = null): String {
            val tasks = JSONArray()
            items.forEach { tasks.put(toJson(it)) }
            val root = JSONObject().put("version", VERSION)
            if (exportedAt != null) root.put("exported", formatInstant(exportedAt))
            return root.put("tasks", tasks).toString()
        }

        fun toJson(item: TaskItem): JSONObject = JSONObject()
            .put("id", item.id)
            .put("title", item.title)
            .put("done", item.done)
            .put("created", formatInstant(item.created))
            .put("due", item.due ?: JSONObject.NULL)
            .put("priority", item.priority.wire)

        /**
         * Reads the app's own file. Tasks that don't fit the format are
         * dropped one by one; a file with another version reads as empty.
         */
        fun decode(text: String): List<TaskItem> {
            // The bounded parser (#567): a file is never trusted to be shallow.
            val root = SafeJson.parseObject(text, JsonSource.LOCAL)
            if (root.optInt("version", -1) != VERSION) return emptyList()
            val tasks = root.optJSONArray("tasks") ?: return emptyList()
            val seen = HashSet<String>()
            val out = ArrayList<TaskItem>(tasks.length())
            for (i in 0 until tasks.length()) {
                val item = tasks.optJSONObject(i)?.let { fromJson(it) } ?: continue
                if (seen.add(item.id)) out.add(item)
            }
            return out
        }

        fun fromJson(json: JSONObject): TaskItem? {
            val id = json.opt("id") as? String ?: return null
            val title = (json.opt("title") as? String)?.let { TaskItem.cleanTitle(it) } ?: return null
            val done = json.opt("done") as? Boolean ?: return null
            val created = (json.opt("created") as? String)?.let { parseInstant(it) } ?: return null
            val due = when (val raw = json.opt("due")) {
                null, JSONObject.NULL -> null
                is String -> if (TaskDays.isDay(raw)) raw else return null
                else -> return null
            }
            val priority = when (val raw = json.opt("priority")) {
                null, JSONObject.NULL -> Priority.MEDIUM
                is String -> Priority.fromWire(raw) ?: return null
                else -> return null
            }
            return TaskItem(id, title, done, created, due, priority)
        }

        private fun utc(pattern: String) = SimpleDateFormat(pattern, Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }

        fun formatInstant(millis: Long): String = utc("yyyy-MM-dd'T'HH:mm:ss'Z'").format(Date(millis))

        /** ISO 8601 UTC with a trailing Z, with or without milliseconds. */
        fun parseInstant(value: String): Long? {
            if (!value.endsWith("Z")) return null
            for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")) {
                try {
                    val format = utc(pattern)
                    val position = java.text.ParsePosition(0)
                    val date = format.parse(value, position)
                    if (date != null && position.index == value.length) return date.time
                } catch (e: ParseException) {
                }
            }
            return null
        }
    }
}
