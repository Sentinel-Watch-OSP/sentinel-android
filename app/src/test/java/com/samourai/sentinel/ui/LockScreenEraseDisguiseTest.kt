package com.samourai.sentinel.ui

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.disguise.DisguiseController
import com.samourai.sentinel.disguise.DisguiseCoordinator
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.tasks.Priority
import com.samourai.sentinel.ui.tasks.TaskItem
import com.samourai.sentinel.ui.tasks.TaskStore
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.LockScreenDialog
import com.samourai.sentinel.util.PaymentNotifications
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File

/**
 * The lock-screen recovery erase (#816) with Hide as Tasks on: like
 * Settings Erase, it puts the Sentinel icon back and clears the Tasks list
 * and payment notifications before the wipe, and wipes nothing when the
 * icon can't be restored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockScreenEraseDisguiseTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val activities = LiveActivities()
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var listFile: File
    private lateinit var tasks: TaskStore
    private lateinit var states: FakeStates
    private lateinit var payload: File
    private val access = AccessFactory.getInstance(null)

    private val main = ComponentName("com.samourai.sentinel", DisguiseController.MAIN_ENTRY)
    private val stealth = ComponentName("com.samourai.sentinel", DisguiseController.STEALTH_ENTRY)

    private inner class FakeStates : DisguiseController.ComponentStates {
        var mainState = COMPONENT_ENABLED_STATE_DEFAULT
        var stealthState = COMPONENT_ENABLED_STATE_DEFAULT
        var ignoreWritesTo: ComponentName? = null
        /** Whether the settings were still unwiped at each launcher write. */
        val unwipedAtWrite = mutableListOf<Boolean>()

        override fun get(component: ComponentName) = if (component == main) mainState else stealthState

        override fun set(component: ComponentName, newState: Int) {
            unwipedAtWrite += prefs.streetMode == true
            if (component == ignoreWritesTo) return
            if (component == main) mainState = newState else stealthState = newState
        }
    }

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        clearAccess()
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        listFile = File(folder.root, "tasks.json")
        tasks = TaskStore(listFile)
        payload = File(File(app.filesDir, "app_wallet"), "collections.payload")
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
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancelAll()
        manager.createNotificationChannel(
            NotificationChannel(PaymentNotifications.CHANNEL_ID, "Payments", NotificationManager.IMPORTANCE_HIGH)
        )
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
            File(app.filesDir, "app_wallet").deleteRecursively()
            clearAccess()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun `lock-screen erase restores the icon and clears the list and payment notifications before the wipe`() {
        states = FakeStates()
        hideNow()
        addTask()
        prefs.streetMode = true
        postPaymentNotification()
        assertEquals(1, showingNotifications())
        assertTrue(recordedPaymentIds())

        val activity = launchLockedOut()
        confirmEraseFromLockScreen(activity)
        waitUntil { activity.isFinishing }

        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.mainState)
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.stealthState)
        assertTrue(states.unwipedAtWrite.isNotEmpty())
        assertTrue("the icon must come back before the wipe", states.unwipedAtWrite.all { it })
        assertEquals(false, prefs.hideAsTasks)
        assertFalse("tasks.json must go", listFile.exists())
        assertEquals("posted payment notifications must go", 0, showingNotifications())
        assertFalse("payment_notification_ids must go", recordedPaymentIds())
        assertEquals("the wipe ran", false, prefs.streetMode)
        assertEquals(app.getString(R.string.pin_erase_done), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `lock-screen erase wipes nothing when the icon can't be restored`() {
        states = FakeStates()
        hideNow()
        addTask()
        prefs.streetMode = true
        states.ignoreWritesTo = main

        val activity = launchLockedOut()
        confirmEraseFromLockScreen(activity)
        waitUntil { ShadowToast.getTextOfLatestToast() == app.getString(R.string.erase_icon_failed) }

        assertEquals("nothing may be wiped", true, prefs.streetMode)
        assertTrue("the wallet payload must survive", payload.exists())
        assertTrue("the list must survive", listFile.exists())
        assertEquals(1, tasks.load().size)
        assertEquals(true, prefs.hideAsTasks)
        assertFalse(activity.isFinishing)
    }

    // ---- helpers ----

    private fun coordinator() = DisguiseCoordinator(
        DisguiseController(states, main, stealth), prefs, tasks, { PaymentNotifications.clearPosted(app) }, {},
    )

    private fun hideNow() {
        val coordinator = DisguiseCoordinator(DisguiseController(states, main, stealth), prefs, tasks, {}, {})
        assertEquals(DisguiseController.Result.SWITCHED, coordinator.setHidden(true))
        states.unwipedAtWrite.clear()
    }

    private fun addTask() {
        tasks.save(listOf(TaskItem(TaskItem.newId(), "Buy milk", false, 1_700_000_000_000L, null, Priority.MEDIUM)))
    }

    private fun postPaymentNotification() {
        assertTrue(
            PaymentNotifications.post(
                context = app,
                id = 7,
                formattedAmount = "0.001 BTC",
                streetMode = false,
                hideAsTasks = false,
                contentIntent = { PendingIntent.getActivity(app, 0, Intent(), PendingIntent.FLAG_IMMUTABLE) },
            )
        )
    }

    private fun showingNotifications(): Int =
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).activeNotifications.size

    private fun recordedPaymentIds(): Boolean =
        app.getSharedPreferences("payment_notification_ids", Context.MODE_PRIVATE).getString("ids", null) != null

    /** Encrypted payloads with no PIN data: the refusal that offers the erase. */
    private fun launchLockedOut(): EntryActivity {
        val dir = payload.parentFile!!.also { it.mkdirs() }
        File(dir, payload.name).writeText(PayloadCipher.PREFIX + "c3ludGhldGljIGNpcGhlcnRleHQ=")
        val controller = activities.track(Robolectric.buildActivity(EntryActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        activity.disguiseCoordinatorProvider = { coordinator() }
        return activity
    }

    private fun confirmEraseFromLockScreen(activity: EntryActivity) {
        activity.supportFragmentManager.setFragmentResult(
            EntryActivity.REQUEST_KEY_UNLOCK_PIN,
            bundleOf(LockScreenDialog.RESULT_PIN to "12345"),
        )
        // The waiting-room overlay is a dialog too; wait for the offer itself.
        waitUntil { shownMessage() != null && eraseOfferButton()?.text?.toString() == app.getString(R.string.pin_recovery_erase) }
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        ShadowLooper.idleMainLooper()
        ShadowToast.reset()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
    }

    private fun eraseOfferButton() =
        (ShadowDialog.getLatestDialog() as? AlertDialog)?.getButton(DialogInterface.BUTTON_NEUTRAL)

    private fun shownMessage(): String? {
        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog ?: return null
        if (!dialog.isShowing) return null
        return dialog.findViewById<TextView>(android.R.id.message)?.text?.toString()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out; last toast: " + ShadowToast.getTextOfLatestToast())
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
    }
}
