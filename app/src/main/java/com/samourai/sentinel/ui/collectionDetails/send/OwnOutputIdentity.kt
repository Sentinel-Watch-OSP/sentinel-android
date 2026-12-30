package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import kotlinx.coroutines.CancellationException
import org.bitcoinj.core.Base58
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.bitcoinj.crypto.DeterministicKey
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex

/**
 * #729: which imported collections a transaction output pays.
 *
 * Every payment output is checked against every imported collection,
 * whatever door the address came in through: the own-collection
 * picker, a paste, or a QR scan. The answer is per output script, so
 * a batched transaction (#722) asks once with all of its payment
 * scripts and reads one answer per output.
 *
 * A match is proven from the collection's own public keys only: the
 * output script must equal, byte for byte, a script the wallet itself
 * derives from a pub of that collection (or, for a standalone-address
 * pub, the script that address pays). Nothing here reads the synced
 * history, the UTXO table, or anything else the Dojo told us, so a
 * Dojo that lies about which addresses belong to an xpub cannot get
 * an outside address painted with a collection's name. A miss only
 * ever means the output is shown as a plain payment; a match is never
 * a guess.
 *
 * Watch-only: public derivation only, no key material, no Dojo calls,
 * no Android. Pure JVM so the matching itself is what the tests run.
 */

/**
 * #729: one imported collection an output pays. [chain] is 0 for the
 * receive chain, 1 for the change chain, and null for a standalone
 * address pub; [index] is the derivation index on that chain (null
 * for a standalone address). The used-address advisory and batching
 * build on these, so they are carried even where the diagram only
 * paints the name.
 *
 * [account] is the BIP32 account number of the matching pub (its own
 * child number, hardened bit cleared), read from the pub's own
 * serialization, never from the Dojo; null for a standalone address.
 * The review reads it to say when a payment lands in a Whirlpool
 * account ([WhirlpoolAccount]).
 */
internal data class OwnOutputMatch(
    val collectionId: String,
    val collectionLabel: String,
    val pubKey: String,
    val chain: Int?,
    val index: Int?,
    val account: Int? = null,
)

/**
 * #729: the Whirlpool accounts a payment is not normally sent to.
 * Premix, Postmix and Bad Bank only receive through Whirlpool's own
 * transactions, so a payment pasted or scanned into one of them goes
 * around the mixing path. The numbers are the same account constants
 * the receive and collection screens refuse (ReceiveFragment,
 * CollectionDetailsActivity).
 */
internal enum class WhirlpoolAccount(val number: Int) {
    PREMIX(2147483645),
    POSTMIX(2147483646),
    BAD_BANK(2147483644);

    companion object {
        /** The Whirlpool account [account] is, or null for any other (Deposit included). */
        fun of(account: Int?): WhirlpoolAccount? =
            if (account == null) null else values().firstOrNull { it.number == account }
    }
}

/**
 * #729: how far past a chain's stored counter the scan reaches. The
 * same reach as the fresh-destination walk (#635), so any address the
 * own-collection picker could have handed out is inside it, and an
 * address a wallet showed a little ahead of the Dojo's counter still
 * matches.
 */
internal const val OWN_OUTPUT_GAP = RECEIVE_WALK_CEILING

/**
 * #729: the most indexes scanned on one chain of one pub. The stored
 * counters come from the Dojo, so an inflated counter must not turn a
 * diagram build into an unbounded derivation loop; past this the
 * scan keeps the top of the window (the newest addresses, the ones a
 * payer is most likely to have been shown). A miss is the only cost.
 */
internal const val OWN_OUTPUT_MAX_SCAN = 1_000

/** #729: the Whirlpool postmix account, which pays like-typed change. */
private val POSTMIX_ACCOUNT = WhirlpoolAccount.POSTMIX.number

/**
 * #729: the indexes scanned on a chain whose stored counter is
 * [counter]: from 0 through [gap] past the counter, keeping only the
 * top [maxScan] when that is longer. A negative counter clamps to 0
 * and a counter near Int.MAX_VALUE clamps its end instead of
 * overflowing.
 */
internal fun ownScanRange(
    counter: Int,
    gap: Int = OWN_OUTPUT_GAP,
    maxScan: Int = OWN_OUTPUT_MAX_SCAN,
): IntRange {
    val safeGap = gap.coerceAtLeast(0)
    val end = counter.coerceAtLeast(0).coerceAtMost(Int.MAX_VALUE - safeGap) + safeGap
    val start = (end - maxScan.coerceAtLeast(0)).coerceAtLeast(0)
    return start until end
}

