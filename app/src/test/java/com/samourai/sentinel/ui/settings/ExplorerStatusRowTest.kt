package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.ui.webview.ExplorerHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ExplorerStatusRowTest {

    private val now = 1_000_000L
    private val phases = NetworkRowLiveliness.Phase.values()

    private fun explorer(health: ExplorerHealth, phase: NetworkRowLiveliness.Phase) =
        ExplorerStatusRow.present(health, phase)

    @Test
    fun explorerCheckingIsAmberForAFirstCheckAndForATappedRetry() {
        // #865: both rows show the same colour while checking. A first
        // check with no last-known-good and a tapped retry are both
        // amber "Checking…" on the explorer row.
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.CHECKING, ExplorerRowTone.AMBER),
            explorer(ExplorerHealth.CHECKING, NetworkRowLiveliness.Phase.UNCHECKED),
        )
        for (health in ExplorerHealth.values()) {
            val row = explorer(health, NetworkRowLiveliness.Phase.RETRYING)
            if (health == ExplorerHealth.NONE ||
                health == ExplorerHealth.TOR_REQUIRED ||
                health == ExplorerHealth.TOR_STARTING
            ) {
                continue
            }
            assertEquals(health.toString(), ExplorerRowText.CHECKING, row.text)
            assertEquals(health.toString(), ExplorerRowTone.AMBER, row.tone)
        }
    }

    @Test
    fun everyDojoCheckingBranchIsAmberLikeTheExplorerRow() {
        val checking = listOf(
            // A registration burst in flight.
            DojoStatusRow.present(
                DojoContact.Unreachable(now, "socks"), now, torReady = true, checking = false,
                registrationInFlight = true,
            ),
            // A first check with no prior contact.
            DojoStatusRow.present(
                DojoContact.Unknown, now, torReady = true, checking = true,
                checkingSinceMillis = now,
            ),
            // A tap on retry, or a recovery re-check after resume.
            DojoStatusRow.present(
                DojoContact.Unreachable(now, "socks"), now, torReady = true, checking = true,
                checkingSinceMillis = now, retrying = true,
            ),
            DojoStatusRow.present(
                DojoContact.Reachable(now - 1_000), now, torReady = true, checking = true,
                checkingSinceMillis = now, retrying = true,
            ),
        )
        for (row in checking) {
            assertEquals(row.toString(), DojoStatusRow.CHECKING, row.text)
            assertEquals(row.toString(), DojoRowTone.AMBER, row.tone)
        }
    }

    @Test
    fun explorerIdleStatesStayQuietAndResultsKeepTheirTone() {
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.NOT_CHECKED, ExplorerRowTone.QUIET),
            explorer(ExplorerHealth.BOUND, NetworkRowLiveliness.Phase.UNCHECKED),
        )
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.NOT_CHECKED, ExplorerRowTone.QUIET),
            explorer(ExplorerHealth.UNREACHABLE, NetworkRowLiveliness.Phase.UNCHECKED),
        )
        for (phase in phases) {
            assertEquals(
                phase.toString(),
                ExplorerRowPresentation(ExplorerRowText.NONE, ExplorerRowTone.QUIET),
                explorer(ExplorerHealth.NONE, phase),
            )
            assertEquals(
                phase.toString(),
                ExplorerRowPresentation(ExplorerRowText.TOR_REQUIRED, ExplorerRowTone.RED),
                explorer(ExplorerHealth.TOR_REQUIRED, phase),
            )
            assertEquals(
                phase.toString(),
                ExplorerRowPresentation(ExplorerRowText.TOR_STARTING, ExplorerRowTone.AMBER),
                explorer(ExplorerHealth.TOR_STARTING, phase),
            )
        }
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.BOUND, ExplorerRowTone.GREEN),
            explorer(ExplorerHealth.BOUND, NetworkRowLiveliness.Phase.LAST_GOOD),
        )
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.THIRD_PARTY, ExplorerRowTone.THIRD_PARTY),
            explorer(ExplorerHealth.THIRD_PARTY, NetworkRowLiveliness.Phase.LAST_GOOD),
        )
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.COULD_NOT_CONFIRM, ExplorerRowTone.AMBER),
            explorer(ExplorerHealth.UNCONFIRMED, NetworkRowLiveliness.Phase.GRACE_EXCEEDED),
        )
        assertEquals(
            ExplorerRowPresentation(ExplorerRowText.UNREACHABLE, ExplorerRowTone.RED),
            explorer(ExplorerHealth.UNREACHABLE, NetworkRowLiveliness.Phase.HARD_FAILURE),
        )
    }

    @Test
    fun dojoIdleAndTorDownStayQuietWhileResultsKeepTheirTone() {
        val idle = DojoStatusRow.present(DojoContact.Unknown, now, torReady = true, checking = false)
        assertEquals(DojoStatusRow.NOT_CHECKED, idle.text)
        assertEquals(DojoRowTone.QUIET, idle.tone)
        val down = DojoStatusRow.present(
            DojoContact.Reachable(now - 1_000), now, torReady = false, checking = true, torDown = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, down.text)
        assertEquals(DojoRowTone.QUIET, down.tone)
        val green = DojoStatusRow.present(
            DojoContact.Reachable(now - 1_000), now, torReady = true, checking = false,
        )
        assertEquals(DojoRowTone.GREEN, green.tone)
        val red = DojoStatusRow.present(
            DojoContact.Unreachable(now, "socks"), now, torReady = true, checking = false,
        )
        assertEquals(DojoRowTone.RED, red.tone)
        val unconfirmed = DojoStatusRow.present(
            DojoContact.Unknown, now, torReady = true, checking = true,
            checkingSinceMillis = now - NetworkRowLiveliness.GRACE_MS - 1,
        )
        assertEquals(DojoStatusRow.COULD_NOT_CONFIRM, unconfirmed.text)
        assertEquals(DojoRowTone.AMBER, unconfirmed.tone)
        assertFalse(green.showRetry)
    }
}
