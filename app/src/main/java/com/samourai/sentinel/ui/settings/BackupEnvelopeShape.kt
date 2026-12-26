package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.util.ImportLimits
import org.json.JSONObject

/**
 * #825: shape-only check for a Sentinel backup envelope pasted into the
 * password field. Cheap string inspection on purpose: it runs from the
 * password watcher on Main, so it must not parse. It does not validate
 * the envelope - [ImportBackUpActivity.validatePayload] still does that
 * after the text is moved to the backup box.
 *
 * Whole field only: after dropping leading and trailing whitespace and
 * invisible characters (byte order mark, zero-width space and other
 * Unicode format characters, which a copied backup can carry), the text
 * must start with `{`, carry `"payload"`, and carry at least one
 * envelope marker (`format`, `time`, `version`, `external`). A
 * complete envelope ends with `}`. A tail-truncated envelope that lost
 * its closing `}` still counts, so it is moved and then reported
 * damaged. A password that merely looks like JSON
 * (`{"payload":"x"}`, or braces and quotes in ordinary text) stays a
 * password. Nothing here logs.
 */
internal fun looksLikeBackupEnvelope(text: String): Boolean =
    looksLikeBackupEnvelope(text as CharSequence)

/**
 * Same check on a slice of inserted text, without copying it first.
 * Text over the backup intake cap is judged from bounded windows at
 * its trimmed start and end (see [oversizedEnvelopeShape]), so a very
 * large paste is not scanned in full on Main.
 */
internal fun looksLikeBackupEnvelope(text: CharSequence): Boolean {
    val start = envelopeEdgeStart(text)
    val end = envelopeEdgeEnd(text, start)
    val length = end - start
    if (length < 2) return false
    if (text[start] != '{') return false
    if (length > ImportLimits.BACKUP_MAX_BYTES) {
        return oversizedEnvelopeShape(text, start, end)
    }
    val trimmed = text.subSequence(start, end).toString()
    if (!trimmed.contains("\"payload\"")) return false
    val hasMarker = trimmed.contains("\"format\"") ||
        trimmed.contains("\"time\"") ||
        trimmed.contains("\"version\"") ||
        trimmed.contains("\"external\"")
    if (!hasMarker) return false
    // Complete envelope, or a tail-truncated one whose top-level object
    // never closes, even when a nested object inside it already closed.
    return trimmed.endsWith("}") || topLevelObjectLeftOpen(trimmed)
}

/**
 * Window read at each trimmed end of text over the intake cap. Every
 * envelope Sentinel or a pairing writes keeps its keys within a few
 * hundred characters of one end: a current backup writes format,
 * version, time and the other small fields first and payload last, and
 * a pairing envelope writes payload first and version and external
 * after it.
 */
private const val OVERSIZED_ENVELOPE_WINDOW_CHARS = 16_384

/**
 * Shape check for text whose trimmed length is over the backup intake
 * cap. Such text is never imported: once moved, intake reports it too
 * large. So it only needs to be recognised, and that is decided from
 * the first and last [OVERSIZED_ENVELOPE_WINDOW_CHARS] characters of
 * the trimmed text: it counts when "payload" and one envelope marker
 * appear there. The closing brace is not checked, because telling a
 * tail-truncated envelope from a closed object followed by other text
 * needs a scan of the whole text. Either way the text is over the cap,
 * so moving it only changes the notice from damaged to too large.
 */
private fun oversizedEnvelopeShape(text: CharSequence, start: Int, end: Int): Boolean {
    val window = OVERSIZED_ENVELOPE_WINDOW_CHARS
    val headEnd = minOf(end, start + window)
    val tailStart = maxOf(start, end - window)
    fun inWindows(needle: String): Boolean =
        containsInRange(text, start, headEnd, needle) ||
            containsInRange(text, tailStart, end, needle)
    if (!inWindows("\"payload\"")) return false
    val hasMarker = inWindows("\"format\"") ||
        inWindows("\"time\"") ||
        inWindows("\"version\"") ||
        inWindows("\"external\"")
    if (!hasMarker) return false
    return true
}

/** True when [needle] occurs in text within [from, to). */
private fun containsInRange(text: CharSequence, from: Int, to: Int, needle: String): Boolean {
    val last = to - needle.length
    for (i in from..last) {
        var k = 0
        while (k < needle.length && text[i + k] == needle[k]) k++
        if (k == needle.length) return true
    }
    return false
}

private fun isEnvelopeEdge(c: Char): Boolean =
    c.isWhitespace() || Character.getType(c) == Character.FORMAT.toInt()

