package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.SyncRoundSignal
import com.samourai.sentinel.ui.collectionDetails.send.SendViewModel.SpendBlocker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #702/#704: the quiet rule. A pool-derived verdict posted while a sync
 * round is still running was judged against a UTXO pool that round is
 * rewriting - the compose refusal and the no-funds and
 * insufficient-funds reads - so it stays unnamed; the round's own table
 * writes re-run prepareSpend and land the honest verdict. Nothing else
 * is ever quieted: the Dojo refusal speaks, every form error speaks,
 * the selection refusals speak, and the pool-derived verdicts speak
 * once no round is in flight.
 */
class SpendBlockerQuietTest {

    @Test
    fun composeRefusalIsQuietWhileARoundRuns() {
        assertTrue(shouldBeQuiet(SpendBlocker.CANNOT_COMPOSE, roundInFlight = true))
    }

    @Test
    fun composeRefusalSpeaksOnceNoRoundIsInFlight() {
        assertFalse(shouldBeQuiet(SpendBlocker.CANNOT_COMPOSE, roundInFlight = false))
    }

    @Test
    fun dojoRefusalIsNeverQuiet() {
        assertFalse(shouldBeQuiet(SpendBlocker.NO_DOJO, roundInFlight = true))
        assertFalse(shouldBeQuiet(SpendBlocker.NO_DOJO, roundInFlight = false))
    }

    @Test
    fun formErrorsAreNeverQuiet() {
        listOf(
            SpendBlocker.NONE,
            SpendBlocker.NO_ADDRESS,
            SpendBlocker.INVALID_ADDRESS,
            SpendBlocker.WRONG_NETWORK,
            SpendBlocker.NO_AMOUNT,
        ).forEach { blocker ->
            assertFalse(shouldBeQuiet(blocker, roundInFlight = true))
        }
    }

    @Test
    fun selectionAndFeeErrorsAreNeverQuiet() {
        listOf(
            SpendBlocker.SELECTION_INSUFFICIENT,
            SpendBlocker.SELECTION_BLOCKED,
            SpendBlocker.SELECTION_MISSING,
            SpendBlocker.INVALID_FEE,
            SpendBlocker.DESTINATION_UNVERIFIED,
        ).forEach { blocker ->
            assertFalse(shouldBeQuiet(blocker, roundInFlight = true))
        }
    }

    @Test
    fun poolReadsAreQuietWhileARoundRuns() {
        listOf(
            SpendBlocker.CANNOT_COMPOSE,
            SpendBlocker.NO_FUNDS,
            SpendBlocker.INSUFFICIENT_FUNDS,
        ).forEach { blocker ->
            assertTrue(shouldBeQuiet(blocker, roundInFlight = true))
        }
    }

    @Test
    fun poolReadsSpeakOnceNoRoundIsInFlight() {
        listOf(
            SpendBlocker.CANNOT_COMPOSE,
            SpendBlocker.NO_FUNDS,
            SpendBlocker.INSUFFICIENT_FUNDS,
        ).forEach { blocker ->
            assertFalse(shouldBeQuiet(blocker, roundInFlight = false))
        }
    }

    @Test
    fun roundSignalTracksItsOwnFlight() {
        SyncRoundSignal.end()
        assertFalse(SyncRoundSignal.isRoundInFlight)
        SyncRoundSignal.begin()
        assertTrue(SyncRoundSignal.isRoundInFlight)
        SyncRoundSignal.end()
        assertFalse(SyncRoundSignal.isRoundInFlight)
    }
}
