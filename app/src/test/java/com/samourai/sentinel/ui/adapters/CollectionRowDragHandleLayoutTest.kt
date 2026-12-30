package com.samourai.sentinel.ui.adapters

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #728, JVM side: the Home collection row must keep the drag
 * handle out of the balance (and street-mode "***") in both
 * the visible-handle and GONE-handle cases, including long
 * figures that ellipsize. Source shape, same idiom as
 * CollectionRowGreyRenderTest - a Robolectric inflate would
 * need a theme harness this module does not have.
 */
class CollectionRowDragHandleLayoutTest {

    @Test
    fun `balance ends at the drag handle, not the parent, with a gap and a gone-margin fallback`() {
        val row = source("app/src/main/res/layout/collection_item_row_layout.xml")
        val balance = block(row, "rvItemCollectionBalance")
        val handle = block(row, "rvItemCollectionDragHandle")

        assertTrue(balance.contains("app:layout_constraintEnd_toStartOf=\"@+id/rvItemCollectionDragHandle\""))
        assertTrue(balance.contains("android:layout_marginEnd=\"12dp\""))
        assertTrue(balance.contains("app:layout_goneMarginEnd=\"24dp\""))
        assertTrue(balance.contains("android:ellipsize=\"end\""))
        assertFalse(balance.contains("app:layout_constraintEnd_toEndOf=\"parent\""))

        // Handle geometry stays the #444 slot so the glyph does not
        // shift; the new 12dp gap is the clearance, not a larger
        // handle that would steal more of a long balance.
        assertTrue(handle.contains("android:layout_width=\"24dp\""))
        assertTrue(handle.contains("android:layout_height=\"24dp\""))
        assertTrue(handle.contains("android:layout_marginEnd=\"8dp\""))
        assertTrue(handle.contains("app:layout_constraintEnd_toEndOf=\"parent\""))
    }

    private fun block(xml: String, id: String): String {
        val marker = "android:id=\"@+id/$id\""
        val start = xml.lastIndexOf('<', xml.indexOf(marker))
        val end = xml.indexOf('>', xml.indexOf(marker)) + 1
        require(start >= 0 && end > start) { "missing $id" }
        return xml.substring(start, end)
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}