/** Index of the first character that [stripBackupEnvelopeEdges] keeps. */
private fun envelopeEdgeStart(text: CharSequence): Int {
    var start = 0
    while (start < text.length && isEnvelopeEdge(text[start])) start++
    return start
}

/** Index after the last character that [stripBackupEnvelopeEdges] keeps. */
private fun envelopeEdgeEnd(text: CharSequence, start: Int): Int {
    var end = text.length
    while (end > start && isEnvelopeEdge(text[end - 1])) end--
    return end
}

/**
 * True when the trimmed text is longer than the backup intake cap,
 * found from the edges without copying the text. Intake counts the
 * length after the same edge stripping, so text that is over the cap
 * only because of surrounding whitespace is not over it.
 */
internal fun backupEnvelopeOverIntakeCap(text: CharSequence): Boolean {
    if (text.length <= ImportLimits.BACKUP_MAX_BYTES) return false
    val start = envelopeEdgeStart(text)
    val end = envelopeEdgeEnd(text, start)
    return end - start > ImportLimits.BACKUP_MAX_BYTES
}

/**
 * True when the text starts an object that is never closed: scanning
 * outside strings, the brace depth never returns to zero. A nested
 * object that closed earlier does not count as the end. A complete
 * object followed by other text does close, so it is not truncated.
 * String contents and escaped quotes are skipped. Parse-free.
 */
private fun topLevelObjectLeftOpen(text: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> depth++
            '}', ']' -> {
                depth--
                if (depth <= 0) return false
            }
        }
    }
    return depth > 0
}

private val BASE64_TEXT = Regex("^[A-Za-z0-9+/]+={0,2}$")

/**
 * Structural check for a pairing envelope moved out of the password
 * field. Pairing envelopes are not checked by BackupCodec, so without
 * this an envelope-shaped password such as
 * {"external":true,"payload":"x"} would be armed as a pairing
 * envelope. A real pairing payload is the Base64 text written by
 * AESUtil: a 16 byte IV followed by whole 16 byte AES blocks. The
 * password itself is not needed. Paste, file pick and scan keep their
 * existing pairing classification.
 */
internal fun looksLikePairingCiphertext(json: JSONObject): Boolean {
    val payload = json.opt("payload") as? String ?: return false
    if (payload.length < 44 || payload.length % 4 != 0) return false
    if (!BASE64_TEXT.matches(payload)) return false
    val padding = payload.countTrailingPadding()
    val bytes = payload.length / 4 * 3 - padding
    return bytes >= 32 && bytes % 16 == 0
}

private fun String.countTrailingPadding(): Int {
    var n = 0
    var i = length - 1
    while (i >= 0 && this[i] == '=') {
        n++
        i--
    }
    return n
}

/**
 * Drops leading and trailing whitespace and invisible Unicode format
 * characters (byte order mark, zero-width space and similar). The local
 * JSON reader strips one leading byte order mark but not a zero-width
 * space, so text moved out of the password field is cleaned the same way
 * before it is validated. Nothing inside the text changes.
 */
internal fun stripBackupEnvelopeEdges(text: String): String =
    text.trim { it.isWhitespace() || Character.getType(it) == Character.FORMAT.toInt() }

/**
 * True when [text], after edge stripping, is a complete backup envelope:
 * it looks like one and its top level object closes with a closing brace.
 * A tail truncated envelope, such as one cut by the password field's 5000
 * character single line cap or by a keyboard that splits a long paste,
 * returns false.
 */
internal fun isCompleteBackupEnvelope(text: String): Boolean {
    val stripped = stripBackupEnvelopeEdges(text)
    if (!stripped.endsWith("}") || !looksLikeBackupEnvelope(stripped)) return false
    // Ending with "}" is not enough: a tail truncated envelope can end
    // at the closing brace of a nested object. The top level object must
    // close exactly at the end of the text.
    return topLevelObjectClosedAtEnd(stripped)
}

/**
 * True when the top level object of [text] closes at its last
 * character. Scanning skips string contents and escaped quotes. A
 * nested object that closed earlier leaves the depth above zero, and a
 * top level object that closed before other text ends earlier.
 */
private fun topLevelObjectClosedAtEnd(text: String): Boolean {
    if (text.isEmpty() || text[0] != '{') return false
    var depth = 0
    var inString = false
    var escaped = false
    for (i in text.indices) {
        val c = text[i]
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> depth++
            '}', ']' -> {
                depth--
                if (depth <= 0) return depth == 0 && i == text.length - 1
            }
        }
    }
    return false
}

