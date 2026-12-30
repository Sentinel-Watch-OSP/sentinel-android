package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * #158: the vocabulary seam + the single-flight holder. Pure JVM - no
 * Android surface, no Robolectric.
 */
class KeyRegistrationBurstTest {

    @Before
    fun resetBurstState() {
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
    }

    @After
    fun clearReachability() {
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
    }

    @Test
    fun progress_counts_attempts_under_the_renamed_vocabulary() {
        val text = KeyRegistrationBurst.progressText(14, 19)
        assertEquals(
            "Registering paths\u2026\n14 of 19",
            text
        )
        // #488: the counter is the whole of the last line, so a tick
        // cannot reflow the label.
        assertEquals(
            listOf("Registering paths\u2026", "14 of 19"),
            text.split('\n')
        )
    }

    @Test
    fun full_pass_states_the_plain_tally() {
        assertEquals(
            "Dojo connected (19 derivation paths registered)",
            KeyRegistrationBurst.resultText(19, 0, 19)
        )
    }

    @Test
    fun partial_pass_states_the_failed_delta_out_loud() {
        // The witnessed case: the row read "19 of 19" (attempts) while an
        // item failed - the completion must name the delta, not just say
        // "partial".
        assertEquals(
            "Dojo connected (18 of 19 derivation paths registered, 1 failed - Retry failed paths)",
            KeyRegistrationBurst.resultText(18, 1, 19)
        )
    }

    @Test
    fun erase_skip_shape_gets_the_retry_note_without_a_zero_failed_wart() {
        val text = KeyRegistrationBurst.resultText(17, 0, 19)
        assertTrue(text.contains("17 of 19 derivation paths registered"))
        assertFalse(text.contains("0 failed"))
        assertTrue(text.contains(KeyRegistrationBurst.RETRY_FAILED_PATHS))
        assertFalse(text.contains("retry pairing"))
        assertFalse(text.contains("unpair"))
    }

    @Test
    fun single_flight_blocks_a_second_burst_while_one_is_live() {
        assertTrue(KeyRegistrationBurst.markStarted())
        assertFalse(KeyRegistrationBurst.markStarted())
    }

    @Test
    fun completion_re_arms_the_gate_so_every_retry_round_reports() {
        // The every-time condition: each round fires its own report, so
        // the gate must re-arm at completion - never stick.
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.complete(18, 1, 19)
        assertFalse(KeyRegistrationBurst.inFlight)
        assertTrue(KeyRegistrationBurst.markStarted())
    }

    @Test
    fun in_flight_row_renders_the_re_entry_marker_from_state() {
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.begin(19)
        KeyRegistrationBurst.onItemStarted(14)
        assertEquals(
            "Registering paths\u2026\n14 of 19",
            KeyRegistrationBurst.statusText("Enabled")
        )
    }

    @Test
    fun partial_round_leaves_residue_on_the_rest_state_until_displaced() {
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.complete(18, 1, 19)
        assertEquals(
            "18 of 19 registered",
            KeyRegistrationBurst.residueText(18, 19)
        )
        assertEquals(
            "18 of 19 registered",
            KeyRegistrationBurst.statusText("Enabled")
        )
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.complete(19, 0, 19)
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
    }

    @Test
    fun empty_wallet_launch_resets_clean_with_no_residue() {
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.markFinished()
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
        assertTrue(KeyRegistrationBurst.markStarted())
    }

    // #409: the observer seam. The frozen-counter mechanism was that view
    // writes rode the launching activity instance; these pin the holder's
    // publish/subscribe contract instead.

    @Test
    fun subscribers_receive_every_progress_tick_and_the_completion_tally() {
        KeyRegistrationBurst.markStarted()
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.onItemStarted(1)
        KeyRegistrationBurst.onItemStarted(2)
        KeyRegistrationBurst.complete(2, 1, 3)
        KeyRegistrationBurst.unsubscribe(listener)
        assertEquals(
            listOf(
                BurstEvent.Progress(0, 3),
                BurstEvent.Progress(1, 3),
                BurstEvent.Progress(2, 3),
                BurstEvent.Finished(2, 1, 3, confirmedReachable = true)
            ),
            seen
        )
    }

