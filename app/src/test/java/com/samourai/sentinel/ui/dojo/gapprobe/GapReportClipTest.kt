package com.samourai.sentinel.ui.dojo.gapprobe

import android.app.Application
import android.content.ClipDescription
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The look-ahead report carries the account key, so its clip is marked sensitive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GapReportClipTest {

    @Test
    fun `report clip is marked sensitive on Android 13 and later`() {
        val clip = gapReportClip("Dojo look-ahead report\nAccount key: dummy")

        assertEquals("Dojo look-ahead report\nAccount key: dummy", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false))
        assertTrue(gapReportClip("x", Build.VERSION_CODES.TIRAMISU).description.extras
            .getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false))
    }

    @Test
    fun `older releases get the plain clip`() {
        val clip = gapReportClip("x", Build.VERSION_CODES.S_V2)
        assertFalse(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) ?: false)
    }
}
