package com.samourai.sentinel.ui.webview

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.R as AppCompatR
import androidx.fragment.app.FragmentActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * #724: the am-i.exposed (and other explorer) privacy advisory keeps the
 * "Don't show again" checkbox on the same horizontal inset as the body
 * text. The old setMessage plus 16dp-padded setView checkbox sat 8dp
 * left of the message (dialogPreferredPadding is 24dp).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExplorerAdvisoryLayoutTest {

    private val activities = LiveActivities()

    @After
    fun closeActivities() {
        activities.closeAll()
    }

    @Test
    fun checkboxStartsOnTheSameInsetAsTheAdvisoryBodyText() {
        val activity = activities.track(Robolectric.buildActivity(ExplorerAdvisoryHostActivity::class.java)).setup().get()
        val builder = MaterialAlertDialogBuilder(activity)
        val body = LayoutInflater.from(builder.context)
            .inflate(R.layout.dialog_explorer_advisory, null)
        val message = body.findViewById<TextView>(R.id.explorer_advisory_message)
        val check = body.findViewById<CheckBox>(R.id.explorer_advisory_dont_show)
        message.text = "This opens am-i.exposed, a third party. It fetches the blockchain data from the mempool.space API."
        val dialog = builder
            .setTitle(R.string.explorer_third_party_title)
            .setView(body)
            .setPositiveButton(R.string.explorer_third_party_continue, null)
            .setNegativeButton(R.string.explorer_close, null)
            .show()
        shadowOf(Looper.getMainLooper()).idle()

        val inset = dialogPreferredPadding(builder.context)
        assertTrue("dialogPreferredPadding=$inset", inset > 0)
        assertEquals(inset, body.paddingStart)
        assertEquals(inset, body.paddingEnd)
        assertEquals(0, check.paddingStart)
        assertEquals(0, message.paddingStart)

        val messageStart = screenStart(message) + message.paddingStart
        val checkboxStart = screenStart(check) + check.paddingStart
        assertEquals(messageStart, checkboxStart)
        assertEquals(inset, messageStart - screenStart(body))
        assertTrue(screenTop(check) >= screenTop(message) + message.height)
        assertEquals(
            activity.getString(R.string.explorer_advisory_dont_show),
            check.text.toString(),
        )
        dialog.dismiss()
    }

    @Test
    fun showAdvisoryInflatesTheSharedLayoutInsteadOfAPaddedCheckbox() {
        val opener = source(
            "app/src/main/java/com/samourai/sentinel/ui/webview/ExplorerOpener.kt",
            "src/main/java/com/samourai/sentinel/ui/webview/ExplorerOpener.kt",
        )
        val show = opener.substringAfter("private fun showAdvisory")
            .substringBefore("private fun currentLoadDecision")
        assertTrue(show.contains("R.layout.dialog_explorer_advisory"))
        assertTrue(show.contains("R.id.explorer_advisory_message"))
        assertTrue(show.contains("R.id.explorer_advisory_dont_show"))
        assertFalse(show.contains(".setMessage("))
        assertFalse(show.contains("setPadding("))
        assertFalse(show.contains("16 * context.resources.displayMetrics"))
    }

    private fun dialogPreferredPadding(context: android.content.Context): Int {
        val ta = context.obtainStyledAttributes(intArrayOf(AppCompatR.attr.dialogPreferredPadding))
        val inset = ta.getDimensionPixelSize(0, -1)
        ta.recycle()
        return inset
    }

    private fun screenStart(view: View): Int {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return loc[0]
    }

    private fun screenTop(view: View): Int {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return loc[1]
    }

    private fun source(vararg relative: String): String {
        val file = relative.map { File(it) }.firstOrNull { it.isFile }
            ?: error("source not found from ${File(".").absolutePath}: ${relative.toList()}")
        return file.readText()
    }
}

class ExplorerAdvisoryHostActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.AppThemeV3)
        super.onCreate(savedInstanceState)
    }
}
