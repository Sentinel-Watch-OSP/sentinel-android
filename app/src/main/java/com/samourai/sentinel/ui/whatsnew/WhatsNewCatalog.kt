package com.samourai.sentinel.ui.whatsnew

import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import org.json.JSONArray
import org.json.JSONException

/**
 * #772: in-app notes bundled in the APK, keyed by versionName.
 * A version with no entry, or with copy that mentions an amount or a
 * balance, is treated as a release with nothing to show.
 */
internal class WhatsNewCatalog(
    private val entriesByVersion: Map<String, List<String>>,
) {
    fun entriesFor(version: String): List<String>? {
        val key = normalizeVersion(version)
        return entriesByVersion[key]
    }

    companion object {
        fun parse(json: String): WhatsNewCatalog {
            // Bundled in the APK. Screened as local JSON so org.json never
            // sees the string from this class.
            val root = try {
                SafeJson.parseObject(json, JsonSource.LOCAL)
            } catch (e: JSONException) {
                return WhatsNewCatalog(emptyMap())
            }
            val versions = root.optJSONArray("versions") ?: return WhatsNewCatalog(emptyMap())
            return WhatsNewCatalog(readVersions(versions))
        }

        private fun readVersions(versions: JSONArray): Map<String, List<String>> {
            val out = LinkedHashMap<String, List<String>>()
            for (i in 0 until versions.length()) {
                val item = versions.optJSONObject(i) ?: continue
                val version = normalizeVersion(item.optString("version"))
                if (!versionTokenOk(version) || out.containsKey(version)) continue
                val lines = item.optJSONArray("entries") ?: continue
                val entries = readEntries(lines) ?: continue
                out[version] = entries
            }
            return out
        }

        /** Null when a line is blank-only, or any line would show an amount or a balance. */
        private fun readEntries(lines: JSONArray): List<String>? {
            val entries = ArrayList<String>(lines.length())
            for (i in 0 until lines.length()) {
                val line = lines.optString(i).trim()
                if (line.isEmpty()) continue
                if (unsafeCopy(line)) return null
                entries.add(line)
            }
            return entries.takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * Street mode can be on while this popup is up. The copy must not
 * carry an amount or the word balance.
 */
internal fun unsafeCopy(line: String): Boolean {
    if (BALANCE.containsMatchIn(line)) return true
    if (AMOUNT.containsMatchIn(line)) return true
    return false
}

private val BALANCE = Regex("(?i)\\bbalances?\\b")

private val AMOUNT = Regex(
    "(?i)(\\\$\\s*\\d)|(\\b\\d[\\d,]*(?:\\.\\d+)?\\s*(btc|mbtc|sats?|usd|eur|gbp)\\b)|(\\b(btc|mbtc|sats?|usd|eur|gbp)\\s*\\d)"
)
