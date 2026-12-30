package com.samourai.sentinel.ui.webview

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.EntryActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #694: ExplorerWebViewActivity uses the same PIN session gate as the
 * other payload screens. A process restored onto this activity must
 * bounce to the lock before the page is shown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExplorerWebViewSessionGateTest {

    private val activities = LiveActivities()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var access: AccessFactory

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        access = AccessFactory.getInstance(app)
        setSessionAdmitted(false)
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { access }
                    single { PrefsUtil(app) }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { ExplorerRepository() }
                }
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (GlobalContext.getOrNull() != null) stopKoin()
            setSessionAdmitted(false)
        }
    }

    @Test
    fun `an unadmitted process bounces to the lock and does not inflate the page`() {
        val activity = activities.track(Robolectric.buildActivity(ExplorerWebViewActivity::class.java, pageIntent())).setup().get()
        assertTrue(activity.isFinishing)
        assertNull(activity.findViewById(R.id.webView))
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(EntryActivity::class.java.name, started.component?.className)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun `an admitted process shows the explorer screen`() {
        access.admitSession()
        val activity = activities.track(Robolectric.buildActivity(ExplorerWebViewActivity::class.java, pageIntent())).setup().get()
        assertFalse(activity.isFinishing)
        assertNotNull(activity.findViewById(R.id.webView))
        assertEquals("txid", activity.title.toString())
    }

    private fun pageIntent(): Intent =
        Intent(app, ExplorerWebViewActivity::class.java)
            .putExtra(ExplorerWebViewActivity.EXTRA_URL, "https://example.com/tx/txid")
            .putExtra(ExplorerWebViewActivity.EXTRA_TITLE, "txid")

    private fun setSessionAdmitted(value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, value)
    }
}
