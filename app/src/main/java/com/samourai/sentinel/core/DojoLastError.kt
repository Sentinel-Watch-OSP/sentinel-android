package com.samourai.sentinel.core

import com.samourai.sentinel.util.ImportTooLargeException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * #782: the last Dojo failure, for the pairing details sheet.
 *
 * Kept in memory only. A successful contact clears it. Resetting
 * reachability (a Tor recovery, a liveness check, Tor stopping) does
 * not: the sheet can still explain the failure that turned the row
 * amber or red. A pairing change forgets it, because that failure
 * belonged to the previous node.
 *
 * What is stored is a layer, a redacted endpoint path, a closed-set
 * result, and the time. Exception text is never stored. A query
 * string, an onion host, an xpub, an address, a txid, or a token
 * cannot appear in the line or in the text the copy action uses.
 * Street mode does not add a second line: this one never carries a
 * balance or an address.
 */
internal enum class DojoFailureLayer {
    /** The request never reached the Dojo. */
    TOR,

    /** An HTTP status came back. The Dojo answered and refused. */
    DOJO,

    /** Failed on the device before sending, or the reply could not be read. */
    APP,
}

internal data class DojoLastError(
    val layer: DojoFailureLayer,
    /** A reply arrived, or a body was started, and the app could not read it. */
    val unreadable: Boolean,
    val path: String,
    val result: String,
    val atMillis: Long,
)

internal data class ClassifiedDojoFailure(
    val layer: DojoFailureLayer,
    val unreadable: Boolean,
    val result: String,
)

/**
 * Endpoint names the Dojo client actually calls. Any other path
 * segment is replaced, so an xpub, an address, a txid, a token, or
 * a balance cannot ride along in the path.
 */
private val PATH_TOKENS = setOf(
    "v2",
    "test",
    "fees",
    "wallet",
    "xpub",
    "auth",
    "login",
    "refresh",
    "tx",
    "HEX",
    "hex",
    "pushtx",
    "txs",
    "seen",
    "import",
    "status",
    "support",
    "rescan",
)

private val SAFE_RESULT = Regex(
    "^[A-Za-z][A-Za-z0-9]{0,40}( \\([a-z ]{1,40}\\))?$|^[1-5][0-9]{2}( \\([a-z ]{1,40}\\))?$",
)

private val UNSAFE_LINE = listOf(
    Regex("(?i)\\.onion"),
    Regex("(?i)\\b(xpub|ypub|zpub|tpub|upub|vpub)[1-9A-HJ-NP-Za-km-z]{20,}"),
    Regex("\\b[0-9a-fA-F]{32,}\\b"),
    Regex("(?i)\\b(?:bcrt1|bc1|tb1)[qpzry9x8gf2tvdw0s3jn54khce6mua7l]{8,}"),
    Regex("[?&=]"),
    Regex("(?i)\\b(at|apikey|access_token|refresh_token)\\b"),
    Regex("\\b[13mn2][1-9A-HJ-NP-Za-km-z]{25,34}\\b"),
    Regex("\\d{8,}"),
    Regex("(?i)\\b(sats|btc|bitcoin)\\b"),
)

internal object DojoLastErrorFormat {
    /**
     * The line the sheet shows and the copy action puts on the
     * clipboard. Null when there is no failure to show. The same
     * text either way: copy never falls back to an exception.
     */
    fun line(error: DojoLastError?, zone: TimeZone = TimeZone.getDefault()): String? {
        error ?: return null
        val layer = when (error.layer) {
            DojoFailureLayer.TOR -> "Tor: request never reached the Dojo"
            DojoFailureLayer.DOJO -> "Dojo: the Dojo answered and refused"
            DojoFailureLayer.APP -> if (error.unreadable) {
                "App: could not read the reply"
            } else {
                "App: failed on this device before sending"
            }
        }
        val path = redactDojoPath(error.path)
        val result = sanitizeResult(error.result)
        val text = "$layer \u00b7 $path \u00b7 $result \u00b7 ${localTime(error.atMillis, zone)}"
        return if (lineIsSafe(text)) text else "Last error withheld"
    }

    fun localTime(atMillis: Long, zone: TimeZone): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        fmt.timeZone = zone
        return fmt.format(Date(atMillis))
    }
}

