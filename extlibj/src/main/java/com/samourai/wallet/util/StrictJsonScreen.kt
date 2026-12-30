package com.samourai.wallet.util

import org.json.JSONArray
import org.json.JSONObject

/**
 * #567 / #575. The iterative pre-scan every untrusted JSON string passes
 * before org.json sees it, shared by the app (com.samourai.sentinel.helpers.SafeJson)
 * and by the parse sites in this library.
 *
 * Android's org.json walks nested `[` / `{` by recursion with no depth
 * limit, so a few kilobytes of brackets throws [StackOverflowError], an
 * [Error] that every `catch (Exception)` lets through. The pass here is one
 * loop with an explicit stack. It accepts only strict RFC 8259 (no comments,
 * no single quotes, no bare words other than true, false and null, no '='
 * or ';', no closer at depth 0, no unclosed value, no trailing text), caps
 * the depth, and caps the number of values so a flat `[{},{},...]` cannot
 * build millions of objects. A refusal is [Rejected], thrown before any
 * parser runs.
 */
object StrictJsonScreen {

    /** Same depth as the app's SafeJson.MAX_JSON_DEPTH. */
    const val DEFAULT_MAX_DEPTH = 32

    /** Same count as the app's SafeJson.MAX_JSON_VALUES. */
    const val DEFAULT_MAX_VALUES = 200_000

    /** Largest document a library parse site accepts by default. */
    const val DEFAULT_MAX_CHARS = 1_000_000

    /**
     * Largest backup envelope (the backup file itself). Matches the app's
     * paste/scan backup intake cap (ImportLimits.BACKUP_MAX_BYTES).
     */
    const val BACKUP_MAX_CHARS = 5_000_000

    /** Why a document was refused. */
    enum class Reason { SIZE, DEPTH, VALUES, SYNTAX, PARSER_OVERFLOW }

    /**
     * Thrown with no cause, before org.json runs. It extends
     * [IllegalArgumentException] so the library's existing narrow catches
     * do not change meaning; callers that need a [org.json.JSONException]
     * map it.
     */
    class Rejected(val reason: Reason) : IllegalArgumentException("JSON refused: $reason")

    /**
     * Throws [Rejected] unless [text] is one strict RFC 8259 value no
     * longer than [maxChars], at most [maxDepth] containers deep, with at
     * most [maxValues] values (keys count as values).
     */
    @JvmStatic
    @JvmOverloads
    fun check(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxValues: Int = DEFAULT_MAX_VALUES,
    ) {
        require(maxChars > 0 && maxDepth > 0 && maxValues > 0) { "limits must be positive" }
        if (text.length > maxChars) throw Rejected(Reason.SIZE)
        Scan(text, maxDepth, maxValues).check()
    }

    /**
     * [check], then org.json. The [StackOverflowError] catch is a backstop
     * only: a document that passed [check] is at most [maxDepth] deep.
     */
    @JvmStatic
    @JvmOverloads
    fun parseObject(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxValues: Int = DEFAULT_MAX_VALUES,
    ): JSONObject {
        check(text, maxChars, maxDepth, maxValues)
        try {
            return JSONObject(text)
        } catch (overflow: StackOverflowError) {
            throw Rejected(Reason.PARSER_OVERFLOW)
        }
    }

    /** As [parseObject], for a top-level array. */
    @JvmStatic
    @JvmOverloads
    fun parseArray(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxValues: Int = DEFAULT_MAX_VALUES,
    ): JSONArray {
        check(text, maxChars, maxDepth, maxValues)
        try {
            return JSONArray(text)
        } catch (overflow: StackOverflowError) {
            throw Rejected(Reason.PARSER_OVERFLOW)
        }
    }

