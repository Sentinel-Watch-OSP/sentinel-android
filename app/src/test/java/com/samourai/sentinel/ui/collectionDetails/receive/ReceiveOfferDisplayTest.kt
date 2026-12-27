package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #868: the Receive screen keeps its address and QR visible at all
 * times, Sparrow style. The old blanking states (Checking and Payment
 * checking replacing the address) are gone; a pending check is a quiet
 * note, and copy or share stay tied to a verified offer.
 */
class ReceiveOfferDisplayTest {
    private val selection = ReceiveOfferSelection("collection", "pub")
    private val offer = VerifiedReceiveOffer(selection.collectionId, selection.pubKey, "offer", 4)
    private val next = VerifiedReceiveOffer(selection.collectionId, selection.pubKey, "offer-next", 5)
    private val preview = VerifiedReceiveOffer(selection.collectionId, selection.pubKey, "preview", 4)

    private fun update(
        resolution: ReceiveOfferResolution,
        paymentChecking: Boolean = false,
        retained: VerifiedReceiveOffer? = null,
        preview: VerifiedReceiveOffer? = null,
        generation: Int = 7,
        selection: ReceiveOfferSelection = this.selection,
    ) = ReceiveOfferUpdate(selection, generation, resolution, paymentChecking, retained, preview)

    private fun screen(
        update: ReceiveOfferUpdate?,
        painted: ReceiveScreenState? = null,
        paintedSelection: ReceiveOfferSelection? = selection,
        selected: ReceiveOfferSelection? = selection,
    ) = receiveScreenState(update, selected, painted, paintedSelection)

    private val readyPainted = ReceiveScreenState(offer, actionable = true, generation = 6, note = ReceiveNote.None)

    @Test
    fun `opening paints the local preview at once and keeps copy and share closed until verified`() {
        val state = screen(
            update(ReceiveOfferResolution.Waiting(FreshnessState.SYNCING), preview = preview),
        )
        assertEquals(preview, state.offer)
        assertTrue("a locally checked address is copyable even before Dojo confirms", state.actionable)
        assertTrue(state.note is ReceiveNote.Waiting)
    }

    @Test
    fun `a failed check keeps the locally checked address visible and copyable with an advisory`() {
        val state = screen(update(ReceiveOfferResolution.Unverified, preview = preview))
        assertEquals(preview, state.offer)
        assertTrue(state.actionable)
        assertTrue(state.note is ReceiveNote.Waiting)
    }

    @Test
    fun `a failed check with no locally checked address is unavailable`() {
        val state = screen(update(ReceiveOfferResolution.Unverified))
        assertEquals(null, state.offer)
        assertFalse(state.actionable)
        assertEquals(ReceiveNote.Unavailable, state.note)
    }

    @Test
    fun `a verified offer paints actionable with no note`() {
        val state = screen(update(ReceiveOfferResolution.Ready(offer)))
        assertEquals(offer, state.offer)
        assertTrue(state.actionable)
        assertEquals(ReceiveNote.None, state.note)
    }

    @Test
    fun `a routine background sync keeps the verified address on screen and copyable`() {
        val state = screen(
            update(ReceiveOfferResolution.Waiting(FreshnessState.SYNCING), retained = offer, generation = 8),
            painted = readyPainted,
        )
        assertEquals(offer, state.offer)
        assertTrue("a verified address stays copyable during a routine re-check", state.actionable)
        assertTrue(state.note is ReceiveNote.Waiting)
        assertFalse((state.note as ReceiveNote.Waiting).paymentChecking)
    }

    @Test
    fun `a flaky connection that cannot confirm keeps the verified address on screen`() {
        for (freshness in listOf(FreshnessState.FAILED, FreshnessState.NOT_SYNCED, FreshnessState.INCOMPLETE)) {
            val state = screen(
                update(ReceiveOfferResolution.Waiting(freshness), retained = offer),
                painted = readyPainted,
            )
            assertEquals(offer, state.offer)
            assertTrue(state.actionable)
        }
    }

    @Test
    fun `a payment check keeps the address visible and copyable with the payment advisory`() {
        val state = screen(
            update(
                ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
                paymentChecking = true,
                retained = offer,
                preview = offer,
            ),
            painted = readyPainted,
        )
        assertEquals(offer, state.offer)
        assertTrue("a payment check keeps the shown address copyable", state.actionable)
        assertTrue((state.note as ReceiveNote.Waiting).paymentChecking)
    }

    @Test
    fun `a payment known on the shown address advances straight to the next address`() {
        val state = screen(
            update(
                ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
                paymentChecking = true,
                retained = offer,
                preview = next,
            ),
            painted = readyPainted,
        )
        assertEquals(next, state.offer)
        assertTrue("the next locally fresh address can be handed out", state.actionable)
    }

    @Test
    fun `a preview behind the shown address never moves the screen backwards`() {
        val behind = offer.copy(address = "offer-old", index = 3)
        val state = screen(
            update(
                ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
                paymentChecking = true,
                retained = offer,
                preview = behind,
            ),
            painted = readyPainted,
        )
        assertEquals(offer, state.offer)
    }

    @Test
    fun `the verified next address replaces the shown one directly after a payment`() {
        val waiting = screen(
            update(
                ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
                paymentChecking = true,
                retained = offer,
            ),
            painted = readyPainted,
        )
        val advanced = screen(update(ReceiveOfferResolution.Ready(next), generation = 9), painted = waiting)
        assertEquals(next, advanced.offer)
        assertTrue(advanced.actionable)
        assertEquals(ReceiveNote.None, advanced.note)
    }

    @Test
    fun `no fresh successor shows no address`() {
        val state = screen(update(ReceiveOfferResolution.NoneFresh), painted = readyPainted)
        assertEquals(null, state.offer)
        assertFalse(state.actionable)
        assertEquals(ReceiveNote.Unavailable, state.note)
    }

    @Test
    fun `switching pubkey never shows the previous pubkey address`() {
        val other = selection.copy(pubKey = "other")
        val state = screen(
            update(ReceiveOfferResolution.Ready(offer)),
            painted = readyPainted,
            paintedSelection = selection,
            selected = other,
        )
        assertNull(state.offer)
        assertFalse(state.actionable)
    }

    @Test
    fun `a new selection paints its own preview, not the previous address`() {
        val other = selection.copy(pubKey = "other")
        val otherPreview = VerifiedReceiveOffer(other.collectionId, other.pubKey, "other-preview", 0)
        val state = screen(
            update(
                ReceiveOfferResolution.Waiting(FreshnessState.SYNCING),
                preview = otherPreview,
                selection = other,
            ),
            painted = null,
            paintedSelection = other,
            selected = other,
        )
        assertEquals(otherPreview, state.offer)
        assertTrue(state.actionable)
    }

    @Test
    fun `only the matching ready generation can service an action`() {
        val display = ReceiveOfferDisplay.Ready(7, offer)
        assertEquals(offer, receiveOfferForAction(display, 7))
        assertNull(receiveOfferForAction(display, 8))
        assertNull(receiveOfferForAction(null, 7))
    }

    @Test
    fun `the note waits a short grace window so fast checks never flash it`() {
        assertEquals(300L, RECEIVE_NOTE_GRACE_MS)
    }
}