internal fun lineIsSafe(line: String): Boolean = UNSAFE_LINE.none { it.containsMatchIn(line) }

internal fun sanitizeResult(result: String): String =
    if (SAFE_RESULT.matches(result)) result else "error"

/** Stored and shown paths stay within this many characters. */
internal const val REDACTED_PATH_MAX_CHARS = 256

/** Appended when a redacted path is longer than [REDACTED_PATH_MAX_CHARS]. */
private const val PATH_CUT = "\u2026"

/**
 * Path only. The host, the query, and the fragment are dropped.
 * A segment that is not a known endpoint name becomes an ellipsis.
 * The result is at most [REDACTED_PATH_MAX_CHARS] characters. A longer
 * path keeps a prefix and ends with [PATH_CUT].
 */
internal fun redactDojoPath(raw: String?): String {
    val path = extractPath(raw)
    val redacted = path.split('/').joinToString("/") { segment ->
        when {
            segment.isEmpty() -> ""
            segment in PATH_TOKENS -> segment
            else -> "\u2026"
        }
    }
    val withSlash = if (redacted.startsWith("/")) redacted else "/$redacted"
    val parts = withSlash.split('/')
    val clean = parts.all { it.isEmpty() || it == "\u2026" || it in PATH_TOKENS }
    val full = if (clean && lineIsSafe(withSlash)) withSlash else "/"
    return capRedactedPath(full)
}

private fun capRedactedPath(path: String): String {
    if (path.length <= REDACTED_PATH_MAX_CHARS) return path
    val room = REDACTED_PATH_MAX_CHARS - PATH_CUT.length
    val head = path.substring(0, room)
    val slash = head.lastIndexOf('/')
    val kept = if (slash >= 1) head.substring(0, slash) else head
    val capped = kept + PATH_CUT
    return if (capped.length <= REDACTED_PATH_MAX_CHARS && lineIsSafe(capped)) capped else "/"
}

private fun extractPath(raw: String?): String {
    if (raw.isNullOrBlank()) return "/"
    val trimmed = raw.trim()
    val path = if ("://" in trimmed || trimmed.startsWith("//")) {
        // URI parsing can fail on a broken URL. An Error is not a
        // bad URL, and a cancellation must not be turned into "/".
        val parsed = try {
            URI(trimmed).rawPath
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            return "/"
        }
        parsed ?: return "/"
    } else {
        trimmed
    }
    val bare = path.substringBefore('?').substringBefore('#')
    if (bare.isEmpty() || bare.contains("://") || bare.contains(".onion", ignoreCase = true)) {
        return "/"
    }
    return if (bare.startsWith("/")) bare else "/$bare"
}

/** An HTTP status came back. The reason is chosen from the code, not from the body text. */
internal fun classifyDojoHttp(
    code: Int,
    errorEnvelope: Boolean,
    tokenExpired: Boolean,
): ClassifiedDojoFailure {
    val reason = when {
        tokenExpired && code == 401 -> "token expired"
        code == 401 || code == 403 -> "access denied"
        code == 404 -> "not found"
        code == 408 || code == 504 -> "timeout"
        code == 429 -> "rate limited"
        code in 500..599 -> "server error"
        errorEnvelope -> "error response"
        else -> null
    }
    val shown = if (code in 100..599) code.toString() else "error"
    val result = if (reason == null) shown else "$shown ($reason)"
    return ClassifiedDojoFailure(DojoFailureLayer.DOJO, unreadable = false, result = result)
}

/**
 * No HTTP status. Tor when the request never got an answer from the
 * Dojo. App when the device failed before sending, or the reply could
 * not be read. The result is an exception class from a fixed list,
 * plus a short reason. The exception message is not copied: it can
 * carry the onion host.
 */
