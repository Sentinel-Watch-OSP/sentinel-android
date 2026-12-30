package com.samourai.sentinel.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #648 wiring guards. The behavior is covered where it lives; these pin
 * the call sites the issue is about, so a later edit cannot quietly put a
 * probe back on the cached snapshot.
 */
class TorLivenessWiringTest {

    private fun source(path: String): String {
        val file = listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }
        return file.readText()
    }

    private val pkg = "java/com/samourai/sentinel"

    @Test
    fun `the Dojo probe on the Network screen is gated on isTorLive`() {
        val activity = source("$pkg/ui/settings/NetworkActivity.kt")
        val probe = activity.substringAfter("private fun maybeProbeDojo(")
            .substringBefore("private fun setNetworkStatus")
        assertTrue(probe.contains("SentinelTorManager.isTorLive()"))
        assertTrue(probe.contains("DojoStatusRow.shouldProbe("))
        assertFalse(probe.contains("newIdentity"))
        assertTrue(activity.contains("getLivenessPhaseLiveData"))
    }

    @Test
    fun `Renew is untouched on the Tor row retry and still calls newIdentity from the button`() {
        val activity = source("$pkg/ui/settings/NetworkActivity.kt")
        val torTap = activity.substringAfter("fun onTorRowTapped()")
            .substringBefore("fun torBootstrapStage")
        assertFalse("#707: Tap to retry never rotates the identity", torTap.contains("newIdentity"))
        assertEquals(1, Regex("SentinelTorManager\\.newIdentity\\(\\)").findAll(activity).count())
    }

    @Test
    fun `Home sync entry points wait for verified liveness, not the cached snapshot`() {
        val vm = source("$pkg/ui/home/HomeViewModel.kt")
        assertFalse(vm.contains("SentinelTorManager.awaitTorReady("))
        assertEquals(3, Regex("SentinelTorManager\\.awaitTorLive\\(").findAll(vm).count())
        val quiet = vm.substringAfter("private fun maybeQuietResync()")
            .substringBefore("private fun load()")
        assertTrue(quiet.contains("isTorLive()"))
        assertFalse(quiet.contains("isTorReady()"))
    }

    @Test
    fun `the explorer request carries liveness from the manager`() {
        val activity = source("$pkg/ui/settings/NetworkActivity.kt")
        val request = activity.substringAfter("private fun currentExplorerRequest()")
            .substringBefore("private fun onExplorerRowTapped")
        assertTrue(request.contains("torLive ="))
        assertTrue(request.contains("livenessEpoch ="))
    }

    @Test
    fun `one app level foreground observer is registered, not one per Activity`() {
        val app = source("$pkg/SentinelApplication.kt")
        assertEquals(1, Regex("ProcessLifecycleOwner\\.get\\(\\)").findAll(app).count())
        assertTrue(app.contains("TorForegroundObserver"))
        val ui = File("src/main/$pkg/ui").takeIf { it.isDirectory } ?: File("app/src/main/$pkg/ui")
        val offenders = ui.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("onAppForegrounded") }
            .map { it.name }.toList()
        assertTrue("no Activity repeats the hook: $offenders", offenders.isEmpty())
    }

    @Test
    fun `buildClient still fails closed and never attaches a null proxy`() {
        val api = source("$pkg/api/ApiService.kt")
        val build = api.substringAfter("fun buildClient(\n            excludeApiKey: Boolean = false, url: String?,")
            .substringBefore("return builder.build()")
        assertEquals(1, Regex("SentinelTorManager\\.getTorState\\(\\)").findAll(build).count())
        assertEquals(1, Regex("SentinelTorManager\\.getProxy\\(\\)").findAll(build).count())
        assertFalse(build.contains("SentinelTorManager.isTorReady()"))
        assertTrue(build.contains("endpointNeedsTor && !torReady"))
        assertTrue(build.contains("throw ApiNotConfigured()"))
        assertTrue(build.contains("torProxy ?: throw ApiNotConfigured()"))
        assertFalse(Regex("^\\s*builder\\.proxy\\(null\\)", RegexOption.MULTILINE).containsMatchIn(api))
        assertFalse(Regex("^\\s*proxy = null", RegexOption.MULTILINE).containsMatchIn(api))
    }

    @Test
    fun `WebSocketHandler connect gate snapshots Tor state once`() {
        val ws = source("$pkg/service/WebSocketHandler.kt")
        val connect = ws.substringAfter("fun connect(reason: String = \"external\"): Job?")
            .substringBefore("synchronized(socketMutex)")
        assertEquals(1, Regex("SentinelTorManager\\.getTorState\\(\\)").findAll(connect).count())
        assertEquals(1, Regex("SentinelTorManager\\.getProxy\\(\\)").findAll(connect).count())
        assertFalse(connect.contains("SentinelTorManager.isTorReady()"))
        assertTrue(connect.contains("torGateRequired && !torReady"))
    }

    @Test
    fun `dormancy stays the background policy and the wipe watchdog is not extended to ON`() {
        val manager = source("$pkg/tor/SentinelTorManager.kt")
        assertTrue(manager.contains("TorOption.DormantClientTimeout.configure(10, IntervalUnit.MINUTES)"))
        assertFalse(manager.contains("startForeground"))
        val watchdog = manager.substringAfter("private fun armWatchdog()")
            .substringBefore("private fun cheapRestart()")
        assertTrue(
            "the watchdog still exits for an ON daemon",
            watchdog.contains("if (st.state == EnumTorState.ON || st.state == EnumTorState.OFF) return@launch"),
        )
    }

    @Test
    fun `the new code carries no onion host logging and no em dash`() {
        val files = listOf(
            "$pkg/tor/TorLiveness.kt",
            "$pkg/tor/TorForegroundObserver.kt",
        )
        for (f in files) {
            val text = source(f)
            assertFalse("$f has an em dash", text.contains('\u2014'))
            assertFalse(text.contains(".onion"))
        }
        val manager = source("$pkg/tor/SentinelTorManager.kt")
        val debug = manager.substringAfter("private fun debugLiveness(")
            .substringBefore("}")
        assertTrue(debug.contains("BuildConfig.DEBUG"))
    }
}
