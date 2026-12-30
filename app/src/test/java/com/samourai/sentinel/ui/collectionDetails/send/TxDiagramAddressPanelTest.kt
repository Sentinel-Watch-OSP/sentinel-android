package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.util.BalanceDisplayFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #729: the review diagram's rows and its one full-width address
 * panel, on the real inflated review sheet: glyphs per row kind, one
 * chip per collection, one panel open at a time, the selected row,
 * the caption, the chunk-aligned zebra address at the panel's real
 * width, TalkBack announcements, and Street Mode.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h780dp-xxhdpi")
class TxDiagramAddressPanelTest {

    private val selfAddress = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val payAddress = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"
    private val changeAddress = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"

    private val context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext<Application>(),
        R.style.AppThemeV3,
    )

    private class Sheet(val root: View) {
        val card: View = root.findViewById(R.id.txDiagramCard)
        val outputs: LinearLayout = root.findViewById(R.id.txDiagramOutputs)
        val panel: View = root.findViewById(R.id.txDiagramAddressPanel)
        val icon: ImageView = root.findViewById(R.id.txDiagramAddressPanelIcon)
        val caption: TextView = root.findViewById(R.id.txDiagramAddressPanelCaption)
        val address: TextView = root.findViewById(R.id.txDiagramAddressPanelAddress)
        val announced = mutableListOf<Pair<View, String>>()
        lateinit var controller: TxDiagramAddressPanel
        var widthPx = 1080
    }

    private fun sheet(widthPx: Int = 1080): Sheet {
        val root = LayoutInflater.from(context).inflate(R.layout.fragment_broadcast_tx, FrameLayout(context), false)
        val sheet = Sheet(root)
        sheet.widthPx = widthPx
        sheet.card.visibility = View.VISIBLE
        sheet.controller = TxDiagramAddressPanel(
            panel = sheet.panel,
            icon = sheet.icon,
            caption = sheet.caption,
            addressView = sheet.address,
            hiddenText = { context.getString(R.string.send_tx_diagram_address_hidden, it) },
            announce = { view, text -> sheet.announced += view to text.toString() },
        )
        layout(sheet, widthPx)
        return sheet
    }

    private fun layout(sheet: Sheet, widthPx: Int = sheet.widthPx) {
        sheet.root.measure(
            MeasureSpec.makeMeasureSpec(widthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(4000, MeasureSpec.AT_MOST),
        )
        sheet.root.layout(0, 0, sheet.root.measuredWidth, sheet.root.measuredHeight)
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun row(sheet: Sheet, spec: TxDiagramRowSpec): View {
        val view = LayoutInflater.from(context).inflate(R.layout.item_tx_diagram_row, sheet.outputs, false)
        bindTxDiagramRow(view, spec)
        sheet.outputs.addView(view)
        return view
    }

    private fun caption(subject: String) = context.getString(R.string.send_tx_diagram_address_caption, subject)

    /** The review's three tappable outputs: self-transfer, external payment, change. */
    private fun threeRows(sheet: Sheet): List<View> {
        val self = row(
            sheet,
            TxDiagramRowSpec(
                "March DCA savings", "0.008", null, TxDiagramGlyph.SELF_TRANSFER,
                chips = listOf("Desktop", "Hardware signer"), address = selfAddress,
                caption = caption("March DCA savings, Desktop, Hardware signer"),
                spoken = "March DCA savings, Desktop, Hardware signer 0.008",
            ),
        )
        val pay = row(
            sheet,
            TxDiagramRowSpec("Payment", "0.007", null, TxDiagramGlyph.PAYMENT, address = payAddress, caption = caption("Payment")),
        )
        val change = row(
            sheet,
            TxDiagramRowSpec("Change", "0.0022", null, TxDiagramGlyph.CHANGE, address = changeAddress, caption = caption("Change")),
        )
        row(sheet, TxDiagramRowSpec("Fee", "0.0001", null, TxDiagramGlyph.FEE))
        sheet.controller.register(0, self, selfAddress, caption("March DCA savings, Desktop, Hardware signer"), TxDiagramGlyph.SELF_TRANSFER)
        sheet.controller.register(1, pay, payAddress, caption("Payment"), TxDiagramGlyph.PAYMENT)
        sheet.controller.register(2, change, changeAddress, caption("Change"), TxDiagramGlyph.CHANGE)
        layout(sheet)
        return listOf(self, pay, change)
    }

    // --- the one-panel-open state machine, pure ---

    @Test
    fun `reveal state - open, swap, close`() {
        val state = TxDiagramRevealState()
        assertNull(state.open)
        assertEquals(TxDiagramRevealState.Transition.Opened(1), state.tap(1))
        assertEquals(1, state.open)
        assertEquals(TxDiagramRevealState.Transition.Swapped(1, 0), state.tap(0))
        assertEquals(0, state.open)
        assertEquals(TxDiagramRevealState.Transition.Closed(0), state.tap(0))
        assertNull(state.open)
        assertEquals(TxDiagramRevealState.Transition.Opened(2), state.tap(2))
        state.reset()
        assertNull(state.open)
        assertEquals(TxDiagramRevealState.Transition.Opened(2), state.tap(2))
    }

    // --- glyphs and chips ---

    @Test
    fun `each row kind wears its own glyph, the fee and inputs keep theirs`() {
        assertEquals(R.drawable.ic_tx_self_transfer_24dp, glyphDrawable(TxDiagramGlyph.SELF_TRANSFER))
        assertEquals(R.drawable.ic_tx_payment_24dp, glyphDrawable(TxDiagramGlyph.PAYMENT))
        assertEquals(R.drawable.ic_tx_change_24dp, glyphDrawable(TxDiagramGlyph.CHANGE))
        assertEquals(R.drawable.ic_tx_fee_24dp, glyphDrawable(TxDiagramGlyph.FEE))
        assertNull(glyphDrawable(TxDiagramGlyph.NONE))
        val sheet = sheet()
        val self = row(sheet, TxDiagramRowSpec("Payment", "1", null, TxDiagramGlyph.SELF_TRANSFER, chips = listOf("A")))
        val input = row(sheet, TxDiagramRowSpec("Input 1", "1", null, TxDiagramGlyph.NONE))
        val selfIcon = self.findViewById<ImageView>(R.id.txDiagramRowIcon)
        assertEquals(View.VISIBLE, selfIcon.visibility)
        assertEquals(
            R.drawable.ic_tx_self_transfer_24dp,
            shadowOf(selfIcon.drawable).createdFromResId,
        )
        // decorative, and the 16dp slot is kept on every row
        assertNull(selfIcon.contentDescription)
        val inputIcon = input.findViewById<ImageView>(R.id.txDiagramRowIcon)
        assertEquals(View.INVISIBLE, inputIcon.visibility)
        val slot = (16 * context.resources.displayMetrics.density).toInt()
        assertEquals(slot, selfIcon.layoutParams.width)
        assertEquals(slot, inputIcon.layoutParams.width)
    }

    @Test
    fun `one quiet non-interactive chip per collection, none for an outside payment`() {
        val sheet = sheet()
        for (names in listOf(listOf("Desktop"), listOf("Desktop", "Hardware signer"), listOf("Phone", "Desktop", "Sparrow"))) {
            val view = row(sheet, TxDiagramRowSpec("Payment", "1", null, TxDiagramGlyph.SELF_TRANSFER, chips = names))
            val chips = view.findViewById<TxDiagramChipFlow>(R.id.txDiagramRowChips)
            assertEquals(View.VISIBLE, chips.visibility)
            assertEquals(names.size, chips.childCount)
            names.forEachIndexed { index, name ->
                val chip = chips.getChildAt(index) as TextView
                assertEquals(name, chip.text.toString())
                assertFalse(chip.isClickable)
                assertFalse(chip.isFocusable)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, chip.importantForAccessibility)
                assertEquals(1, chip.maxLines)
            }
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, chips.importantForAccessibility)
        }
        val outside = row(sheet, TxDiagramRowSpec("Payment", "1", null, TxDiagramGlyph.PAYMENT))
        val none = outside.findViewById<TxDiagramChipFlow>(R.id.txDiagramRowChips)
        assertEquals(View.GONE, none.visibility)
        assertEquals(0, none.childCount)
    }

    @Test
    fun `chips wrap to more lines in a narrow column and a long name stays inside its own chip`() {
        val sheet = sheet()
        val view = row(
            sheet,
            TxDiagramRowSpec(
                "Payment", "1", null, TxDiagramGlyph.SELF_TRANSFER,
                chips = listOf("Phone", "Desktop", "Sparrow", "Hardware signer Mk4 Backup wallet from the old office"),
            ),
        )
        val chips = view.findViewById<TxDiagramChipFlow>(R.id.txDiagramRowChips)
        // A column with room for exactly the first two chips side by
        // side, whatever the font metrics: the rest must wrap, and the
        // long name must shrink into its own chip.
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val first = chips.getChildAt(0).also { it.measure(unspecified, unspecified) }.measuredWidth
        val second = chips.getChildAt(1).also { it.measure(unspecified, unspecified) }.measuredWidth
        val longest = chips.getChildAt(3).also { it.measure(unspecified, unspecified) }.measuredWidth
        val spacing = (3 * context.resources.displayMetrics.density).toInt()
        val column = view.paddingLeft + view.paddingRight + chips.paddingStart + chips.paddingEnd +
            first + spacing + second
        assertTrue("the long name alone is wider than the row", longest > first + spacing + second)
        view.measure(
            MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        assertEquals(chips.getChildAt(0).top, chips.getChildAt(1).top)
        assertTrue(chips.getChildAt(2).top > chips.getChildAt(1).top)
        assertEquals("chips wrapped", 3, chips.lineCount())
        val inner = chips.width - chips.paddingStart - chips.paddingEnd
        for (index in 0 until chips.childCount) {
            val chip = chips.getChildAt(index)
            assertTrue("chip $index inside the row", chip.right <= chips.width - chips.paddingEnd)
            assertTrue(chip.width <= inner)
        }
        // the row grew by its chip lines, the first line did not
        val line = view.findViewById<View>(R.id.txDiagramRowLine)
        assertTrue(view.measuredHeight > line.measuredHeight + view.paddingTop + view.paddingBottom)
    }

    @Test
    fun `the amount is never squeezed by a long title`() {
        val sheet = sheet()
        val view = row(
            sheet,
            TxDiagramRowSpec("March DCA savings for the cold storage", "0.00812345", null, TxDiagramGlyph.SELF_TRANSFER),
        )
        val value = view.findViewById<TextView>(R.id.txDiagramRowValue)
        val name = view.findViewById<TextView>(R.id.txDiagramRowName)
        val needed = value.paint.measureText("0.00812345").toInt()
        val title = name.paint.measureText("March DCA savings for the cold storage").toInt()
        // Room for the amount plus a sliver of the title, whatever the font metrics.
        val slot = (16 * context.resources.displayMetrics.density).toInt()
        val column = view.paddingLeft + view.paddingRight + 2 * slot + needed + value.paddingLeft +
            value.paddingRight + title / 4
        view.measure(
            MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        assertTrue("amount ${value.measuredWidth} >= $needed", value.measuredWidth >= needed)
        val nameText = name.measuredWidth - name.paddingLeft - name.paddingRight
        assertTrue("the title yields: $nameText < $title", nameText < title)
        assertEquals(android.text.TextUtils.TruncateAt.END, name.ellipsize)
    }

    // --- the panel ---

    // --- a long title: shortened in the row, whole in the panel ---

    private val longTitle =
        "Quarterly consolidation of the small deposits that came in from the old cold " +
            "storage wallet before the migration, kept together for the accountant"

    private fun longTitleRow(sheet: Sheet): View {
        val subject = addressCaptionSubject(longTitle, listOf("Desktop"))
        val view = row(
            sheet,
            TxDiagramRowSpec(
                longTitle, "0.008", null, TxDiagramGlyph.SELF_TRANSFER,
                chips = listOf("Desktop"), address = selfAddress, caption = caption(subject),
                spoken = rowSpokenName(longTitle, listOf("Desktop")) + " 0.008",
            ),
        )
        sheet.controller.register(0, view, selfAddress, caption(subject), TxDiagramGlyph.SELF_TRANSFER)
        layout(sheet)
        return view
    }

    @Test
    fun `a long row title stays on one ellipsized line`() {
        val sheet = sheet()
        val view = longTitleRow(sheet)
        val name = view.findViewById<TextView>(R.id.txDiagramRowName)
        assertEquals(1, name.maxLines)
        assertEquals(android.text.TextUtils.TruncateAt.END, name.ellipsize)
        // the full title is still the row's text, only drawn shortened
        assertEquals(longTitle, name.text.toString())
    }

    @Test
    fun `the open panel's caption shows the full title, wrapped, never ellipsized`() {
        val sheet = sheet()
        val view = longTitleRow(sheet)
        view.performClick()
        layout(sheet)
        val expected = caption(addressCaptionSubject(longTitle, listOf("Desktop")))
        assertEquals(expected, sheet.caption.text.toString())
        assertTrue(sheet.caption.text.toString().contains(longTitle))
        assertEquals(Int.MAX_VALUE, sheet.caption.maxLines)
        assertNull(sheet.caption.ellipsize)
        // free to wrap: no single-line cap, a height that follows its text,
        // and the width left over beside the icon (Robolectric's legacy
        // text metrics cannot prove the wrapping itself; the 360dp render
        // does)
        assertFalse(sheet.caption.isSingleLine)
        assertEquals(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, sheet.caption.layoutParams.height)
        assertEquals(0, sheet.caption.layoutParams.width)
        assertEquals(android.view.Gravity.TOP, (sheet.caption.parent as LinearLayout).gravity and android.view.Gravity.VERTICAL_GRAVITY_MASK)
        // the address below it is untouched by the longer caption
        assertEquals(selfAddress, sheet.address.text.toString().replace("\n", ""))
    }

    @Test
    fun `TalkBack announces the full title in the caption`() {
        val sheet = sheet()
        val view = longTitleRow(sheet)
        view.performClick()
        val expected = caption(addressCaptionSubject(longTitle, listOf("Desktop")))
        assertEquals(view to "$expected, $selfAddress", sheet.announced.last())
        assertTrue(sheet.announced.last().second.contains(longTitle))
        assertTrue(view.contentDescription.toString().contains(longTitle))
    }

    @Test
    fun `tapping a row opens one full-width panel with its caption, glyph and chunked address`() {
        val sheet = sheet()
        val (self, pay, _) = threeRows(sheet)
        assertEquals(View.GONE, sheet.panel.visibility)
        val heightsBefore = (0 until sheet.outputs.childCount).map { sheet.outputs.getChildAt(it).height }

        self.performClick()
        layout(sheet)
        assertEquals(0, sheet.controller.openIndex)
        assertEquals(View.VISIBLE, sheet.panel.visibility)
        assertTrue(self.isSelected)
        assertFalse(pay.isSelected)
        assertEquals("March DCA savings, Desktop, Hardware signer address", sheet.caption.text.toString())
        assertEquals(View.VISIBLE, sheet.icon.visibility)
        assertEquals(R.drawable.ic_tx_self_transfer_24dp, shadowOf(sheet.icon.drawable).createdFromResId)
        // full card width: the panel spans the card's content, wider than a column
        assertTrue(sheet.panel.width > sheet.outputs.width)
        // never truncated, striped, and broken only between whole chunks
        val shown = sheet.address.text
        assertEquals(selfAddress, shown.toString().replace("\n", ""))
        assertTrue(ZebraStripedAddress.hasStripeSpans(shown))
        shown.toString().split("\n").dropLast(1).forEach { assertEquals(0, it.length % 4) }
        assertNull(sheet.address.ellipsize)
        // the address is in the panel, never inside the row: no row grew
        assertEquals(heightsBefore, (0 until sheet.outputs.childCount).map { sheet.outputs.getChildAt(it).height })
    }

    @Test
    fun `the address wraps on chunk boundaries at the panel's real width`() {
        // Size the sheet so the panel's text width holds 10.5 chunks of
        // this address, whatever the font metrics: the card's insets are
        // read from a first layout, then the sheet is laid out again.
        val probe = sheet()
        threeRows(probe).last().performClick()
        layout(probe)
        val insets = probe.root.width - (probe.address.width - probe.address.paddingLeft - probe.address.paddingRight)
        val room = probe.address.paint.measureText(changeAddress.take(42)).toInt()
        val sheetWidth = insets + room
        val sheet = sheet(widthPx = sheetWidth)
        val (_, _, change) = threeRows(sheet)
        change.performClick()
        layout(sheet, sheetWidth)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        layout(sheet, sheetWidth)
        val lines = sheet.address.text.toString().split("\n")
        assertEquals(listOf(40, 22), lines.map { it.length })
        assertEquals(changeAddress, lines.joinToString(""))
        lines.dropLast(1).forEach { assertEquals(0, it.length % 4) }
        val width = sheet.address.width - sheet.address.paddingLeft - sheet.address.paddingRight
        assertTrue(width > 0)
        lines.forEach { line ->
            assertTrue("'$line' fits $width", sheet.address.paint.measureText(line) <= width)
        }
        // greedy: the next whole chunk would not have fit on any broken line
        for (index in 0 until lines.lastIndex) {
            val next = lines[index + 1].take(4)
            assertTrue(sheet.address.paint.measureText(lines[index] + next) > width)
        }
    }

    @Test
    fun `tapping another row swaps the panel, tapping the open row closes it`() {
        val sheet = sheet()
        val (self, pay, change) = threeRows(sheet)
        self.performClick()
        pay.performClick()
        assertEquals(1, sheet.controller.openIndex)
        assertFalse(self.isSelected)
        assertTrue(pay.isSelected)
        assertFalse(change.isSelected)
        assertEquals("Payment address", sheet.caption.text.toString())
        assertEquals(payAddress, sheet.address.text.toString().replace("\n", ""))
        assertEquals(R.drawable.ic_tx_payment_24dp, shadowOf(sheet.icon.drawable).createdFromResId)

        pay.performClick()
        assertNull(sheet.controller.openIndex)
        assertEquals(View.GONE, sheet.panel.visibility)
        assertFalse(pay.isSelected)
        assertEquals("", sheet.address.text.toString())
    }

    @Test
    fun `TalkBack - the row stays the focusable unit, open says caption then plain address, close says hidden`() {
        val sheet = sheet()
        val (self, pay, _) = threeRows(sheet)
        assertTrue(self.isFocusable)
        assertTrue(self.isClickable)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, sheet.panel.importantForAccessibility)
        assertEquals("March DCA savings, Desktop, Hardware signer 0.008", self.contentDescription.toString())

        self.performClick()
        assertEquals(self to "March DCA savings, Desktop, Hardware signer address, $selfAddress", sheet.announced.last())
        // while open the row's own description carries the plain address
        assertEquals(
            "March DCA savings, Desktop, Hardware signer 0.008, March DCA savings, Desktop, Hardware signer address: $selfAddress",
            self.contentDescription.toString(),
        )
        pay.performClick()
        assertEquals(pay to "Payment address, $payAddress", sheet.announced.last())
        assertEquals("March DCA savings, Desktop, Hardware signer 0.008", self.contentDescription.toString())
        pay.performClick()
        assertEquals(pay to "Payment address hidden", sheet.announced.last())
        assertEquals("Payment 0.007", pay.contentDescription.toString())
        // the announcement is the plain address: no stripe breaks spoken
        sheet.announced.forEach { assertFalse(it.second.contains("\n")) }
    }

    @Test
    fun `Street Mode - amounts stay masked and an explicit tap still reveals the address`() {
        val masked = BalanceDisplayFormatter.formatForDisplay(800_000L, "BTC", streetMode = true, diagramStyle = true)
        assertFalse(masked.any { it.isDigit() })
        val sheet = sheet()
        val view = row(
            sheet,
            TxDiagramRowSpec("Payment", masked, null, TxDiagramGlyph.SELF_TRANSFER, chips = listOf("Desktop"), spoken = "Payment, Desktop $masked"),
        )
        sheet.controller.register(0, view, selfAddress, caption("Desktop"), TxDiagramGlyph.SELF_TRANSFER)
        layout(sheet)
        assertEquals(masked, view.findViewById<TextView>(R.id.txDiagramRowValue).text.toString())
        view.performClick()
        assertEquals(View.VISIBLE, sheet.panel.visibility)
        assertEquals(selfAddress, sheet.address.text.toString().replace("\n", ""))
        // the chips stay: they are names, not amounts
        assertEquals(1, view.findViewById<TxDiagramChipFlow>(R.id.txDiagramRowChips).childCount)
        assertFalse(view.contentDescription.toString().contains("800"))
    }

    @Test
    fun `a new diagram closes the panel and forgets the old rows`() {
        val sheet = sheet()
        val (self, _, _) = threeRows(sheet)
        self.performClick()
        sheet.controller.reset()
        assertNull(sheet.controller.openIndex)
        assertEquals(View.GONE, sheet.panel.visibility)
        assertFalse(self.isSelected)
        // a stale row's tap does nothing to the panel once forgotten
        sheet.controller.tap(0)
        assertEquals(View.GONE, sheet.panel.visibility)
        assertNotNull(self)
    }
}
