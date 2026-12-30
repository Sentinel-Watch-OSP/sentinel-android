package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #701 follow-up: the diagram body is an exact compact height - the
 * taller side's natural wrap_content size - so a fillViewport
 * ScrollView cannot stretch the card and push the PSBT QR off the
 * first screen. [TxDiagramColumnLayout.apply] is idempotent, even
 * after a previous pass has already stretched the rows into equal
 * bands.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TxDiagramColumnLayoutTest {

    private fun inflate(): View {
        val context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Application>(),
            R.style.AppThemeV3,
        )
        return LayoutInflater.from(context).inflate(
            R.layout.fragment_broadcast_tx,
            FrameLayout(context),
            false,
        )
    }

    private fun layout(root: View) {
        root.measure(
            MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(2200, MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun addRows(column: LinearLayout, count: Int, name: String) {
        repeat(count) { index ->
            val row = LayoutInflater.from(column.context).inflate(
                R.layout.item_tx_diagram_row,
                column,
                false,
            )
            row.findViewById<TextView>(R.id.txDiagramRowName).text = "$name $index"
            row.findViewById<TextView>(R.id.txDiagramRowValue).text = "0.12345678"
            column.addView(row)
        }
    }

    private fun columnWidth(body: LinearLayout, links: View): Int {
        val bodyWidth = body.width - body.paddingStart - body.paddingEnd
        val linksWidth = if (links.width > 0) links.width else links.layoutParams.width
        return ((bodyWidth - linksWidth) / 2).coerceAtLeast(0)
    }

    private fun apply(root: View): Int {
        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        val links = root.findViewById<View>(R.id.txDiagramLinks)
        val target = TxDiagramColumnLayout.apply(
            body = body,
            inputs = root.findViewById(R.id.txDiagramInputs),
            outputs = root.findViewById(R.id.txDiagramOutputs),
            links = links,
            columnWidth = columnWidth(body, links),
        )
        layout(root)
        return target
    }

    @Test
    fun eightByThreeBodyStaysCompactAndLeavesTheQrVisible() {
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        val inputs = root.findViewById<LinearLayout>(R.id.txDiagramInputs)
        val outputs = root.findViewById<LinearLayout>(R.id.txDiagramOutputs)
        addRows(inputs, 8, "Input")
        addRows(outputs, 3, "Out")
        layout(root)

        val width = columnWidth(body, root.findViewById(R.id.txDiagramLinks))
        val expected = diagramBodyHeight(
            TxDiagramColumnLayout.naturalRowHeights(inputs, width),
            TxDiagramColumnLayout.naturalRowHeights(outputs, width),
        )
        assertTrue("expected a compact 8-row body, was $expected", expected > 0)

        val first = apply(root)
        assertEquals(expected, first)
        assertEquals(expected, body.height)

        val second = apply(root)
        assertEquals(first, second)
        assertEquals(expected, body.height)

        val qr = root.findViewById<View>(R.id.psbtQRCodeCard)
        val qrHeight = (300 * root.resources.displayMetrics.density).toInt()
        assertEquals(qrHeight, qr.height)
        assertTrue(qr.height > 0)
        assertTrue(
            "diagram body filled the viewport and hid the QR",
            body.height + qr.height < 2200,
        )
        // The body is the compact 8-row height, not a 2.5x stretch
        // toward the 2200px viewport.
        assertTrue(
            "diagram body stretched toward the viewport: ${body.height} vs compact $expected",
            body.height < expected * 2,
        )
    }

    @Test
    fun applyShrinksAStretchedBodyBackToCompactHeight() {
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        addRows(root.findViewById(R.id.txDiagramInputs), 8, "Input")
        addRows(root.findViewById(R.id.txDiagramOutputs), 3, "Out")
        layout(root)

        val compact = apply(root)

        // Reproduce the runaway: a huge exact height and weighted
        // bands, as if the viewport had stretched the card.
        (body.layoutParams as LinearLayout.LayoutParams).height = 2000
        body.requestLayout()
        layout(root)
        assertEquals(2000, body.height)

        val restored = apply(root)
        assertEquals(compact, restored)
        assertEquals(compact, body.height)
    }

    private fun addChipRow(column: LinearLayout, name: String, chips: List<String>) {
        val row = LayoutInflater.from(column.context).inflate(R.layout.item_tx_diagram_row, column, false)
        bindTxDiagramRow(
            row,
            TxDiagramRowSpec(name, "0.008", null, TxDiagramGlyph.SELF_TRANSFER, chips = chips),
        )
        column.addView(row)
    }

    @Test
    fun aChipRowGrowsOnlyItsOwnSideByItsOwnExtraHeight() {
        // #729: natural heights. The old equal bands made every output
        // row as tall as the tallest one; now the body is the plain sum.
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val inputs = root.findViewById<LinearLayout>(R.id.txDiagramInputs)
        val outputs = root.findViewById<LinearLayout>(R.id.txDiagramOutputs)
        addRows(inputs, 2, "Input")
        addChipRow(outputs, "March DCA savings", listOf("Desktop", "Hardware signer"))
        addRows(outputs, 3, "Out")
        layout(root)

        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        val width = columnWidth(body, root.findViewById(R.id.txDiagramLinks))
        val outHeights = TxDiagramColumnLayout.naturalRowHeights(outputs, width)
        val oneLine = outHeights[1]
        assertTrue("the chip row is taller than a one-line row", outHeights[0] > oneLine)
        assertEquals(listOf(oneLine, oneLine, oneLine), outHeights.drop(1))

        val target = apply(root)
        assertEquals(outHeights.sum(), target)
        assertEquals(target, body.height)
        assertTrue("no equal banding", target < 4 * outHeights[0])
        // every row is laid out at its natural height, stacked from the top
        var top = 0
        for (index in 0 until outputs.childCount) {
            val row = outputs.getChildAt(index)
            assertEquals(outHeights[index], row.height)
            assertEquals(top, row.top)
            top += row.height
        }
        // idempotent
        assertEquals(target, apply(root))
    }

    @Test
    fun theShorterSideIsCenteredAndEveryArmLandsOnItsRowsFirstLine() {
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val inputs = root.findViewById<LinearLayout>(R.id.txDiagramInputs)
        val outputs = root.findViewById<LinearLayout>(R.id.txDiagramOutputs)
        val links = root.findViewById<TxDiagramLinks>(R.id.txDiagramLinks)
        addRows(inputs, 2, "Input")
        addChipRow(outputs, "March DCA savings", listOf("Desktop", "Hardware signer"))
        addRows(outputs, 3, "Out")
        links.setSlots(listOf(10L, 5L), listOf(8L, 4L, 2L, 1L), 15L)
        layout(root)
        val target = apply(root)

        // inputs: centered in the body
        val inTotal = inputs.getChildAt(0).height + inputs.getChildAt(1).height
        assertEquals((target - inTotal) / 2, inputs.getChildAt(0).top)

        val (inYs, outYs) = links.armYs()
        assertEquals(2, inYs.size)
        assertEquals(4, outYs.size)
        fun firstLineCenter(row: View): Float {
            val line = row.findViewById<View>(R.id.txDiagramRowLine)
            return (row.top + line.top + line.height / 2).toFloat()
        }
        for (index in 0 until inputs.childCount) {
            assertEquals(firstLineCenter(inputs.getChildAt(index)), inYs[index], 0.5f)
        }
        for (index in 0 until outputs.childCount) {
            assertEquals(firstLineCenter(outputs.getChildAt(index)), outYs[index], 0.5f)
        }
        // The chip row's arm is on its first line, above its midpoint.
        val chipRow = outputs.getChildAt(0)
        assertTrue(outYs[0] < chipRow.top + chipRow.height / 2f)
        // With every row one line below the chip row, the gaps between
        // the one-line arms are all one row height.
        assertEquals(outYs[2] - outYs[1], outYs[3] - outYs[2], 0.5f)
    }

    @Test
    fun armAnchorsStackNaturalHeightsAndCenterTheShorterSide() {
        val rows = listOf(
            TxDiagramColumnLayout.RowMetrics(height = 50, firstLineCenter = 12),
            TxDiagramColumnLayout.RowMetrics(height = 24, firstLineCenter = 12),
            TxDiagramColumnLayout.RowMetrics(height = 24, firstLineCenter = 12),
        )
        // as tall as the body: starts at 0
        assertEquals(listOf(12f, 62f, 86f), diagramArmAnchors(rows, 98))
        // a taller body centers the stack (integer centering, LinearLayout's)
        assertEquals(listOf(13f, 63f, 87f), diagramArmAnchors(rows, 101))
        assertEquals(listOf(22f, 72f, 96f), diagramArmAnchors(rows, 118))
        assertEquals(emptyList<Float>(), diagramArmAnchors(emptyList(), 100))
        // never negative, even if the body were short
        assertEquals(listOf(12f, 62f, 86f), diagramArmAnchors(rows, 10))
    }
}
