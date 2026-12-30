package com.samourai.sentinel.ui.dojo.gapprobe

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The result dialog's wording: found coins already count in the
 * account, a stop before any address was checked is not "none found",
 * and a Dojo without an indexer still shows the can't-check message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GapProbeResultTextTest {

    private val ctx = ApplicationProvider.getApplicationContext<Application>()

    private fun report(
        chain: Int,
        start: Int = 0,
        endExclusive: Int = 1000,
        asked: Int = 0,
        unknown: Int = 0,
        used: List<UsedAddress> = emptyList(),
    ) = ChainReport(ProbeWindow(chain, start, endExclusive), asked, unknown, used)

    private fun result(
        status: GapProbeStatus,
        receiveAsked: Int = 0,
        changeAsked: Int = 0,
        total: Int = 2000,
        unknown: Int = 0,
        used: List<UsedAddress> = emptyList(),
    ) = GapProbeResult(
        status = status,
        receive = report(CHAIN_RECEIVE, asked = receiveAsked, unknown = unknown, used = used.filter { it.chain == CHAIN_RECEIVE }),
        change = report(CHAIN_CHANGE, start = 0, endExclusive = 1000, asked = changeAsked, used = used.filter { it.chain == CHAIN_CHANGE }),
        total = total,
    )

    @Test
    fun `added coins already count and the operator still has to extend Dojo`() {
        val used = listOf(UsedAddress(CHAIN_RECEIVE, 450, "tb1qfound", null))
        val text = GapProbeDialogs.resultText(ctx, result(GapProbeStatus.COMPLETE, 1000, 1000, used = used), added = true)
        assertTrue(text.contains("have been added to this account"))
        assertTrue(text.contains("now count in its balance"))
        assertTrue(text.contains("operator still needs to extend the look-ahead so the Dojo itself will track"))
        assertFalse(text.contains("won't show in Sentinel"))
        assertFalse(text.contains("won\'t show in Sentinel"))
    }

    @Test
    fun `cancel before any address was checked is not none found`() {
        val text = GapProbeDialogs.resultText(ctx, result(GapProbeStatus.CANCELLED, 0, 0, total = 2000), added = false)
        assertEquals(ctx.getString(R.string.gap_probe_nothing_checked_cancelled), text)
        assertFalse(text.contains(ctx.getString(R.string.gap_probe_nothing_found_partial)))
        assertFalse(text.contains("The results cover only those"))
    }

    @Test
    fun `error before any address was checked is not none found`() {
        val text = GapProbeDialogs.resultText(ctx, result(GapProbeStatus.FAILED, 0, 0, total = 2000), added = false)
        assertEquals(ctx.getString(R.string.gap_probe_nothing_checked_failed), text)
        assertFalse(text.contains(ctx.getString(R.string.gap_probe_nothing_found_partial)))
        assertFalse(text.contains("The results cover only those"))
    }

    @Test
    fun `a partial check with no used addresses still says none in the part that was checked`() {
        val text = GapProbeDialogs.resultText(ctx, result(GapProbeStatus.CANCELLED, 150, 150, total = 2000), added = false)
        assertTrue(text.contains("Stopped after 300 of 2000 addresses"))
        assertTrue(text.contains(ctx.getString(R.string.gap_probe_nothing_found_partial)))
        assertFalse(text.contains("Nothing was checked"))
    }

    @Test
    fun `unsupported Dojo with nothing checked still shows the indexer message`() {
        val text = GapProbeDialogs.resultText(ctx, result(GapProbeStatus.UNSUPPORTED, 0, 0, total = 2000), added = false)
        assertEquals(ctx.getString(R.string.gap_probe_unsupported_dojo), text)
        assertTrue(text.contains("/seen"))
        assertTrue(text.contains("indexer"))
        assertTrue(text.contains("bitcoind"))
    }
}
