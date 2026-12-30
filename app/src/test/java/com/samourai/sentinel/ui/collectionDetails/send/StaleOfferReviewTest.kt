package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator.Phase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleOfferReviewTest {

    @Test
    fun `other destinations and current offers get no new warning`() {
        listOf(
            OfferReviewState.NOT_AUTOMATIC_OFFER,
            OfferReviewState.CURRENT,
        ).forEach { state ->
            val decision = offerReviewDecision(state)
            assertNull(decision.warning)
            assertNull(decision.recomposeLabel)
            assertFalse(decision.recomposeEnabled)
        }
    }

    @Test
    fun `payment check suspends replacement without clearing the review`() {
        val decision = offerReviewDecision(OfferReviewState.CHECKING)
        assertEquals(
            "Payment detected; checking for a fresh address.",
            decision.warning,
        )
        assertNull(decision.recomposeLabel)
        assertFalse(decision.recomposeEnabled)
    }

    @Test
    fun `stale offer keeps snapshot and requires explicit recomposition`() {
        val decision = offerReviewDecision(OfferReviewState.STALE)
        assertEquals("Recompose with fresh address", decision.recomposeLabel)
        assertTrue(decision.recomposeEnabled)
        assertTrue(decision.warning.orEmpty().contains("has not changed"))
    }

    @Test
    fun `unavailable replacement cannot silently reuse the reviewed address`() {
        val decision = offerReviewDecision(OfferReviewState.UNAVAILABLE)
        assertEquals(STALE_OFFER_UNAVAILABLE, decision.warning)
        assertFalse(decision.recomposeEnabled)
    }

    @Test
    fun `queued and syncing refreshes suspend the review with the checking note`() {
        assertEquals(OfferReviewState.CHECKING, offerStateAfterInboundRefresh(Phase.QUEUED, null))
        assertEquals(OfferReviewState.CHECKING, offerStateAfterInboundRefresh(Phase.QUEUED, true))
        assertEquals(OfferReviewState.CHECKING, offerStateAfterInboundRefresh(Phase.SYNCING, false))
    }

    @Test
    fun `a synced refresh reads the evidence as it now stands`() {
        assertEquals(OfferReviewState.STALE, offerStateAfterInboundRefresh(Phase.SYNCED, true))
        assertEquals(OfferReviewState.CURRENT, offerStateAfterInboundRefresh(Phase.SYNCED, false))
    }

    @Test
    fun `a failed refresh still judges the unchanged local evidence`() {
        assertEquals(OfferReviewState.STALE, offerStateAfterInboundRefresh(Phase.FAILED, true))
        assertEquals(OfferReviewState.CURRENT, offerStateAfterInboundRefresh(Phase.FAILED, false))
    }

    @Test
    fun `unreadable evidence and absent phases change nothing`() {
        assertNull(offerStateAfterInboundRefresh(Phase.SYNCED, null))
        assertNull(offerStateAfterInboundRefresh(Phase.FAILED, null))
        assertNull(offerStateAfterInboundRefresh(null, true))
    }

    @Test
    fun `reviewed offer staleness follows the same doors as the fresh walk`() {
        val fresh = { address: String -> false }
        assertTrue(reviewedOfferIsStale("addr", 3, 5, setOf("addr"), fresh, fresh))
        assertTrue(reviewedOfferIsStale("addr", 3, 5, emptySet(), { it == "addr" }, fresh))
        assertTrue(reviewedOfferIsStale("addr", 3, 5, emptySet(), fresh, { it == "addr" }))
        assertTrue(reviewedOfferIsStale("addr", 3, 5, emptySet(), fresh, fresh))
        assertFalse(reviewedOfferIsStale("addr", 5, 5, emptySet(), fresh, fresh))
        assertFalse(reviewedOfferIsStale("addr", 7, 5, emptySet(), fresh, fresh))
        assertFalse(reviewedOfferIsStale("addr", null, 5, emptySet(), fresh, fresh))
        assertFalse(reviewedOfferIsStale("addr", 3, null, emptySet(), fresh, fresh))
    }

    @Test
    fun `recompose walks from the counter but never below the offer index`() {
        assertEquals(5, recomposeWalkStart(5, 3))
        assertEquals(7, recomposeWalkStart(5, 7))
        assertEquals(3, recomposeWalkStart(-2, 3))
        assertEquals(0, recomposeWalkStart(-2, null))
        assertEquals(4, recomposeWalkStart(4, 4))
    }
}
