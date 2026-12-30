package com.samourai.sentinel.ui.views

import android.app.Application
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.test.confirmPinOnPad
import com.samourai.sentinel.core.access.PinAttemptThrottle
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
import java.util.concurrent.TimeUnit

/**
 * #791: the lock pad's wait state after too many wrong PINs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LockScreenDialogThrottleTest {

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

    @Test
    fun `a pad opened during a wait shows the seconds and refuses digits`() {
        prefs.pinAttemptState = "4:0:${now + 5_000L}"
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val pad = host.pad()
        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)

        assertEquals("Too many wrong attempts. Try again in 5 s.", prompt.text.toString())
        assertEquals(host.getColor(R.color.red), prompt.currentTextColor)

        pad.requireView().findViewById<View>(R.id.ta).performClick()
        assertEquals(0, pinBuffer(pad).length)
        assertEquals("Too many wrong attempts. Try again in 5 s.", prompt.text.toString())
    }

    @Test
    fun `the wait expires and the pad takes a pin again`() {
        prefs.pinAttemptState = "4:0:${now + 5_000L}"
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val pad = host.pad()
        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)

        now += 5_000L
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        assertEquals("Enter pin code", prompt.text.toString())
        confirmPinOnPad(pad, PIN)
        ShadowLooper.idleMainLooper()
        assertEquals(PIN, host.lastResult?.getString(LockScreenDialog.RESULT_PIN))
    }

    @Test
    fun `showError under a wait keeps the wait message`() {
        prefs.pinAttemptState = "4:0:${now + 5_000L}"
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val pad = host.pad()

        pad.showError()

        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)
        assertEquals("Too many wrong attempts. Try again in 5 s.", prompt.text.toString())
    }

    @Test
    fun `a pad with no lockout starts on its message`() {
        val host = launchHost()
        host.show(LockScreenDialog.PURPOSE_GATE)
        val pad = host.pad()
        val prompt = pad.requireView().findViewById<TextView>(R.id.lockScreenText)

        assertEquals("Enter pin code", prompt.text.toString())
        confirmPinOnPad(pad, PIN)
        ShadowLooper.idleMainLooper()
        assertEquals(PIN, host.lastResult?.getString(LockScreenDialog.RESULT_PIN))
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
