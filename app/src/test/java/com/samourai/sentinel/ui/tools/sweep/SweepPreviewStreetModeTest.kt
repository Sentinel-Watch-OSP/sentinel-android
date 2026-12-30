package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.MonetaryUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #643 / #741: the sweep preview painted the balance of the unspent
 * outputs and the cost of the sweep transaction in the clear with
 * street mode on. Both now read through [SweepPreviewAmounts]. Street
 * mode still masks the balance. The miner fee stays visible, and every
 * rewrite of the cost (slider, custom fee, back to slider) goes
 * through the same door.
 */
class SweepPreviewStreetModeTest {

    @Test
    fun `street mode masks the balance of unspent output`() {
        val text = SweepPreviewAmounts.balanceText(123_456L, streetMode = true)
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, text)
        assertFalse(text.any { it.isDigit() })
    }

    @Test
    fun `street mode leaves the cost of the sweep transaction visible`() {
        val text = SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "BTC")
        assertEquals("2345 sats", text)
        assertTrue(text.any { it.isDigit() })
    }

    @Test
    fun `street mode leaves the fee visible when the display preference is not masked`() {
        for (pref in listOf("BTC", "SATS", null)) {
            val text = SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = pref)
            assertEquals(pref ?: "default", "2345 sats", text)
            assertTrue(text.any { it.isDigit() })
        }
    }

    @Test
    fun `a masked display preference hides the sweep fee`() {
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "MASKED"),
        )
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            SweepPreviewAmounts.costText(2_345L, streetMode = false, balanceDisplayMode = "MASKED"),
        )
        assertFalse(
            SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "MASKED")
                .any { it.isDigit() }
        )
    }

    @Test
    fun `street mode off keeps the existing readouts`() {
        assertEquals(
            "${MonetaryUtil.getInstance().getBTCDecimalFormat(123_456L)} BTC",
            SweepPreviewAmounts.balanceText(123_456L, streetMode = false)
        )
        assertEquals(
            "2345 sats",
            SweepPreviewAmounts.costText(2_345L, streetMode = false, balanceDisplayMode = "BTC"),
        )
    }

    @Test
    fun `every preview write of the balance and the cost goes through the masking door`() {
        val preview = previewSource()

        // The balance line is drawn only through the helper, with the street-mode flag.
        assertTrue(preview.contains("binding.amount.text = SweepPreviewAmounts.balanceText("))
        assertEquals(1, Regex("""binding\.amount\.text\s*=""").findAll(preview).count())
        assertFalse(preview.contains("getBTCDecimalFormat"))

        // The fee text is the helper's own result: visible in sats unless
        // the display preference is masked.
        assertEquals(
            "2345 sats",
            SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "BTC"),
        )
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "MASKED"),
        )
        assertFalse(Regex("""\} sats"|\bfee sats"""").containsMatchIn(preview))

        // Initial render, slider change, custom rate, back-to-slider and the
        // #784 refresh re-apply all repaint through showCost.
        assertEquals(5, Regex("""\bshowCost\(""").findAll(preview).count() - 1)

        assertTrue(preview.contains("prefsUtil.streetMode == true"))
    }

    private fun previewSource(): String {
        val relative = "app/src/main/java/com/samourai/sentinel/ui/tools/sweep/SweepPrivKeyFragment.kt"
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
            .substringAfter("class PreviewBottomSheet")
            .substringBefore("class ScanPrivKeyFragment")
    }
}
