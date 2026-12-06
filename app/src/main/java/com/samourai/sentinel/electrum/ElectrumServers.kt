package com.samourai.sentinel.electrum

import com.samourai.sentinel.helpers.SafeJson
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Sha256Hash

/** An Electrum server and where Sentinel learned it. */
data class ElectrumServerChoice(val endpoint: ElectrumEndpoint, val source: Source) {
    enum class Source {
        /** Entered by the user in Settings, Network. */
        CUSTOM,

        /** Published by the paired Dojo at `/support/services`. */
        DOJO,
    }
}

/**
 * The server to use: the user's own entry when there is one, else the one the
 * paired Dojo publishes. Null when neither parses.
 */
fun chooseElectrumServer(customUrl: String?, dojoUrl: String?): ElectrumServerChoice? {
    ElectrumEndpoint.parse(customUrl)?.let {
        return ElectrumServerChoice(it, ElectrumServerChoice.Source.CUSTOM)
    }
    ElectrumEndpoint.parse(dojoUrl)?.let {
        return ElectrumServerChoice(it, ElectrumServerChoice.Source.DOJO)
    }
    return null
}

/**
 * The Electrum endpoint in a Dojo's `GET /support/services` answer, or null.
 *
 * Dojo (v1.27.0 and later) answers with the bare object
 * `{"services":[{"type":"indexer","kind":"fulcrum","url":"..."}, ...]}`,
 * listing the indexer only when it runs a local one (electrs or Fulcrum) and
 * its operator has set an external URI. The route is behind the ordinary
 * pairing API key.
 */
fun parseDojoIndexer(body: String?): ElectrumEndpoint? {
    if (body.isNullOrBlank()) return null
    val services = try {
        SafeJson.parseObject(body).optJSONArray("services")
    } catch (e: Exception) {
        null
    } ?: return null
    for (i in 0 until services.length()) {
        val service = services.optJSONObject(i) ?: continue
        if (service.optString("type") != "indexer") continue
        ElectrumEndpoint.parse(service.optString("url"))?.let { return it }
    }
    return null
}

/** The server's chain is not the one this wallet is on. */
class ElectrumWrongNetwork : java.io.IOException("Electrum server is on a different network")

/** Genesis block hashes, as usually written. */
internal const val GENESIS_MAINNET = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"
internal const val GENESIS_TESTNET3 = "000000000933ea01ad0ee984209779baaec3ced90fa3f408719526f8d77f4943"
internal const val GENESIS_TESTNET4 = "00000000da84f2bafbbc53dee25a72ae507ff4914b867c565be350b0da8bf043"
internal const val GENESIS_SIGNET = "00000008819873e925422c1ff0f99f7cc9bbb232af63a077a480a3633bee1ef6"
internal const val GENESIS_REGTEST = "0f9188f13cb7b2c71f2a335e3a4fc328bf5beb436012afca590b1a11466e2206"

/**
 * The genesis hashes a server may report for a wallet on [isMainnet]. Sentinel's
 * test-network parameters are testnet3's, but a testnet Dojo may run testnet4
 * or signet, which share its address formats, so any test chain is accepted
 * there. What must never happen is mainnet against a test chain or the
 * reverse.
 */
internal fun acceptedGenesis(isMainnet: Boolean): Set<String> =
    if (isMainnet) {
        setOf(GENESIS_MAINNET)
    } else {
        setOf(GENESIS_TESTNET3, GENESIS_TESTNET4, GENESIS_SIGNET, GENESIS_REGTEST)
    }

/**
 * Checks that [client] serves a chain [params] can use: the hash of the
 * header it returns for height 0 must be an accepted genesis block. A scan
 * against the wrong chain would report every address as unused.
 */
fun verifyElectrumNetwork(client: ElectrumClient, params: NetworkParameters) {
    val header = client.call("blockchain.block.header", org.json.JSONArray().put(0)) as? String
        ?: throw ElectrumProtocolException("blockchain.block.header did not return hex")
    val isMainnet = params.id == NetworkParameters.ID_MAINNET
    if (genesisHashOfHeader(header) !in acceptedGenesis(isMainnet)) throw ElectrumWrongNetwork()
}

/** The block hash, as usually written, of an 80-byte header given in hex. */
internal fun genesisHashOfHeader(headerHex: String): String {
    if (headerHex.length != 160 || !headerHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        throw ElectrumProtocolException("Header is not 80 bytes of hex")
    }
    val bytes = ByteArray(80) { headerHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    return Sha256Hash.wrapReversed(Sha256Hash.hashTwice(bytes)).toString()
}
