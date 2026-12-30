package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DerivedNetwork
import com.samourai.sentinel.ui.dojo.normalizeDeclaredNetwork
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * The import screen's preview card, two halves:
 *
 * 1. backupPreviewLine - #404 (decision 7)'s calm summary line.
 *    Built from envelope-level fields ONLY - validatePayload parses
 *    but does not decrypt, so "network" and "time" are the only two
 *    facts worth summarizing, and that is by design.
 *
 *    Shape: network first, date last, joined with " \u00b7 " (middle
 *    dot). No "created" prefix, no source/type segment.
 *
 *    Absent means absent, never a placeholder:
 *     - "network": the optional #404 declaration, written by export
 *       only on a unanimous keychain (mixed/empty write nothing). Old
 *       and foreign (Samourai/Ashigaru) backups carry no field, so no
 *       segment. normalizeDeclaredNetwork's fail-closed rule applies:
 *       anything but "mainnet"/"testnet" (case-insensitive) is no
 *       declaration, never a guess.
 *     - "time": epoch millis; absent, zero or negative yields no
 *       segment (epoch zero is not a creation date anyone made a
 *       backup on).
 *
 *    Zero segments - the Samourai/Ashigaru shape carries neither
 *    field - is the agreed fallback: "Valid backup file". The file
 *    decrypted and classified; there is simply nothing extra to say
 *    about it.
 *
 * 2. backupEnvelopeDump - the details behind the Show details
 *    toggle, BENEATH the line. #405 removed the old json.toString(2)
 *    dump as UI noise, but it carried real distinguishing value:
 *    format, kdf era, app version, blob size - enough to tell two
 *    same-day backups apart, which a date-only line cannot (an old
 *    backup renders date-only and reads as "the data is gone").
 *    The details bring those fields back without the raw JSON: the
 *    object is rebuilt from an allowlist of known envelope fields,
 *    the salt and unknown keys are left out, and the payload is
 *    shown only as its approximate size plus "hidden", never as
 *    blob text, not even a prefix. Nothing decrypts: every value
 *    shown is envelope-level, the ciphertext stays ciphertext.
 *
 *    The output is serialized by org.json, which escapes every char
 *    in U+2000-U+20FF inside string values, so the payload note uses
 *    plain ASCII words only. (The middle dot in the line above never
 *    passes through a JSON serializer, so it keeps its character.)
 *
 * Both pure on purpose: the DateFormat travels as a parameter so the
 * JVM test pins output without locale or timezone luck; the dump has
 * no date at all and no Android imports.
 */
fun backupPreviewLine(json: JSONObject, dateFormat: DateFormat): String {
    val segments = mutableListOf<String>()
    when (normalizeDeclaredNetwork(json.optString("network"))) {
        DerivedNetwork.MAINNET -> segments.add("Mainnet")
        DerivedNetwork.TESTNET -> segments.add("Testnet")
        DerivedNetwork.UNKNOWN, null -> Unit
    }
    val time = json.optLong("time", 0L)
    if (time > 0L) {
        segments.add(dateFormat.format(Date(time)))
    }
    if (segments.isEmpty()) {
        return "Valid backup file"
    }
    return segments.joinToString(" \u00b7 ")
}

/**
 * The details view behind the Show details toggle: the envelope's
 * known fields as pretty-printed JSON, rebuilt from an allowlist.
 *
 * Only format, version, time, network, external, kdf and the three
 * Argon2 parameters are copied, and each only when it has the type
 * and value the backup format defines. Unknown keys are dropped, so a
 * crafted envelope cannot put arbitrary text (keys, URLs, tokens)
 * into the details. The salt is left out. The payload is shown only
 * as its approximate size, never as blob text, not even a prefix.
 * Nothing decrypts.
 */
