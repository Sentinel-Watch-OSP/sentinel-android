package com.samourai.sentinel.ui.tasks

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Export and import of the to-do list as a JSON file (format version 1).
 * The file carries only tasks: no app name, package, version or device
 * detail, and neither does its name or MIME type.
 */
object TaskExchange {

    const val MAX_BYTES = 1_000_000
    const val MAX_TASKS = 2_000
    const val MIME_JSON = "application/json"
    val IMPORT_MIME_TYPES = arrayOf("application/json", "text/plain")

    private val UUID = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )

    /** `tasks-export-YYYY-MM-DD.json`, with the local date. */
    fun fileName(day: String): String = "tasks-export-$day.json"

    fun export(items: List<TaskItem>, nowMillis: Long): String =
        TaskStore.encode(items, exportedAt = nowMillis)

    /**
     * Reads at most [MAX_BYTES] and decodes strict UTF-8. Null when the
     * stream is longer or is not valid UTF-8.
     */
    fun read(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            buffer.write(chunk, 0, n)
            if (buffer.size() > MAX_BYTES) return null
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(buffer.toByteArray()))
                .toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }

    /**
     * The tasks in a version 1 file, or null when the file is rejected
     * whole: not valid JSON, `version` not 1, over 1 MB or 2,000 tasks,
     * or any task with a missing field or a value of the wrong type or
     * format. Unknown fields are ignored. `exported` is ignored. Line
     * breaks in a title become spaces.
     */
    fun parse(text: String): List<TaskItem>? {
        if (text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return null
        return try {
            val root = SafeJson.parseObject(text, JsonSource.LOCAL, maxChars = MAX_BYTES)
            val version = root.opt("version")
            if ((version !is Int && version !is Long) || (version as Number).toLong() != 1L) return null
            val array = root.opt("tasks") as? org.json.JSONArray ?: return null
            if (array.length() > MAX_TASKS) return null
            val seen = HashSet<String>()
            val out = ArrayList<TaskItem>(array.length())
            for (i in 0 until array.length()) {
                val item = parseTask(array.opt(i) as? JSONObject ?: return null) ?: return null
                if (!seen.add(item.id)) return null
                out.add(item)
            }
            out
        } catch (e: org.json.JSONException) {
            null
        }
    }

    private fun parseTask(json: JSONObject): TaskItem? {
        val id = json.opt("id") as? String ?: return null
        if (!UUID.matches(id)) return null
        val title = (json.opt("title") as? String)
            ?.replace(Regex("[\\r\\n]+"), " ")?.trim() ?: return null
        if (title.isEmpty() || title.length > TaskItem.MAX_TITLE) return null
        val done = json.opt("done") as? Boolean ?: return null
        val created = (json.opt("created") as? String)?.let { TaskStore.parseInstant(it) } ?: return null
        val due = when (val raw = json.opt("due")) {
            null, JSONObject.NULL -> null
            is String -> if (TaskDays.isRealDay(raw)) raw else return null
            else -> return null
        }
        val priority = when (val raw = json.opt("priority")) {
            null -> Priority.MEDIUM
            is String -> Priority.fromWire(raw) ?: return null
            else -> return null
        }
        return TaskItem(id, title, done, created, due, priority)
    }

    /**
     * `ACTION_CREATE_DOCUMENT` for `application/json`, with the suggested
     * file name as the input. No storage permission, no FileProvider and
     * no share sheet are involved.
     */
    class CreateFile : ActivityResultContract<String, Uri?>() {
        override fun createIntent(context: Context, input: String): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(MIME_JSON)
                .putExtra(Intent.EXTRA_TITLE, input)

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == android.app.Activity.RESULT_OK) intent?.data else null
    }

    /** `ACTION_OPEN_DOCUMENT` accepting `application/json` and `text/plain`. */
    class OpenFile : ActivityResultContract<Unit, Uri?>() {
        override fun createIntent(context: Context, input: Unit): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, IMPORT_MIME_TYPES)

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == android.app.Activity.RESULT_OK) intent?.data else null
    }
}
