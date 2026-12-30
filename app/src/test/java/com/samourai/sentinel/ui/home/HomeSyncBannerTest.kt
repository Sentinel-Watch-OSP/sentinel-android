package com.samourai.sentinel.ui.home

import com.samourai.sentinel.core.SyncState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #820: the bottom-left circle keeps spinning through Tor boot, and the
 * banner percent advances when the daemon is already ON.
 */
class HomeSyncBannerTest {

    @Test
    fun torWaitSpinsAtEveryBootstrapPercent() {
        assertEquals(BannerSpinner.Spinning, bannerSpinner(SyncState.WaitingForTor()))
        assertEquals(BannerSpinner.Spinning, bannerSpinner(SyncState.WaitingForTor(0)))
        assertEquals(BannerSpinner.Spinning, bannerSpinner(SyncState.WaitingForTor(1)))
        assertEquals(BannerSpinner.Spinning, bannerSpinner(SyncState.WaitingForTor(50)))
        assertEquals(BannerSpinner.Spinning, bannerSpinner(SyncState.WaitingForTor(99)))
        assertEquals(BannerSpinner.Spinning, bannerSpinner(SyncState.Syncing(0, 1)))
    }

    @Test
    fun idleSuccessAndFailedHideTheCircle() {
        assertEquals(BannerSpinner.Hidden, bannerSpinner(SyncState.Idle))
        assertEquals(BannerSpinner.Hidden, bannerSpinner(SyncState.Success(1L)))
        assertEquals(BannerSpinner.Hidden, bannerSpinner(SyncState.Failed("Tor is not connected.")))
    }

    @Test
    fun labelCarriesThePercentOnlyOnceItIsReal() {
        assertEquals("Connecting via Tor\u2026", torBootBannerText(-1))
        assertEquals("Connecting via Tor\u2026", torBootBannerText(0))
        assertEquals("Connecting via Tor\u2026", torBootBannerText(100))
        assertEquals("Connecting via Tor\u2026 1%", torBootBannerText(1))
        assertEquals("Connecting via Tor\u2026 40%", torBootBannerText(40))
        assertEquals("Connecting via Tor\u2026 99%", torBootBannerText(99))
    }

    @Test
    fun anOnClimbUpdatesAWaitingBannerAndDoesNotRepeatTheSamePercent() {
        val waiting = SyncState.WaitingForTor(0)
        assertEquals(15, bootstrapBannerProgress(waiting, 15))
        assertEquals(40, bootstrapBannerProgress(SyncState.WaitingForTor(15), 40))
        assertNull(bootstrapBannerProgress(SyncState.WaitingForTor(40), 40))
    }

    @Test
    fun publishWritesOnlyANewPercentOnAWaitingBanner() {
        val writes = mutableListOf<SyncState>()
        publishBootstrapLabel(SyncState.WaitingForTor(10), 20) { writes += it }
        assertEquals(listOf(SyncState.WaitingForTor(20)), writes)

        writes.clear()
        publishBootstrapLabel(SyncState.WaitingForTor(20), 20) { writes += it }
        publishBootstrapLabel(SyncState.Idle, 30) { writes += it }
        publishBootstrapLabel(SyncState.WaitingForTor(90), 100) { writes += it }
        publishBootstrapLabel(SyncState.Syncing(0, 1), 40) { writes += it }
        publishBootstrapLabel(null, 15) { writes += it }
        assertEquals(emptyList<SyncState>(), writes)
    }

    @Test
    fun aFinishedClimbAndAnyOtherBannerAreLeftAlone() {
        val waiting = SyncState.WaitingForTor(90)
        assertNull(bootstrapBannerProgress(waiting, 100))
        assertNull(bootstrapBannerProgress(waiting, -1))
        assertNull(bootstrapBannerProgress(SyncState.Idle, 15))
        assertNull(bootstrapBannerProgress(SyncState.Syncing(0, 1), 15))
        assertNull(bootstrapBannerProgress(SyncState.Success(1L), 15))
        assertNull(bootstrapBannerProgress(SyncState.Failed("down"), 15))
        assertNull(bootstrapBannerProgress(null, 15))
    }
}
