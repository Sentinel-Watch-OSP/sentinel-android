package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel

/**
 * #729 item 3: a payment destination that is one of our own addresses
 * and has already been used, and the fresh address of the same
 * collection the Send screen offers instead.
 *
 * Pure: the caller reads the synced history, the label store, the
 * recently-paid list and the sync health, and hands them in. Whether
 * the address is ours comes from [identifyOwnOutputs] (proven from the
 * collection's own keys, never from the Dojo); whether it is used comes
 * from the same rules the fresh-address walk applies ([freshnessOf] and
 * the stored counter), so the advisory and the walk can never disagree:
 * an address the walk hands out is never flagged here.
 *
 * Advisory only: nothing here blocks a compose.
 */

/** #729: why a destination counts as used. */
internal enum class ReuseReason {
    /** The synced history pays it, or a broadcast from this app just did. */
    RECEIVED_FUNDS,

    /** A handed-out label marks it, or it sits below the stored receive counter. */
    HANDED_OUT,
}

/** #729: why no fresh address can be offered. */
internal enum class NoSwapReason {
    /** A single watched address (Taproot included): no key to derive from. */
    SINGLE_ADDRESS,

    /** A Whirlpool account, and the collection has no Deposit of the same script type. */
    NO_DEPOSIT,
}

/**
 * #729: where the swap walks. [pub] is always a Deposit (never a
 * Premix, Postmix or Bad Bank account) of the same script type as the
 * used address. [start] is the highest stored receive counter of every
 * import of that key, and [historyKeys] names every (collection, pub)
 * holding it, so a stale duplicate import cannot hand out an index the
 * other one saw used.
 */
internal data class SwapTarget(
    val collectionId: String,
    val collectionLabel: String,
    val pub: PubKeyModel,
    val start: Int,
    val historyKeys: List<Pair<String, String>>,
)

/**
 * #729: one used own destination. [chain] is 0 (receive), 1 (change)
 * or null (a single watched address); [index] the derivation index.
 * [whirlpool] is set when the address is in a Premix, Postmix or Bad
 * Bank account. Exactly one of [target] and [noSwap] is set.
 * [freshness] says whether the matched and target pubs are synced
 * well enough to confirm the fresh address is unused (see
 * [SyncFreshness.kt]); when it is not CONFIRMED the verdict and the
 * fresh address only know what the last sync ([lastGoodSync], 0 for
 * never) saw.
 */
internal data class ReusedOwnAddress(
    val address: String,
    val collectionId: String,
    val collectionLabel: String,
    val chain: Int?,
    val index: Int?,
    val reason: ReuseReason,
    val whirlpool: WhirlpoolAccount?,
    val target: SwapTarget?,
    val noSwap: NoSwapReason?,
    val freshness: FreshnessState,
    val lastGoodSync: Long,
)

/**
 * #729: the verdict for [address], whose script [identifyOwnOutputs]
 * matched as [matches] (collection order). Null when no match is used.
 *
 * Used, per match:
 * - receive chain: the history pays it or a broadcast just did
 *   (RECEIVED_FUNDS); else a handed-out label or an index below the
 *   stored receive counter (HANDED_OUT; an address we passed is never
 *   bet on as unused);
 * - change chain: only when actually used (history or a broadcast);
 * - single watched address: history, a broadcast, or a label.
 *
 * The first used match names the collection; the reason is
 * RECEIVED_FUNDS when any used match has funds.
 */