internal fun classifyDojoThrowable(
    error: Throwable,
    unreadableReply: Boolean = false,
): ClassifiedDojoFailure {
    val chain = causeChain(error)
    if (unreadableReply || chain.any { it.isUnreadable() }) {
        val source = chain.firstOrNull { it.isUnreadable() } ?: error
        return app(unreadable = true, failureLabel(source), "could not read the reply")
    }
    if (chain.any { it is SSLPeerUnverifiedException }) {
        return app(false, "SSLPeerUnverifiedException", "failed before sending")
    }
    chain.firstOrNull { it is ConnectException }?.let {
        return tor(failureLabel(it), "connect failed")
    }
    if (chain.any { it is UnknownHostException }) {
        return tor("UnknownHostException", "could not resolve the host")
    }
    chain.firstOrNull { it is NoRouteToHostException }?.let {
        return tor(failureLabel(it), "no route")
    }
    if (chain.any { isSocksFailure(it) }) {
        return tor("SocketException", "onion unreachable")
    }
    val timeout = chain.firstOrNull { isTimeout(it) }
    if (timeout != null) {
        val reason = if (chain.any { isTimeout(it) && isConnectTimeout(it) }) {
            "connect timeout"
        } else {
            "timeout"
        }
        return tor(failureLabel(timeout), reason)
    }
    chain.firstOrNull { it is SSLHandshakeException || it is SSLException }?.let {
        return tor(failureLabel(it), "handshake failed")
    }
    chain.firstOrNull { it is SocketException }?.let { socket ->
        val reason = socketReason(socket)
        return if (reason == null) {
            ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketException")
        } else {
            tor("SocketException", reason)
        }
    }
    if (chain.any { it is IOException }) {
        val io = chain.first { it is IOException }
        return ClassifiedDojoFailure(DojoFailureLayer.TOR, false, failureLabel(io))
    }
    return app(false, failureLabel(error), "failed before sending")
}

private fun app(unreadable: Boolean, label: String, reason: String) =
    ClassifiedDojoFailure(DojoFailureLayer.APP, unreadable, "$label ($reason)")

private fun tor(label: String, reason: String) =
    ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "$label ($reason)")

/**
 * Fixed labels. [Throwable.javaClass] is not used: a renamed or
 * crafted class must not become the text on screen.
 */
internal fun failureLabel(error: Throwable): String = when (error) {
    is SocketTimeoutException -> "SocketTimeoutException"
    is ConnectException -> "ConnectException"
    is NoRouteToHostException -> "NoRouteToHostException"
    is UnknownHostException -> "UnknownHostException"
    is SSLHandshakeException -> "SSLHandshakeException"
    is SSLPeerUnverifiedException -> "SSLPeerUnverifiedException"
    is SSLException -> "SSLException"
    is EOFException -> "EOFException"
    is InterruptedIOException -> "InterruptedIOException"
    is ProtocolException -> "ProtocolException"
    is SocketException -> "SocketException"
    is ImportTooLargeException -> "ImportTooLargeException"
    is IOException -> "IOException"
    is IllegalArgumentException -> "IllegalArgumentException"
    is IllegalStateException -> "IllegalStateException"
    is SecurityException -> "SecurityException"
    else -> "error"
}

private fun Throwable.isUnreadable(): Boolean =
    this is ProtocolException || this is EOFException || this is ImportTooLargeException

private fun isTimeout(error: Throwable): Boolean = when (error) {
    is SocketTimeoutException -> true
    is InterruptedIOException -> {
        val message = error.message ?: return false
        message.contains("timeout", ignoreCase = true) ||
            message.contains("timed out", ignoreCase = true)
    }
    else -> false
}

private fun isConnectTimeout(error: Throwable): Boolean {
    val message = error.message ?: return false
    return message.contains("connect", ignoreCase = true)
}

private fun isSocksFailure(error: Throwable): Boolean {
    if (error !is SocketException) return false
    if (error is ConnectException || error is NoRouteToHostException) return false
    val message = error.message ?: return false
    return message.contains("SOCKS") || message.contains("TTL expired")
}

private fun socketReason(error: Throwable): String? {
    val message = error.message?.lowercase() ?: return null
    return when {
        message.contains("reset") -> "connection reset"
        message.contains("refused") -> "connection refused"
        message.contains("broken pipe") -> "connection closed"
        else -> null
    }
}

private fun causeChain(error: Throwable): List<Throwable> {
    val out = ArrayList<Throwable>(8)
    val seen = HashSet<Throwable>()
    var current: Throwable? = error
    while (current != null && out.size < 8 && seen.add(current)) {
        out.add(current)
        current = current.cause
    }
    return out
}
