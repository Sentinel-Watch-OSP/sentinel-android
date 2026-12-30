package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState

internal const val RECEIVE_CHECKING =
    "Checking that the next receive address is unused."
internal const val RECEIVE_PAYMENT_CHECKING =
    "Payment detected; checking for a fresh address."
internal const val RECEIVE_UNAVAILABLE =
    "No verified receive address is available."

/** #868: how long a pending check may run before its quiet note appears. */
internal const val RECEIVE_NOTE_GRACE_MS = 300L

/**
 * #868: what the Receive screen paints, Sparrow style. Once a locally
 * checked address is derived, the address and its QR stay visible,
 * copyable and shareable, even while Dojo is syncing, offline, not
 * synced, incomplete or failed. An unconfirmed Dojo state is said
 * quietly in the note under the address, never by hiding it or locking
 * copy and share. A payment check, and a payment check that failed,
 * are the same: the shown address stays copyable and shareable, and
 * the note says the payment is being checked. The screen moves
 * straight on to the next locally fresh address when local evidence
 * shows the shown one used. Copy and share are off only when no
 * address is shown, which happens only when no fresh address exists
 * (NoneFresh) or no key is selected.
 *
 * [offer] is the address on screen. [actionable] is true when [offer]
 * may be copied or shared, at [generation]. [note] is the quiet
 * advisory under the address.
 */
internal data class ReceiveScreenState(
    val offer: VerifiedReceiveOffer?,
    val actionable: Boolean,
    val generation: Int,
    val note: ReceiveNote,
)

internal sealed interface ReceiveNote {
    data object None : ReceiveNote
    /** The unused-address check has not confirmed yet. */
    data class Waiting(
        val state: FreshnessState,
        val lastGoodSync: Long,
        val paymentChecking: Boolean,
    ) : ReceiveNote
    /** No verified address can be offered for this selection. */
    data object Unavailable : ReceiveNote
}

/**
 * Decides the screen for [update] on [selected].
 *
 * [painted] is what the screen shows now for [paintedSelection].
 *
 * - A Ready result paints its verified offer, actionable. A failed
 *   payment check on that same address keeps it actionable and adds
 *   the payment advisory.
 * - A routine check that has not confirmed (syncing, offline, failed,
 *   incomplete or not synced) keeps the retained verified offer, or
 *   else the locally checked preview, visible and actionable, with the
 *   quiet note.
 * - Unverified keeps a locally checked address visible and actionable
 *   with an advisory; with no address at all it is unavailable.
 * - NoneFresh shows no address.
 * - A payment check keeps the watched address visible and actionable,
 *   with the payment advisory. When the local preview already moved
 *   past it, the preview replaces it directly and is actionable.
 * - An address whose payment check failed stays visible and actionable
 *   with the payment advisory, until a verified result replaces it or
 *   local evidence moves past it.
 * - A result for another selection never paints; the screen keeps what
 *   it shows only if that belongs to [selected].
 * - A different selection never inherits the previous one's address.
 */
internal fun receiveScreenState(
    update: ReceiveOfferUpdate?,
    selected: ReceiveOfferSelection?,
    painted: ReceiveScreenState?,
    paintedSelection: ReceiveOfferSelection?,
): ReceiveScreenState {
    val kept = painted?.takeIf {
        selected != null && paintedSelection == selected &&
            it.offer != null &&
            it.offer.collectionId == selected.collectionId &&
            it.offer.pubKey == selected.pubKey
    }
    if (selected == null) {
        return ReceiveScreenState(null, false, 0, ReceiveNote.Unavailable)
    }
    if (update == null || update.selection != selected) {
        return kept ?: ReceiveScreenState(null, false, 0, ReceiveNote.None)
    }
    val generation = update.generation
    val resolution = update.resolution
    if (update.paymentChecking) {
        val note = ReceiveNote.Waiting(
            (resolution as? ReceiveOfferResolution.Waiting)?.state ?: FreshnessState.SYNCING,
            (resolution as? ReceiveOfferResolution.Waiting)?.lastGoodSync ?: 0L,
            paymentChecking = true,
        )
        val current = kept?.offer
        val preview = update.preview
        // With nothing painted yet there is no shown address to have
        // moved past, so the preview is shown and stays copyable.
        val advanced = preview != null && current != null &&
            preview.address != current.address && preview.index > current.index
        return when {
            advanced -> ReceiveScreenState(preview, true, generation, note)
            current != null -> ReceiveScreenState(current, true, generation, note)
            preview != null -> ReceiveScreenState(preview, true, generation, note)
            else -> ReceiveScreenState(null, false, generation, note)
        }
    }
    if (resolution == ReceiveOfferResolution.NoneFresh) {
        return ReceiveScreenState(null, false, generation, ReceiveNote.Unavailable)
    }
    if (resolution is ReceiveOfferResolution.Ready) {
        val unconfirmed = update.unconfirmedPaid == resolution.offer.address
        return ReceiveScreenState(
            resolution.offer,
            actionable = true,
            generation = generation,
            note = if (unconfirmed) {
                ReceiveNote.Waiting(FreshnessState.FAILED, 0L, paymentChecking = true)
            } else {
                ReceiveNote.None
            },
        )
    }
    val lockedShown = update.unconfirmedPaid != null
    val note = if (resolution is ReceiveOfferResolution.Waiting) {
        ReceiveNote.Waiting(resolution.state, resolution.lastGoodSync, paymentChecking = false)
    } else {
        ReceiveNote.Waiting(FreshnessState.NOT_SYNCED, 0L, paymentChecking = false)
    }
    val retained = update.retained
    val preview = update.preview
    val shown = when {
        preview != null && retained != null && preview.address != retained.address &&
            preview.index > retained.index -> preview
        retained != null -> retained
        preview != null -> preview
        kept?.offer != null -> kept.offer
        else -> null
    }
    if (shown == null) {
        // Nothing derived yet: keep waiting quietly. A settled result
        // with no locally checked address has nothing to offer.
        val settledEmpty = resolution !is ReceiveOfferResolution.Waiting ||
            resolution.state != FreshnessState.SYNCING
        return if (kept == null && settledEmpty && preview == null && retained == null &&
            resolution !is ReceiveOfferResolution.Waiting
        ) {
            ReceiveScreenState(null, false, generation, ReceiveNote.Unavailable)
        } else {
            ReceiveScreenState(null, false, generation, note)
        }
    }
    val unconfirmed = lockedShown && shown.address == update.unconfirmedPaid
    val shownNote = if (unconfirmed && note is ReceiveNote.Waiting) {
        // A failed payment check did not confirm, so the advisory stays.
        note.copy(paymentChecking = true)
    } else {
        note
    }
    return ReceiveScreenState(shown, true, generation, shownNote)
}

/** A dialog action must revalidate its captured generation before use. */
internal fun receiveOfferForAction(
    display: ReceiveOfferDisplay.Ready?,
    generation: Int,
): VerifiedReceiveOffer? = display?.offer?.takeIf {
    display.generation == generation
}

/** Only Ready can paint, copy or share, and only at this generation. */
internal sealed interface ReceiveOfferDisplay {
    data object Checking : ReceiveOfferDisplay
    data object PaymentChecking : ReceiveOfferDisplay
    data object Unavailable : ReceiveOfferDisplay
    data class Ready(
        val generation: Int,
        val offer: VerifiedReceiveOffer,
    ) : ReceiveOfferDisplay
}
