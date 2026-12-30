package com.samourai.sentinel.ui.utils

import android.text.Spanned
import android.text.style.ForegroundColorSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #729: the full-width address panel breaks the zebra address only
 * between 4-character chunks, never inside one, and never drops or
 * reorders a character.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZebraChunkWrapTest {

    private val text = 0xFFEAEAEA.toInt()
    private val background = 0xFF272727.toInt()

    // BIP173 examples: 42-char P2WPKH and 62-char P2WSH.
    private val p2wpkh = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val p2wsh = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"

    /** A monospace stand-in: a line fits when it has at most [chars] characters. */
    private fun fitsChars(chars: Int): (String) -> Boolean = { it.length <= chars }

    @Test
    fun `lines break only on chunk boundaries and join back to the address`() {
        for (address in listOf(p2wpkh, p2wsh)) {
            for (width in 1..70) {
                val lines = ZebraStripedAddress.chunkLines(address, fitsChars(width))
                assertEquals(address, lines.joinToString(""))
                // every line but the last is whole chunks
                lines.dropLast(1).forEach { assertEquals("width $width: $it", 0, it.length % 4) }
                // a line never splits a chunk: every boundary is a multiple of 4
                var offset = 0
                lines.forEach { line ->
                    assertEquals(0, offset % 4)
                    offset += line.length
                }
            }
        }
    }

    @Test
    fun `greedy - each line takes as many whole chunks as fit`() {
        // 38 chars of room (the 360dp mockup's live width) takes 9 chunks
        // (36 chars), not 38 - the old char wrap split kv8|f3t4.
        assertEquals(
            listOf("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7k", "v8f3t4"),
            ZebraStripedAddress.chunkLines(p2wpkh, fitsChars(38)),
        )
        // 46 chars of room (412dp): one line for 42 chars
        assertEquals(listOf(p2wpkh), ZebraStripedAddress.chunkLines(p2wpkh, fitsChars(46)))
        // 62 chars at 38 and 46 chars of room: two lines either way
        assertEquals(2, ZebraStripedAddress.chunkLines(p2wsh, fitsChars(38)).size)
        assertEquals(2, ZebraStripedAddress.chunkLines(p2wsh, fitsChars(46)).size)
        assertEquals(
            listOf("bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdc", "ccefvpysxf3qccfmv3"),
            ZebraStripedAddress.chunkLines(p2wsh, fitsChars(46)),
        )
    }

    @Test
    fun `a chunk wider than the line still gets its own line, never split or dropped`() {
        val lines = ZebraStripedAddress.chunkLines(p2wpkh, fitsChars(2))
        assertEquals(p2wpkh.chunked(4), lines)
        assertEquals(emptyList<String>(), ZebraStripedAddress.chunkLines("", fitsChars(10)))
        assertEquals(listOf("bc1"), ZebraStripedAddress.chunkLines("bc1", fitsChars(1)))
    }

    @Test
    fun `the wrapped stripe inserts breaks only between chunks and keeps every stripe on its characters`() {
        val plain = ZebraStripedAddress.stripe(p2wsh, text, background) as Spanned
        val wrapped = ZebraStripedAddress.stripeChunkWrapped(p2wsh, text, background, fitsChars(24)) as Spanned
        val chars = wrapped.toString()
        assertEquals(p2wsh, chars.replace("\n", ""))
        assertEquals(listOf(24, 24, 14), chars.split("\n").map { it.length })
        chars.split("\n").dropLast(1).forEach { assertEquals(0, it.length % 4) }
        // Every original character keeps the colour it had unwrapped.
        fun colorAt(text: Spanned, index: Int): Int? =
            text.getSpans(index, index + 1, ForegroundColorSpan::class.java)
                .firstOrNull { text.getSpanStart(it) <= index && index < text.getSpanEnd(it) }
                ?.foregroundColor
        var wrappedIndex = 0
        for (index in p2wsh.indices) {
            while (chars[wrappedIndex] == '\n') wrappedIndex++
            assertEquals("char $index", colorAt(plain, index), colorAt(wrapped, wrappedIndex))
            wrappedIndex++
        }
    }

    @Test
    fun `a one-line fit stays the plain stripe, no break`() {
        val wrapped = ZebraStripedAddress.stripeChunkWrapped(p2wpkh, text, background, fitsChars(100))
        assertEquals(p2wpkh, wrapped.toString())
        assertTrue(ZebraStripedAddress.hasStripeSpans(wrapped))
    }
}
