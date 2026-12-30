package com.samourai.sentinel.ui.dojo

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoLastErrorFormat
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * #782. The pairing details sheet shows the redacted last error and
 * copies that same line. A later success clears it. Street mode does
 * not put a balance or an address on the line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoLastErrorSheetTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var app: Application

    private val onion = "d".repeat(56) + ".onion"
    private val xpub = "xpub" + "6".repeat(100)
    private val address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val token = "access-token-value-should-not-appear"
    private val atMillis = utc(2026, Calendar.DECEMBER, 6, 13, 25, 2)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        DojoReachability.reset()
        DojoReachability.forgetLastError()
        GlobalContext.getOrNull()?.let { stopKoin() }
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.enableTor = false
        prefs.testnet = false
        prefs.streetMode = true
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                    single { ApiService() }
                    single { DojoUtility() }
                }
            )
        }
        val dojo = KoinJavaComponent.get(DojoUtility::class.java)
        dojo.setDojoPayload(
            """{"pairing":{"type":"dojo.api","version":"1.0.0","apikey":"synthetic-node-key","url":"http://$onion/v2"}}""",
        )
        DojoReachability.recordHttp(
            401,
            errorEnvelope = true,
            now = atMillis,
            path = "http://$onion/v2/fees?at=$token&active=$xpub&address=$address",
            tokenExpired = true,
        )
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            DojoReachability.reset()
            DojoReachability.forgetLastError()
            DojoUtility.skipAsyncPayloadRead = false
            prefs.streetMode = false
            File(app.filesDir, "app_wallet/dojo.payload").delete()
            File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun theSheetShowsTheRedactedLineAndCopyUsesThatLine() {
        val sheet = show()
        val value = sheet.requireView().findViewById<TextView>(R.id.dojoLastErrorValue)
        val copy = sheet.requireView().findViewById<View>(R.id.dojoCopyLastErrorButton)
        val shown = value.text.toString()
        val expected = DojoLastErrorFormat.line(DojoReachability.lastError, TimeZone.getDefault())
        assertEquals(expected, shown)
        assertTrue(shown, shown.startsWith("Dojo: the Dojo answered and refused"))
        assertTrue(shown, shown.contains("/v2/fees"))
        assertTrue(shown, shown.contains("401 (token expired)"))
        assertEquals(View.VISIBLE, copy.visibility)
        assertSecretsAbsent(shown)
        assertFalse(shown.contains("synthetic-node-key"))
        assertTrue(prefs.streetMode == true)

        copy.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val clip = (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val copied = clip?.getItemAt(0)?.text?.toString()
        assertEquals(shown, copied)
        assertSecretsAbsent(copied!!)
        assertFalse(copied.contains("Invalid JSON"))
        assertFalse(copied.contains("Exception"))
    }

    @Test
    fun theNextSuccessfulContactClearsTheLine() {
        val sheet = show()
        val value = sheet.requireView().findViewById<TextView>(R.id.dojoLastErrorValue)
        assertTrue(value.text.toString().contains("401"))

        DojoReachability.recordHttp(200, errorEnvelope = false, now = atMillis + 1_000, path = "/fees")
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(DojoReachability.current is DojoContact.Reachable)
        assertEquals(null, DojoReachability.lastError)
        assertEquals(
            app.getString(R.string.dojo_last_error_none),
            value.text.toString(),
        )
        assertEquals(
            View.GONE,
            sheet.requireView().findViewById<View>(R.id.dojoCopyLastErrorButton).visibility,
        )
    }

    private fun show(): DojoCredentialsBottomSheet {
        val activity = activities.track(Robolectric.buildActivity(AppCompatActivity::class.java))
            .also { it.get().setTheme(R.style.AppThemeV3) }
            .setup()
            .get()
        val sheet = DojoCredentialsBottomSheet()
        sheet.show(activity.supportFragmentManager, "dojo_last_error")
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        return sheet
    }

    private fun assertSecretsAbsent(text: String) {
        assertFalse(text, text.contains(onion))
        assertFalse(text, text.contains(".onion"))
        assertFalse(text, text.contains(xpub))
        assertFalse(text, text.contains(address))
        assertFalse(text, text.contains(token))
        assertFalse(text, text.contains("at="))
        assertFalse(text, text.contains("?"))
        assertFalse(text, text.contains("BTC"))
        assertFalse(text, text.contains("sats"))
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.set(year, month, day, hour, minute, second)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }
}
