package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.TorLivenessPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorStatusRowTest {

    private val now = 5_000_000L
    private val grace = NetworkRowLiveliness.GRACE_MS

    @Test
    fun offAndStoppingAreImmediateRedAndClearTheCache() {
        val off = TorStatusRow.present(
            EnumTorState.OFF, 100, torReady = false,
            lastConfirmedAt = now - 1_000, now = now,
        )
        assertEquals(TorRowTone.RED, off.tone)
        assertTrue(off.showRetry)
        assertTrue(off.clearConfirmed)
        assertFalse(off.showEnabledText)
        val stopping = TorStatusRow.present(
            EnumTorState.STOPPING, 0, torReady = false,
            lastConfirmedAt = now - 1_000, now = now,
        )
        assertEquals(TorRowTone.RED, stopping.tone)
        assertFalse(stopping.showRetry)
        assertTrue(stopping.clearConfirmed)
    }

    @Test
    fun aFreshBootstrapShowsProgressAndNeverKeepsGreen() {
        val starting = TorStatusRow.present(
            EnumTorState.STARTING, 40, torReady = false,
            lastConfirmedAt = now - 1_000, now = now,
        )
        assertEquals(TorRowTone.AMBER, starting.tone)
        assertFalse(starting.showEnabledText)
        assertFalse(starting.showRetry)
        assertTrue(starting.clearConfirmed)
        val climbing = TorStatusRow.present(
            EnumTorState.ON, 75, torReady = false,
            lastConfirmedAt = now - 1_000, now = now,
        )
        assertEquals(TorRowTone.AMBER, climbing.tone)
        assertFalse(climbing.showEnabledText)
        assertFalse(climbing.showRetry)
        assertTrue(climbing.clearConfirmed)
    }

    @Test
    fun aReadyConnectionIsGreenAndRecordsTheTimestamp() {
        val row = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = true,
            lastConfirmedAt = null, now = now,
        )
        assertEquals(TorRowTone.GREEN, row.tone)
        assertTrue(row.showEnabledText)
        assertTrue(row.recordConfirmed)
        assertFalse(row.showRetry)
    }

    @Test
    fun anUnknownGapKeepsLastGreenQuietlyFromWhenTheGapStarted() {
        val held = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = false,
            lastConfirmedAt = now - grace * 5, now = now,
            gapStartedAt = now - 1_000,
        )
        assertEquals(TorRowTone.GREEN, held.tone)
        assertTrue(held.showEnabledText)
        assertFalse(held.showRetry)
        assertFalse(held.clearConfirmed)
        val stale = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = false,
            lastConfirmedAt = now - grace * 5, now = now,
            gapStartedAt = now - grace - 1,
        )
        assertEquals(TorRowTone.AMBER, stale.tone)
        assertFalse(stale.showEnabledText)
        assertTrue(stale.showRetry)
        val cold = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = false,
            lastConfirmedAt = null, now = now,
            gapStartedAt = now,
        )
        assertEquals(TorRowTone.QUIET, cold.tone)
        assertFalse(cold.showEnabledText)
        assertFalse(cold.showRetry)
    }

    @Test
    fun memoryRecordsClearsAndSeedsTheConfirmedTimestamp() {
        TorStatusMemory.clear()
        TorStatusMemory.recordConfirmed(now)
        assertEquals(now, TorStatusMemory.lastConfirmedAt)
        TorStatusMemory.noteGap(now + 10)
        assertEquals(now + 10, TorStatusMemory.gapStartedAt)
        TorStatusMemory.noteGap(now + 20)
        assertEquals(now + 10, TorStatusMemory.gapStartedAt)
        TorStatusMemory.clear()
        assertEquals(null, TorStatusMemory.lastConfirmedAt)
        assertEquals(null, TorStatusMemory.gapStartedAt)
        TorStatusMemory.seedFromReady(ready = false, now = now)
        assertEquals(null, TorStatusMemory.lastConfirmedAt)
        TorStatusMemory.seedFromReady(ready = true, now = now)
        assertEquals(now, TorStatusMemory.lastConfirmedAt)
        TorStatusMemory.seedFromReady(ready = true, now = now + 50)
        assertEquals(now, TorStatusMemory.lastConfirmedAt)
        TorStatusMemory.clear()
    }

    // ---- #648: verify and rotate phases ----

    @Test
    fun verifyingPaintsAmberReconnectingNeverTheStaleEnabled() {
        val row = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = true,
            lastConfirmedAt = now - 3_600_000, now = now,
            phase = TorLivenessPhase.VERIFYING,
        )
        assertEquals(TorRowTone.AMBER, row.tone)
        assertEquals(TorStatusRow.RECONNECTING, row.phaseLabel)
        assertEquals("Reconnecting", row.phaseLabel)
        assertFalse(row.showEnabledText)
        assertFalse(row.showRetry)
        assertFalse(row.recordConfirmed)
        assertTrue("hours-old green is dropped, not held for the grace window", row.clearConfirmed)
    }

    @Test
    fun verifyingNeverTakesTheGracePathEvenInsideTheWindow() {
        val row = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = false,
            lastConfirmedAt = now - 1_000, now = now, gapStartedAt = now - 500,
            phase = TorLivenessPhase.VERIFYING,
        )
        assertEquals(TorRowTone.AMBER, row.tone)
        assertFalse(row.showEnabledText)
        assertEquals(TorStatusRow.RECONNECTING, row.phaseLabel)
    }

    @Test
    fun rotatingShowsRotatingCircuitsInAmber() {
        val row = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = true,
            lastConfirmedAt = now - 1_000, now = now,
            phase = TorLivenessPhase.ROTATING,
        )
        assertEquals(TorRowTone.AMBER, row.tone)
        assertEquals("Rotating circuits", row.phaseLabel)
        assertFalse(row.showEnabledText)
        assertTrue(row.clearConfirmed)
    }

    @Test
    fun aLivePhaseKeepsTheUsualEnabledRowAndOffAndBootstrapKeepTheirOwnRows() {
        val live = TorStatusRow.present(
            EnumTorState.ON, 100, torReady = true,
            lastConfirmedAt = null, now = now, phase = TorLivenessPhase.LIVE,
        )
        assertEquals(TorRowTone.GREEN, live.tone)
        assertTrue(live.showEnabledText)
        assertEquals(null, live.phaseLabel)

        val off = TorStatusRow.present(
            EnumTorState.OFF, 0, torReady = false,
            lastConfirmedAt = null, now = now, phase = TorLivenessPhase.VERIFYING,
        )
        assertEquals(TorRowTone.RED, off.tone)
        assertEquals(null, off.phaseLabel)

        val climbing = TorStatusRow.present(
            EnumTorState.ON, 40, torReady = false,
            lastConfirmedAt = null, now = now, phase = TorLivenessPhase.VERIFYING,
        )
        assertEquals(null, climbing.phaseLabel)
        assertEquals(TorRowTone.AMBER, climbing.tone)
    }
}
