package com.samourai.sentinel.ui

import android.content.Intent
import com.samourai.sentinel.core.access.AccessFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * #290. The PIN window counts from the last real interaction, an
 * expired window is never revived by a touch, and an expiry locks in
 * place instead of clearing the task.
 */
class PinInactivityTimeoutTest {

    private var now = 1_000L
    private val access = AccessFactory.getInstance(null)
    private val window = AccessFactory.TIMEOUT_DELAY

    @Before
    fun setUp() {
        now = 1_000L
        AccessFactory.setClockForTest { now }
        access.reset()
    }

    @After
    fun tearDown() {
        access.reset()
        AccessFactory.setClockForTest(null)
    }

    @Test
    fun `a process that never unlocked is timed out`() {
        assertTrue(access.isTimedOut)
        assertFalse(access.refreshIfActive())
        assertTrue(access.isTimedOut)
    }

    @Test
    fun `interaction inside the window extends it past fifteen minutes from unlock`() {
        access.updatePin()
        now += window - 1
        assertFalse(access.isTimedOut)
        assertTrue(access.refreshIfActive())
        now += window - 1
        assertFalse(access.isTimedOut)
        assertTrue(access.refreshIfActive())
        now += window - 1
        assertFalse(access.isTimedOut)
    }

    @Test
    fun `fifteen minutes of inactivity locks`() {
        access.updatePin()
        now += window
        assertFalse(access.isTimedOut)
        now += 1
        assertTrue(access.isTimedOut)
    }

    @Test
    fun `interaction after expiry does not extend or unlock`() {
        access.updatePin()
        now += window + 1
        assertTrue(access.isTimedOut)
        assertFalse(access.refreshIfActive())
        assertTrue(access.isTimedOut)
        now += 1
        assertFalse(access.refreshIfActive())
        assertTrue(access.isTimedOut)
    }

    @Test
    fun `only a fresh unlock restarts an expired window`() {
        access.updatePin()
        now += window + 1
        assertTrue(access.isTimedOut)
        access.updatePin()
        assertFalse(access.isTimedOut)
    }

    @Test
    fun `reset forgets the unlock`() {
        access.updatePin()
        access.reset()
        assertTrue(access.isTimedOut)
    }

    @Test
    fun `interaction after expiry relocks and interaction inside the window does not`() {
        access.updatePin()
        now += window + 1
        assertTrue(shouldRelockOnInteraction(access.refreshIfActive()))
        now = 1_000L
        access.updatePin()
        now += window - 1
        assertFalse(shouldRelockOnInteraction(access.refreshIfActive()))
    }

    @Test
    fun `a foreground touch on an expired session launches the relock`() {
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/SentinelActivity.kt")
        val start = activity.indexOf("override fun onUserInteraction()")
        val body = activity.substring(start, activity.indexOf("override fun onOptionsItemSelected"))
        assertTrue(body.contains("accessFactory.refreshIfActive()"))
        assertTrue(body.contains("shouldRelockOnInteraction(refreshed)"))
        assertTrue(body.contains("lockInPlace()"))
        assertFalse(body.contains("updatePin()"))
        val lock = activity.substring(activity.indexOf("private fun lockInPlace()"), activity.indexOf("override fun onUserInteraction()"))
        assertTrue(lock.contains("if (relocking) return"))
        assertTrue(lock.indexOf("relocking = true") < lock.indexOf("startActivity("))
    }

