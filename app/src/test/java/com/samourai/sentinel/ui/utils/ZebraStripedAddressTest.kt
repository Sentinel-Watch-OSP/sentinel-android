package com.samourai.sentinel.ui.utils

import android.content.Context
import android.graphics.Color
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.ContextThemeWrapper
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
 * #713: the zebra helper and the Send To field paint. Colour math
 * and chunking are tested with injected colours; the theme path
 * pins that resolved colours are real ARGB, not resource ids.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZebraStripedAddressTest {

    private val textDark = 0xFFEAEAEA.toInt()
    private val bgDark = 0xFF272727.toInt()
    private val textLight = 0xFF000000.toInt()
    private val bgLight = 0xFFFFFFFF.toInt()

    // 42-char and 62-char stand-ins for bech32 P2WPKH and P2TR.
    // stripe() does not validate the string, only paints it.
    private val p2wpkh = "bc1q" + "a".repeat(38)
    private val p2tr = "bc1p" + "b".repeat(58)

    @Test
    fun `empty and short addresses stay unspanned and unshortened`() {
        assertEquals("", ZebraStripedAddress.stripe("", textDark, bgDark).toString())
        val short = "bc1q"
        val painted = ZebraStripedAddress.stripe(short, textDark, bgDark)
        assertEquals(short, painted.toString())
        assertEquals(short.length, painted.length)
        assertFalse(ZebraStripedAddress.hasStripeSpans(painted))
    }

    @Test
    fun `stripe never rewrites characters and keeps the full length`() {
        for (addr in listOf(p2wpkh, p2tr, p2wpkh + "xy", "x".repeat(5))) {
            val painted = ZebraStripedAddress.stripe(addr, textDark, bgDark)
            assertEquals(addr, painted.toString())
            assertEquals(addr.length, painted.length)
        }
    }

    @Test
    fun `first chunk is unstyled, later alternate chunks sit on 4-char edges`() {
        val painted = ZebraStripedAddress.stripe(p2wpkh, textDark, bgDark) as Spanned
        val spans = painted.getSpans(0, painted.length, ForegroundColorSpan::class.java)
        assertTrue(spans.isNotEmpty())
        // chars 0-3 (first chunk) must stay unspanned
        assertEquals(0, painted.getSpans(0, ZebraStripedAddress.CHUNK, ForegroundColorSpan::class.java).size)
        for (span in spans) {
            val start = painted.getSpanStart(span)
            val end = painted.getSpanEnd(span)
            assertEquals(0, start % ZebraStripedAddress.CHUNK)
            assertTrue(end - start in 1..ZebraStripedAddress.CHUNK)
            // 2nd, 4th, ... chunks only (start = 4, 12, 20, ...)
            val chunkIndex = start / ZebraStripedAddress.CHUNK
            // 2nd, 4th, ... chunks are 0-based indices 1, 3, 5, ...
            assertEquals(1, chunkIndex % 2)
        }
    }

    @Test
    fun `dark and light pairs keep alternate chunks at or above 3 to 1`() {
        for ((text, bg) in listOf(textDark to bgDark, textLight to bgLight)) {
            val painted = ZebraStripedAddress.stripe(p2tr, text, bg) as Spanned
            val spans = painted.getSpans(0, painted.length, ForegroundColorSpan::class.java)
            assertTrue(spans.isNotEmpty())
            for (span in spans) {
                assertTrue(
                    ZebraStripedAddress.contrastRatio(span.foregroundColor, bg) >= 3.0,
                )
            }
        }
    }

    @Test
    fun `a background that cannot clear 3 to 1 falls back to the full text colour`() {
        val same = 0xFF808080.toInt()
        val painted = ZebraStripedAddress.stripe(p2wpkh, same, same) as Spanned
        val spans = painted.getSpans(0, painted.length, ForegroundColorSpan::class.java)
        assertTrue(spans.isNotEmpty())
        for (span in spans) {
            assertEquals(Color.red(same), Color.red(span.foregroundColor))
            assertEquals(Color.green(same), Color.green(span.foregroundColor))
            assertEquals(Color.blue(same), Color.blue(span.foregroundColor))
        }
    }

    @Test
    fun `theme resolution yields a real colour, not a resource id`() {
        val ctx = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.AppThemeV3,
        )
        val painted = ZebraStripedAddress.stripe(ctx, p2wpkh) as Spanned
        assertEquals(p2wpkh, painted.toString())
        val spans = painted.getSpans(0, painted.length, ForegroundColorSpan::class.java)
        assertTrue(spans.isNotEmpty())
        for (span in spans) {
            val color = span.foregroundColor
            // A resource id read as ARGB (the navy bug) typically
            // carries a non-opaque alpha in the 0x7f package space.
            // The navy bug read a resource id as ARGB, which leaves
            // alpha at 0x7F (the Android package nibble) rather than
            // opaque. A resolved colour is fully opaque.
            assertEquals(255, Color.alpha(color))
        }
    }

    @Test
    fun `paintField stripes a valid address, keeps the cursor, leaves the plain string unchanged`() {
        val cursor = 17
        val painted = ZebraStripedAddress.paintField(p2wpkh, true, cursor, textDark, bgDark)
        assertEquals(p2wpkh, painted.text.toString())
        assertEquals(cursor, painted.cursor)
        assertTrue(ZebraStripedAddress.hasStripeSpans(painted.text))
    }

    @Test
    fun `paintField on a partial or invalid value drops leftover spans and stays plain`() {
        val striped = ZebraStripedAddress.stripe(p2wpkh, textDark, bgDark)
        assertTrue(ZebraStripedAddress.hasStripeSpans(striped))
        val partial = p2wpkh.dropLast(1)
        val painted = ZebraStripedAddress.paintField(
            current = partial,
            valid = false,
            cursor = partial.length,
        )
        assertEquals(partial, painted.text.toString())
        assertEquals(partial.length, painted.cursor)
        assertFalse(ZebraStripedAddress.hasStripeSpans(painted.text))
        assertFalse(ZebraStripedAddress.needsRepaint(painted.text, valid = false))
    }

    @Test
    fun `paintField is a no-op on the plain string when re-striping a valid address`() {
        val first = ZebraStripedAddress.paintField(p2tr, true, 8, textDark, bgDark)
        val second = ZebraStripedAddress.paintField(
            first.text.toString(), true, first.cursor, textDark, bgDark,
        )
        assertEquals(p2tr, first.text.toString())
        assertEquals(first.text.toString(), second.text.toString())
        assertEquals(first.cursor, second.cursor)
        assertTrue(ZebraStripedAddress.hasStripeSpans(second.text))
    }

    @Test
    fun `paintField clamps the cursor and preserves a missing selection`() {
        val over = ZebraStripedAddress.paintField(p2wpkh, true, 9_999, textDark, bgDark)
        assertEquals(p2wpkh.length, over.cursor)
        val missing = ZebraStripedAddress.paintField(p2wpkh, true, -1, textDark, bgDark)
        assertEquals(-1, missing.cursor)
    }

    @Test
    fun `Send To re-stripe replay is a no-op for the filing watcher`() {
        // The two-watcher protocol in SendFragment: both return
        // immediately while stripingToField is true, so the setText
        // that applies the spans neither re-files nor drops the label.
        val field = ToFieldSimulation()
        field.userEdit(p2wpkh, cursor = 10, valid = true)
        assertEquals(1, field.fileCount)
        assertEquals(p2wpkh, field.filed)
        assertEquals(p2wpkh, field.text.toString())
        assertEquals(10, field.cursor)
        assertTrue(ZebraStripedAddress.hasStripeSpans(field.text))

        // A second user edit of the same valid string re-stripes, but
        // the replay of that setText must not file again.
        field.userEdit(p2wpkh, cursor = 10, valid = true)
        assertEquals(2, field.fileCount)
        assertEquals(p2wpkh, field.filed)

        // Editing down to a partial value files once, then clears spans
        // without a second filing.
        val partial = p2wpkh.dropLast(1)
        field.userEdit(partial, cursor = partial.length, valid = false)
        assertEquals(3, field.fileCount)
        assertEquals(partial, field.filed)
        assertEquals(partial, field.text.toString())
        assertFalse(ZebraStripedAddress.hasStripeSpans(field.text))
        assertEquals(partial.length, field.cursor)
    }

    /**
     * The Send To field's two-watcher contract, extracted so the
     * re-stripe guard, leftover-span clear, cursor restore and
     * string identity can be pinned without inflating the fragment.
     */
    private class ToFieldSimulation {
        var striping = false
        var fileCount = 0
        var filed: String? = null
        var text: CharSequence = ""
        var cursor = 0

        fun userEdit(newText: String, cursor: Int, valid: Boolean) {
            text = newText
            this.cursor = cursor
            onChanged(valid)
        }

        private fun onChanged(valid: Boolean) {
            if (!striping) {
                fileCount++
                filed = text.toString()
            }
            if (striping) return
            if (!ZebraStripedAddress.needsRepaint(text, valid)) return
            val painted = ZebraStripedAddress.paintField(
                text.toString(), valid, cursor, 0xFFEAEAEA.toInt(), 0xFF272727.toInt(),
            )
            striping = true
            try {
                text = painted.text
                if (painted.cursor >= 0) cursor = painted.cursor
                onChanged(valid)
            } finally {
                striping = false
            }
        }
    }
}
