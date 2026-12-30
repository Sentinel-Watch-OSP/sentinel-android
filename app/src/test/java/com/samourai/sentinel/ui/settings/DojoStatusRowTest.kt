package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DojoStatusRowTest {

    private val now = 1_000_000L
    private val grace = NetworkRowLiveliness.GRACE_MS

    @Test
    fun rowFollowsTheLastContact() {
        assertEquals(
            DojoRowPresentation(DojoStatusRow.CONNECTED, DojoRowTone.GREEN),
            DojoStatusRow.present(DojoContact.Reachable(now - 1_000), now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.NOT_CHECKED, DojoRowTone.QUIET),
            DojoStatusRow.present(DojoContact.Unknown, now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.CHECKING, DojoRowTone.AMBER),
            DojoStatusRow.present(
                DojoContact.Unknown, now, torReady = true, checking = true,
                checkingSinceMillis = now,
            ),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.DOJO_ERROR, DojoRowTone.AMBER, showRetry = true),
            DojoStatusRow.present(DojoContact.DojoError(now, 500, "http"), now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.TOR_LAYER, DojoRowTone.RED, showRetry = true),
            DojoStatusRow.present(
                DojoContact.Unreachable(now, "socks"),
                now,
                torReady = true,
                checking = false,
            ),
        )
    }

    @Test
    fun anOlderContactStaysGreenQuietlyWhileARecheckRuns() {
        val older = DojoContact.Reachable(now - grace * 5)
        val row = DojoStatusRow.present(
            older, now, torReady = true, checking = true,
            checkingSinceMillis = now - 1_000,
        )
        assertEquals(DojoStatusRow.CONNECTED, row.text)
        assertEquals(DojoRowTone.GREEN, row.tone)
        assertFalse(row.showRetry)
        assertTrue(DojoStatusRow.shouldProbe(older, now, torReady = true))
    }

    @Test
    fun graceExceededAndHardFailuresOfferRetryAndARetryShowsChecking() {
        val older = DojoContact.Reachable(now - grace * 5)
        val lapsed = DojoStatusRow.present(
            older, now, torReady = true, checking = true,
            checkingSinceMillis = now - grace - 1,
        )
        assertEquals(DojoStatusRow.COULD_NOT_CONFIRM, lapsed.text)
        assertEquals(DojoRowTone.AMBER, lapsed.tone)
        assertTrue(lapsed.showRetry)
        assertTrue(DojoStatusRow.shouldProbe(older, now, torReady = true))
        assertTrue(DojoStatusRow.shouldProbe(DojoContact.Unknown, now, torReady = true))
        assertFalse(
            DojoStatusRow.shouldProbe(DojoContact.DojoError(now, 500, "http"), now, torReady = true),
        )
        assertFalse(
            DojoStatusRow.shouldProbe(DojoContact.Unreachable(now, "io"), now, torReady = true),
        )
        assertTrue(
            DojoStatusRow.shouldProbe(DojoContact.Unreachable(now, "io"), now, torReady = true, force = true),
        )
        val retrying = DojoStatusRow.present(
            DojoContact.Unreachable(now, "io"),
            now,
            torReady = true,
            checking = true,
            checkingSinceMillis = now,
            retrying = true,
        )
        assertEquals(DojoStatusRow.CHECKING, retrying.text)
        // #865: "Checking…" is amber, matching the explorer row.
        assertEquals(DojoRowTone.AMBER, retrying.tone)
        assertFalse(retrying.showRetry)
    }

    @Test
    fun torDownNeverPaintsGreenButANotReadyGapCanKeepIt() {
        val reachable = DojoContact.Reachable(now - 1_000)
        val down = DojoStatusRow.present(
            reachable, now, torReady = false, checking = true, torDown = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, down.text)
        assertEquals(DojoRowTone.QUIET, down.tone)
        assertFalse(down.showRetry)
        val gap = DojoStatusRow.present(
            reachable, now, torReady = false, checking = true, torDown = false,
            checkingSinceMillis = now,
        )
        assertEquals(DojoStatusRow.CONNECTED, gap.text)
        assertEquals(DojoRowTone.GREEN, gap.tone)
        assertFalse(gap.showRetry)
        assertFalse(DojoStatusRow.shouldProbe(reachable, now, torReady = false))
    }

    @Test
    fun dojoAndExplorerShareTheUncheckedAndCheckingCopy() {
        assertEquals(NetworkRowLiveliness.NOT_CHECKED, DojoStatusRow.NOT_CHECKED)
        assertEquals(NetworkRowLiveliness.CHECKING, DojoStatusRow.CHECKING)
        assertEquals(NetworkRowLiveliness.COULD_NOT_CONFIRM, DojoStatusRow.COULD_NOT_CONFIRM)
    }


    @Test
    fun anOnNotReadyGapHoldsLastGreenOnlyForSixtySeconds() {
        val reachable = DojoContact.Reachable(now - grace * 5)
        val started = DojoStatusRow.nextCheckingSince(
            current = null,
            now = now,
            checking = false,
            retrying = false,
            torReady = false,
            torDown = false,
            torBootstrapping = false,
        )
        assertEquals(now, started)
        val held = DojoStatusRow.present(
            reachable, now, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = started,
        )
        assertEquals(DojoStatusRow.CONNECTED, held.text)
        assertEquals(DojoRowTone.GREEN, held.tone)
        assertFalse(held.showRetry)

        val later = DojoStatusRow.nextCheckingSince(
            current = started,
            now = now + 30_000,
            checking = false,
            retrying = false,
            torReady = false,
            torDown = false,
            torBootstrapping = false,
        )
        assertEquals(started, later)

        val lapsed = DojoStatusRow.present(
            reachable, now + grace + 1, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = started,
        )
        assertEquals(DojoStatusRow.COULD_NOT_CONFIRM, lapsed.text)
        assertEquals(DojoRowTone.AMBER, lapsed.tone)
        assertTrue(lapsed.showRetry)
    }

    @Test
    fun aNullClockInANotReadyGapDoesNotHoldLastGreen() {
        val reachable = DojoContact.Reachable(now - grace * 5)
        val row = DojoStatusRow.present(
            reachable, now, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = null,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, row.text)
        assertEquals(DojoRowTone.QUIET, row.tone)
        assertFalse(row.showRetry)
    }

    @Test
    fun startingAndBootstrapNeverKeepLastGreenAndClearTheGapClock() {
        val reachable = DojoContact.Reachable(now - 1_000)
        val starting = DojoStatusRow.present(
            reachable, now, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = now, torBootstrapping = true,
        )
        assertEquals(DojoStatusRow.WAITING_FOR_TOR, starting.text)
        assertEquals(DojoRowTone.AMBER, starting.tone)
        assertFalse(starting.showRetry)
        assertNull(
            DojoStatusRow.nextCheckingSince(
                current = now,
                now = now + 1_000,
                checking = false,
                retrying = false,
                torReady = false,
                torDown = false,
                torBootstrapping = true,
            ),
        )
    }

    @Test
    fun idleAndReadyClearsTheClockAndStillKeepsLastGood() {
        assertNull(
            DojoStatusRow.nextCheckingSince(
                current = now,
                now = now + 1_000,
                checking = false,
                retrying = false,
                torReady = true,
                torDown = false,
                torBootstrapping = false,
            ),
        )
        val idle = DojoStatusRow.present(
            DojoContact.Reachable(now - grace * 5),
            now,
            torReady = true,
            checking = false,
            checkingSinceMillis = null,
        )
        assertEquals(DojoStatusRow.CONNECTED, idle.text)
        assertEquals(DojoRowTone.GREEN, idle.tone)
        assertFalse(idle.showRetry)
    }

    // ---- #648: verified liveness ----

    @Test
    fun verifyingShowsWaitingForTorNeverRedEvenWithALeftoverUnreachable() {
        val leftovers = listOf(
            DojoContact.Unreachable(now - 1_000, "socks"),
            DojoContact.DojoError(now - 1_000, 500, "http"),
            DojoContact.Reachable(now - grace * 100),
        )
        for (contact in leftovers) {
            val row = DojoStatusRow.present(
                contact, now, torReady = false, checking = false,
                checkingSinceMillis = now - grace * 10, torVerifying = true,
            )
            assertEquals(DojoStatusRow.WAITING_FOR_TOR, row.text)
            assertEquals(DojoRowTone.AMBER, row.tone)
            assertFalse(row.showRetry)
            assertFalse(row.text == DojoStatusRow.DOJO_ERROR)
            assertFalse(row.text == DojoStatusRow.TOR_LAYER)
            assertFalse(row.text == DojoStatusRow.APP_LAYER)
        }
    }

    @Test
    fun verifyingBeatsARetryInFlightAndABootstrapShowsTheSameLine() {
        val retrying = DojoStatusRow.present(
            DojoContact.Unreachable(now, "io"), now, torReady = false, checking = true,
            checkingSinceMillis = now, retrying = true, torVerifying = true,
        )
        assertEquals(DojoStatusRow.WAITING_FOR_TOR, retrying.text)
        val bootstrapping = DojoStatusRow.present(
            DojoContact.Unreachable(now, "io"), now, torReady = false, checking = false,
            torBootstrapping = true,
        )
        assertEquals(DojoStatusRow.WAITING_FOR_TOR, bootstrapping.text)
        assertEquals(DojoRowTone.AMBER, bootstrapping.tone)
    }

    @Test
    fun tornDownStaysQuietNotCheckedEvenIfVerifyingIsSet() {
        val row = DojoStatusRow.present(
            DojoContact.Reachable(now), now, torReady = false, checking = false,
            torDown = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, row.text)
        assertEquals(DojoRowTone.QUIET, row.tone)
    }

    @Test
    fun afterVerificationALeftoverFailureStillNeedsAProbeNotAPaint() {
        // Verification resets the contact to unknown, so the row is quiet
        // and the probe is allowed. A hard failure that survived would
        // paint, which is why the reset is part of the phase change.
        val unknown = DojoStatusRow.present(
            DojoContact.Unknown, now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, unknown.text)
        assertTrue(DojoStatusRow.shouldProbe(DojoContact.Unknown, now, torReady = true, torLive = true))
    }

    @Test
    fun shouldProbeIsGatedOnVerifiedLivenessEvenWhenTheSnapshotIsReady() {
        for (contact in listOf(
            DojoContact.Unknown,
            DojoContact.Reachable(now),
            DojoContact.Unreachable(now, "io"),
        )) {
            assertFalse(
                DojoStatusRow.shouldProbe(contact, now, torReady = true, torLive = false),
            )
            assertFalse(
                DojoStatusRow.shouldProbe(contact, now, torReady = true, force = true, torLive = false),
            )
        }
        assertTrue(
            DojoStatusRow.shouldProbe(
                DojoContact.Unreachable(now, "io"), now, torReady = true, force = true, torLive = true,
            ),
        )
    }

    @Test
    fun anUnknownContactWithACheckInFlightIsAmberChecking() {
        val row = DojoStatusRow.present(
            DojoContact.Unknown, now, torReady = true, checking = true,
            checkingSinceMillis = now, retrying = false,
        )
        assertEquals(DojoStatusRow.CHECKING, row.text)
        assertEquals(DojoRowTone.AMBER, row.tone)
        assertFalse(row.showRetry)
    }

    @Test
    fun checkingOnResumeAfterATorRestartIsAmberLikeTheExplorerRow() {
        // #865: after a background pause Tor restarts and the Dojo row
        // re-checks as a recovery (retrying), which used to paint the
        // "Checking…" line quiet while the explorer row painted it amber.
        val contacts = listOf(
            DojoContact.Unknown,
            DojoContact.Reachable(now - 1_000),
            DojoContact.DojoError(now, 500, "http"),
            DojoContact.Unreachable(now, "socks"),
        )
        for (contact in contacts) {
            val row = DojoStatusRow.present(
                contact, now, torReady = true, checking = true,
                checkingSinceMillis = now, retrying = true,
            )
            assertEquals(contact.toString(), DojoStatusRow.CHECKING, row.text)
            assertEquals(contact.toString(), DojoRowTone.AMBER, row.tone)
            assertFalse(contact.toString(), row.showRetry)
        }
    }

    @Test
    fun anIdleUnknownContactStaysQuietNotChecked() {
        val row = DojoStatusRow.present(
            DojoContact.Unknown, now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, row.text)
        assertEquals(DojoRowTone.QUIET, row.tone)
        assertFalse(row.showRetry)
    }

    @Test
    fun anUnknownContactStillCheckingPastGraceIsCouldNotConfirm() {
        val row = DojoStatusRow.present(
            DojoContact.Unknown, now, torReady = true, checking = true,
            checkingSinceMillis = now - grace - 1, retrying = false,
        )
        assertEquals(DojoStatusRow.COULD_NOT_CONFIRM, row.text)
        assertEquals(DojoRowTone.AMBER, row.tone)
        assertTrue(row.showRetry)
    }

    @Test
    fun aReachableContactStillHoldsGreenWhileARecheckRunsInsideGrace() {
        val row = DojoStatusRow.present(
            DojoContact.Reachable(now - 1_000), now, torReady = true, checking = true,
            checkingSinceMillis = now,
        )
        assertEquals(DojoStatusRow.CONNECTED, row.text)
        assertEquals(DojoRowTone.GREEN, row.tone)
        assertFalse(row.showRetry)
    }

    // ---- #719: registration burst tone hold ----

    @Test
    fun aBurstInFlightHoldsAmberAgainstEveryTransientContact() {
        // A transient Unreachable mid-round paints amber, never red.
        val unreachable = DojoStatusRow.present(
            DojoContact.Unreachable(now, "socks"), now,
            torReady = true, checking = false,
            registrationInFlight = true,
        )
        assertEquals(DojoStatusRow.CHECKING, unreachable.text)
        assertEquals(DojoRowTone.AMBER, unreachable.tone)
        assertFalse(unreachable.showRetry)

        // A DojoError, a stale Reachable, a fresh Reachable (the usual
        // mid-burst contact), and an Unknown contact all hold the same
        // amber while paths tick.
        for (contact in listOf(
            DojoContact.DojoError(now, 500, "http"),
            DojoContact.Reachable(now - NetworkRowLiveliness.GRACE_MS - 1),
            DojoContact.Reachable(now),
            DojoContact.Unknown,
        )) {
            val row = DojoStatusRow.present(
                contact, now, torReady = true, checking = false,
                registrationInFlight = true,
            )
            assertEquals(DojoStatusRow.CHECKING, row.text)
            assertEquals(DojoRowTone.AMBER, row.tone)
            assertFalse(row.showRetry)
        }

        // The burst ends: the row returns to the real contact at once.
        val restored = DojoStatusRow.present(
            DojoContact.Reachable(now - 1_000), now,
            torReady = true, checking = false,
            registrationInFlight = false,
        )
        assertEquals(DojoStatusRow.CONNECTED, restored.text)
        assertEquals(DojoRowTone.GREEN, restored.tone)

        // #779: if the mid-burst DojoError were left in place, the row
        // would stay amber with a retry cue. A successful complete must
        // hand present() a fresh Reachable instead.
        val staleError = DojoStatusRow.present(
            DojoContact.DojoError(now, 500, "http"), now,
            torReady = true, checking = false,
            registrationInFlight = false,
        )
        assertEquals(DojoStatusRow.DOJO_ERROR, staleError.text)
        assertEquals(DojoRowTone.AMBER, staleError.tone)
        assertTrue(staleError.showRetry)
        assertFalse(
            DojoStatusRow.shouldProbe(
                DojoContact.DojoError(now, 500, "http"), now, torReady = true,
            ),
        )
    }

    @Test
    fun aFullyFailedBurstStillPaintsTheRealError() {
        val failed = DojoStatusRow.present(
            DojoContact.DojoError(now, 400, "http"), now,
            torReady = true, checking = false,
            registrationInFlight = false,
        )
        assertEquals(DojoStatusRow.DOJO_ERROR, failed.text)
        assertEquals(DojoRowTone.AMBER, failed.tone)
        assertTrue(failed.showRetry)
    }

    @Test
    fun torDownStillWinsOverABurstInFlight() {
        // #719: Tor down is the one state that beats the hold - the
        // registration cannot run without it, and the quiet not-checked
        // row is the fail-closed answer.
        val row = DojoStatusRow.present(
            DojoContact.Unreachable(now, "io"), now,
            torReady = false, checking = false,
            torDown = true,
            registrationInFlight = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, row.text)
        assertEquals(DojoRowTone.QUIET, row.tone)
        assertFalse(row.showRetry)
    }

    // ---- #819: name the layer, and re-check after Tor drops ----

    @Test
    fun aGenuineFailureNamesTorDojoOrTheAppAndDoesNotEchoTheTransport() {
        val socks = DojoStatusRow.present(
            DojoContact.Unreachable(now, "socks"), now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.TOR_LAYER, socks.text)
        assertEquals(DojoRowTone.RED, socks.tone)
        assertTrue(socks.showRetry)

        val timeout = DojoStatusRow.present(
            DojoContact.Unreachable(now, "timeout"), now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.TIMEOUT_LAYER, timeout.text)
        assertEquals(DojoRowTone.RED, timeout.tone)
        assertTrue(timeout.showRetry)
        assertFalse(timeout.text.contains("app"))
        assertFalse(timeout.text.contains("onion"))

        val io = DojoStatusRow.present(
            DojoContact.Unreachable(now, "io"), now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.APP_LAYER, io.text)

        val leaked = DojoStatusRow.present(
            DojoContact.Unreachable(now, "abcd.onion"), now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.APP_LAYER, leaked.text)
        assertFalse(leaked.text.contains("onion"))
        assertFalse(leaked.text.contains("abcd"))

        val dojo = DojoStatusRow.present(
            DojoContact.DojoError(now, 500, "http"), now, torReady = true, checking = false,
        )
        assertEquals(DojoStatusRow.DOJO_ERROR, dojo.text)
        assertEquals(DojoRowTone.AMBER, dojo.tone)
        assertTrue(dojo.showRetry)
        assertFalse(dojo.text.contains("500"))
    }

    @Test
    fun aHardFailureIsProbedAgainOnlyWhileTorRecoveryIsArmed() {
        val error = DojoContact.DojoError(now, 500, "http")
        val socks = DojoContact.Unreachable(now, "socks")
        assertFalse(DojoStatusRow.shouldProbe(error, now, torReady = true, torLive = true))
        assertFalse(DojoStatusRow.shouldProbe(socks, now, torReady = true, torLive = true))
        assertTrue(
            DojoStatusRow.shouldProbe(
                error, now, torReady = true, torLive = true, recovering = true,
            ),
        )
        assertTrue(
            DojoStatusRow.shouldProbe(
                socks, now, torReady = true, torLive = true, recovering = true,
            ),
        )
        // Recovery does not open a probe while Tor itself is still unverified.
        assertFalse(
            DojoStatusRow.shouldProbe(
                error, now, torReady = true, torLive = false, recovering = true,
            ),
        )
        assertFalse(
            DojoStatusRow.shouldProbe(
                error, now, torReady = false, torLive = true, recovering = true,
            ),
        )
    }
}
