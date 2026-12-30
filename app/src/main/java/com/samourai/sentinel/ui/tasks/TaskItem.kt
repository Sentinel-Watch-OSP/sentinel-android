package com.samourai.sentinel.ui.tasks

import java.util.Calendar
import java.util.UUID

enum class Priority(val wire: String, val rank: Int) {
    HIGH("high", 0),
    MEDIUM("medium", 1),
    LOW("low", 2);

    companion object {
        fun fromWire(value: String?): Priority? = values().firstOrNull { it.wire == value }
    }
}

/** The four day-based views of the Tasks screen. */
enum class TaskView { TODAY, TOMORROW, UPCOMING, BACKLOG }

/**
 * One to-do item. [due] is a local calendar day as `YYYY-MM-DD`, or null
 * for Backlog. [created] is epoch milliseconds (written as ISO 8601 UTC).
 */
data class TaskItem(
    val id: String,
    val title: String,
    val done: Boolean,
    val created: Long,
    val due: String?,
    val priority: Priority,
) {
    companion object {
        const val MAX_TITLE = 200

        /** Trims, turns line breaks into spaces and caps the length. Null when nothing is left. */
        fun cleanTitle(raw: String): String? {
            val oneLine = raw.replace(Regex("[\\r\\n]+"), " ").trim()
            if (oneLine.isEmpty()) return null
            return if (oneLine.length > MAX_TITLE) oneLine.substring(0, MAX_TITLE).trim() else oneLine
        }

        fun newId(): String = UUID.randomUUID().toString()
    }
}

/**
 * A local calendar day as `YYYY-MM-DD`. ISO days compare correctly as
 * strings, which keeps the view filters free of java.time (API 26+).
 */
object TaskDays {
    private val DAY = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    fun isDay(value: String?): Boolean = value != null && DAY.matches(value)

    /** [isDay] and a date that exists: 2026-02-30 is not one. */
    fun isRealDay(value: String?): Boolean {
        if (!isDay(value)) return false
        val parts = value!!.split("-").map { it.toInt() }
        val calendar = Calendar.getInstance().apply {
            clear()
            isLenient = false
            set(parts[0], parts[1] - 1, parts[2])
        }
        return try {
            calendar.timeInMillis
            true
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    fun of(calendar: Calendar): String = String.format(
        java.util.Locale.ROOT,
        "%04d-%02d-%02d",
        calendar.get(Calendar.YEAR),
        calendar.get(Calendar.MONTH) + 1,
        calendar.get(Calendar.DAY_OF_MONTH),
    )

    /** [day] moved by [days] calendar days, in the default time zone. */
    fun plus(day: String, days: Int): String {
        val calendar = toCalendar(day)
        calendar.add(Calendar.DAY_OF_MONTH, days)
        return of(calendar)
    }

    fun toCalendar(day: String): Calendar {
        val parts = day.split("-")
        return Calendar.getInstance().apply {
            clear()
            set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt())
        }
    }

    fun today(nowMillis: Long = System.currentTimeMillis()): String =
        of(Calendar.getInstance().apply { timeInMillis = nowMillis })
}
