package com.samourai.sentinel.ui.whatsnew

import android.app.Application
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.EntryActivity
import com.samourai.sentinel.ui.MigrationActivity
import com.samourai.sentinel.ui.TasksEntryActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.tasks.TasksActivity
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * #772: the notes go through Home's own resume gate. A locked session,
 * the lock screen, migration, and the Tasks disguise never build the
 * dialog, and copying the address does not open a browser.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WhatsNewHomeGateTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private var savedAdmitted = false
    private var clock = 1_000L
    private var homeController: ActivityController<HomeActivity>? = null
    private lateinit var notesCatalog: WhatsNewCatalog

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        AccessFactory.resetProcessStateForTest()
        setAdmitted(false)
        AccessFactory.setClockForTest { clock }
        access.updatePin()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.hideAsTasks = false
        prefs.enableTor = false
        prefs.firstRun = false
        prefs.notificationPromptDone = true
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"
        prefs.lastSynced = System.currentTimeMillis()
        clearSeen(app)
        val direct = Executor { it.run() }
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                    single { TransactionsRepository() }
                },
            )
        }
        notesCatalog = WhatsNewCatalog.parse(
            """
            {"versions":[{"version":"${BuildConfig.VERSION_NAME}","entries":[
              "Send can pay more than one destination.",
              "The review names where a payment goes.",
              "A used address offers a fresh one."
            ]}]}
            """.trimIndent(),
        )
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            AccessFactory.resetProcessStateForTest()
            AccessFactory.setClockForTest(null)
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
            setAdmitted(savedAdmitted)
            if (this::prefs.isInitialized) {
                prefs.pinHash = ""
                prefs.pinKeyMaterial = ""
                prefs.pinEnabled = false
                prefs.apiEndPoint = null
                prefs.apiEndPointTor = null
            }
        }
    }

    @Test
    fun `an unlocked home shows the notes and copying them opens no browser`() {
        val home = launchHome(admitted = true)
        val dialog = home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as WhatsNewDialog?
        assertNotNull(dialog)
        dialog!!.requireDialog().findViewById<android.view.View>(com.samourai.sentinel.R.id.whats_new_copy)
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val clip = home.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        assertEquals(true, clip.primaryClip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertNull(shadowOf(home).nextStartedActivity)
        assertNoViewIntent(home)
    }

    @Test
    fun `a locked session never shows the notes`() {
        prefs.pinHash = "stored-pin"
        setAdmitted(false)
        val bounced = activities.track(Robolectric.buildActivity(HomeActivity::class.java)).create().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bounced.isFinishing)
        assertNull(bounced.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(EntryActivity::class.java.name, shadowOf(bounced).nextStartedActivity?.component?.className)

        setAdmitted(true)
        access.updatePin()
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        val home = controller.create().get()
        clock += AccessFactory.TIMEOUT_DELAY + 1
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(EntryActivity::class.java.name, shadowOf(home).nextStartedActivity?.component?.className)
        assertNull(WhatsNewStore(home).seenVersion())
    }

    @Test
    fun `pausing or locking closes the notes without counting as a dismissal`() {
        val home = launchHome(admitted = true)
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))

        homeController!!.pause()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(home).seenVersion())

        homeController!!.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))

        prefs.pinHash = "stored-pin"
        clock += AccessFactory.TIMEOUT_DELAY + 1
        home.onUserInteraction()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(home).seenVersion())
        assertEquals(
            EntryActivity::class.java.name,
            shadowOf(home).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun `rotation keeps the popup open`() {
        val home = launchHome(admitted = true)
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        val recreated = homeController!!.recreate()
        homeController = recreated
        shadowOf(Looper.getMainLooper()).idle()
        val restored = recreated.get()
        assertNotNull(restored.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(restored).seenVersion())
    }

    @Test
    fun `unlocking back to home offers the notes again`() {
        val home = launchHome(admitted = true)
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        prefs.pinHash = "stored-pin"
        clock += AccessFactory.TIMEOUT_DELAY + 1
        home.onUserInteraction()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(home).seenVersion())

        access.updatePin()
        // A real unlock opens payload access before this screen resumes.
        access.payloadSession.resume()
        homeController!!.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `a touch on the popup uses the same idle clock as the activity`() {
        prefs.pinHash = "stored-pin"
        val home = launchHome(admitted = true)
        val dialog = home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as WhatsNewDialog
        clock += AccessFactory.TIMEOUT_DELAY - 1_000
        dispatchDown(dialog)
        clock += AccessFactory.TIMEOUT_DELAY - 1_000
        assertTrue("a touch inside the window must refresh the idle clock", !access.isTimedOut)

        clock += 2_000
        dispatchDown(dialog)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(
            EntryActivity::class.java.name,
            shadowOf(home).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun `the lock screen, migration, and the tasks disguise do not build the dialog`() {
        prefs.pinHash = "stored-pin"
        listOf(
            EntryActivity::class.java,
            TasksEntryActivity::class.java,
            MigrationActivity::class.java,
            TasksActivity::class.java,
        ).forEach { kind ->
            val activity = activities.track(Robolectric.buildActivity(kind)).setup().get()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(activity.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        }
    }

    @Test
    fun `a fresh install records its version before any screen opens`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        resetAppData(app)
        setPackageTimes(app, 1_000L, 1_000L)

        WhatsNew.initialize(app)

        assertEquals(BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())
        val home = launchHomeWithPackageTimes()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `clearing data after an update stays quiet after onboarding and a visit to network`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        setPackageTimes(app, 1_000L, 5_000L)
        WhatsNewStore(app).remember("1.0.0")
        resetAppData(app)
        assertEquals(InstallKind.UPGRADE, installKindOf(app))
        assertNull(WhatsNewStore(app).seenVersion())

        WhatsNew.initialize(app)
        assertEquals(BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())

        prefs.firstRun = false
        prefs.testnet = true
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"
        val home = launchHomeWithPackageTimes()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))

        home.startActivity(Intent(home, com.samourai.sentinel.ui.settings.NetworkActivity::class.java))
        homeController!!.pause().stop()
        shadowOf(Looper.getMainLooper()).idle()
        homeController!!.restart().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))

        WhatsNew.initialize(app)
        homeController!!.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertEquals(BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())
    }

    @Test
    fun `an upgrade keeps its notes pending until the first unlock and shows them once`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        setPackageTimes(app, 1_000L, 5_000L)
        prefs.pinHash = "stored-pin"

        WhatsNew.initialize(app)
        assertNull(WhatsNewStore(app).seenVersion())

        val bounced = activities.track(Robolectric.buildActivity(HomeActivity::class.java)).create().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(bounced.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
        assertNull(WhatsNewStore(app).seenVersion())

        val home = launchHomeWithPackageTimes()
        val dialog = home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG) as WhatsNewDialog?
        assertNotNull(dialog)
        dialog!!.requireDialog().findViewById<android.view.View>(com.samourai.sentinel.R.id.whats_new_dismiss)
            .performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())

        WhatsNew.initialize(app)
        homeController!!.pause().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `existing wallet files alone mark an upgrade from an older version`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        resetAppData(app)
        setPackageTimes(app, 1_000L, 5_000L)
        val legacy = java.io.File(app.filesDir.parentFile, "app_wallet/sentinel.dat")
        legacy.parentFile!!.mkdirs()
        try {
            legacy.writeText("{}")
            WhatsNew.initialize(app)
            assertNull(WhatsNewStore(app).seenVersion())
        } finally {
            legacy.delete()
        }
    }

    @Test
    fun `the next update after a recorded first run still offers its notes`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        resetAppData(app)
        setPackageTimes(app, 1_000L, 1_000L)
        WhatsNew.initialize(app, installedVersion = "1.0.0")
        prefs.firstRun = false
        prefs.notificationPromptDone = true
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"

        setPackageTimes(app, 1_000L, 5_000L)
        WhatsNew.initialize(app)
        assertEquals("1.0.0", WhatsNewStore(app).seenVersion())
        val home = launchHomeWithPackageTimes()
        assertNotNull(home.supportFragmentManager.findFragmentByTag(WhatsNewDialog.TAG))
    }

    @Test
    fun `wallet backups and the protection marker alone keep an upgrade pending`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        setPackageTimes(app, 1_000L, 5_000L)
        val wallet = java.io.File(app.filesDir, "app_wallet")
        val leftovers = listOf(
            java.io.File(wallet, "collections.payload.bak"),
            java.io.File(wallet, "dojo.payload.bak"),
            java.io.File(wallet, "utxo.meta.payload.bak"),
            java.io.File(wallet, "fee.payload.bak"),
            java.io.File(wallet, "found.beyond.payload.bak"),
            java.io.File(wallet, "other.payload.bak"),
            java.io.File(wallet, ".protected"),
            java.io.File(app.filesDir.parentFile, "app_wallet/sentinel.dat.bak"),
        )
        try {
            for (leftover in leftovers) {
                resetAppData(app)
                leftover.parentFile!!.mkdirs()
                leftover.writeText(if (leftover.name == ".protected") "" else "{}")
                WhatsNew.initialize(app)
                assertNull(leftover.name, WhatsNewStore(app).seenVersion())

                resetAppData(app)
                assertFalse(leftover.name, leftover.exists())
                WhatsNew.initialize(app)
                assertEquals(leftover.name, BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())
            }
        } finally {
            leftovers.forEach { it.delete() }
        }
    }

    @Test
    fun `clearing data also removes the database and its sidecar files`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        resetAppData(app)
        setPackageTimes(app, 1_000L, 5_000L)
        val db = app.getDatabasePath(com.samourai.sentinel.data.db.SentinelRoomDb.DB_NAME)
        db.parentFile!!.mkdirs()
        val files = listOf("", "-wal", "-shm", "-journal").map { java.io.File(db.path + it) }
        try {
            files.forEach { it.writeText("data") }
            WhatsNew.initialize(app)
            assertNull(WhatsNewStore(app).seenVersion())

            resetAppData(app)
            files.forEach { assertFalse(it.name, it.exists()) }
            WhatsNew.initialize(app)
            assertEquals(BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    @Config(sdk = [24, 26, 34])
    fun `interrupted writes and database migrations alone keep an upgrade pending`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        setPackageTimes(app, 1_000L, 5_000L)
        val files = app.filesDir
        val data = files.parentFile!!
        val noBackup = app.noBackupFilesDir
        val databases = app.getDatabasePath("sentinel_database").parentFile!!
        val leftovers = listOf(
            "collections.payload.tmp",
            "dojo.payload.tmp",
            "utxo.meta.payload.tmp",
            "fee.payload.tmp",
            "found.beyond.payload.tmp",
        ).map { java.io.File(files, "app_wallet/" + it) } + listOf(
            java.io.File(data, "app_wallet/sentinel.dat.tmp"),
            java.io.File(files, "sentinel_room.key.tmp"),
            java.io.File(files, "tasks.json.bak"),
            java.io.File(files, "tasks.json.new"),
            java.io.File(noBackup, "dojo_auth.sealed.bak"),
            java.io.File(noBackup, "dojo_auth.sealed.new"),
        ) + listOf(".plaintext", ".plaintext-old", ".encrypting", ".encrypting-failed").flatMap { suffix ->
            listOf("", "-wal", "-journal").map { java.io.File(databases, "sentinel_database" + suffix + it) }
        }
        val unrelated = listOf(
            java.io.File(files, "other.tmp"),
            java.io.File(files, "app_wallet/other.payload.tmp"),
            java.io.File(files, "tasks.json.tmp"),
            java.io.File(noBackup, "dojo_auth.sealed.tmp"),
            java.io.File(databases, "other_database.plaintext"),
            java.io.File(databases, "sentinel_database.encrypting.other"),
        )
        try {
            for (leftover in leftovers) {
                resetAppData(app)
                leftover.parentFile!!.mkdirs()
                leftover.writeText("data")
                WhatsNew.initialize(app)
                assertNull(leftover.name, WhatsNewStore(app).seenVersion())
                assertTrue(leftover.name, leftover.delete())
            }

            resetAppData(app)
            unrelated.forEach {
                it.parentFile!!.mkdirs()
                it.writeText("data")
            }
            WhatsNew.initialize(app)
            assertEquals(BuildConfig.VERSION_NAME, WhatsNewStore(app).seenVersion())
        } finally {
            (leftovers + unrelated).forEach { it.delete() }
        }
    }

    private fun launchHomeWithPackageTimes(): HomeActivity {
        setAdmitted(true)
        access.updatePin()
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        homeController = controller
        val activity = controller.create().get()
        activity.whatsNewCatalog = { notesCatalog }
        controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun resetAppData(context: Context) {
        clearSeen(context)
        context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("payment_notification_ids", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val files = context.filesDir
        val paths = listOf(
            java.io.File(files, "app_wallet"),
            java.io.File(files.parentFile, "app_wallet"),
            com.samourai.sentinel.data.db.DatabaseKeyStore.keyFile(context),
            java.io.File(files, com.samourai.sentinel.ui.tasks.TaskStore.FILE_NAME),
            java.io.File(context.noBackupFilesDir, com.samourai.sentinel.core.access.DojoTokenStore.FILE_NAME),
        )
        paths.forEach { path ->
            if (path.exists()) assertTrue("could not delete " + path.name, path.deleteRecursively())
        }
        context.databaseList().forEach { name ->
            val file = context.getDatabasePath(name)
            context.deleteDatabase(name)
            if (file.exists()) assertTrue("could not delete " + name, file.deleteRecursively())
        }
        val db = context.getDatabasePath(com.samourai.sentinel.data.db.SentinelRoomDb.DB_NAME)
        listOf("", "-wal", "-shm", "-journal").map { java.io.File(db.path + it) }.forEach { file ->
            if (file.exists()) assertTrue("could not delete " + file.name, file.deleteRecursively())
        }
    }

    private fun setPackageTimes(context: Context, first: Long, last: Long) {
        val info = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName)
        info.firstInstallTime = first
        info.lastUpdateTime = last
        assertEquals(first, installTimes(context).first)
        assertEquals(last, installTimes(context).second)
    }

    @Suppress("DEPRECATION")
    private fun installTimes(context: Context): Pair<Long, Long> {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.firstInstallTime to info.lastUpdateTime
    }

    private fun launchHome(admitted: Boolean): HomeActivity {
        setAdmitted(admitted)
        if (admitted) access.updatePin()
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        homeController = controller
        val activity = controller.create().get()
        activity.whatsNewCatalog = { notesCatalog }
        activity.whatsNewInstallKind = { InstallKind.UPGRADE }
        if (admitted) controller.start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun dispatchDown(dialog: WhatsNewDialog) {
        val down = MotionEvent.obtain(clock, clock, MotionEvent.ACTION_DOWN, 24f, 24f, 0)
        dialog.requireDialog().window!!.decorView.dispatchTouchEvent(down)
        down.recycle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertNoViewIntent(home: HomeActivity) {
        val started = shadowOf(home).nextStartedActivity
        if (started != null) {
            assertTrue(started.action != Intent.ACTION_VIEW)
        }
    }

    private fun clearSeen(context: Context) {
        context.getSharedPreferences(WhatsNewStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun setAdmitted(value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, value)
    }
}
