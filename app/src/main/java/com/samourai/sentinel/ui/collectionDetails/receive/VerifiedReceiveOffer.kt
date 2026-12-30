package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.ui.collectionDetails.send.FreshWalk
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.RECEIVE_WALK_CEILING
import com.samourai.sentinel.ui.collectionDetails.send.derivedReceiveAddress
import com.samourai.sentinel.ui.collectionDetails.send.firstFresh
import com.samourai.sentinel.ui.collectionDetails.send.walkAddressMatches

/** A verified address and its exact key/index identity. */
internal data class VerifiedReceiveOffer(
    val collectionId: String,
    val pubKey: String,
    val address: String,
    val index: Int,
)

internal sealed interface ReceiveOfferResolution {
    data class Ready(val offer: VerifiedReceiveOffer) : ReceiveOfferResolution
    /**
     * #844: [lastGoodSync] is when the keys last proved synced in this
     * process (0 = never), so the screen can say when the evidence was
     * checked.
     */
    data class Waiting(val state: FreshnessState, val lastGoodSync: Long = 0L) : ReceiveOfferResolution
    data object NoneFresh : ReceiveOfferResolution
    data object Unverified : ReceiveOfferResolution
}

/**
 * Resolves an offer only against synchronized evidence supplied by the caller.
 *
 * The walk starts at the Dojo-proven counter and skips history from every
 * holder of the key, handed-out labels, recently-paid addresses, and other
 * screens' live reservations. CONFIRMED must hold both before and after the
 * walk. The winning address is checked against an independent derivation.
 *
 * This function does not mutate the counter or derive through a new crypto
 * path. A changed result replaces an offer; it never advances a stored index.
 */
internal fun resolveVerifiedReceiveOffer(
    collectionId: String,
    pubKey: String,
    type: AddressTypes,
    startIndex: Int,
    historyAddresses: Set<String>,
    labelledAddresses: Set<String>,
    reservedAddresses: Set<String>,
    isRecentlyPaid: (String) -> Boolean,
    freshnessBefore: FreshnessState,
    freshnessAfter: () -> FreshnessState,
    derive: (Int) -> String? = { index ->
        derivedReceiveAddress(pubKey, type, index)
    },
    verify: (String, Int) -> Boolean = { address, index ->
        walkAddressMatches(address, pubKey, type, index)
    },
): ReceiveOfferResolution {
    if (freshnessBefore != FreshnessState.CONFIRMED) {
        return ReceiveOfferResolution.Waiting(freshnessBefore)
    }

    val walk = firstFresh(
        start = startIndex,
        ceiling = RECEIVE_WALK_CEILING,
        usedAddresses = historyAddresses + reservedAddresses,
        isLabelled = { it in labelledAddresses },
        isRecentlyPaid = isRecentlyPaid,
        derive = derive,
    )
    val found = walk as? FreshWalk.Found
        ?: return ReceiveOfferResolution.NoneFresh

    if (freshnessAfter() != FreshnessState.CONFIRMED) {
        return ReceiveOfferResolution.Waiting(freshnessAfter())
    }
    if (!verify(found.address, found.index)) {
        return ReceiveOfferResolution.Unverified
    }

    return ReceiveOfferResolution.Ready(
        VerifiedReceiveOffer(
            collectionId = collectionId,
            pubKey = pubKey,
            address = found.address,
            index = found.index,
        )
    )
}
