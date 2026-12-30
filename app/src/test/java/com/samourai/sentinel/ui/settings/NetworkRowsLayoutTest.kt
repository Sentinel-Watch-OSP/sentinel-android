package com.samourai.sentinel.ui.settings

import android.app.Application
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Network screen's Dojo and Dojo Bay rows:
 * - The Dojo status sits right under "Dojo Full Node", beside the
 *   buttons, with no blank line between them, paired ("Change / Disable"
 *   on two lines) or not. #720: a burst label stays in that same title
 *   column, rather than jumping under the buttons.
 * - The Dojo Bay row shows Dojo Bay's logo in the status column the other
 *   rows use, where it used to have an empty 64dp gap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class NetworkRowsLayoutTest {

    private val themed = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext<Application>(), R.style.AppThemeV3
    )

    private fun inflate(): View {
        val root = LayoutInflater.from(themed).inflate(R.layout.activity_network, null)
        return root
    }

    private fun layout(root: View) {
        val d = themed.resources.displayMetrics.density
        root.measure(
            MeasureSpec.makeMeasureSpec((411 * d).toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((891 * d).toInt(), MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun yOnScreen(v: View): Int {
        var y = v.top
        var p = v.parent
        while (p is View) { y += p.top; p = p.parent }
        return y
    }

    @Test
    fun `the Dojo status sits right under the title at rest and during a burst`() {
        for (paired in listOf(false, true)) {
            val root = inflate()
            val row = root.findViewById<ViewGroup>(R.id.network_dojo_layout)
            val details = row.findViewById<Button>(R.id.networking_dojo_details_btn)
            val button = row.findViewById<Button>(R.id.networking_dojo_btn)
            val status = row.findViewById<TextView>(R.id.network_dojo_status)
            val block = row.findViewById<ViewGroup>(R.id.network_dojo_title_block)
            val title = block.getChildAt(0) as TextView
            assertEquals("Dojo Full Node", title.text.toString())
            if (paired) {
                details.visibility = View.VISIBLE
                button.text = themed.getString(R.string.disable_dojo)
                status.text = DojoStatusRow.CONNECTED
            } else {
                button.text = themed.getString(R.string.enable)
                status.text = themed.getString(R.string.disabled)
            }
            DojoRowLayout.placeStatus(row, wide = false)
            layout(root)
            assertSame(block, status.parent)
            assertEquals("paired=$paired: no gap under the title", yOnScreen(title) + title.height, yOnScreen(status))
            // The status is not pushed under the buttons.
            assertTrue("paired=$paired", yOnScreen(status) < yOnScreen(button) + button.height)

            // #720: a burst label stays in the title column, with no gap
            // and without running under Details.
            status.text = KeyRegistrationBurst.progressText(3, 9)
            layout(root)
            assertSame("paired=$paired: burst stays in the title block", block, status.parent)
            assertEquals(
                "paired=$paired: no gap under the title during a burst",
                yOnScreen(title) + title.height,
                yOnScreen(status)
            )
            assertTrue(
                "paired=$paired: burst must not run under Details " +
                    "(status.right=${status.right} details.left=${details.left})",
                details.visibility != View.VISIBLE || status.right <= details.left
            )
            assertTrue(
                "paired=$paired: burst starts above the button bottom",
                yOnScreen(status) < yOnScreen(button) + button.height
            )
            assertEquals(1, (0 until block.childCount).count { block.getChildAt(it) === status })
        }
    }

    private fun xOnScreen(v: View): Int {
        var x = v.left
        var p = v.parent
        while (p is View) { x += p.left; p = p.parent }
        return x
    }

    /** Distance from the button's left edge to where its label starts. */
    private fun labelLeftInset(b: Button): Int {
        val text = b.layout ?: return b.paddingStart
        var left = Float.MAX_VALUE
        for (i in 0 until text.lineCount) left = minOf(left, text.getLineLeft(i))
        return if (left == Float.MAX_VALUE) b.paddingStart else left.toInt()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `Retry failed paths lines up on the start under the Dojo title and status`() {
        val root = inflate()
        val row = root.findViewById<ViewGroup>(R.id.network_dojo_layout)
        val column = row.findViewById<ViewGroup>(R.id.network_dojo_column)
        val block = row.findViewById<ViewGroup>(R.id.network_dojo_title_block)
        val title = block.getChildAt(0) as TextView
        val status = row.findViewById<TextView>(R.id.network_dojo_status)
        val details = row.findViewById<Button>(R.id.networking_dojo_details_btn)
        val button = row.findViewById<Button>(R.id.networking_dojo_btn)
        val retry = row.findViewById<Button>(R.id.networking_dojo_retry_paths_btn)
        details.visibility = View.VISIBLE
        button.text = themed.getString(R.string.disable_dojo)
        status.text = "7 of 20 registered"
        retry.text = themed.getString(R.string.retry_failed_paths)
        retry.visibility = View.VISIBLE
        layout(root)

        // Directly under the status line, in the same column.
        assertSame("retry sits in the Dojo column", column, retry.parent)
        assertTrue("retry is below the status", yOnScreen(retry) >= yOnScreen(status) + status.height)

        // Not a full-width control centered across the row.
        assertTrue(
            "retry is only as wide as its label (retry.width=${retry.width} column.width=${column.width})",
            retry.width < column.width
        )
        val lp = retry.layoutParams as LinearLayout.LayoutParams
        assertEquals("start layout gravity", android.view.Gravity.START, lp.gravity and android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)

        // RTL-safe: alignment uses start, not a hard-coded left or center.
        assertEquals("label gravity is start", android.view.Gravity.START, retry.gravity and android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK)

        // The label starts on the same edge as the title and status text.
        val labelX = xOnScreen(retry) + labelLeftInset(retry)
        val titleX = xOnScreen(title) + title.paddingStart
        val statusX = xOnScreen(status) + status.paddingStart
        assertEquals("label lines up with the title", titleX, labelX)
        assertEquals("label lines up with the status", statusX, labelX)

        // Touch target stays at least 48dp tall.
        val d = themed.resources.displayMetrics.density
        assertTrue("retry height ${retry.height}", retry.height >= (48 * d).toInt())
    }

    @Test
    fun `the Dojo Bay row shows Dojo Bay's logo in the status column`() {
        val root = inflate()
        layout(root)
        val icon = root.findViewById<ImageView>(R.id.network_directory_icon)
        assertNotNull(icon.drawable)
        assertEquals("Dojo Bay", icon.contentDescription)
        val d = themed.resources.displayMetrics.density
        assertEquals((64 * d).toInt(), icon.width)
        val torIcon = root.findViewById<View>(R.id.network_tor_status_icon)
        assertEquals(torIcon.left, icon.left)
        assertEquals(torIcon.width, icon.width)
        val dirRow = root.findViewById<ViewGroup>(R.id.network_directory_layout)
        assertEquals(0, dirRow.paddingStart)
        assertNotNull(ContextCompat.getDrawable(themed, R.drawable.ic_dojobay_logo))
    }

    private fun offMain(block: () -> Unit): Throwable? {
        var thrown: Throwable? = null
        val t = Thread { try { block() } catch (e: Throwable) { thrown = e } }
        t.start()
        t.join()
        return thrown
    }

    @Test
    fun `off the main thread a debug build fails loudly and leaves the status where it was`() {
        val row = inflate().findViewById<ViewGroup>(R.id.network_dojo_layout)
        val status = row.findViewById<TextView>(R.id.network_dojo_status)
        val block = row.findViewById<ViewGroup>(R.id.network_dojo_title_block)
        DojoRowLayout.placeStatus(row, wide = false)
        val thrown = offMain { DojoRowLayout.placeStatus(row, wide = true, strict = true) }
        assertTrue(thrown is IllegalStateException)
        // Nothing was removed: the status is not orphaned.
        assertSame(block, status.parent)
        assertSame(status, row.findViewById<View>(R.id.network_dojo_status))
    }

    @Test
    fun `off the main thread a release build touches nothing there and moves the status on the main thread`() {
        val row = inflate().findViewById<ViewGroup>(R.id.network_dojo_layout)
        val status = row.findViewById<TextView>(R.id.network_dojo_status)
        val block = row.findViewById<ViewGroup>(R.id.network_dojo_title_block)
        val column = row.findViewById<ViewGroup>(R.id.network_dojo_column)
        DojoRowLayout.placeStatus(row, wide = false)
        assertNull(offMain { DojoRowLayout.placeStatus(row, wide = true, strict = false) })
        assertSame(block, status.parent)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(column, status.parent)
    }
}
