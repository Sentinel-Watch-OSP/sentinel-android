package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DerivedNetwork
import com.samourai.sentinel.ui.dojo.normalizeDeclaredNetwork
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * The at-a-glance metadata block on the import screen's loaded card.
 *
 * #825 replaced the raw envelope JSON with "Backup loaded" plus the
 * calm summary line, and moved the envelope behind a Show details
 * toggle. The summary line only carries network and date, so the
 * parameters that tell two backups apart (format, app version, key
 * derivation, encrypted size) stopped being visible at a glance.
 *
 * This block brings those parameters back as labeled, human-readable
 * lines, without bringing back raw JSON:
 *
 *  - Allowlist only. Each line is built from one known envelope field
 *    (format, version, time, network, external, kdf and its three
 *    parameters) or from the LENGTH of the payload. Unknown keys are
 *    never read, so a crafted envelope cannot smuggle text onto the
 *    screen through an extra field.
 *  - Typed reads. Numbers are shown only when the value really is a
 *    number, booleans only when really boolean, and the two string
 *    fields are mapped to fixed words (mainnet/testnet, argon2id).
 *    No string value from the backup is ever copied into the output.
 *  - The payload blob, the salt, and anything inside the encrypted
 *    payload never appear. Nothing decrypts here.
 *  - When the object is a decrypted or plain backup (collections,
 *    prefs, dojo at the top level), only counts and yes/no facts are
 *    shown, never labels, keys, or URLs.
 *
 * Pure on purpose: the DateFormat travels as a parameter so the JVM
 * test pins output without locale or timezone luck.
 */
fun backupMetadataPreview(json: JSONObject, dateFormat: DateFormat): String {
    return try {
        buildMetadataLines(json, dateFormat).joinToString("\n")
    } catch (_: Exception) {
        ""
    }
}

private fun buildMetadataLines(json: JSONObject, dateFormat: DateFormat): List<String> {
    val lines = mutableListOf<String>()
    val payload = json.opt("payload")
    val hasEnvelopePayload = payload is String && payload.isNotEmpty()
    val external = json.opt("external") as? Boolean
    // An envelope always carries a payload key (and pairing envelopes an
    // external key), even when the payload is not a string. Such an object
    // is never treated as a decrypted or plain backup.
    val envelopeShaped = json.has("payload") || json.has("external")

    if (hasEnvelopePayload) {
        val format = intValue(json, "format")
        lines.add(
            "Type: " + when {
                external == true -> "Samourai or Ashigaru backup"
                format == 3 -> "Sentinel backup"
                json.has("format") -> "Sentinel backup"
                else -> "Older Sentinel backup"
            }
        )
    } else if (!envelopeShaped &&
        (json.opt("collections") is JSONArray || json.opt("prefs") is JSONObject)
    ) {
        lines.add("Type: Unencrypted backup")
    }

    previewVersionOrNull(versionValue(json))?.let { lines.add("Version: " + versionLabel(it)) }

    when (normalizeDeclaredNetwork(json.opt("network") as? String)) {
        DerivedNetwork.MAINNET -> lines.add("Network: Mainnet")
        DerivedNetwork.TESTNET -> lines.add("Network: Testnet")
        else -> when (json.opt("testnet") as? Boolean) {
            true -> lines.add("Network: Testnet")
            false -> lines.add("Network: Mainnet")
            null -> Unit
        }
    }

    val time = previewTimeOrNull(longValue(json, "time"))
    if (time != null) {
        lines.add("Created: " + dateFormat.format(Date(time)))
    }

    if (hasEnvelopePayload) {
        val format = intValue(json, "format")
        if (format == 3) {
            lines.add("Encryption: AES-GCM")
        } else if (!json.has("format") && external != true &&
            previewVersionOrNull(versionValue(json)) != null
        ) {
            lines.add("Encryption: Legacy")
        }
        if ((json.opt("kdf") as? String)?.trim()?.lowercase() == "argon2id") {
            lines.add("Key derivation: Argon2id")
            val params = mutableListOf<String>()
            previewMemoryKiBOrNull(intValue(json, "memoryKiB"))?.let { params.add(memoryLabel(it)) }
            previewIterationsOrNull(intValue(json, "iterations"))?.let {
                params.add(if (it == 1) "1 iteration" else "$it iterations")
            }
            previewParallelismOrNull(intValue(json, "parallelism"))?.let { params.add("parallelism $it") }
            if (params.isNotEmpty()) {
                lines.add("Parameters: " + params.joinToString(", "))
            }
        }
        lines.add("Encrypted data: " + blobSizeNote((payload as String).length))
    }

    if (!envelopeShaped) appendContentCounts(json, lines)
    return lines
}

/** Counts only, for a decrypted or plain backup object. */
private fun appendContentCounts(json: JSONObject, lines: MutableList<String>) {
    val collections = json.opt("collections") as? JSONArray
    if (collections != null) {
        val n = collections.length()
        lines.add(if (n == 1) "Collections: 1" else "Collections: $n")
        var keys = 0
        var sawPubs = false
        for (i in 0 until n) {
            val pubs = (collections.opt(i) as? JSONObject)?.opt("pubs") as? JSONArray ?: continue
            sawPubs = true
            keys += pubs.length()
        }
        if (sawPubs) {
            lines.add(if (keys == 1) "Public keys: 1" else "Public keys: $keys")
        }
    }
    if (json.opt("prefs") is JSONObject) lines.add("Preferences: included")
    if (json.opt("dojo") is JSONObject) lines.add("Dojo pairing: included")
}

/**
 * App version codes are packed as major * 10000000 + minor * 100000 +
 * patch * 1000 + sequence. Small legacy codes are shown as they are.
 */
private fun versionLabel(code: Int): String {
    if (code < 10_000_000) return code.toString()
    val major = code / 10_000_000
    val minor = (code / 100_000) % 100
    val patch = (code / 1_000) % 100
    val sequence = code % 1_000
    val base = "$major.$minor.$patch"
    return if (sequence == 0) "$base ($code)" else "$base.$sequence ($code)"
}

private fun memoryLabel(kib: Int): String {
    return if (kib >= 1024 && kib % 1024 == 0) "${kib / 1024} MiB memory" else "$kib KiB memory"
}

private fun intValue(json: JSONObject, key: String): Int? {
    val v = json.opt(key) ?: return null
    return when (v) {
        is Int -> v
        is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) v.toInt() else null
        else -> null
    }
}

/** Legacy envelopes may carry the version as a digit string; only digits are read. */
private fun versionValue(json: JSONObject): Int? {
    intValue(json, "version")?.let { return it }
    val v = json.opt("version") as? String ?: return null
    if (v.isEmpty() || v.length > 10 || !v.all { it in '0'..'9' }) return null
    return v.toIntOrNull()
}

private fun longValue(json: JSONObject, key: String): Long? {
    return when (val v = json.opt(key)) {
        is Int -> v.toLong()
        is Long -> v
        else -> null
    }
}

/**
 * The loaded card: "Backup loaded", the calm summary line, then the
 * metadata block when there is anything safe to say about the backup.
 */
fun loadedBackupCardText(
    context: android.content.Context,
    json: JSONObject,
    dateFormat: DateFormat,
): String {
    val head = context.getString(com.samourai.sentinel.R.string.import_backup_loaded) +
        "\n" + backupPreviewLine(json, dateFormat)
    val metadata = backupMetadataPreview(json, dateFormat)
    return if (metadata.isEmpty()) head else head + "\n\n" + metadata
}
