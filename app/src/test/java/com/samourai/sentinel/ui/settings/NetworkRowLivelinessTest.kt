package com.samourai.sentinel.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRowLivelinessTest {

    private val now = 2_000_000L
    private val grace = NetworkRowLiveliness.GRACE_MS

    @Test
    fun graceWindowIsInTheAgreedRangeAndInclusive() {
        assertTrue(grace in 45_000L..60_000L)
        assertTrue(NetworkRowLiveliness.withinGrace(now, now))
        assertTrue(NetworkRowLiveliness.withinGrace(now - grace, now))
        assertFalse(NetworkRowLiveliness.withinGrace(now - grace - 1, now))
        assertFalse(NetworkRowLiveliness.withinGrace(now + 1, now))
        assertFalse(NetworkRowLiveliness.withinGrace(null, now))
    }

    @Test
    fun lastGoodIsHeldFromTheStartOfTheCheckNotTheAgeOfTheConfirmation() {
        // A success from well before the window still stays last-good
        // while a fresh re-check is inside 60s.
        assertTrue(
            NetworkRowLiveliness.holdLastGood(
                confirmedAtMillis = now - grace * 5,
                checkingSinceMillis = now - 1_000,
                now = now,
            ),
        )
        assertTrue(
            NetworkRowLiveliness.holdLastGood(
                confirmedAtMillis = now - grace * 5,
                checkingSinceMillis = null,
                now = now,
            ),
        )
        assertFalse(
            NetworkRowLiveliness.holdLastGood(
                confirmedAtMillis = now - grace * 5,
                checkingSinceMillis = now - grace - 1,
                now = now,
            ),
        )
        assertFalse(
            NetworkRowLiveliness.holdLastGood(
                confirmedAtMillis = null,
                checkingSinceMillis = now,
                now = now,
            ),
        )
    }

    @Test
    fun decideHoldsLastGoodQuietlyAndAlarmsOnlyAfterGraceOrAHardFailure() {
        val held = NetworkRowLiveliness.decide(
            hardFailure = false,
            confirmedAtMillis = now - grace * 5,
            checkingSinceMillis = now - 1_000,
            now = now,
        )
        assertEquals(NetworkRowLiveliness.Phase.LAST_GOOD, held.phase)
        assertEquals(NetworkRowLiveliness.Tone.GREEN, held.tone)
        assertFalse(held.showRetry)

        val unchecked = NetworkRowLiveliness.decide(
            hardFailure = false,
            confirmedAtMillis = null,
            checkingSinceMillis = now - 1_000,
            now = now,
        )
        assertEquals(NetworkRowLiveliness.Phase.UNCHECKED, unchecked.phase)
        assertEquals(NetworkRowLiveliness.Tone.QUIET, unchecked.tone)
        assertFalse(unchecked.showRetry)

        val retrying = NetworkRowLiveliness.decide(
            hardFailure = true,
            confirmedAtMillis = null,
            checkingSinceMillis = now - 1_000,
            now = now,
            retrying = true,
        )
        assertEquals(NetworkRowLiveliness.Phase.RETRYING, retrying.phase)
        assertEquals(NetworkRowLiveliness.Tone.QUIET, retrying.tone)
        assertEquals(NetworkRowLiveliness.CHECKING, NetworkRowLiveliness.CHECKING)
        assertFalse(retrying.showRetry)

        val lapsed = NetworkRowLiveliness.decide(
            hardFailure = false,
            confirmedAtMillis = now - grace * 5,
            checkingSinceMillis = now - grace - 1,
            now = now,
        )
        assertEquals(NetworkRowLiveliness.Phase.GRACE_EXCEEDED, lapsed.phase)
        assertEquals(NetworkRowLiveliness.Tone.AMBER, lapsed.tone)
        assertTrue(lapsed.showRetry)

        val hard = NetworkRowLiveliness.decide(
            hardFailure = true,
            confirmedAtMillis = now,
            checkingSinceMillis = now,
            now = now,
        )
        assertEquals(NetworkRowLiveliness.Phase.HARD_FAILURE, hard.phase)
        assertTrue(hard.showRetry)
    }

    @Test
    fun retryIsOnlyForAHardFailureOrALapsedGraceWindow() {
        assertEquals(
            NetworkRowLiveliness.RetryReason.HARD_FAILURE,
            NetworkRowLiveliness.retryReason(
                hardFailure = true,
                confirmedAtMillis = now,
                now = now,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.NONE,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = now - grace * 5,
                now = now,
                checkingSinceMillis = now - 1_000,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.GRACE_EXCEEDED,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = now - grace * 5,
                now = now,
                checkingSinceMillis = now - grace - 1,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.NONE,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = null,
                now = now,
                checkingSinceMillis = now - 1_000,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.GRACE_EXCEEDED,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = null,
                now = now,
                checkingSinceMillis = now - grace - 1,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.NONE,
            NetworkRowLiveliness.retryReason(
                hardFailure = true,
                confirmedAtMillis = null,
                now = now,
                checkingSinceMillis = now,
                retrying = true,
            ),
        )
        assertFalse(
            NetworkRowLiveliness.showRetry(NetworkRowLiveliness.RetryReason.NONE),
        )
        assertTrue(
            NetworkRowLiveliness.showRetry(NetworkRowLiveliness.RetryReason.GRACE_EXCEEDED),
        )
        assertTrue(
            NetworkRowLiveliness.showRetry(NetworkRowLiveliness.RetryReason.HARD_FAILURE),
        )
    }
}
