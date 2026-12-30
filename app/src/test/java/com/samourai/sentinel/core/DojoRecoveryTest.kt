package com.samourai.sentinel.core

import com.samourai.sentinel.ui.settings.NetworkRowLiveliness
import com.samourai.sentinel.ui.webview.ExplorerProbeCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #819: after Tor drops out and comes back, a hard Dojo failure is not
 * the last word. The row re-checks on its own, twice, then stops.
 */
class DojoRecoveryTest {

    private val error = DojoContact.DojoError(1L, 500, "http")

    @Test
    fun aHardFailureAfterTorDropsIsRecheckedUntilItConnectsOrTheBudgetEnds() {
        val recovery = DojoRecovery()
        assertFalse(recovery.allowsProbe())
        assertNull(recovery.onAttemptFinished(error))

        recovery.onTorInterrupted()
        assertTrue(recovery.allowsProbe())
        assertEquals(DojoRecovery.DEFAULT_DELAYS_MS[0], recovery.onAttemptFinished(error))
        assertEquals(
            DojoRecovery.DEFAULT_DELAYS_MS[1],
            recovery.onAttemptFinished(DojoContact.Unreachable(2L, "socks")),
        )
        assertNull(recovery.onAttemptFinished(DojoContact.Unreachable(3L, "timeout")))
        assertFalse(recovery.allowsProbe())

        // A later interrupt starts a fresh budget. A reachable answer ends it.
        recovery.onTorInterrupted()
        assertTrue(recovery.allowsProbe())
        assertEquals(DojoRecovery.DEFAULT_DELAYS_MS[0], recovery.onAttemptFinished(error))
        assertNull(recovery.onAttemptFinished(DojoContact.Reachable(4L)))
        assertFalse(recovery.allowsProbe())
        assertNull(recovery.onAttemptFinished(error))
    }

    @Test
    fun theWaitsMatchTheExplorerRowAndOneAttemptFitsInTheGraceWindow() {
        assertEquals(2, DojoRecovery.DEFAULT_DELAYS_MS.size)
        assertEquals(ExplorerProbeCoordinator.AUTO_RETRY_DELAYS_MS[0], DojoRecovery.DEFAULT_DELAYS_MS[0])
        assertEquals(ExplorerProbeCoordinator.AUTO_RETRY_DELAYS_MS[1], DojoRecovery.DEFAULT_DELAYS_MS[1])
        assertTrue(DojoRecovery.PROBE_TIMEOUT_MS < NetworkRowLiveliness.GRACE_MS)
        assertTrue(DojoRecovery.PROBE_TIMEOUT_MS > 0L)
    }

    @Test
    fun theGateFollowsTheSameBudgetAndCanBeCleared() {
        try {
            DojoRecoveryGate.clear()
            assertFalse(DojoRecoveryGate.allowsProbe())
            DojoRecoveryGate.onTorInterrupted()
            assertTrue(DojoRecoveryGate.allowsProbe())
            assertNull(DojoRecoveryGate.onAttemptFinished(DojoContact.Reachable(1L)))
            assertFalse(DojoRecoveryGate.allowsProbe())
        } finally {
            DojoRecoveryGate.clear()
        }
    }

    @Test
    fun torComingBackRechecksDojoEvenAfterAHardFailure() {
        val activity = source("java/com/samourai/sentinel/ui/settings/NetworkActivity.kt")
        val socks = activity.substringAfter("getSocksEpochLiveData()")
            .substringBefore("getNewNymNoticeLiveData")
        assertTrue(socks.contains("maybeProbeDojo()"))
        assertTrue(socks.contains("cancelDojoProbe()"))

        val tap = activity.substringAfter("fun onDojoRowTapped()")
            .substringBefore("One fees read while this screen is open")
        val cancelAt = tap.indexOf("cancelDojoProbe()")
        val probeAt = tap.indexOf("maybeProbeDojo(force = true)")
        assertTrue(cancelAt >= 0 && probeAt > cancelAt)

        val probe = activity.substringAfter("private fun maybeProbeDojo(")
            .substringBefore("private fun setNetworkStatus")
        assertTrue(probe.contains("DojoRecoveryGate.allowsProbe()"))
        assertTrue(probe.contains("withTimeoutOrNull(DojoRecovery.PROBE_TIMEOUT_MS)"))
        assertTrue(probe.contains("recordAppTimeoutIfUnconfirmed"))
        assertTrue(probe.contains("feeRepository.getDynamicFees()"))

        val manager = source("java/com/samourai/sentinel/tor/SentinelTorManager.kt")
        assertEquals(3, Regex("DojoRecoveryGate\\.onTorInterrupted\\(\\)").findAll(manager).count())
    }

    private fun source(path: String): String {
        val file = listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }
        return file.readText()
    }
}
