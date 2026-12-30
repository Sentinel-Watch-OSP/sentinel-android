package com.samourai.sentinel.ui.settings

import android.app.Application
import android.app.Dialog
import android.content.ComponentName
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.CheckBoxPreference
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.disguise.DisguiseController
import com.samourai.sentinel.disguise.DisguiseCoordinator
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.tasks.Priority
import com.samourai.sentinel.ui.tasks.TaskItem
import com.samourai.sentinel.ui.tasks.TaskStore
import com.samourai.sentinel.test.confirmPinOnPad
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.ConfirmBottomSheet
import com.samourai.sentinel.ui.views.LockScreenDialog
import com.samourai.sentinel.ui.views.PinHandoff
import com.samourai.sentinel.ui.webview.ExplorerRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.util.ArrayDeque

/**
 * Settings > Hide as Tasks: the confirmations, the countdown, the User PIN
 * gate, the closing dialog, and the Erase integration.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsHideAsTasksTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private lateinit var listFile: File
    private lateinit var tasks: TaskStore
    private lateinit var states: FakeStates
    private var cleared = 0
    private val closed = mutableListOf<android.app.Activity>()
    private var controller: ActivityController<SettingsActivity>? = null

    private val main = ComponentName("com.samourai.sentinel", DisguiseController.MAIN_ENTRY)
    private val stealth = ComponentName("com.samourai.sentinel", DisguiseController.STEALTH_ENTRY)

    private inner class FakeStates : DisguiseController.ComponentStates {
        var mainState = COMPONENT_ENABLED_STATE_DEFAULT
        var stealthState = COMPONENT_ENABLED_STATE_DEFAULT
        var ignoreWritesTo: ComponentName? = null
        var writes = 0
        var onWrite: () -> Unit = {}

        override fun get(component: ComponentName) = if (component == main) mainState else stealthState

        override fun set(component: ComponentName, newState: Int) {
            writes++
            onWrite()
            if (component == ignoreWritesTo) return
            if (component == main) mainState = newState else stealthState = newState
        }
    }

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
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        listFile = File(folder.root, "tasks.json")
        tasks = TaskStore(listFile)
        states = FakeStates()
        cleared = 0
        closed.clear()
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
        if (this::prefs.isInitialized) {
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
        }
        access.reset()
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
        PinHandoff.clear()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    // ---- the toggle ----

    @Test
    fun `the toggle sits right after Street mode in the Wallet category`() {
        val settings = openSettings()
        val fragment = settingsFragment(settings)
        val street = fragment.findPreference<Preference>("streetMode")!!
        val hide = fragment.findPreference<Preference>("hideAsTasks")!!
        assertTrue(hide is CheckBoxPreference)
        val category = street.parent as PreferenceGroup
        assertEquals(category, hide.parent)
        assertEquals("Wallet", category.title.toString())
        val keys = (0 until category.preferenceCount).map { category.getPreference(it).key }
        assertEquals(keys.indexOf("streetMode") + 1, keys.indexOf("hideAsTasks"))
        assertEquals("Hide as Tasks", hide.title.toString())
    }

    @Test
    fun `turning on shows the full confirmation with a 5 second countdown on Continue`() {
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "hideAsTasks")

        val dialog = topAlert()
        val text = dialogText(dialog)
        assertTrue(text.contains("Hide Sentinel as Tasks?"))
        assertTrue(text.contains("five times within 3 seconds"))
        assertTrue(text.contains("Long-press, App info and uninstall still show"))
        assertTrue(text.contains("Payment notifications are turned off while Hide as Tasks is on"))
        assertTrue(text.contains("Pinned shortcuts"))
        assertFalse("must not name the backup or the notification limits it has no business with",
            text.contains("Tor") || text.contains("import", ignoreCase = true))

        val continueButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        assertFalse(continueButton.isEnabled)
        assertEquals("Continue (5)", continueButton.text.toString())

        advance(4_500)
        assertFalse(continueButton.isEnabled)
        assertEquals("Continue (1)", continueButton.text.toString())

        advance(1_000)
        assertTrue(continueButton.isEnabled)
        assertEquals("Continue", continueButton.text.toString())

        // Nothing has changed yet.
        assertEquals(false, prefs.hideAsTasks)
        assertEquals(0, states.writes)
    }

    @Test
    fun `Continue stays disabled until the countdown ends`() {
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "hideAsTasks")
        val dialog = topAlert()
        advance(2_000)
        // A disabled button takes no taps on a device.
        assertFalse(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        assertTrue(dialog.isShowing)
        assertFalse(anyDialogContains("Hide Sentinel now?"))
        assertEquals(0, states.writes)
    }

    @Test
    fun `cancelling at either confirmation changes nothing`() {
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "hideAsTasks")
        topAlert().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(0, states.writes)

        clickPref(settings, "hideAsTasks")
        advance(5_500)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(anyDialogContains("Hide Sentinel now?"))
        assertTrue(anyDialogContains("five times within 3 seconds"))
        topAlert().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()

        assertEquals(false, prefs.hideAsTasks)
        assertEquals(0, states.writes)
        assertFalse(checkbox(settings).isChecked)
        assertFalse(settings.isFinishing)
    }

    @Test
    fun `after the PIN the closing dialog comes first and OK runs the switch and closes`() {
        storePinInVault()
        val settings = openSettings()
        confirmHideThroughDialogs(settings)

        assertFalse(gatePadVisible(settings))
        // The dialog is up before anything has changed.
        assertTrue(anyDialogContains(CLOSING_HIDDEN))
        assertEquals(0, states.writes)
        assertEquals(false, prefs.hideAsTasks)
        assertTrue(closed.isEmpty())

        // It can't be dismissed.
        val closing = showingDialogs().first { dialogText(it).contains(CLOSING_HIDDEN) } as AlertDialog
        closing.onBackPressed()
        idle()
        assertTrue(closing.isShowing)
        assertEquals(0, states.writes)

        closing.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Sentinel closed") { closed.isNotEmpty() }

        assertEquals(true, prefs.hideAsTasks)
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.stealthState)
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.mainState)
        assertEquals(1, cleared)
        assertTrue(checkbox(settings).isChecked)
        assertEquals(listOf<android.app.Activity>(settings), closed)
    }

    @Test
    fun `OK closes the whole task through the real closer`() {
        storePinInVault()
        val settings = openSettings(realCloser = true)
        confirmHideThroughDialogs(settings)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Settings finishing") { settings.isFinishing }
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.stealthState)
    }

    @Test
    fun `the toggle still closes Sentinel when the system already finished the screens during the switch`() {
        // Opened from the Sentinel icon, disabling that entry makes Android finish the task.
        storePinInVault()
        val settings = openSettings()
        states.onWrite = {
            android.os.Handler(Looper.getMainLooper()).post { controller?.get()?.finish() }
        }
        confirmHideThroughDialogs(settings)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Sentinel closed") { closed.isNotEmpty() }

        assertEquals(true, prefs.hideAsTasks)
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.stealthState)
        assertEquals(1, cleared)
    }

    @Test
    fun `leaving the closing dialog unanswered changes nothing`() {
        storePinInVault()
        val settings = openSettings()
        confirmHideThroughDialogs(settings)
        assertTrue(anyDialogContains(CLOSING_HIDDEN))
        closeActivity()
        idleUntilQuiet()
        assertEquals(0, states.writes)
        assertEquals(false, prefs.hideAsTasks)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `a current PIN in key material with pinHash cleared still gates hiding`() {
        storePinInVault()
        assertTrue(prefs.pinHash.isNullOrBlank())
        assertFalse(prefs.pinKeyMaterial.isNullOrBlank())
        assertTrue(prefs.isPinConfigured())

        val settings = openSettings()
        confirmHideThroughDialogs(settings, enterPin = false)

        assertTrue("the unlock pad must appear", gatePadVisible(settings))
        assertEquals("nothing switches before the PIN", 0, states.writes)
        assertEquals(false, prefs.hideAsTasks)

        enterGatePin(settings, WRONG_PIN)
        waitUntil("incorrect PIN") { gatePadText(settings) == settings.getString(R.string.pin_incorrect) }
        assertEquals(0, states.writes)
        assertFalse(anyDialogContains(CLOSING_HIDDEN))

        enterGatePin(settings, RIGHT_PIN)
        waitUntil("closing dialog") { anyDialogContains(CLOSING_HIDDEN) }
        assertFalse(gatePadVisible(settings))
        assertEquals("the switch waits for OK", 0, states.writes)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Sentinel closed") { closed.isNotEmpty() }
        assertEquals(true, prefs.hideAsTasks)
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.stealthState)
    }

    @Test
    fun `with no PIN set turning on asks for a PIN first and changes nothing`() {
        assertFalse(prefs.isPinConfigured())
        val settings = openSettings()
        clickPref(settings, "hideAsTasks")

        val text = dialogText(topAlert())
        assertTrue(text.contains("Set a User PIN first"))
        assertTrue(text.contains("Hide as Tasks needs a User PIN"))
        assertFalse("no countdown confirmation without a PIN", anyDialogContains("Hide Sentinel as Tasks?"))
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntilQuiet()

        assertFalse(anyDialogContains("Hide Sentinel now?"))
        assertFalse(gatePadVisible(settings))
        assertEquals(false, prefs.hideAsTasks)
        assertEquals(0, states.writes)
        assertFalse(checkbox(settings).isChecked)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `with a PIN set the confirmation says the User PIN stays required`() {
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "hideAsTasks")
        assertTrue(dialogText(topAlert()).contains("Your User PIN will still be required"))
    }

    @Test
    fun `the User PIN cannot be removed while Hide as Tasks is on`() {
        storePinInVault()
        prefs.pinEnabled = true
        hideNow()
        val settings = openSettings()
        val pinBox = settingsFragment(settings).findPreference<CheckBoxPreference>("pinEnabled")!!
        pinBox.isChecked = true
        pinBox.performClick()
        idle()

        assertTrue(anyDialogContains("Turn off Hide as Tasks before you remove the User PIN"))
        assertNull(settings.supportFragmentManager.findFragmentByTag(MainSettingsFragment.TAG_PIN_ENTER))
        assertTrue(pinBox.isChecked)
        assertTrue(prefs.isPinConfigured())
        assertEquals(true, prefs.hideAsTasks)
    }

    @Test
    fun `with Hide as Tasks off the User PIN removal pad still opens`() {
        storePinInVault()
        prefs.pinEnabled = true
        val settings = openSettings()
        val pinBox = settingsFragment(settings).findPreference<CheckBoxPreference>("pinEnabled")!!
        pinBox.isChecked = true
        pinBox.performClick()
        idle()
        assertFalse(anyDialogContains("Turn off Hide as Tasks before you remove the User PIN"))
        assertNotNull(settings.supportFragmentManager.findFragmentByTag(MainSettingsFragment.TAG_PIN_ENTER))
    }

    @Test
    fun `turning off uses a short confirm with no countdown and ends pointing at the Sentinel icon`() {
        hideNow()
        val settings = openSettings()
        assertTrue(checkbox(settings).isChecked)
        clickPref(settings, "hideAsTasks")

        val dialog = topAlert()
        assertTrue(dialogText(dialog).contains("Show the Sentinel icon again?"))
        val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        assertTrue("no countdown when turning off", confirm.isEnabled)
        confirm.performClick()
        idle()

        assertTrue(anyDialogContains(CLOSING_SHOWN))
        assertEquals("nothing has changed yet", true, prefs.hideAsTasks)
        val closing = showingDialogs().first { dialogText(it).contains(CLOSING_SHOWN) } as AlertDialog
        closing.onBackPressed()
        idle()
        assertTrue(closing.isShowing)
        closing.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Sentinel closed") { closed.isNotEmpty() }

        assertEquals(false, prefs.hideAsTasks)
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.mainState)
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.stealthState)
        assertFalse(checkbox(settings).isChecked)
    }

    @Test
    fun `turning off asks for the PIN too`() {
        hideNow()
        storePinInVault()
        val settings = openSettings()
        clickPref(settings, "hideAsTasks")
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(gatePadVisible(settings))
        assertEquals(true, prefs.hideAsTasks)

        enterGatePin(settings, RIGHT_PIN)
        waitUntil("closing dialog") { anyDialogContains(CLOSING_SHOWN) }
        assertEquals(true, prefs.hideAsTasks)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil("Sentinel closed") { closed.isNotEmpty() }
        assertEquals(false, prefs.hideAsTasks)
    }

    @Test
    fun `a failed icon switch changes nothing and does not close Sentinel`() {
        storePinInVault()
        states.ignoreWritesTo = stealth
        val settings = openSettings()
        confirmHideThroughDialogs(settings)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntilQuiet()

        assertEquals(false, prefs.hideAsTasks)
        assertFalse(checkbox(settings).isChecked)
        assertEquals(0, cleared)
        assertEquals(COMPONENT_ENABLED_STATE_DEFAULT, states.mainState)
        assertTrue(closed.isEmpty())
        assertFalse(settings.isFinishing)
    }

    // ---- Erase ----

    @Test
    fun `Erase shows no tasks warning when hiding is off and the list is empty`() {
        val settings = openSettings()
        clickPref(settings, "clear")
        val text = eraseSheetText(settings)
        assertTrue(text.contains("All collections will be erased"))
        assertFalse(text.contains("Tasks to-do list"))
    }

    @Test
    fun `Erase appends the tasks warning when the list has items`() {
        addTask()
        val settings = openSettings()
        clickPref(settings, "clear")
        val text = eraseSheetText(settings)
        assertTrue(text.contains("All collections will be erased"))
        assertTrue(text.contains(ERASE_WARNING))
    }

    @Test
    fun `Erase appends the tasks warning when Hide as Tasks is on, even with an empty list`() {
        hideNow()
        val settings = openSettings()
        clickPref(settings, "clear")
        assertTrue(eraseSheetText(settings).contains(ERASE_WARNING))
    }

    @Test
    fun `Erase aborts with the list, setting and wallet data intact when the icon can't be restored`() {
        hideNow()
        addTask()
        prefs.streetMode = true
        states.ignoreWritesTo = main

        val settings = openSettings()
        clickPref(settings, "clear")
        confirmErase(settings)
        idleUntilQuiet()

        assertTrue("list must survive", listFile.exists())
        assertEquals(1, tasks.load().size)
        assertEquals(true, prefs.hideAsTasks)
        assertEquals("nothing may be wiped", true, prefs.streetMode)
        assertFalse(settings.isFinishing)
    }

    @Test
    fun `Erase restores the icon and deletes the list before the wipe`() {
        hideNow()
        addTask()
        prefs.streetMode = true

        val settings = openSettings()
        clickPref(settings, "clear")
        confirmErase(settings)
        waitUntil("erase finishes") { settings.isFinishing }

        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.mainState)
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.stealthState)
        assertFalse(listFile.exists())
        assertEquals(false, prefs.hideAsTasks)
        assertEquals("the wipe ran", false, prefs.streetMode)
    }

    // ---- helpers ----

    private fun hideNow() {
        val coordinator = DisguiseCoordinator(
            DisguiseController(states, main, stealth), prefs, tasks, { cleared++ }, {},
        )
        assertEquals(DisguiseController.Result.SWITCHED, coordinator.setHidden(true))
        cleared = 0
    }

    private fun addTask() {
        tasks.save(listOf(TaskItem(TaskItem.newId(), "Buy milk", false, 1_700_000_000_000L, null, Priority.MEDIUM)))
    }

    private fun storePinInVault() {
        PinVault(prefs).enable(RIGHT_PIN)
        prefs.pinHash = ""
        assertTrue(prefs.isPinConfigured())
        access.updatePin()
    }

    private fun openSettings(realCloser: Boolean = false): SettingsActivity {
        closeActivity()
        val built = Robolectric.buildActivity(SettingsActivity::class.java)
        built.get().setTheme(R.style.AppThemeV3)
        controller = built.setup()
        idle()
        val activity = controller!!.get()
        assertFalse(activity.isFinishing)
        settingsFragment(activity).disguiseCoordinatorProvider = {
            DisguiseCoordinator(
                DisguiseController(states, main, stealth), prefs, tasks, { cleared++ }, {},
            )
        }
        if (!realCloser) settingsFragment(activity).taskCloser = { closed += it }
        return activity
    }

    private fun closeActivity() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        idle()
    }

    private fun settingsFragment(activity: SettingsActivity): MainSettingsFragment =
        activity.supportFragmentManager.fragments.filterIsInstance<MainSettingsFragment>().single()

    private fun checkbox(activity: SettingsActivity): CheckBoxPreference =
        settingsFragment(activity).findPreference("hideAsTasks")!!

    private fun clickPref(activity: SettingsActivity, key: String) {
        val pref = settingsFragment(activity).findPreference<Preference>(key)
        assertNotNull("missing preference $key", pref)
        pref!!.performClick()
        idle()
    }

    /** Hide as Tasks confirmation, wait out the countdown, Continue, then the final confirm. */
    /**
     * Hide as Tasks confirmation, wait out the countdown, Continue, the
     * final confirm, then (with [enterPin]) the right PIN on the gate pad.
     * A User PIN must be set: hiding is refused without one.
     */
    private fun confirmHideThroughDialogs(settings: SettingsActivity, enterPin: Boolean = true) {
        clickPref(settings, "hideAsTasks")
        assertTrue(dialogText(topAlert()).contains("Your User PIN will still be required"))
        advance(5_500)
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(anyDialogContains("Hide Sentinel now?"))
        topAlert().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        if (enterPin) {
            assertTrue("the unlock pad must appear", gatePadVisible(settings))
            enterGatePin(settings, RIGHT_PIN)
            waitUntil("closing dialog") { anyDialogContains(CLOSING_HIDDEN) }
        }
    }

    private fun confirmErase(settings: SettingsActivity) {
        val sheet = settings.supportFragmentManager.fragments.filterIsInstance<ConfirmBottomSheet>().last()
        sheet.requireView().findViewById<MaterialButton>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        idle()
    }

    private fun eraseSheetText(settings: SettingsActivity): String {
        val sheet = settings.supportFragmentManager.fragments.filterIsInstance<ConfirmBottomSheet>().last()
        return dialogText(sheet.requireView())
    }

    private fun gatePadVisible(activity: SettingsActivity): Boolean {
        val pad = activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_GATE) as? LockScreenDialog
        return pad != null && pad.isAdded && pad.view != null
    }

    private fun gatePadText(activity: SettingsActivity): String? {
        val pad = activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_GATE) as? LockScreenDialog
        return pad?.view?.findViewById<TextView>(R.id.lockScreenText)?.text?.toString()
    }

    private fun enterGatePin(activity: SettingsActivity, pin: String) {
        val pad = activity.supportFragmentManager
            .findFragmentByTag(MainSettingsFragment.TAG_PIN_GATE) as? LockScreenDialog
        assertNotNull("the gate pad must be on screen", pad)
        assertEquals(LockScreenDialog.PURPOSE_GATE, pad!!.purpose)
        PinHandoff.clear()
        confirmPinOnPad(pad, pin)
        idle()
        val left = PinHandoff.take()
        assertEquals("the gate must not leave a PIN in the unlock handoff", 0, left.size)
    }

    private fun showingDialogs(): List<Dialog> = ShadowDialog.getShownDialogs().filter { it.isShowing }

    private fun topAlert(): AlertDialog =
        showingDialogs().filterIsInstance<AlertDialog>().last()

    private fun anyDialogContains(needle: String): Boolean =
        showingDialogs().any { dialogText(it).contains(needle) }

    private fun dialogText(root: Any): String {
        val view: View = when (root) {
            is Dialog -> root.window?.decorView
            is View -> root
            else -> null
        } ?: return ""
        val parts = ArrayList<String>()
        val pending = ArrayDeque<View>()
        pending.add(view)
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (next is TextView) {
                val t = next.text?.toString().orEmpty()
                if (t.isNotEmpty()) parts.add(t)
            }
            if (next is ViewGroup) for (i in 0 until next.childCount) pending.add(next.getChildAt(i))
        }
        return parts.joinToString("\n")
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        idle()
    }

    private fun waitUntil(desc: String, timeoutMs: Long = 20_000, pred: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!pred()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $desc" }
            idle()
            Thread.sleep(20)
        }
        idle()
    }

    /** Lets background work started by a click finish when there is nothing to wait for. */
    private fun idleUntilQuiet() {
        repeat(25) {
            idle()
            Thread.sleep(20)
        }
    }

    private fun idle() {
        controller?.get()?.supportFragmentManager?.executePendingTransactions()
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
    }

    companion object {
        // Obviously fake test values, not a real user PIN.
        private const val RIGHT_PIN = "24680"
        private const val WRONG_PIN = "13579"
        private const val CLOSING_HIDDEN =
            "Sentinel will close now. To open it again, tap the new icon, then tap the title five times."
        private const val CLOSING_SHOWN =
            "Sentinel will close now. To open it again, tap the Sentinel icon."
        private const val ERASE_WARNING =
            "This also deletes your Tasks to-do list. It isn't included in Export Sentinel Backup and can't be restored afterward. To keep a copy, export it from Tasks first."
    }
}
