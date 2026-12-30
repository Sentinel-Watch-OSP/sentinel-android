package com.samourai.sentinel.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.core.os.bundleOf
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.data.db.LegacyDatForm
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.openLegacySentinelDat
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.LockScreenDialog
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
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * #817: a leave that is destroyed before Home opens must run again
 * on the next create, from the saved flag.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EntryPostponeResumeTest {

    private val activities = LiveActivities()
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        clearAccess()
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
            app.getDir("wallet", Context.MODE_PRIVATE).deleteRecursively()
            clearAccess()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun nextCreateRunsThePostponedLeaveAndOpensHome() {
        writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        val saved = Bundle().apply {
            putBoolean(EntryActivity.STATE_MIGRATION_POSTPONED, true)
        }
        val activity = launch(saved)
        val started = waitForStart(activity)
        assertEquals(HomeActivity::class.java.name, started)
        assertEquals(LegacyDatForm.PLAINTEXT, activity.openLegacySentinelDat().readForm())
        val toast = ShadowToast.getTextOfLatestToast()?.toString().orEmpty()
        assertFalse(toast.contains("could not read or protect"))
    }

    @Test
    fun destroyMidPostponeRestoresTheFlagAndSkipsMigration() {
        writeLegacy("""{"bip84":[{"zpub6rSYNTHETIC":"Savings"}]}""")
        PinVault(prefs).enable(PIN)
        val controller = activities.track(Robolectric.buildActivity(EntryActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        assertNotNull(pad(activity))
        assertNull(shadowOf(activity).nextStartedActivity)

        deliverMigrationResult(activity)
        val saved = Bundle()
        controller.saveInstanceState(saved)
        controller.destroy()
        assertTrue(saved.getBoolean(EntryActivity.STATE_MIGRATION_POSTPONED))

        val restored = launch(saved)
        assertNotNull("a fresh process still has to unlock", pad(restored))
        assertNull(shadowOf(restored).nextStartedActivity)

        restored.supportFragmentManager.setFragmentResult(
            EntryActivity.REQUEST_KEY_UNLOCK_PIN,
            bundleOf(LockScreenDialog.RESULT_PIN to PIN),
        )
        val started = waitForStart(restored)
        assertEquals(HomeActivity::class.java.name, started)
        assertEquals(LegacyDatForm.PROTECTED, restored.openLegacySentinelDat().readForm())
    }

    private fun launch(saved: Bundle?): EntryActivity {
        val controller = activities.track(Robolectric.buildActivity(EntryActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.create(saved).start().resume().get()
        ShadowLooper.idleMainLooper()
        return activity
    }

    private fun deliverMigrationResult(activity: EntryActivity) {
        val method = Activity::class.java.getDeclaredMethod(
            "onActivityResult",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            android.content.Intent::class.java,
        )
        method.isAccessible = true
        method.invoke(activity, 20, Activity.RESULT_CANCELED, null)
    }

    private fun pad(activity: EntryActivity): LockScreenDialog? =
        activity.supportFragmentManager.findFragmentByTag(EntryActivity.TAG_UNLOCK_PIN) as LockScreenDialog?

    /**
     * Home's own graph is not part of this test. The intent is what
     * shows the leave resumed into Home rather than migration.
     */
    private fun waitForStart(activity: EntryActivity): String? {
        val deadline = System.currentTimeMillis() + 10_000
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

    private fun writeLegacy(body: String) {
        val dir = app.getDir("wallet", Context.MODE_PRIVATE)
        File(dir, "sentinel.dat").writeText(body)
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, false)
    }

    private companion object {
        const val PIN = "19283"
    }
}