internal fun reusedOwnAddressFor(
    address: String,
    script: ByteArray,
    matches: List<OwnOutputMatch>,
    collections: List<PubKeyCollection>,
    activeIsTestnet: Boolean,
    historyOf: (collectionId: String, pubKey: String) -> Set<String>,
    isLabelled: (String) -> Boolean,
    isRecentlyPaid: (String) -> Boolean,
    syncStateOf: (pubKeys: Collection<String>) -> FreshnessState,
    lastSyncOf: (pubKeys: Collection<String>) -> Long = { 0L },
): ReusedOwnAddress? {
    var primary: OwnOutputMatch? = null
    var funds = false
    for (match in matches) {
        val collection = collections.firstOrNull { it.id == match.collectionId } ?: continue
        val pub = collection.pubs.firstOrNull { it.pubKey == match.pubKey } ?: continue
        val history = historyOf(match.collectionId, match.pubKey)
        val received = freshnessOf(address, history, { false }, isRecentlyPaid) != null
        val labelled = freshnessOf(address, emptySet(), isLabelled) == FreshnessReason.LABEL
        val used = when (match.chain) {
            0 -> received || labelled || (match.index != null && match.index < pub.account_index)
            1 -> received
            else -> received || labelled
        }
        if (!used) continue
        if (primary == null) primary = match
        if (received) funds = true
    }
    val hit = primary ?: return null
    val collection = collections.first { it.id == hit.collectionId }
    val matchedPub = collection.pubs.first { it.pubKey == hit.pubKey }
    val whirlpool = WhirlpoolAccount.of(hit.account)
    var noSwap: NoSwapReason? = null
    var target: SwapTarget? = null
    if (hit.chain == null) {
        noSwap = NoSwapReason.SINGLE_ADDRESS
    } else {
        val pub = depositFor(collection, matchedPub, ownScriptFormOf(script), activeIsTestnet)
        if (pub == null) {
            noSwap = NoSwapReason.NO_DEPOSIT
        } else {
            val holders = collections.flatMap { c ->
                c.pubs.filter { it.pubKey == pub.pubKey }.map { c to it }
            }
            target = SwapTarget(
                collectionId = collection.id,
                collectionLabel = collection.collectionLabel,
                pub = pub,
                start = holders.maxOf { it.second.account_index }.coerceAtLeast(pub.account_index),
                historyKeys = holders.map { it.first.id to it.second.pubKey }.distinct(),
            )
        }
    }
    return ReusedOwnAddress(
        address = address,
        collectionId = collection.id,
        collectionLabel = collection.collectionLabel,
        chain = hit.chain,
        index = hit.index,
        reason = if (funds) ReuseReason.RECEIVED_FUNDS else ReuseReason.HANDED_OUT,
        whirlpool = whirlpool,
        target = target,
        noSwap = noSwap,
        freshness = syncStateOf(listOfNotNull(matchedPub.pubKey, target?.pub?.pubKey)),
        lastGoodSync = lastSyncOf(listOfNotNull(matchedPub.pubKey, target?.pub?.pubKey)),
    )
}

/**
 * #729: the Deposit of [collection] a swap walks, for a used address
 * of [form] found on [matched]: never a Premix, Postmix or Bad Bank
 * account, always the same script type, never a pub of the other
 * network, never a key whose account number cannot be read. The matched
 * pub itself when it qualifies; otherwise (a
 * Whirlpool match) a paired wallet's Deposit, or a manual collection's
 * first plain account. Null when there is none.
 */
internal fun depositFor(
    collection: PubKeyCollection,
    matched: PubKeyModel,
    form: OwnScriptForm?,
    activeIsTestnet: Boolean,
): PubKeyModel? {
    if (form == null) return null
    val eligible = collection.pubs.filter { pub ->
        pub.type != AddressTypes.ADDRESS &&
            ownScriptFormOf(pub.type) == form &&
            isPlainAccount(accountNumberOf(pub.pubKey)) &&
            !pubIsCrossNetwork(pub, activeIsTestnet)
    }
    if (eligible.any { it.pubKey == matched.pubKey }) return matched
    if (collection.isImportFromWallet) {
        return eligible.firstOrNull { it.label.startsWith("Deposit") }
    }
    return eligible.firstOrNull()
}

/**
 * #729 / #722: one verdict per payment output, keyed by
 * [ownScriptKey], for every destination in [destinations] (script key
 * to the address string it pays). Outputs that pay no used own address
 * are absent.
 */
internal fun reusedOwnAddressesFor(
    destinations: Map<String, Pair<String, ByteArray>>,
    ownOutputs: Map<String, List<OwnOutputMatch>>,
    collections: List<PubKeyCollection>,
    activeIsTestnet: Boolean,
    historyOf: (collectionId: String, pubKey: String) -> Set<String>,
    isLabelled: (String) -> Boolean,
    isRecentlyPaid: (String) -> Boolean,
    syncStateOf: (pubKeys: Collection<String>) -> FreshnessState,
    lastSyncOf: (pubKeys: Collection<String>) -> Long = { 0L },
): Map<String, ReusedOwnAddress> {
    val out = LinkedHashMap<String, ReusedOwnAddress>()
    for ((key, destination) in destinations) {
        val matches = ownOutputs[key].orEmpty()
        if (matches.isEmpty()) continue
        reusedOwnAddressFor(
            destination.first, destination.second, matches, collections, activeIsTestnet,
            historyOf, isLabelled, isRecentlyPaid, syncStateOf, lastSyncOf,
        )?.let { out[key] = it }
    }
    return out
}
