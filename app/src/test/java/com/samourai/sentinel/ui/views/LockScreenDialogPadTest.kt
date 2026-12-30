package com.samourai.sentinel.ui.views

import android.app.Application
import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.test.confirmPinOnPad
import com.samourai.sentinel.ui.EntryActivity
import com.samourai.sentinel.ui.TasksEntryActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * The lock pad's confirm button, not a planted fragment result.
 * Gate, set, confirm, remove, and import return the PIN in the result.
 * Unlock puts it in [PinHandoff] and posts an empty bundle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockScreenDialogPadTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.scramblePin = false
        prefs.haptics = false
        PinHandoff.clear()
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            PinHandoff.clear()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `set confirm remove import and gate pads return the typed PIN`() {
        val host = launchHost()
        val purposes = listOf(
            LockScreenDialog.PURPOSE_SET,
            LockScreenDialog.PURPOSE_CONFIRM,
            LockScreenDialog.PURPOSE_REMOVE,
            LockScreenDialog.PURPOSE_IMPORT,
            LockScreenDialog.PURPOSE_GATE,
        )
        for (purpose in purposes) {
            PinHandoff.clear()
            host.show(purpose)
            assertEquals(purpose, host.pad().purpose)
            confirmPinOnPad(host.pad(), PIN)
            ShadowLooper.idleMainLooper()
            assertEquals(purpose, PIN, host.lastResult?.getString(LockScreenDialog.RESULT_PIN))
            val left = PinHandoff.take()
            assertEquals("$purpose must not leave a PIN in the unlock handoff", 0, left.size)
        }
    }

    @Test
    fun `the unlock pad hands the PIN off and posts an empty result`() {
        val host = launchHost()
        PinHandoff.clear()
        host.show(LockScreenDialog.PURPOSE_UNLOCK)
        confirmPinOnPad(host.pad(), PIN)
        ShadowLooper.idleMainLooper()
        val bundle = host.lastResult
        assertNotNull(bundle)
        assertFalse(bundle!!.containsKey(LockScreenDialog.RESULT_PIN))
        val taken = PinHandoff.take()
        assertEquals(PIN, String(taken))
        taken.fill('\u0000')
        assertEquals(0, PinHandoff.take().size)
    }

    @Test
    fun `destroying the pad wipes partial digits`() {
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val pad = host.pad()
        repeat(3) {
            pad.requireView().findViewById<android.view.View>(R.id.ta).performClick()
        }
        val buffer = pinBuffer(pad)
        assertEquals("111", buffer.snapshot())
        assertTrue(buffer.retained().any { it == '1' })

        host.supportFragmentManager.beginTransaction().remove(pad).commitNow()

        assertEquals(0, buffer.length)
        assertTrue(buffer.retained().all { it == '\u0000' })
    }

    @Test
    fun `a wrong PIN on the gate pad says Incorrect PIN`() {
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val pad = host.pad()
        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)
        assertEquals("Enter pin code", prompt.text.toString())
        pad.showError()
        assertEquals(host.getString(R.string.pin_incorrect), prompt.text.toString())
        assertEquals(host.getColor(R.color.red), prompt.currentTextColor)
    }

    @Test
    fun `set and confirm keep their own mismatch message`() {
        val host = launchHost()
        for (purpose in listOf(LockScreenDialog.PURPOSE_SET, LockScreenDialog.PURPOSE_CONFIRM)) {
            host.show(purpose)
            val pad = host.pad()
            val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)
            val before = prompt.text.toString()
            val color = prompt.currentTextColor
            pad.showError()
            assertEquals(before, prompt.text.toString())
            assertEquals(color, prompt.currentTextColor)
        }
    }

    private fun pinBuffer(pad: LockScreenDialog): PinBuffer {
        val field = LockScreenDialog::class.java.getDeclaredField("userInput")
        field.isAccessible = true
        return field.get(pad) as PinBuffer
    }

    private fun launchHost(): PinPadHostActivity {
        val controller = activities.track(Robolectric.buildActivity(PinPadHostActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        return activity
    }

    private companion object {
        const val PIN = "24680"
    }
}

/**
 * Entry and the Tasks hand-off still unlock from the real pad, which
 * delivers the PIN only through [PinHandoff].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EntryUnlockPadTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.scramblePin = false
        prefs.haptics = false
        AccessFactory.resetProcessStateForTest()
        PinHandoff.clear()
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
                    single { FeeRepository() }
                }
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (this::db.isInitialized) db.close()
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
            PinHandoff.clear()
            AccessFactory.resetProcessStateForTest()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `EntryActivity unlocks from the pad handoff`() {
        assertUnlocks(EntryActivity::class.java, R.style.AppThemeV3)
    }

    @Test
    fun `TasksEntryActivity unlocks from the pad handoff`() {
        assertUnlocks(TasksEntryActivity::class.java, R.style.Theme_TasksEntry)
    }

    private fun <T : EntryActivity> assertUnlocks(type: Class<T>, theme: Int) {
        PinVault(prefs).enable(PIN)
        prefs.pinHash = ""
        PinHandoff.clear()
        val controller = activities.track(Robolectric.buildActivity(type))
        controller.get().setTheme(theme)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        val pad = activity.supportFragmentManager
            .findFragmentByTag(EntryActivity.TAG_UNLOCK_PIN) as LockScreenDialog
        assertEquals(LockScreenDialog.PURPOSE_UNLOCK, pad.purpose)
        assertEquals(0, PinHandoff.take().size)
        confirmPinOnPad(pad, PIN)
        assertEquals(HomeActivity::class.java.name, waitForStart(activity))
        assertEquals(0, PinHandoff.take().size)
    }

    private fun waitForStart(activity: EntryActivity): String? {
        val deadline = System.currentTimeMillis() + 30_000
        var started = shadowOf(activity).nextStartedActivity
        while (started == null && System.currentTimeMillis() < deadline) {
            try {
                ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                started = shadowOf(activity).nextStartedActivity
                break
            }
            Thread.sleep(10)
            started = shadowOf(activity).nextStartedActivity
        }
        return started?.component?.className
    }

    private companion object {
        const val PIN = "24680"
    }
}

class PinPadHostActivity : AppCompatActivity() {
    var lastResult: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportFragmentManager.setFragmentResultListener(REQUEST, this) { _, bundle ->
            lastResult = Bundle(bundle)
        }
    }

    fun show(purpose: String) {
        lastResult = null
        val fm = supportFragmentManager
        fm.findFragmentByTag(TAG)?.let { fm.beginTransaction().remove(it).commitNow() }
        fm.beginTransaction()
            .add(
                android.R.id.content,
                LockScreenDialog.newInstance("Enter pin code", REQUEST, purpose),
                TAG,
            )
            .commitNow()
    }

    fun pad(): LockScreenDialog {
        val shown = supportFragmentManager.findFragmentByTag(TAG) as LockScreenDialog
        assertNotNull(shown.view)
        return shown
    }

    companion object {
        const val REQUEST = "pad_result"
        const val TAG = "pad"
    }
}
