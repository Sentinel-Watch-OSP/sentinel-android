package com.samourai.sentinel.ui.collectionDetails

import android.app.Application
import android.content.res.XmlResourceParser
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/**
 * #655: the receive advanced path line and the destination picker path
 * line share one proportional face, so hardened apostrophes render
 * tight on both screens. Other roboto_mono siblings on the receive
 * advanced view stay as they are.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DerivationPathTextLayoutTest {

    private val themed = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext<Application>(),
        R.style.AppThemeV3,
    )

    @Test
    fun pathLinesUseTheSharedProportionalStyleAndReceiveSiblingsStayMono() {
        val receivePath = attrs(R.layout.advanced_receive_fragment, R.id.path)
        val pickerPath = attrs(R.layout.item_destination_picker, R.id.destinationPickerPath)

        assertEquals(R.style.DerivationPathText, receivePath.style)
        assertEquals(R.style.DerivationPathText, pickerPath.style)
        assertEquals(0, receivePath.fontFamily)
        assertEquals(0, pickerPath.fontFamily)

        val styleFonts = themed.obtainStyledAttributes(
            R.style.DerivationPathText,
            intArrayOf(android.R.attr.fontFamily),
        )
        try {
            assertEquals("sans-serif", styleFonts.getString(0))
        } finally {
            styleFonts.recycle()
        }

        listOf(
            R.id.amountBTC,
            R.id.amountSAT,
            R.id.textView,
            R.id.textView2,
            R.id.textView3,
        ).forEach { id ->
            val sibling = attrs(R.layout.advanced_receive_fragment, id)
            assertEquals(
                "sibling ${themed.resources.getResourceEntryName(id)} should stay on roboto_mono",
                R.font.roboto_mono,
                sibling.fontFamily,
            )
            assertNotEquals(R.style.DerivationPathText, sibling.style)
        }

        // Layouts still inflate under the app theme.
        val inflater = LayoutInflater.from(themed)
        val receive = inflater.inflate(R.layout.advanced_receive_fragment, null)
        val picker = inflater.inflate(R.layout.item_destination_picker, null)
        assertNotNull(receive.findViewById<TextView>(R.id.path))
        assertNotNull(picker.findViewById<TextView>(R.id.destinationPickerPath))
    }

    private data class ViewAttrs(val style: Int, val fontFamily: Int)

    private fun attrs(layout: Int, viewId: Int): ViewAttrs {
        val parser: XmlResourceParser = themed.resources.getXml(layout)
        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val id = parser.getAttributeResourceValue(ANDROID, "id", 0)
                    if (id == viewId) {
                        val style = parser.getAttributeResourceValue(null, "style", 0).let {
                            if (it != 0) it else parser.getAttributeResourceValue(ANDROID, "style", 0)
                        }
                        val font = parser.getAttributeResourceValue(ANDROID, "fontFamily", 0)
                        return ViewAttrs(style, font)
                    }
                }
                event = parser.next()
            }
        } finally {
            parser.close()
        }
        throw AssertionError(
            "view ${themed.resources.getResourceEntryName(viewId)} not found in layout",
        )
    }

    companion object {
        private const val ANDROID = "http://schemas.android.com/apk/res/android"
    }
}
