package com.samourai.sentinel.ui.views

import android.app.Application
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.PinAttemptThrottle
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.test.confirmPinOnPad
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * #791 review follow-up: the wait state only applies to pads that check the
 * device PIN (unlock, gate, remove).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockScreenDialogLockoutPurposeTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private var now = 1_000_000L

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.pinAttemptState = ""
        prefs.scramblePin = false
        prefs.haptics = false
        LockScreenDialog.lockoutNowForTest = { now }
        PinAttemptThrottle.setBootCountForTest { 0 }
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
            LockScreenDialog.lockoutNowForTest = null
            PinAttemptThrottle.setBootCountForTest(null)
            prefs.pinAttemptState = ""
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    private fun seedWait() {
        prefs.pinAttemptState = "4:0:" + (now + 5_000L)
    }

    private fun assertPadIgnoresWait(purpose: String) {
        seedWait()
        val host = launchHost()
        host.show(purpose)
        val pad = host.pad()
        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)
        assertEquals("Enter pin code", prompt.text.toString())

        confirmPinOnPad(pad, PIN)
        ShadowLooper.idleMainLooper()
        assertEquals(PIN, host.lastResult?.getString(LockScreenDialog.RESULT_PIN))
    }

    private fun assertPadShowsWait(purpose: String) {
        seedWait()
        val host = launchHost()
        host.show(purpose)
        val pad = host.pad()
        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)
        assertEquals("Too many wrong attempts. Try again in 5 s.", prompt.text.toString())
    }

    @Test
    fun setPadIsNotBlockedByADeviceWait() = assertPadIgnoresWait(LockScreenDialog.PURPOSE_SET)

    @Test
    fun confirmPadIsNotBlockedByADeviceWait() = assertPadIgnoresWait(LockScreenDialog.PURPOSE_CONFIRM)

    @Test
    fun importPadIsNotBlockedByADeviceWait() = assertPadIgnoresWait(LockScreenDialog.PURPOSE_IMPORT)

    @Test
    fun unlockPadShowsTheWait() = assertPadShowsWait(LockScreenDialog.PURPOSE_UNLOCK)

    @Test
    fun gatePadShowsTheWait() = assertPadShowsWait(LockScreenDialog.PURPOSE_GATE)

    @Test
    fun removePadShowsTheWait() = assertPadShowsWait(LockScreenDialog.PURPOSE_REMOVE)

    @Test
    fun gatePadCountdownFollowsTheMonotonicClock() {
        seedWait()
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val prompt = host.pad().requireView().findViewById<TextView>(R.id.lockScreenText)
        now += 2_000L
        ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("Too many wrong attempts. Try again in 3 s.", prompt.text.toString())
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
