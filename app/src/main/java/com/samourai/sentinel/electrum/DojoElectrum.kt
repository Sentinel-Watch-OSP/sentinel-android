package com.samourai.sentinel.electrum

import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.ui.utils.PrefsUtil

/**
 * Reads the Electrum server the paired Dojo publishes into
 * [PrefsUtil.dojoElectrumUrl] and returns it, or null when the Dojo publishes
 * none.
 *
 * A Dojo older than v1.27.0 has no /support/services route; its 404 is read
 * as "none". Any other failed answer leaves the stored value as it was and
 * returns it: a Dojo that is briefly unreachable has not stopped publishing
 * its server. Transport errors and [ApiService.ApiNotConfigured] are thrown
 * to the caller.
 */
suspend fun refreshDojoElectrum(api: ApiService, prefs: PrefsUtil): ElectrumEndpoint? {
    api.getServices().use { response ->
        if (response.code == 404) {
            prefs.dojoElectrumUrl = null
            return null
        }
        if (!response.isSuccessful) return ElectrumEndpoint.parse(prefs.dojoElectrumUrl)
        val endpoint = parseDojoIndexer(response.body?.string())
        prefs.dojoElectrumUrl = endpoint?.toString()
        return endpoint
    }
}

/** What a deep scan says about the Dojo's view of the same key. */
enum class DeepScanVerdict {
    /** Nothing used on either chain. */
    NOTHING_FOUND,

    /** Everything found is below the Dojo's next unused indices. */
    WITHIN_DOJO,

    /** Used addresses at or past the Dojo's next unused index on a chain. */
    BEYOND_DOJO,
}

/**
 * [dojoReceiveNext] and [dojoChangeNext] are the Dojo's next unused indices
 * (its `account_index` and `change_index`), so the Dojo has seen every used
 * address below them and none at or above.
 */
fun deepScanVerdict(result: DeepScanResult, dojoReceiveNext: Int, dojoChangeNext: Int): DeepScanVerdict {
    if (result.receive.highestUsed < 0 && result.change.highestUsed < 0) return DeepScanVerdict.NOTHING_FOUND
    if (result.receive.highestUsed >= dojoReceiveNext || result.change.highestUsed >= dojoChangeNext) {
        return DeepScanVerdict.BEYOND_DOJO
    }
    return DeepScanVerdict.WITHIN_DOJO
}

/**
 * The host for display: an onion address cut to its first ten characters,
 * the way the explorer row shows one, so the screen never carries the whole
 * address. Clearnet hosts are shown as they are.
 */
fun shortElectrumLabel(endpoint: ElectrumEndpoint): String {
    val host = if (endpoint.isOnion && endpoint.host.length > 16) {
        endpoint.host.take(10) + "…onion"
    } else {
        endpoint.host
    }
    return "$host:${endpoint.port}${if (endpoint.tls) " (TLS)" else ""}"
}