/**
 * #729: the BIP32 account number a serialized xpub (any SLIP-132
 * prefix) carries in its own child-number field, hardened bit
 * cleared; null when it does not decode. No network and no Dojo: the
 * number is read from the key's own bytes, the same value
 * [OwnOutputMatch.account] carries.
 */
internal fun accountNumberOf(pubKey: String): Int? =
    try {
        val raw = Base58.decodeChecked(pubKey.trim())
        if (raw.size != 78) {
            null
        } else {
            val child = ((raw[9].toInt() and 0xff) shl 24) or ((raw[10].toInt() and 0xff) shl 16) or
                ((raw[11].toInt() and 0xff) shl 8) or (raw[12].toInt() and 0xff)
            child and 0x7fffffff
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

/**
 * #729: true only for a key whose account number was read and is not a
 * Premix, Postmix or Bad Bank account. A key that does not decode is
 * unknown, and unknown is not plain: it is never a destination and
 * never a swap target (fail safe, not fail open).
 */
internal fun isPlainAccount(account: Int?): Boolean =
    account != null && WhirlpoolAccount.of(account) == null

/** #729: the output script shapes the wallet derives. */
internal enum class OwnScriptForm { P2WPKH, P2SH_P2WPKH, P2PKH }

/** #729: the shape of [script], or null for any other (Taproot included). */
internal fun ownScriptFormOf(script: ByteArray): OwnScriptForm? = when {
    script.size == 22 && script[0] == 0x00.toByte() && script[1] == 0x14.toByte() -> OwnScriptForm.P2WPKH
    script.size == 23 && script[0] == 0xa9.toByte() && script[1] == 0x14.toByte() &&
        script[22] == 0x87.toByte() -> OwnScriptForm.P2SH_P2WPKH
    script.size == 25 && script[0] == 0x76.toByte() && script[1] == 0xa9.toByte() &&
        script[2] == 0x14.toByte() && script[23] == 0x88.toByte() && script[24] == 0xac.toByte() ->
        OwnScriptForm.P2PKH
    else -> null
}

/** #729: the shape a receive address of [type] has, or null for a type the wallet does not derive. */
internal fun ownScriptFormOf(type: AddressTypes?): OwnScriptForm? = when (type) {
    AddressTypes.BIP84 -> OwnScriptForm.P2WPKH
    AddressTypes.BIP49 -> OwnScriptForm.P2SH_P2WPKH
    AddressTypes.BIP44 -> OwnScriptForm.P2PKH
    else -> null
}

/** #729: the lookup key for an output script. */
internal fun ownScriptKey(script: ByteArray): String = Hex.toHexString(script)

/**
 * #729: every imported collection each of [scripts] pays, keyed by
 * [ownScriptKey]. A script that pays no collection is absent from the
 * map. Within one script the matches keep [collections] order, one
 * per collection (the first pub that matched), so an address that two
 * collections both hold (the same xpub imported twice) names both.
 *
 * A pub is skipped, never guessed at, when it belongs to the other
 * network (#654, classified by its own serialization), when its key
 * does not parse, or when its type is one the wallet does not derive.
 */
internal fun identifyOwnOutputs(
    scripts: Collection<ByteArray>,
    collections: List<PubKeyCollection>,
    params: NetworkParameters,
    activeIsTestnet: Boolean,
    gap: Int = OWN_OUTPUT_GAP,
    maxScan: Int = OWN_OUTPUT_MAX_SCAN,
    cache: OwnKeyHashCache = OwnKeyHashCache.shared,
    checkCancelled: () -> Unit = {},
): Map<String, List<OwnOutputMatch>> {
    val targets = scripts.mapTo(HashSet()) { ownScriptKey(it) }
    if (targets.isEmpty()) return emptyMap()
    val forms = ScriptForms.of(scripts)
    val found = LinkedHashMap<String, MutableList<OwnOutputMatch>>()
    for (collection in collections) {
        val pubs = collection.pubs.toList()
        for (pub in pubs) {
            if (pubIsCrossNetwork(pub, activeIsTestnet)) continue
            checkCancelled()
            val hits = matchPub(pub, targets, forms, params, gap, maxScan, cache, checkCancelled)
            for ((key, hit) in hits) {
                val list = found.getOrPut(key) { mutableListOf() }
                if (list.none { it.collectionId == collection.id }) {
                    list += OwnOutputMatch(
                        collectionId = collection.id,
                        collectionLabel = collection.collectionLabel,
                        pubKey = pub.pubKey,
                        chain = hit.chain,
                        index = hit.index,
                        account = hit.account,
                    )
                }
            }
        }
    }
    return found
}

/** One pub's hit: where on the pub the script sits, and the pub's account number. */
private class PubHit(val chain: Int?, val index: Int?, val account: Int? = null)

/**
 * The script shapes present among the targets, so a pub whose type
 * cannot produce any of them is never derived at all.
 */
private class ScriptForms(val p2wpkh: Boolean, val p2sh: Boolean, val p2pkh: Boolean) {
    companion object {
        fun of(scripts: Collection<ByteArray>) = ScriptForms(
            p2wpkh = scripts.any { isP2wpkh(it) },
            p2sh = scripts.any { isP2sh(it) },
            p2pkh = scripts.any { isP2pkh(it) },
        )

        private fun isP2wpkh(s: ByteArray) = s.size == 22 && s[0] == 0x00.toByte() && s[1] == 0x14.toByte()

        private fun isP2sh(s: ByteArray) = s.size == 23 && s[0] == 0xa9.toByte() &&
            s[1] == 0x14.toByte() && s[22] == 0x87.toByte()

        private fun isP2pkh(s: ByteArray) = s.size == 25 && s[0] == 0x76.toByte() &&
            s[1] == 0xa9.toByte() && s[2] == 0x14.toByte() &&
            s[23] == 0x88.toByte() && s[24] == 0xac.toByte()
    }
}

private fun p2pkhScript(hash: ByteArray) =
    byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())

private fun p2wpkhScript(hash: ByteArray) = byteArrayOf(0x00, 0x14) + hash

private fun p2shP2wpkhScript(hash: ByteArray) =
    byteArrayOf(0xa9.toByte(), 0x14) + Utils.sha256hash160(p2wpkhScript(hash)) +
        byteArrayOf(0x87.toByte())

/**
 * The script shapes [type] pays on [chain]. A Whirlpool postmix
 * account (BIP84) also pays like-typed change: its change chain can
 * carry a P2SH-P2WPKH or P2PKH output built from the same key, the
 * shapes TransactionComposer's postmix change door produces.
 */
private fun shapesFor(type: AddressTypes?, chain: Int, postmix: Boolean): List<(ByteArray) -> ByteArray> =
    when (type) {
        AddressTypes.BIP44 -> listOf(::p2pkhScript)
        AddressTypes.BIP49 -> listOf(::p2shP2wpkhScript)
        AddressTypes.BIP84 -> if (postmix && chain == 1) {
            listOf(::p2wpkhScript, ::p2shP2wpkhScript, ::p2pkhScript)
        } else {
            listOf(::p2wpkhScript)
        }
        else -> emptyList()
    }

private fun canProduce(type: AddressTypes?, postmix: Boolean, forms: ScriptForms): Boolean =
    when (type) {
        AddressTypes.BIP44 -> forms.p2pkh
        AddressTypes.BIP49 -> forms.p2sh
        AddressTypes.BIP84 -> forms.p2wpkh || (postmix && (forms.p2sh || forms.p2pkh))
        else -> false
    }

private fun matchPub(
    pub: PubKeyModel,
    targets: Set<String>,
    forms: ScriptForms,
    params: NetworkParameters,
    gap: Int,
    maxScan: Int,
    cache: OwnKeyHashCache,
    checkCancelled: () -> Unit,
): Map<String, PubHit> {
    if (pub.type == AddressTypes.ADDRESS) {
        val script = standaloneScript(pub.pubKey, params) ?: return emptyMap()
        val key = ownScriptKey(script)
        return if (key in targets) mapOf(key to PubHit(null, null)) else emptyMap()
    }
    val account = accountKeyOf(pub.pubKey, params) ?: return emptyMap()
    val accountNumber = account.childNumber.i() and 0x7fffffff
    val postmix = accountNumber == POSTMIX_ACCOUNT
    if (!canProduce(pub.type, postmix, forms)) return emptyMap()
    val hits = HashMap<String, PubHit>()
    for (chain in 0..1) {
        val shapes = shapesFor(pub.type, chain, postmix)
        if (shapes.isEmpty()) continue
        val counter = if (chain == 0) pub.account_index else pub.change_index
        val chainKey = lazy(LazyThreadSafetyMode.NONE) {
            try {
                HDKeyDerivation.deriveChildKey(account, chain)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        for (index in ownScanRange(counter, gap, maxScan)) {
            checkCancelled()
            // BIP32: an index whose child is invalid is skipped, it
            // never stops the scan of the rest of the chain.
            val hash = cache.hashAt(params, pub.pubKey, chain, index) {
                val parent = chainKey.value ?: return@hashAt null
                try {
                    HDKeyDerivation.deriveChildKey(parent, index).pubKeyHash
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            } ?: continue
            for (shape in shapes) {
                val key = ownScriptKey(shape(hash))
                if (key in targets && key !in hits) hits[key] = PubHit(chain, index, accountNumber)
            }
            if (hits.size == targets.size) return hits
        }
    }
    return hits
}

/**
 * The account key a serialized xpub (any SLIP-132 prefix) carries,
 * stood up under the network's plain xpub header, the same door as
 * [independentReceiveScript]. Null when it does not parse.
 */
private fun accountKeyOf(pubKey: String, params: NetworkParameters): DeterministicKey? =
    try {
        val raw = Base58.decodeChecked(pubKey)
        if (raw.size != 78) {
            null
        } else {
            val header = params.bip32HeaderPub
            raw[0] = (header ushr 24).toByte()
            raw[1] = (header ushr 16).toByte()
            raw[2] = (header ushr 8).toByte()
            raw[3] = header.toByte()
            DeterministicKey.deserializeB58(
                Base58.encode(raw + Sha256Hash.hashTwice(raw).copyOfRange(0, 4)),
                params,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

/**
 * The script a standalone-address pub pays on the active network, or
 * null when the address does not parse there. Both encodings check
 * the network: bech32 decodes against the active hrp and base58
 * against the active version bytes, so an address saved on the other
 * network never matches.
 */
private fun standaloneScript(address: String, params: NetworkParameters): ByteArray? =
    try {
        scriptForAddress(address.trim(), params)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

/**
 * #729: the key hashes already derived, so the scan pays for each
 * (pub, chain, index) once per process. A child key is a pure
 * function of the serialized account key, the chain and the index,
 * so an entry can never go stale: a counter that moves only widens
 * the window, it never changes what an index derives to. Keyed by
 * network too, since the account key is stood up under the active
 * network's header.
 *
 * Bounded: the least recently used chains are dropped past
 * [maxChains], and a chain that has grown past [maxPerChain] entries
 * (a window that kept sliding up) starts over. Thread-safe: derivation
 * runs outside the lock, so two scans can at worst derive the same
 * index twice and store the same bytes.
 */
internal class OwnKeyHashCache(
    private val maxChains: Int = 64,
    private val maxPerChain: Int = 4 * OWN_OUTPUT_MAX_SCAN,
) {
    private val chains = object : LinkedHashMap<String, HashMap<Int, ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HashMap<Int, ByteArray>>?): Boolean =
            size > maxChains
    }

    /**
     * The hash160 of the child key at [index] on [chain] of [pubKey],
     * from the cache or from [derive]. Null when the child does not
     * derive (an invalid BIP32 child, or a chain key that would not
     * step); a null is remembered too.
     */
    fun hashAt(
        params: NetworkParameters,
        pubKey: String,
        chain: Int,
        index: Int,
        derive: () -> ByteArray?,
    ): ByteArray? {
        val chainKey = "${params.id}|$chain|$pubKey"
        synchronized(this) {
            chains[chainKey]?.get(index)?.let { return if (it.isEmpty()) null else it }
        }
        val derived = derive()
        synchronized(this) {
            val entries = chains.getOrPut(chainKey) { HashMap() }
            if (entries.size >= maxPerChain) entries.clear()
            entries[index] = derived ?: NOT_DERIVABLE
        }
        return derived
    }

    /** How many indexes are held, across every chain. For tests. */
    fun size(): Int = synchronized(this) { chains.values.sumOf { it.size } }

    companion object {
        private val NOT_DERIVABLE = ByteArray(0)

        /** The process-wide cache the send screen shares. */
        val shared = OwnKeyHashCache()
    }
}
