package com.samourai.sentinel.ui.dojo.gapprobe

import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive
import com.google.gson.reflect.TypeToken
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.helpers.readUntrustedJson
import okhttp3.Response

/**
 * The gap probe's read-only source: Dojo `GET /seen?addresses=a|b|c`.
 *
 * Dojo answers from its indexer whether each address was ever used, as
 * `{"<address>": true|false}`. It stores nothing: no address import, no
 * registration, no tracking afterwards. An indexer error comes back as
 * an empty map, so those addresses count as unknown, not unused. The
 * reply carries no balances.
 *
 * Dojo refuses `/seen` with "Cannot use bitcoind as an importer" when it
 * has no indexer, and Dojo releases without the endpoint answer 404.
 * Both are reported as [GapProbeUnsupported].
 */
class DojoSeenSource(
    private val call: suspend (List<String>) -> Response,
) : GapProbeSource {

    override suspend fun check(addresses: List<String>): Map<String, AddressActivity> {
        if (addresses.isEmpty()) return emptyMap()
        call(addresses).use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                when {
                    response.code == 404 -> throw GapProbeUnsupported(GapProbeUnsupported.Reason.NO_SEEN_ENDPOINT)
                    response.code == 400 && body.contains(NO_IMPORTER_ERROR) ->
                        throw GapProbeUnsupported(GapProbeUnsupported.Reason.NO_INDEXER)
                    else -> throw GapProbeHttpError(response.code)
                }
            }
            return parseSeenReply(body)
        }
    }

    companion object {
        /** Dojo's errors.multiaddr.NO_IMPORTER text. */
        const val NO_IMPORTER_ERROR = "Cannot use bitcoind as an importer"
    }
}

/**
 * A `/seen` reply: one JSON object of address to boolean. Anything else
 * is refused, including a string such as "true", which Gson's boolean
 * adapter would quietly read as a value.
 */
internal fun parseSeenReply(body: String): Map<String, AddressActivity> {
    val type = object : TypeToken<Map<String, JsonElement>>() {}.type
    val parsed: Map<String, JsonElement?> = readUntrustedJson(body, type, maxChars = SafeJson.SMALL_BODY_MAX_BYTES)
        ?: throw GapProbeBadReply()
    return parsed.mapValues { (_, value) ->
        val primitive = (value as? JsonPrimitive)?.takeIf { it.isBoolean } ?: throw GapProbeBadReply()
        AddressActivity(used = primitive.asBoolean)
    }
}