/**
 * Shortest piece of a backup that clipboard recovery treats as a paste
 * piece. Typing adds one character at a time, so a typed "{" or a short
 * typed start of a password never reaches it.
 */
internal const val BACKUP_PASTE_PIECE_MIN_CHARS = 16

/**
 * How long after a backup is moved out of the password field later
 * multi-character chunks of the same split paste are still dropped.
 */
internal const val BACKUP_PASTE_BURST_MS = 500L

/**
 * True when [text] is long enough, and shaped enough, to be a piece of a
 * pasted backup. The password field checks this before it reads the
 * clipboard, so ordinary typing never reads the clipboard. A piece
 * counts when it holds envelope JSON punctuation (`":`, `:"` or
 * `",`), or is a run of payload Base64 (which can carry the backslash
 * of an escaped solidus) of at least
 * [BACKUP_PASTE_PIECE_MIN_CHARS] characters.
 */
internal fun mayBeCutBackupPastePiece(text: CharSequence): Boolean {
    val start = envelopeEdgeStart(text)
    val end = envelopeEdgeEnd(text, start)
    val length = end - start
    if (length < BACKUP_PASTE_PIECE_MIN_CHARS) return false
    // JSON punctuation of an envelope: a key separator, a key and value
    // separator, or a comma between members.
    if (containsInRange(text, start, end, "\":")) return true
    if (containsInRange(text, start, end, ":\"")) return true
    if (containsInRange(text, start, end, "\",")) return true
    for (i in start until end) {
        val c = text[i]
        val base64 = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '+' || c == '/' || c == '=' || c == '\\'
        if (!base64) return false
    }
    return true
}

/**
 * True when [next] continues [piece] inside [backup]: [piece] occurs in
 * [backup] and [next] is the text that follows one of its occurrences.
 * Used to drop later chunks of a split paste after the backup was moved.
 */
internal fun continuesBackupPiece(backup: String, piece: String, next: String): Boolean {
    if (piece.isEmpty() || next.isEmpty()) return false
    var from = 0
    while (true) {
        val at = backup.indexOf(piece, from)
        if (at < 0) return false
        if (backup.startsWith(next, at + piece.length)) return true
        from = at + 1
    }
}

/**
 * True when [text] could be a piece of a backup envelope: the envelope
 * itself or a tail truncated start of one, a piece cut from inside its
 * JSON, or a run of payload Base64. Ordinary passwords do not match
 * unless they contain JSON punctuation.
 */
internal fun looksLikeBackupFragment(text: String): Boolean {
    val stripped = stripBackupEnvelopeEdges(text)
    if (stripped.isEmpty()) return false
    if (looksLikeBackupEnvelope(stripped)) return true
    if (stripped[0] == '{' || stripped[0] == '"') return true
    if (stripped.contains("\":\"")) return true
    if (stripped.length < 16) return false
    return stripped.all { c ->
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '+' || c == '/' || c == '=' || c == '"' || c == '}' || c == ','
    }
}

/**
 * The clipboard backup to import instead of [candidate], or null to keep
 * [candidate].
 *
 * Keyboards can truncate or split a long paste, and the password field
 * cuts inserted text at 5000 characters, while the clipboard still holds
 * the whole backup. When [clipboard] is a complete backup envelope and
 * [candidate] is a strict piece of it (a prefix, or a chunk from inside
 * it) that looks like backup text, the whole clipboard backup is
 * returned with its true length. A candidate that is already the whole
 * clipboard text, a clipboard that is not a complete backup, and text
 * that is not part of the clipboard backup return null, so a genuinely
 * truncated backup is still reported damaged and ordinary passwords are
 * left alone. Nothing here logs.
 */
internal fun clipboardBackupForPasswordCandidate(candidate: String, clipboard: String?): String? {
    if (clipboard.isNullOrEmpty()) return null
    val clip = stripBackupEnvelopeEdges(clipboard)
    if (!isCompleteBackupEnvelope(clip)) return null
    val cand = stripBackupEnvelopeEdges(candidate)
    if (cand.isEmpty() || cand == clip) return null
    if (cand.length >= clip.length) return null
    // A prefix shorter than a paste piece, such as a typed "{", is not
    // treated as a cut paste.
    val isPrefix = cand.length >= BACKUP_PASTE_PIECE_MIN_CHARS && clip.startsWith(cand)
    // A chunk from inside the envelope can hold JSON punctuation such
    // as ':' or '{', so a contained chunk is judged by length only.
    val isChunk = cand.length >= 16 && clip.contains(cand)
    if (!isChunk && !looksLikeBackupFragment(cand)) return null
    if (!isPrefix && !isChunk) return null
    return clip
}