    /**
     * One value, then nothing but whitespace. Containers are an explicit
     * stack so a 100,000-deep document cannot overflow this pass. Strings
     * are double-quoted only, and a backslash escapes one character: `\"`
     * stays in the string, `\\` followed by a quote ends it, and `\u0022`
     * is a character inside the string rather than a closer.
     */
    private class Scan(
        private val text: String,
        private val maxDepth: Int,
        private val maxValues: Int,
    ) {
        private var i = 0
        private var values = 0
        private val stack = ArrayDeque<Frame>()

        fun check() {
            var started = false
            var need = Need.VALUE
            while (true) {
                skipWs()
                if (i >= text.length) {
                    if (started && need == Need.AFTER && stack.isEmpty()) return
                    syntax()
                }
                val c = text[i]
                when (need) {
                    Need.VALUE, Need.VALUE_OR_END -> {
                        if (need == Need.VALUE_OR_END && c == ']') {
                            i++
                            close(Frame.ARRAY)
                            need = Need.AFTER
                            continue
                        }
                        if (c == '}' || c == ']') syntax()
                        started = true
                        when (c) {
                            '{' -> {
                                open(Frame.OBJECT)
                                need = Need.KEY_OR_END
                            }
                            '[' -> {
                                open(Frame.ARRAY)
                                need = Need.VALUE_OR_END
                            }
                            '"' -> {
                                string()
                                count()
                                need = Need.AFTER
                            }
                            else -> {
                                literal()
                                count()
                                need = Need.AFTER
                            }
                        }
                    }
                    Need.KEY_OR_END, Need.KEY -> {
                        if (need == Need.KEY_OR_END && c == '}') {
                            i++
                            close(Frame.OBJECT)
                            need = Need.AFTER
                            continue
                        }
                        if (c != '"') syntax()
                        string()
                        count()
                        need = Need.COLON
                    }
                    Need.COLON -> {
                        if (c != ':') syntax()
                        i++
                        need = Need.VALUE
                    }
                    Need.AFTER -> {
                        if (stack.isEmpty()) syntax()
                        when (stack.last()) {
                            Frame.ARRAY -> when (c) {
                                ']' -> {
                                    i++
                                    close(Frame.ARRAY)
                                }
                                ',' -> {
                                    i++
                                    need = Need.VALUE
                                }
                                else -> syntax()
                            }
                            Frame.OBJECT -> when (c) {
                                '}' -> {
                                    i++
                                    close(Frame.OBJECT)
                                }
                                ',' -> {
                                    i++
                                    need = Need.KEY
                                }
                                else -> syntax()
                            }
                        }
                    }
                }
            }
        }

        private fun open(frame: Frame) {
            if (stack.size + 1 > maxDepth) throw Rejected(Reason.DEPTH)
            i++
            count()
            stack.addLast(frame)
        }

        private fun close(expected: Frame) {
            if (stack.isEmpty() || stack.removeLast() != expected) syntax()
        }

        private fun count() {
            values++
            if (values > maxValues) throw Rejected(Reason.VALUES)
        }

        private fun string() {
            if (i >= text.length || text[i] != '"') syntax()
            i++
            while (i < text.length) {
                val c = text[i++]
                when {
                    c == '"' -> return
                    c == '\\' -> escape()
                    c < ' ' -> syntax()
                }
            }
            syntax()
        }

        private fun escape() {
            if (i >= text.length) syntax()
            when (text[i++]) {
                '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                'u' -> {
                    repeat(4) {
                        if (i >= text.length || text[i] !in HEX) syntax()
                        i++
                    }
                }
                else -> syntax()
            }
        }

        private fun literal() {
            val c = text[i]
            if (c == '-' || c.isAsciiDigit()) {
                number()
                return
            }
            if (!c.isLetter()) syntax()
            val start = i
            while (i < text.length && text[i].isLetter()) i++
            when (text.substring(start, i)) {
                "true", "false", "null" -> Unit
                else -> syntax()
            }
        }

        private fun number() {
            if (text[i] == '-') {
                i++
                if (i >= text.length || !text[i].isAsciiDigit()) syntax()
            }
            if (i >= text.length || !text[i].isAsciiDigit()) syntax()
            if (text[i] == '0') {
                i++
                if (i < text.length && text[i].isAsciiDigit()) syntax()
            } else {
                while (i < text.length && text[i].isAsciiDigit()) i++
            }
            if (i < text.length && text[i] == '.') {
                i++
                if (i >= text.length || !text[i].isAsciiDigit()) syntax()
                while (i < text.length && text[i].isAsciiDigit()) i++
            }
            if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
                i++
                if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
                if (i >= text.length || !text[i].isAsciiDigit()) syntax()
                while (i < text.length && text[i].isAsciiDigit()) i++
            }
        }

        private fun skipWs() {
            while (i < text.length && text[i].isJsonWs()) i++
        }

        private fun syntax(): Nothing = throw Rejected(Reason.SYNTAX)

        private enum class Frame { OBJECT, ARRAY }

        private enum class Need { VALUE, VALUE_OR_END, KEY, KEY_OR_END, COLON, AFTER }

        private companion object {
            val HEX = "0123456789abcdefABCDEF".toSet()
        }
    }
}

private fun Char.isJsonWs(): Boolean = this == ' ' || this == '\t' || this == '\n' || this == '\r'

/** RFC 8259 digits. [Char.isDigit] is true for Arabic-Indic digits too. */
private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
