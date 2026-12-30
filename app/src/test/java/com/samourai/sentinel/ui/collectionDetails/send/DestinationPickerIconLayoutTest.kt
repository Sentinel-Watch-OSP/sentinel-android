package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #642, JVM side: the destination picker row carries the same
 * 24dp collection icon slot the home list uses, and the sheet
 * binds it through the shared collectionIcon helper (no new
 * assets). Source shape, same idiom as CollectionRowGreyRenderTest.
 */
class DestinationPickerIconLayoutTest {

    @Test
    fun `picker row keeps a 24dp icon beside the text column`() {
        val row = source("app/src/main/res/layout/item_destination_picker.xml")
        val icon = block(row, "destinationPickerIcon")
        assertTrue(icon.contains("android:layout_width=\"24dp\""))
        assertTrue(icon.contains("android:layout_height=\"24dp\""))
        assertTrue(icon.contains("app:srcCompat=\"@drawable/ic_baseline_wallet_24\""))
        assertTrue(icon.contains("android:tint=\"#E4E4E4\""))
        // Default XML is the generic glyph; bindCollectionIcon swaps
        // the Ashigaru logo in at bind time for wallet imports.
        assertFalse(row.contains("ic_ashigaru_logo"))
        // Text column stays a weighted vertical stack to the right
        // of the icon, so label, balance, path and badge still wrap.
        assertTrue(row.contains("android:orientation=\"horizontal\""))
        assertTrue(row.contains("android:layout_weight=\"1\""))
        assertTrue(row.contains("destinationPickerLabel"))
        assertTrue(row.contains("destinationPickerBalance"))
        assertTrue(row.contains("destinationPickerPath"))
        assertTrue(row.contains("destinationPickerBadge"))
    }

    @Test
    fun `sheet binds the shared icon helper and dims the icon with the row`() {
        val src = source(
            "app/src/main/java/com/samourai/sentinel/ui/collectionDetails/send/DestinationPickerBottomSheet.kt"
        )
        val bind = src.substringAfter("override fun onBindViewHolder")
        assertTrue(bind.contains("bindCollectionIcon(holder.icon, collection.isImportFromWallet)"))
        assertTrue(bind.contains("holder.icon.alpha = dim"))
        // Recycled rows cannot inherit a previous collection's glyph:
        // both wallet-import and plain collections go through the
        // same unconditional helper.
        assertFalse(bind.contains("setImageResource"))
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