fun backupEnvelopeDump(json: JSONObject): String {
    val dump = JSONObject()
    previewFormatOrNull(intFieldOrNull(json, "format"))?.let { dump.put("format", it) }
    previewVersionOrNull(versionFieldOrNull(json))?.let { dump.put("version", it) }
    previewTimeOrNull(longFieldOrNull(json, "time"))?.let { dump.put("time", it) }
    val network = (json.opt("network") as? String)?.trim()?.lowercase()
    if (network == "mainnet" || network == "testnet") {
        dump.put("network", network)
    }
    (json.opt("external") as? Boolean)?.let { dump.put("external", it) }
    if ((json.opt("kdf") as? String)?.trim()?.lowercase() == "argon2id") {
        dump.put("kdf", "argon2id")
    }
    previewMemoryKiBOrNull(intFieldOrNull(json, "memoryKiB"))?.let { dump.put("memoryKiB", it) }
    previewIterationsOrNull(intFieldOrNull(json, "iterations"))?.let { dump.put("iterations", it) }
    previewParallelismOrNull(intFieldOrNull(json, "parallelism"))?.let { dump.put("parallelism", it) }
    val payload = json.opt("payload")
    if (payload is String && payload.isNotEmpty()) {
        dump.put("payload", "(" + blobSizeNote(payload.length) + ", hidden)")
    }
    return dump.toString(2)
}

private fun intFieldOrNull(json: JSONObject, key: String): Int? {
    return when (val v = json.opt(key)) {
        is Int -> v
        is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else null
        else -> null
    }
}

private fun longFieldOrNull(json: JSONObject, key: String): Long? {
    return when (val v = json.opt(key)) {
        is Int -> v.toLong()
        is Long -> v
        else -> null
    }
}

/** Legacy envelopes may carry the version as a digit string. */
private fun versionFieldOrNull(json: JSONObject): Int? {
    intFieldOrNull(json, "version")?.let { return it }
    val v = json.opt("version") as? String ?: return null
    if (v.length > 10 || v.isEmpty() || !v.all { it in '0'..'9' }) return null
    return v.toIntOrNull()
}

/*
 * Display bounds for envelope numbers, shared by the details view and
 * the metadata block on the loaded card.
 *
 * Current and legacy Sentinel envelopes pass BackupCodec.validateEnvelope
 * before they load, but pairing (Samourai or Ashigaru) envelopes do not,
 * so a crafted pairing envelope can carry any number. A value outside
 * the range the backup format defines is left out rather than shown, so
 * the preview cannot claim "Version: -5" or "parallelism 2147483647".
 */

/** The only format BackupCodec accepts when the field is present. */
private const val PREVIEW_FORMAT_AES_GCM = 3

/** 9999-12-31T23:59:59.999Z; anything later is not a creation date. */
private const val PREVIEW_MAX_TIME_MILLIS = 253_402_300_799_999L

/** BackupCodec accepts Argon2id memory from 8 MiB up to the backup profile. */
private const val PREVIEW_MIN_MEMORY_KIB = 8 * 1024
private const val PREVIEW_MAX_MEMORY_KIB = 64 * 1024
private const val PREVIEW_MAX_ITERATIONS = 3
private const val PREVIEW_MAX_PARALLELISM = 1

/** App version codes are positive; zero and negative codes are not versions. */
internal fun previewVersionOrNull(version: Int?): Int? = version?.takeIf { it > 0 }

internal fun previewFormatOrNull(format: Int?): Int? =
    format?.takeIf { it == PREVIEW_FORMAT_AES_GCM }

/** Epoch millis after zero and no later than the end of year 9999. */
internal fun previewTimeOrNull(time: Long?): Long? =
    time?.takeIf { it > 0L && it <= PREVIEW_MAX_TIME_MILLIS }

internal fun previewMemoryKiBOrNull(memoryKiB: Int?): Int? =
    memoryKiB?.takeIf { it in PREVIEW_MIN_MEMORY_KIB..PREVIEW_MAX_MEMORY_KIB }

internal fun previewIterationsOrNull(iterations: Int?): Int? =
    iterations?.takeIf { it in 1..PREVIEW_MAX_ITERATIONS }

internal fun previewParallelismOrNull(parallelism: Int?): Int? =
    parallelism?.takeIf { it in 1..PREVIEW_MAX_PARALLELISM }

/** "N B" under 1 KiB, "N.N KB" above - Locale.US pins the decimal point. */
internal fun blobSizeNote(base64Chars: Int): String {
    val bytes = base64Chars * 3 / 4
    return if (bytes >= 1024) {
        String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    } else {
        "$bytes B"
    }
}
