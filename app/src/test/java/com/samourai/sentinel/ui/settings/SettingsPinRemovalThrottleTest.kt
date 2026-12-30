package com.samourai.sentinel.ui.settings

import android.app.Application
import android.app.Dialog
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinAttemptThrottle
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.test.confirmPinOnPad
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.LockScreenDialog
import com.samourai.sentinel.ui.views.PinHandoff
import com.samourai.sentinel.ui.webview.ExplorerRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #791 review follow-up: PIN removal takes one check at a time, survives a
 * failed write, and shows the wait instead of the wrong-PIN cross when the
 * shared wrong-PIN wait refuses the check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsPinRemovalThrottleTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private var controller: ActivityController<SettingsActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        access.reset()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        access.admitSession()
        access.updatePin()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.pinAttemptState = ""
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { ExplorerRepository() }
                    single { Bip329Importer(db) }
                    single { Bip329Exporter(db.utxoLabelDao(), db.labelEntryDao()) }
                }
            )
        }
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        if (this::db.isInitialized) db.close()
        prefs.pinAttemptState = ""
        PinHandoff.clear()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun aThrottledRemovalShowsTheWaitInsteadOfTheWrongPinCross() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        clickPref(settings, "pinEnabled")
        val pad = removePad(settings)!!
        assertEquals(LockScreenDialog.PURPOSE_REMOVE, pad.purpose)

        // The wait starts while this removal check is running.
        fragment.removePinDisabler = { _, _ ->
            prefs.pinAttemptState = "4:" + PinAttemptThrottle.deviceBootCount() + ":" +
                (SystemClock.elapsedRealtime() + 60_000L)
            false
        }
        confirmPinOnPad(pad, WRONG_PIN)
        idle()
        waitUntil("removal check finishes") { !removingPinOverlayVisible() }

        val current = removePad(settings)!!
        val prompt = current.requireView().findViewById<TextView>(R.id.lockScreenText)
        assertTrue(
            "prompt should show the wait, was: " + prompt.text,
            prompt.text.toString().startsWith("Too many wrong attempts. Try again in "),
        )
        assertFalse(prompt.text.toString() == current.requireContext().getString(R.string.pin_incorrect))
        assertTrue(prefs.isPinConfigured())
    }

    @Test
    fun aSecondRemovalEntryWhileOneIsRunningIsIgnored() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val box = pinEnabledPref(settings)
        clickPref(settings, "pinEnabled")
        val pad = removePad(settings)!!

        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fragment.removePinDisabler = { _, _ ->
            calls.incrementAndGet()
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            false
        }
        confirmPinOnPad(pad, WRONG_PIN)
        idle()
        assertTrue("disabler did not start", entered.await(5, TimeUnit.SECONDS))

        val method = MainSettingsFragment::class.java.getDeclaredMethod(
            "removePinCode",
            String::class.java,
            LockScreenDialog::class.java,
            CheckBoxPreference::class.java,
        )
        method.isAccessible = true
        method.invoke(fragment, WRONG_PIN, pad, box)
        idle()
        Thread.sleep(200)
        assertEquals(1, calls.get())

        release.countDown()
        idle()
        waitUntil("removal check finishes") { !removingPinOverlayVisible() }
        assertEquals(1, calls.get())

        // Once the first check is done, a new entry runs again.
        val again = removePad(settings)!!
        confirmPinOnPad(again, WRONG_PIN)
        idle()
        waitUntil("second removal check finishes") { calls.get() == 2 && !removingPinOverlayVisible() }
        assertEquals(2, calls.get())
    }

    @Test
    fun aFailedRemovalWriteDoesNotCrashAndShowsTheWrongPinError() {
        storePinInVault()
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        clickPref(settings, "pinEnabled")
        val pad = removePad(settings)!!
        fragment.removePinDisabler = { _, _ ->
            throw IllegalStateException("commit failed")
        }
        confirmPinOnPad(pad, RIGHT_PIN)
        idle()
        waitUntil("removal check finishes") { !removingPinOverlayVisible() }
        assertFalse(settings.isFinishing)
        assertTrue(removePadVisible(settings))
        assertTrue(prefs.isPinConfigured())

        // The busy latch was released, so the next entry runs.
        val calls = AtomicInteger()
        fragment.removePinDisabler = { _, _ ->
            calls.incrementAndGet()
            false
        }
        confirmPinOnPad(removePad(settings)!!, WRONG_PIN)
        idle()
        waitUntil("next removal check runs") { calls.get() == 1 }
    }

    private fun storePinInVault() {
        PinVault(prefs).enable(RIGHT_PIN)
        prefs.pinHash = ""
        prefs.pinEnabled = true
        assertTrue(prefs.isPinConfigured())
        access.updatePin()
    }

    private fun openSettings(): SettingsActivity {
        val built = Robolectric.buildActivity(SettingsActivity::class.java)
        built.get().setTheme(R.style.AppThemeV3)
        controller = built.setup()
        idle()
        return controller!!.get()
    }

    private fun settingsFragment(activity: SettingsActivity): MainSettingsFragment =
        activity.supportFragmentManager.fragments.filterIsInstance<MainSettingsFragment>().single()

    private fun clickPref(activity: SettingsActivity, key: String) {
        val pref = settingsFragment(activity).findPreference<Preference>(key)
        assertNotNull("missing preference " + key, pref)
        pref!!.performClick()
        idle()
    }

    private fun pinEnabledPref(activity: SettingsActivity): CheckBoxPreference =
        settingsFragment(activity).findPreference<CheckBoxPreference>("pinEnabled")!!

    private fun removePad(activity: SettingsActivity): LockScreenDialog? =
        activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_ENTER) as? LockScreenDialog

    private fun removePadVisible(activity: SettingsActivity): Boolean {
        val pad = removePad(activity)
        return pad != null && pad.isAdded && pad.view != null
    }

    private fun showingDialogs(): List<Dialog> = ShadowDialog.getShownDialogs()

    private fun dialogText(root: Any): String {
        val parts = ArrayList<String>()
        fun walk(v: View) {
            if (v is TextView) parts.add(v.text?.toString().orEmpty())
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        if (root is Dialog) root.window?.decorView?.let { walk(it) }
        return parts.joinToString(" ")
    }

    private fun removingPinOverlayVisible(): Boolean =
        showingDialogs().any { it.isShowing && "Removing pin" in dialogText(it) }

    private fun waitUntil(desc: String, timeoutMs: Long = 20_000, pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!pred()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for " + desc }
            idle()
            Thread.sleep(20)
        }
        idle()
    }

    private fun idle() {
        controller?.get()?.supportFragmentManager?.executePendingTransactions()
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        looper.runToEndOfTasks()
    }

    private companion object {
        const val RIGHT_PIN = "24680"
        const val WRONG_PIN = "13579"
    }
}
