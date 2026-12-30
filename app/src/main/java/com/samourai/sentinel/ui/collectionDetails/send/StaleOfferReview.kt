package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator.Phase

internal const val STALE_OFFER_RECOMPOSE = "Recompose with fresh address"
internal const val STALE_OFFER_WARNING =
    "This receive address may now be used. The reviewed transaction has not " +
        "changed. Recompose with a fresh address before proceeding."
internal const val OFFER_REVIEW_CHECKING =
    "Payment detected; checking for a fresh address."
internal const val STALE_OFFER_UNAVAILABLE =
    "A fresh address cannot be offered right now. The reviewed transaction " +
        "has not changed."

/** Only automatically offered own addresses enter this state machine. */
internal enum class OfferReviewState {
    NOT_AUTOMATIC_OFFER,
    CHECKING,
    STALE,
    CURRENT,
    UNAVAILABLE,
}

internal data class OfferReviewDecision(
    val warning: String?,
    val recomposeLabel: String?,
    val recomposeEnabled: Boolean,
)

/**
 * Decides presentation only. Nothing replaces, clears or recomposes the
 * reviewed PSBT here; stale artifacts stay byte-for-byte unchanged until
 * the user explicitly requests a new generation.
 */
internal fun offerReviewDecision(
    state: OfferReviewState,
): OfferReviewDecision = when (state) {
    OfferReviewState.NOT_AUTOMATIC_OFFER,
    OfferReviewState.CURRENT,
    -> OfferReviewDecision(null, null, false)

    OfferReviewState.CHECKING -> OfferReviewDecision(
        warning = OFFER_REVIEW_CHECKING,
        recomposeLabel = null,
        recomposeEnabled = false,
    )

    OfferReviewState.STALE -> OfferReviewDecision(
        warning = STALE_OFFER_WARNING,
        recomposeLabel = STALE_OFFER_RECOMPOSE,
        recomposeEnabled = true,
    )

    OfferReviewState.UNAVAILABLE -> OfferReviewDecision(
        warning = STALE_OFFER_UNAVAILABLE,
        recomposeLabel = STALE_OFFER_RECOMPOSE,
        recomposeEnabled = false,
    )
}

/**
 * #730: the automatic offer a reviewed transaction pays - everything a
 * re-check of "is this address still fresh?" needs, frozen next to the
 * reviewed bytes at compose time. Only a verified own-collection pick
 * ever builds one; every other destination is NOT_AUTOMATIC_OFFER and
 * the review never warns about it.
 */
internal data class ReviewedOffer(
    val collectionId: String,
    val address: String,
    val pubKey: String,
    val type: AddressTypes?,
    val start: Int,
    /** #730: where the walk landed - a counter advanced past it handed the address out. */
    val index: Int?,
    val historyKeys: List<Pair<String, String>>,
    val exclude: Set<String>,
)

/**
 * #730: what an inbound refresh of the reviewed offer's own collection
 * does to the review's offer state. Null is "no opinion": the review
 * keeps the state it already shows.
 *
 * QUEUED and SYNCING are invalidation boundaries - the collection's
 * tables may be half-rewritten, so the review suspends replacement
 * with the checking note instead of judging from them. SYNCED and
 * FAILED are terminal: the local evidence is read as it now stands
 * (SYNCED rewrote it; FAILED left it untouched) and the reviewed
 * address is STALE when any of it says the address was used, CURRENT
 * when none does. Evidence that cannot be read changes nothing, and
 * neither state ever blocks the broadcast: the reviewed transaction
 * stays exactly what the user reviewed.
 */
internal fun offerStateAfterInboundRefresh(
    phase: Phase?,
    isStale: Boolean?,
): OfferReviewState? = when (phase) {
    Phase.QUEUED,
    Phase.SYNCING,
    -> OfferReviewState.CHECKING

    Phase.SYNCED,
    Phase.FAILED,
    -> when (isStale) {
        null -> null
        true -> OfferReviewState.STALE
        false -> OfferReviewState.CURRENT
    }

    null -> null
}

/**
 * #730: whether the reviewed offer's address is used as the caller's
 * evidence stands. The same doors the fresh walk trusts - the synced
 * history, the handed-out labels, the recently-paid list - plus the
 * stored receive counter: a counter advanced past the offer's index
 * means the Dojo handed the address out, exactly the rule the used-
 * own-address verdict applies. Pure: the caller reads everything.
 */
internal fun reviewedOfferIsStale(
    address: String,
    index: Int?,
    counter: Int?,
    usedAddresses: Set<String>,
    isLabelled: (String) -> Boolean,
    isRecentlyPaid: (String) -> Boolean,
): Boolean =
    freshnessOf(address, usedAddresses, isLabelled, isRecentlyPaid) != null ||
        (index != null && counter != null && index < counter)

/**
 * #730: where the recompose walk starts - the highest stored
 * receive counter of the offer's key, never below the offer's own
 * index (the address was proven handed out, used or not). Both
 * inputs clamp at zero; neither can overflow.
 */
internal fun recomposeWalkStart(counter: Int, offerIndex: Int?): Int =
    maxOf(
        counter.coerceAtLeast(0),
        (offerIndex ?: 0).coerceAtLeast(0),
    )