    @Test
    fun a_mid_burst_subscriber_receives_the_current_count_immediately() {
        // The re-entry case at the heart of #409: a screen that appears
        // mid-burst must not wait for the NEXT tick to show a real count.
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(19)
        KeyRegistrationBurst.onItemStarted(14)
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        KeyRegistrationBurst.unsubscribe(listener)
        assertEquals(listOf(BurstEvent.Progress(14, 19)), seen)
    }

    @Test
    fun an_unsubscribed_listener_receives_nothing() {
        KeyRegistrationBurst.markStarted()
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        KeyRegistrationBurst.unsubscribe(listener)
        KeyRegistrationBurst.begin(2)
        KeyRegistrationBurst.onItemStarted(1)
        KeyRegistrationBurst.complete(2, 0, 2)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun a_cleared_in_flight_round_tells_listeners_to_redraw() {
        KeyRegistrationBurst.markStarted()
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        KeyRegistrationBurst.begin(4)
        KeyRegistrationBurst.onItemStarted(1)
        KeyRegistrationBurst.discardFailedPaths()
        KeyRegistrationBurst.complete(1, 0, 4)
        KeyRegistrationBurst.unsubscribe(listener)
        assertTrue(seen.any { it is BurstEvent.Cleared })
        assertTrue(seen.none { it is BurstEvent.Finished })
        assertFalse(KeyRegistrationBurst.inFlight)
        assertFalse(KeyRegistrationBurst.isInvalidated())
        assertEquals("Enabled", KeyRegistrationBurst.statusText("Enabled"))
    }

    @Test
    fun markFinished_redraws_a_visible_round_and_stays_silent_for_an_empty_wallet() {
        KeyRegistrationBurst.markStarted()
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        KeyRegistrationBurst.begin(2)
        KeyRegistrationBurst.markFinished()
        assertEquals(listOf(BurstEvent.Progress(0, 2), BurstEvent.Cleared), seen)
        KeyRegistrationBurst.unsubscribe(listener)

        KeyRegistrationBurst.markStarted()
        val silent = mutableListOf<BurstEvent>()
        val silentListener: (BurstEvent) -> Unit = { silent.add(it) }
        KeyRegistrationBurst.subscribe(silentListener)
        KeyRegistrationBurst.markFinished()
        KeyRegistrationBurst.unsubscribe(silentListener)
        assertTrue(silent.isEmpty())
    }

    @Test
    fun an_empty_wallet_after_a_completed_or_discarded_round_publishes_nothing() {
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.onItemStarted(2)
        KeyRegistrationBurst.complete(3, 0, 3)
        assertNoClearedOnEmptyWalletFinish()

        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.onItemStarted(1)
        KeyRegistrationBurst.complete(2, 1, 3)
        KeyRegistrationBurst.discardFailedPaths()
        assertNoClearedOnEmptyWalletFinish()
    }

    private fun assertNoClearedOnEmptyWalletFinish() {
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.markFinished()
        KeyRegistrationBurst.unsubscribe(listener)
        assertTrue(seen.none { it is BurstEvent.Cleared })
    }

    @Test
    fun the_empty_wallet_silent_reset_publishes_nothing() {
        // #98's silence leg must survive the seam: no event, no snackbar
        // for an empty wallet's skipped burst.
        KeyRegistrationBurst.markStarted()
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        KeyRegistrationBurst.markFinished()
        KeyRegistrationBurst.unsubscribe(listener)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun a_successful_complete_confirms_reachability_even_with_no_subscriber() {
        // #779: complete() confirms process-wide, so a mid-burst DojoError
        // does not survive even if the Network page was destroyed mid-round.
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        assertTrue(DojoReachability.current is DojoContact.DojoError)
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.complete(20, 0, 20)
        assertTrue(DojoReachability.current is DojoContact.Reachable)
    }

    @Test
    fun a_partial_round_with_at_least_one_registration_also_confirms() {
        DojoReachability.recordHttp(400, errorEnvelope = false, now = 10L)
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.complete(10, 10, 20)
        assertTrue(DojoReachability.current is DojoContact.Reachable)
    }

    @Test
    fun a_fully_failed_complete_leaves_the_last_real_contact() {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        val before = DojoReachability.current
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.complete(0, 20, 20)
        assertEquals(before, DojoReachability.current)
        assertTrue(DojoReachability.current is DojoContact.DojoError)
    }

    @Test
    fun the_empty_wallet_silent_reset_does_not_confirm_reachability() {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.markFinished()
        assertTrue(DojoReachability.current is DojoContact.DojoError)
    }
}
