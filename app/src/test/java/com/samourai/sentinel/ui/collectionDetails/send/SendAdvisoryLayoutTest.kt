package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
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
 * #706 / #673: the BTC and USD amount boxes stay on one line whatever
 * advisory or error the Send page shows. The lines live in one centred,
 * full-width container under the rows - they used to be TextInputLayout
 * errors inside the BTC field, which grew its box and floated the USD
 * one off it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendAdvisoryLayoutTest {

    private fun inflate(): View {
        val context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Application>(),
            R.style.AppThemeV3,
        )
        val parent = FrameLayout(context)
        return LayoutInflater.from(context).inflate(R.layout.fragment_spend, parent, false)
    }

    private fun layout(root: View) {
        root.measure(
            MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(2200, MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun topIn(root: View, v: View): Int {
        var top = 0
        var cur: View = v
        while (cur !== root) {
            top += cur.top
            cur = cur.parent as View
        }
        return top
    }

    private fun lines(root: View): List<TextView> = listOf(
        R.id.addressAdvisory, R.id.amountAdvisory, R.id.unsyncedXpubNote, R.id.roundNote,
    ).map { root.findViewById(it) }

    @Test
    fun amountBoxesShareATopWithAndWithoutAdvisories() {
        val root = inflate()
        val btc = root.findViewById<View>(R.id.btcEditTextLayout)
        val fiat = root.findViewById<View>(R.id.fiatEditTextLayout)
        layout(root)
        val quietBtc = topIn(root, btc)
        assertEquals(quietBtc, topIn(root, fiat))

        // Every line up at once, one of them long enough to wrap.
        lines(root).forEachIndexed { i, line ->
            line.text = "advisory $i " + "word ".repeat(if (i == 1) 30 else 2)
            line.visibility = View.VISIBLE
        }
        layout(root)
        assertEquals(quietBtc, topIn(root, btc))
        assertEquals(topIn(root, btc), topIn(root, fiat))
        assertEquals(btc.height, fiat.height)
    }

    @Test
    fun advisoriesSitCentredAndFullWidthBelowTheAmountRows() {
        val root = inflate()
        val container = root.findViewById<ViewGroup>(R.id.sendAdvisories)
        val btc = root.findViewById<View>(R.id.btcEditTextLayout)
        val fiat = root.findViewById<View>(R.id.fiatEditTextLayout)
        lines(root).forEach { it.text = "x"; it.visibility = View.VISIBLE }
        layout(root)
        val rowsBottom = maxOf(topIn(root, btc) + btc.height, topIn(root, fiat) + fiat.height)
        assertTrue(topIn(root, container) >= rowsBottom)
        lines(root).forEach { line ->
            assertEquals(container.width, line.width)
            assertEquals(android.view.Gravity.CENTER, line.gravity)
        }
    }

    @Test
    fun quietLinesTakeNoRoom() {
        val root = inflate()
        val container = root.findViewById<View>(R.id.sendAdvisories)
        layout(root)
        assertEquals(0, container.height)
    }
}
