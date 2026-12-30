package com.samourai.sentinel.disguise

import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import com.samourai.sentinel.disguise.DisguiseController.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Launcher switch rules: enable first, read back before disabling,
 * write only on a difference, and never leave both entries disabled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisguiseControllerTest {

    private val main = ComponentName("com.samourai.sentinel", DisguiseController.MAIN_ENTRY)
    private val stealth = ComponentName("com.samourai.sentinel", DisguiseController.STEALTH_ENTRY)

    /** In-memory package manager. Checks after every write that one entry is still enabled. */
    private inner class FakeStates(
        var mainState: Int = COMPONENT_ENABLED_STATE_DEFAULT,
        var stealthState: Int = COMPONENT_ENABLED_STATE_DEFAULT,
    ) : DisguiseController.ComponentStates {
        val writes = mutableListOf<Pair<String, Int>>()
        var ignoreWritesTo: ComponentName? = null
        var throwOn: ComponentName? = null

        override fun get(component: ComponentName): Int =
            if (component == main) mainState else stealthState

        override fun set(component: ComponentName, newState: Int) {
            if (component == throwOn) throw SecurityException("denied")
            writes += (if (component == main) "main" else "stealth") to newState
            if (component != ignoreWritesTo) {
                if (component == main) mainState = newState else stealthState = newState
            }
            assertTrue("both launcher entries disabled", mainEnabled() || stealthEnabled())
        }

        fun mainEnabled() = mainState != COMPONENT_ENABLED_STATE_DISABLED
        fun stealthEnabled() = stealthState == COMPONENT_ENABLED_STATE_ENABLED
    }

    private fun controller(states: FakeStates) = DisguiseController(states, main, stealth)

    @Test
    fun `a fresh install that never hides writes nothing`() {
        val states = FakeStates()
        val c = controller(states)
        assertEquals(Result.UNCHANGED, c.repair(storedHidden = false))
        assertEquals(Result.UNCHANGED, c.setHidden(false))
        assertTrue(states.writes.isEmpty())
        assertTrue(c.isMainEnabled())
        assertFalse(c.isStealthEnabled())
        assertFalse(c.isHidden())
    }

    @Test
    fun `an upgrade with the main entry left at its default writes nothing`() {
        // An upgraded install that never hid reports DEFAULT for both,
        // and an older explicit ENABLED on the main entry is also fine.
        for (mainState in listOf(COMPONENT_ENABLED_STATE_DEFAULT, COMPONENT_ENABLED_STATE_ENABLED)) {
            val states = FakeStates(mainState = mainState)
            assertEquals(Result.UNCHANGED, controller(states).repair(storedHidden = false))
            assertTrue(states.writes.isEmpty())
        }
    }

    @Test
    fun `hiding enables the stealth entry before disabling the main one`() {
        val states = FakeStates()
        val c = controller(states)
        assertEquals(Result.SWITCHED, c.setHidden(true))
        assertEquals(
            listOf("stealth" to COMPONENT_ENABLED_STATE_ENABLED, "main" to COMPONENT_ENABLED_STATE_DISABLED),
            states.writes,
        )
        assertTrue(c.isHidden())
    }

    @Test
    fun `showing again enables the main entry before disabling the stealth one`() {
        val states = FakeStates(
            mainState = COMPONENT_ENABLED_STATE_DISABLED,
            stealthState = COMPONENT_ENABLED_STATE_ENABLED,
        )
        val c = controller(states)
        assertEquals(Result.SWITCHED, c.setHidden(false))
        assertEquals(
            listOf("main" to COMPONENT_ENABLED_STATE_ENABLED, "stealth" to COMPONENT_ENABLED_STATE_DISABLED),
            states.writes,
        )
        assertFalse(c.isHidden())
        assertTrue(c.isMainEnabled())
    }

    @Test
    fun `a failed read-back stops without disabling anything`() {
        val states = FakeStates().apply { ignoreWritesTo = stealth }
        assertEquals(Result.FAILED, controller(states).setHidden(true))
        assertEquals(listOf("stealth" to COMPONENT_ENABLED_STATE_ENABLED), states.writes)
        assertTrue(states.mainEnabled())
    }

    @Test
    fun `a package manager error stops without disabling anything`() {
        val states = FakeStates().apply { throwOn = stealth }
        assertEquals(Result.FAILED, controller(states).setHidden(true))
        assertTrue(states.writes.isEmpty())
        assertTrue(states.mainEnabled())
    }

    @Test
    fun `an error on the disable step rolls the destination back`() {
        val states = FakeStates().apply { throwOn = main }
        assertEquals(Result.FAILED, controller(states).setHidden(true))
        assertTrue(states.mainEnabled())
        assertFalse(states.stealthEnabled())
        assertEquals(
            listOf(
                "stealth" to COMPONENT_ENABLED_STATE_ENABLED,
                "stealth" to COMPONENT_ENABLED_STATE_DEFAULT,
            ),
            states.writes,
        )
    }

    @Test
    fun `a disable that does not take rolls the destination back`() {
        val states = FakeStates().apply { ignoreWritesTo = main }
        assertEquals(Result.FAILED, controller(states).setHidden(true))
        assertTrue(states.mainEnabled())
        assertFalse(states.stealthEnabled())
    }

    @Test
    fun `showing again rolls the main entry back when the Tasks entry cannot be disabled`() {
        val states = FakeStates(
            mainState = COMPONENT_ENABLED_STATE_DISABLED,
            stealthState = COMPONENT_ENABLED_STATE_ENABLED,
        ).apply { throwOn = stealth }
        val c = controller(states)
        assertEquals(Result.FAILED, c.setHidden(false))
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.mainState)
        assertTrue(states.stealthEnabled())
        assertTrue(c.isHidden())
    }

    @Test
    fun `a failing rollback still reports FAILED`() {
        val states = object : DisguiseController.ComponentStates {
            var stealthState = COMPONENT_ENABLED_STATE_DEFAULT
            var stealthWrites = 0
            override fun get(component: ComponentName): Int =
                if (component == main) COMPONENT_ENABLED_STATE_DEFAULT else stealthState
            override fun set(component: ComponentName, newState: Int) {
                if (component == main) throw SecurityException("denied")
                stealthWrites++
                if (stealthWrites > 1) throw IllegalStateException("rollback denied")
                stealthState = newState
            }
        }
        assertEquals(Result.FAILED, DisguiseController(states, main, stealth).setHidden(true))
        assertEquals(2, states.stealthWrites)
    }

    @Test
    fun `writes only what differs`() {
        val hidden = FakeStates(
            mainState = COMPONENT_ENABLED_STATE_DISABLED,
            stealthState = COMPONENT_ENABLED_STATE_ENABLED,
        )
        assertEquals(Result.UNCHANGED, controller(hidden).setHidden(true))
        assertTrue(hidden.writes.isEmpty())

        // Stealth already on (crash after the enable step): only the disable is written.
        val half = FakeStates(stealthState = COMPONENT_ENABLED_STATE_ENABLED)
        assertEquals(Result.SWITCHED, controller(half).setHidden(true))
        assertEquals(listOf("main" to COMPONENT_ENABLED_STATE_DISABLED), half.writes)
    }

    @Test
    fun `repair after a mid-switch failure follows the stored setting`() {
        // A crash between the two writes leaves both entries enabled.
        val stillHiding = FakeStates(stealthState = COMPONENT_ENABLED_STATE_ENABLED)
        assertEquals(Result.SWITCHED, controller(stillHiding).repair(storedHidden = true))
        assertEquals(listOf("main" to COMPONENT_ENABLED_STATE_DISABLED), stillHiding.writes)
        assertTrue(controller(stillHiding).isHidden())

        val notHiding = FakeStates(stealthState = COMPONENT_ENABLED_STATE_ENABLED)
        assertEquals(Result.SWITCHED, controller(notHiding).repair(storedHidden = false))
        assertEquals(listOf("stealth" to COMPONENT_ENABLED_STATE_DISABLED), notHiding.writes)
        assertFalse(controller(notHiding).isHidden())
    }

    @Test
    fun `repair after cleared app data brings the Sentinel icon back`() {
        // Clearing data wipes the pref but not the component state.
        val states = FakeStates(
            mainState = COMPONENT_ENABLED_STATE_DISABLED,
            stealthState = COMPONENT_ENABLED_STATE_ENABLED,
        )
        assertEquals(Result.SWITCHED, controller(states).repair(storedHidden = false))
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, states.mainState)
        assertEquals(COMPONENT_ENABLED_STATE_DISABLED, states.stealthState)
    }

    @Test
    fun `repair recovers when both entries were found disabled`() {
        val states = FakeStates(mainState = COMPONENT_ENABLED_STATE_DISABLED)
        // FakeStates asserts after each write; the first write already enables one.
        assertEquals(Result.SWITCHED, controller(states).repair(storedHidden = false))
        assertTrue(states.mainEnabled())
    }

    @Test
    fun `a user-disabled state counts as disabled`() {
        val states = FakeStates(mainState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER)
        assertFalse(controller(states).isMainEnabled())
    }

    @Test
    fun `writes keep the app alive and are synchronous from API 30`() {
        assertEquals(PackageManager.DONT_KILL_APP, DisguiseController.writeFlags(24))
        assertEquals(PackageManager.DONT_KILL_APP, DisguiseController.writeFlags(29))
        assertEquals(
            PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS,
            DisguiseController.writeFlags(30),
        )
        assertEquals(
            PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS,
            DisguiseController.writeFlags(33),
        )
    }
}