    @Test
    fun `expiry locks in place instead of clearing the task`() {
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/SentinelActivity.kt")
        val start = activity.indexOf("final override fun onResume()")
        val body = activity.substring(start, activity.indexOf("protected open fun onAdmittedResume()", start))
        assertTrue(body.contains("accessFactory.isTimedOut"))
        assertTrue(body.contains("lockInPlace()"))
        assertFalse(body.contains("CLEAR_TASK"))
        assertFalse(body.contains("finish()"))
        val lock = activity.substring(activity.indexOf("private fun lockInPlace()"), activity.indexOf("override fun onUserInteraction()"))
        assertTrue(lock.contains("EntryActivity.relockIntent(this)"))
        assertFalse(lock.contains("CLEAR_TASK"))
        // Locked: bail out before the admitted hook. Admitted: the hook runs last.
        val bail = body.indexOf("return", body.indexOf("lockInPlace()"))
        assertTrue(bail > 0)
        assertTrue(bail < body.indexOf("onAdmittedResume()"))
        assertTrue(activity.contains("accessFactory.refreshIfActive()"))
        assertFalse(activity.contains("accessFactory.updatePin()"))
    }

    @Test
    fun `subclass resume work cannot run on a locked session`() {
        val activity = source("app/src/main/java/com/samourai/sentinel/ui/SentinelActivity.kt")
        assertTrue(activity.contains("final override fun onResume()"))
        val root = sequenceOf(File("app/src/main/java"), File("src/main/java")).first { it.isDirectory }
        val offenders = root.walkTopDown().filter { it.extension == "kt" }.filter { file ->
            val text = file.readText()
            // BroadcastTx.kt only overrides onResume in its ScanTxFragment.
            file.name != "SentinelActivity.kt" && file.name != "BroadcastTx.kt" && text.contains(": SentinelActivity") &&
                text.contains("override fun onResume()")
        }.map { it.name }.toList()
        assertTrue(offenders.toString(), offenders.isEmpty())
        listOf("home/HomeActivity.kt", "settings/NetworkActivity.kt").forEach {
            val text = source("app/src/main/java/com/samourai/sentinel/ui/$it")
            assertTrue(it, text.contains("override fun onAdmittedResume()"))
        }
    }

    @Test
    fun `camera scanner fragments do not start while the host is locked`() {
        listOf(
            "broadcast/BroadcastTx.kt",
            "dojo/DojoConfigureBottomSheet.kt",
            "tools/sweep/SweepPrivKeyFragment.kt",
            "fragments/AddNewPubKeyBottomSheet.kt",
        ).forEach {
            val text = source("app/src/main/java/com/samourai/sentinel/ui/$it")
            assertTrue(it, text.contains("if (isHostSessionLocked()) return"))
        }
    }

    @Test
    fun `relock intent does not clear the task and a correct pin only closes it`() {
        val flags = Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK
        assertTrue(flags != 0)
        val main = source("app/src/main/java/com/samourai/sentinel/ui/EntryActivity.kt")
        val factory = main.substring(main.indexOf("internal fun relockIntent"), main.indexOf("const val TAG_UNLOCK_PIN"))
        assertTrue(factory.contains("EXTRA_RELOCK, true"))
        assertFalse(factory.contains("addFlags"))
        val relock = main.substring(main.indexOf("private fun finishRelock()"), main.indexOf("private fun checkMigration()"))
        assertTrue(relock.contains("accessFactory.updatePin()"))
        assertTrue(relock.contains("finish()"))
        assertFalse(relock.contains("HomeActivity"))
        // Only the PIN success path reaches it, via navigate().
        val navigate = main.substring(main.indexOf("private fun navigate()"), main.indexOf("private fun finishRelock()"))
        assertTrue(navigate.contains("isRelock && prefsUtil.isPinConfigured()"))
    }

    @Test
    fun `backing out of the relock pad still removes the task`() {
        val main = source("app/src/main/java/com/samourai/sentinel/ui/EntryActivity.kt")
        val back = main.substring(main.indexOf("override fun onBackPressed()"), main.indexOf("companion object"))
        assertTrue(back.contains("finishAndRemoveTask()"))
        assertEquals(1, Regex("finishAndRemoveTask\\(\\)").findAll(back).count())
    }

    private fun source(path: String): String =
        sequenceOf(File(path), File(path.removePrefix("app/")))
            .firstOrNull { it.isFile }?.readText() ?: error("missing $path")
}
