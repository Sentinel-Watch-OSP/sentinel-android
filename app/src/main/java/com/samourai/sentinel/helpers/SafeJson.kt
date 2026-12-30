package com.samourai.sentinel.helpers

import com.samourai.sentinel.util.ImportLimits
import com.samourai.wallet.util.StrictJsonScreen
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Where a string came from. Network input rejects a leading U+FEFF.
 * Local input strips exactly one and then parses the rest strictly.
 */
enum class JsonSource {
    NETWORK,
    LOCAL,
}

/**
 * #567. Android's org.json walks nested `[` / `{` by recursion and has
 * no depth limit, so a few kilobytes of brackets throws
 * [StackOverflowError]. That is an [Error], and every `catch (Exception)`
 * lets it kill the process.
 *
 * The jar on the unit-test classpath (`org.json:json` in app/build.gradle)
 * is a different parser. It does not enforce a depth cap on
 * `JSONObject(String)`, and when the recursion does overflow it catches
 * [StackOverflowError] and rethrows [JSONException]. A test that accepts
 * any [JSONException] therefore passes on code that crashes a device.
 *
 * [screen] is one iterative pass ([StrictJsonScreen] in extlibj, shared
 * with the library's own parse sites since #575). It accepts only strict RFC 8259: no
 * comments, no single quotes, no bare words other than true, false and
 * null, no '=' or ';', no closer at depth 0, no unclosed value, and no
 * trailing text. Android's parser accepts all of those, and a comment
 * or a single quote can hide thousands of brackets from a scan that
 * only knows double quotes. The pass also caps depth and the number of
 * values, so a flat `[{},{},...]` cannot build millions of objects.
 * It throws [UnsafeJsonException] with no cause, before org.json runs.
 *
 * The only backstop is the [StackOverflowError] catch around the parse
 * call itself. Nothing else is caught. [org.json.JSONObject.toString]
 * and the nested getters walk the tree by recursion, and that walk is
 * outside the catch. A document that fails this pass never becomes a
 * tree, and one that passes is at most [MAX_JSON_DEPTH] containers deep.
 */
class UnsafeJsonException(message: String) : JSONException(message)

object SafeJson {

    /**
     * One depth for network and local input. A deeper document is
     * refused. A reviewer can tune this; a limit that is too low fails
     * the call instead of parsing.
     */
    const val MAX_JSON_DEPTH = 32

    /**
     * Default character count [screen] will walk. This matches the
     * previous-transaction envelope. `/wallet` and `/txs` bodies opt into
     * [WALLET_MAX_BYTES] with `maxChars`; smaller endpoints use their own
     * socket caps.
     */
    const val MAX_JSON_BYTES = 1_000_000

    /**
     * Largest character count a caller may opt into with `maxChars`.
     * It is the paste/scan backup intake cap ([ImportLimits.BACKUP_MAX_BYTES]),
     * so a valid backup that intake admits is never refused here by a
     * smaller silent cap. Depth and value caps still apply at any size.
     * Every other caller keeps [MAX_JSON_BYTES].
     */
    const val LOCAL_BACKUP_MAX_BYTES = ImportLimits.BACKUP_MAX_BYTES

    /**
     * Login, refresh, and the pairing POST. A real authorization body
     * is a few hundred bytes.
     */
    const val AUTH_MAX_BYTES = 64 * 1024

    /** Fee estimates are a handful of integer tiers. */
    const val FEES_MAX_BYTES = 64 * 1024

    /**
     * Import status, rescan, broadcast, segwit import, and exchange
     * rates. None of those documents is a wallet page.
     */
    const val SMALL_BODY_MAX_BYTES = 64 * 1024

    /**
     * One `/wallet` page: the newest transactions plus unspent outputs,
     * and one `/txs` page. A page over this fails that pub instead of
     * being parsed.
     *
     * #575: 1,000,000 bytes refused wallets with roughly 2,400 or more
     * unspent outputs (an unspent output is about 400 bytes on the wire)
     * with "Dojo reply too large". Dojo's `/wallet` returns every unspent
     * output in one answer and has no page parameter, so the request
     * cannot be paged; the cap is doubled instead, to about 5,000
     * unspent outputs. Bodies this size are parsed with
     * [WALLET_MAX_VALUES], not [MAX_JSON_VALUES].
     */
    const val WALLET_MAX_BYTES = 2 * 1024 * 1024

    /**
     * Value cap for a `/wallet` or `/txs` body (keys count). An unspent
     * output is about 23 values, so a full [WALLET_MAX_BYTES] page of them
     * is about 120,000, plus 50 transactions. Twice the default cap; still
     * a fifth of the empty-object list that fits in [WALLET_MAX_BYTES].
     */
    const val WALLET_MAX_VALUES = 400_000

    /** Largest value cap a caller may opt into with `maxValues`. */
    const val MAX_OPT_IN_VALUES = WALLET_MAX_VALUES

    /** One esplora-shaped transaction (`/tx/{txid}`). */
    const val TX_MAX_BYTES = 512 * 1024

