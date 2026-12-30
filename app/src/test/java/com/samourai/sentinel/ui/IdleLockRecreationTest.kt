package com.samourai.sentinel.ui

import android.app.Application
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.lockIdleSecrets
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import org.robolectric.annotation.Config

/**
 * #787. A screen created while the idle lock already dropped the key
 * does not draw wallet data and does not resume the admitted work.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IdleLockRecreationTest {

    private lateinit var prefs: PrefsUtil
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        AccessFactory.setClockForTest { 1_000L }
        AccessFactory.resetProcessStateForTest()
        IdleLockHostActivity.creates = 0
        IdleLockHostActivity.resumes = 0
        startKoin {
            androidContext(app)
            modules(module {
                single { prefs }
                single { access }
            })
        }
    }

    @After
    fun tearDown() {
        AccessFactory.resetProcessStateForTest()
        AccessFactory.setClockForTest(null)
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `a recreated screen while locked stays hidden and does not resume`() {
        access.admitSession()
        access.setPinProtected(true)
        access.updatePin()
        val key = byteArrayOf(4, 4, 4, 4)
        access.dataKey = key
        lockIdleSecrets(access)
        assertNull(access.dataKey)
        assertTrue(key.all { it == 0.toByte() })
        assertTrue(access.payloadSession.isPaused)

        val controller = Robolectric.buildActivity(IdleLockHostActivity::class.java)
        controller.get().setTheme(androidx.appcompat.R.style.Theme_AppCompat)
        controller.create().start().resume()
        val activity = controller.get()
        assertEquals(View.INVISIBLE, activity.window.decorView.visibility)
        assertEquals(1, IdleLockHostActivity.creates)
        assertEquals(0, IdleLockHostActivity.resumes)
        val shown = activity.findViewById<TextView>(android.R.id.text1)
        assertEquals("wallet-secret", shown.text.toString())
        assertEquals(View.INVISIBLE, shown.rootView.visibility)
        controller.pause().stop().destroy()
    }
}

class IdleLockHostActivity : SentinelActivity() {
    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        creates++
        val label = TextView(this)
        label.id = android.R.id.text1
        label.text = "wallet-secret"
        setContentView(label)
    }

    override fun onAdmittedResume() {
        resumes++
    }

    companion object {
        var creates = 0
        var resumes = 0
    }
}
