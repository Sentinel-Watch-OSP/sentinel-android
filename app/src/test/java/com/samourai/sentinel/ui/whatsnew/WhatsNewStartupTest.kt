package com.samourai.sentinel.ui.whatsnew

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.SentinelApplication
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SentinelApplication::class)
class WhatsNewStartupTest {

    @After
    fun tearDown() {
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `application startup records the version of a new setup`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(app is SentinelApplication)
        val prefs = app.getSharedPreferences(WhatsNewStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals(
            BuildConfig.VERSION_NAME,
            prefs.getString(WhatsNewStore.KEY_SEEN_VERSION, null),
        )
    }

    @Test
    fun `application startup records the version before it starts the rest of the app`() {
        val path = "app/src/main/java/com/samourai/sentinel/SentinelApplication.kt"
        val text = listOf(File(path), File(path.removePrefix("app/"))).first { it.isFile }.readText()
        val code = text
            .replace(Regex("/\\*.*?\\*/", setOf(RegexOption.DOT_MATCHES_ALL)), "")
            .replace(Regex("//[^\\n]*"), "")
        val start = code.indexOf("override fun onCreate()")
        assertTrue(start >= 0)
        val end = code.indexOf("private fun repairLauncherEntries()", start)
        assertTrue(end > start)
        val body = code.substring(start, end)
        val call = Regex("""(?m)^\s*(?:com\.samourai\.sentinel\.ui\.whatsnew\.)?WhatsNew\.initialize\(this\)\s*$""")
            .find(body)
        assertTrue("SentinelApplication.onCreate must initialize What's New", call != null)
        for (step in listOf(
            "setUpChannels()",
            "initializeDI()",
            "repairLauncherEntries()",
            "setUpTor()",
            "registerProcessObservers()",
            "scheduleAutoOriginMigration()",
        )) {
            val index = body.indexOf(step)
            assertTrue(step + " is missing from onCreate", index >= 0)
            assertTrue("What's New must be initialized before " + step, call!!.range.first < index)
        }
    }
}