    /**
     * Objects, arrays, strings, numbers, and the three literals.
     * A heavy wallet page — 50 transactions with a hundred inputs and
     * outputs each, plus several thousand unspent outputs — is on the
     * order of a few tens of thousands of values. 200_000 is several
     * times that, and about a tenth of the empty-object list that fits
     * in a megabyte (`{}` is two bytes and one value). Each object is
     * a heap allocation, so the count is what stops that list from
     * exhausting the process. `OutOfMemoryError` is an [Error].
     */
    const val MAX_JSON_VALUES = 200_000

    const val DEPTH_MESSAGE = "JSON nesting is deeper than $MAX_JSON_DEPTH"
    const val SIZE_MESSAGE = "JSON is longer than $MAX_JSON_BYTES characters"
    const val VALUES_MESSAGE = "JSON has more than $MAX_JSON_VALUES values"
    const val SYNTAX_MESSAGE = "JSON is not strict RFC 8259"
    const val BOM_MESSAGE = "JSON starts with a byte order mark"
    const val SECOND_BOM_MESSAGE = "JSON has a second byte order mark"
    const val PARSER_OVERFLOW = "JSON parser overflowed its stack"

    fun parseObject(
        text: String,
        source: JsonSource = JsonSource.NETWORK,
        maxChars: Int = MAX_JSON_BYTES,
        maxValues: Int = MAX_JSON_VALUES,
    ): JSONObject {
        val body = screen(text, source, maxChars, maxValues)
        try {
            return JSONObject(body)
        } catch (overflow: StackOverflowError) {
            throw UnsafeJsonException(PARSER_OVERFLOW).also { it.initCause(overflow) }
        }
    }

    fun parseArray(
        text: String,
        source: JsonSource = JsonSource.NETWORK,
        maxChars: Int = MAX_JSON_BYTES,
        maxValues: Int = MAX_JSON_VALUES,
    ): JSONArray {
        val body = screen(text, source, maxChars, maxValues)
        try {
            return JSONArray(body)
        } catch (overflow: StackOverflowError) {
            throw UnsafeJsonException(PARSER_OVERFLOW).also { it.initCause(overflow) }
        }
    }

    /**
     * Rejects a document org.json must not see. Iterative, one pass,
     * no recursion. Strings are double-quoted only, and a backslash
     * escapes one character: `\"` stays in the string, `\\` followed
     * by a quote ends it, and `\u0022` is a character inside the
     * string rather than a closer.
     */
    internal fun screen(
        text: String,
        source: JsonSource,
        maxChars: Int = MAX_JSON_BYTES,
        maxValues: Int = MAX_JSON_VALUES,
    ): String {
        require(maxChars in 1..LOCAL_BACKUP_MAX_BYTES) {
            "maxChars must be in 1..$LOCAL_BACKUP_MAX_BYTES"
        }
        require(maxValues in 1..MAX_OPT_IN_VALUES) {
            "maxValues must be in 1..$MAX_OPT_IN_VALUES"
        }
        if (text.length > maxChars) {
            throw UnsafeJsonException(
                if (maxChars == MAX_JSON_BYTES) SIZE_MESSAGE
                else "JSON is longer than $maxChars characters",
            )
        }
        val body = when (source) {
            JsonSource.NETWORK -> {
                if (text.isNotEmpty() && text[0] == '\uFEFF') {
                    throw UnsafeJsonException(BOM_MESSAGE)
                }
                text
            }
            JsonSource.LOCAL -> stripOneLeadingBom(text)
        }
        try {
            StrictJsonScreen.check(body, maxChars, MAX_JSON_DEPTH, maxValues)
        } catch (refused: StrictJsonScreen.Rejected) {
            // No cause: the refusal happened before any parser ran.
            throw UnsafeJsonException(
                when (refused.reason) {
                    StrictJsonScreen.Reason.DEPTH -> DEPTH_MESSAGE
                    StrictJsonScreen.Reason.VALUES ->
                        if (maxValues == MAX_JSON_VALUES) VALUES_MESSAGE
                        else "JSON has more than $maxValues values"
                    StrictJsonScreen.Reason.SIZE ->
                        if (maxChars == MAX_JSON_BYTES) SIZE_MESSAGE
                        else "JSON is longer than $maxChars characters"
                    StrictJsonScreen.Reason.SYNTAX,
                    StrictJsonScreen.Reason.PARSER_OVERFLOW -> SYNTAX_MESSAGE
                },
            )
        }
        return body
    }

    private fun stripOneLeadingBom(text: String): String {
        if (text.isEmpty() || text[0] != '\uFEFF') return text
        val rest = text.substring(1)
        if (rest.isNotEmpty() && rest[0] == '\uFEFF') {
            throw UnsafeJsonException(SECOND_BOM_MESSAGE)
        }
        return rest
    }
}

/**
 * Reads at most [maxBytes] and decodes them as UTF-8. Byte
 * `maxBytes + 1` throws before it is kept, so an oversized body never
 * becomes a String. Closes [this].
 */
fun ResponseBody.readUtf8Capped(maxBytes: Int = SafeJson.MAX_JSON_BYTES): String {
    return byteStream().use { input ->
        ImportLimits.readBoundedBytes(input, maxBytes).toString(Charsets.UTF_8)
    }
}
