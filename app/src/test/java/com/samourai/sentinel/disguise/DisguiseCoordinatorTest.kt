package com.samourai.sentinel.disguise

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.disguise.DisguiseController.Result
import com.samourai.sentinel.ui.tasks.Priority
import com.samourai.sentinel.ui.tasks.TaskItem
import com.samourai.sentinel.ui.tasks.TaskStore
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * What Settings and Erase do around the launcher switch: setting, to-do
 * list and payment notifications, in the right order.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DisguiseCoordinatorTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val main = ComponentName("com.samourai.sentinel", DisguiseController.MAIN_ENTRY)
    private val stealth = ComponentName("com.samourai.sentinel", DisguiseController.STEALTH_ENTRY)

    private lateinit var prefs: PrefsUtil
    private lateinit var listFile: File
    private lateinit var tasks: TaskStore
    private lateinit var states: FakeStates
    private var cleared = 0
    private var drained = 0
    private val events = mutableListOf<String>()

    private inner class FakeStates : DisguiseController.ComponentStates {
        var mainState = COMPONENT_ENABLED_STATE_DEFAULT
        var stealthState = COMPONENT_ENABLED_STATE_DEFAULT
        var ignoreWritesTo: ComponentName? = null

        override fun get(component: ComponentName) = if (component == main) mainState else stealthState

        override fun set(component: ComponentName, newState: Int) {
            events += "switch:" + (if (component == main) "main" else "stealth") +
                ":listExists=" + listFile.exists()
            if (component == ignoreWritesTo) return
            if (component == main) mainState = newState else stealthState = newState
        }
    }

    @Before
    fun setUp() {
        prefs = PrefsUtil(ApplicationProvider.getApplicationContext<Application>())
        prefs.clearAll()
        listFile = File(folder.root, "tasks.json")
        tasks = TaskStore(listFile)
        states = FakeStates()
        cleared = 0
        drained = 0
        events.clear()
    }

    private fun coordinator() = DisguiseCoordinator(
        DisguiseController(states, main, stealth),
        prefs,
        tasks,
        clearPaymentNotifications = { cleared++; events += "clear" },
        drainTaskWrites = { drained++; events += "drain" },
    )

    private fun addItem() {
        tasks.save(listOf(TaskItem(TaskItem.newId(), "Buy milk", false, 1_700_000_000_000L, null, Priority.MEDIUM)))
        assertTrue(listFile.exists())
    }

    private fun hiddenLauncher() = states.stealthState == COMPONENT_ENABLED_STATE_ENABLED &&
        states.mainState == COMPONENT_ENABLED_STATE_DISABLED

    @Test
    fun `hiding stores the setting, switches the icon and clears payment notifications`() {
        assertEquals(Result.SWITCHED, coordinator().setHidden(true))
        assertEquals(true, prefs.hideAsTasks)
        assertTrue(hiddenLauncher())
        assertEquals(1, cleared)
    }

    @Test
    fun `showing stores the setting, restores the icon and clears nothing`() {
        coordinator().setHidden(true)
        cleared = 0
        assertEquals(Result.SWITCHED, coordinator().setHidden(false))
        assertEquals(false, prefs.hideAsTasks)
        assertFalse(hiddenLauncher())
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.mainState)
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.stealthState)
        assertEquals(0, cleared)
    }

    @Test
    fun `a failed switch puts the setting back and clears nothing`() {
        states.ignoreWritesTo = stealth
        assertEquals(Result.FAILED, coordinator().setHidden(true))
        assertEquals(false, prefs.hideAsTasks)
        assertEquals(COMPONENT_ENABLED_STATE_DEFAULT, states.mainState)
        assertEquals(0, cleared)
    }

    @Test
    fun `a failed switch back keeps the setting on`() {
        coordinator().setHidden(true)
        states.ignoreWritesTo = main
        assertEquals(Result.FAILED, coordinator().setHidden(false))
        assertEquals(true, prefs.hideAsTasks)
        assertTrue(hiddenLauncher())
    }

    @Test
    fun `the Erase warning is needed when Hide as Tasks is on or the list has items`() {
        assertFalse(coordinator().eraseWarningNeeded())
        addItem()
        assertTrue(coordinator().eraseWarningNeeded())
        tasks.delete()
        assertFalse(coordinator().eraseWarningNeeded())
        prefs.hideAsTasks = true
        assertTrue(coordinator().eraseWarningNeeded())
    }

    @Test
    fun `Erase restores the icon first and deletes the list after`() {
        coordinator().setHidden(true)
        events.clear()
        cleared = 0
        addItem()

        assertTrue(coordinator().restoreForErase())

        assertEquals(false, prefs.hideAsTasks)
        assertFalse(hiddenLauncher())
        assertFalse(listFile.exists())
        // The icon was switched while the list still existed; the list went after.
        val firstSwitch = events.indexOfFirst { it.startsWith("switch:") }
        assertTrue(events[firstSwitch].endsWith("listExists=true"))
        assertTrue(events.indexOf("drain") > events.indexOfLast { it.startsWith("switch:") })
        assertEquals(1, drained)
        // Payment notifications and their recorded ids go after the switch.
        assertEquals(1, cleared)
        assertTrue(events.indexOf("clear") > events.indexOfLast { it.startsWith("switch:") })
    }

    @Test
    fun `Erase aborts with the list and setting intact when the icon cannot be restored`() {
        coordinator().setHidden(true)
        addItem()
        states.ignoreWritesTo = main
        cleared = 0

        assertFalse(coordinator().restoreForErase())

        assertEquals(true, prefs.hideAsTasks)
        assertTrue(listFile.exists())
        assertEquals(1, tasks.load().size)
        assertEquals(0, drained)
        assertEquals(0, cleared)
    }

    @Test
    fun `Erase with the app never hidden still deletes the list and writes nothing`() {
        addItem()
        assertTrue(coordinator().restoreForErase())
        assertFalse(listFile.exists())
        assertTrue(events.none { it.startsWith("switch:") })
    }

    @Test
    fun `the setting is left out of a backup and a restore cannot turn it on`() {
        prefs.hideAsTasks = true
        prefs.streetMode = true
        assertFalse(prefs.export().has("hideAsTasks"))
        assertTrue(prefs.export().has("streetMode"))

        prefs.hideAsTasks = false
        prefs.import(JSONObject().put("hideAsTasks", true).put("streetMode", false))
        assertEquals(false, prefs.hideAsTasks)
        assertEquals(false, prefs.streetMode)
    }
}
