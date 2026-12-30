package com.samourai.sentinel.ui.home

import com.samourai.sentinel.core.ConnectionIndicator
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.tor.EnumTorState
import org.junit.Assert.assertEquals
import org.junit.Test

/** #648: the toolbar dot while Tor is being verified or its circuits rotate. */
class HomeConnectionIndicatorLivenessTest {

    private val now = 1_000_000L

    private fun dot(
        reachability: DojoContact,
        verifying: Boolean,
        sync: SyncState = SyncState.Idle,
        torRequired: Boolean = true,
    ) = homeConnectionIndicator(
        sync = sync,
        torRequired = torRequired,
        torState = EnumTorState.ON,
        torProgress = 100,
        endpointEnabled = true,
        reachability = reachability,
        torVerifying = verifying,
    )

    @Test
    fun verifyingIsYellowNotRedFromAStaleUnreachable() {
        assertEquals(
            ConnectionIndicator.RED,
            dot(DojoContact.Unreachable(now, "socks"), verifying = false),
        )
        assertEquals(
            ConnectionIndicator.YELLOW,
            dot(DojoContact.Unreachable(now, "socks"), verifying = true),
        )
        assertEquals(
            ConnectionIndicator.YELLOW,
            dot(
                DojoContact.Unknown,
                verifying = true,
                sync = SyncState.Failed(SyncRoundTerminal.DOJO_UNREACHABLE, retryable = true),
            ),
        )
    }

    @Test
    fun verifyingIsNotGreenFromAnOldReachable() {
        assertEquals(
            ConnectionIndicator.GREEN,
            dot(DojoContact.Reachable(now), verifying = false),
        )
        assertEquals(
            ConnectionIndicator.YELLOW,
            dot(DojoContact.Reachable(now), verifying = true),
        )
    }

    @Test
    fun tornDownStillWinsAndAnUnrequiredTorIgnoresThePhase() {
        assertEquals(
            ConnectionIndicator.RED,
            homeConnectionIndicator(
                sync = SyncState.Idle,
                torRequired = true,
                torState = EnumTorState.OFF,
                torProgress = 0,
                endpointEnabled = true,
                torVerifying = true,
            ),
        )
        assertEquals(
            "Tor not required: the phase is not this dot's business",
            ConnectionIndicator.RED,
            dot(DojoContact.Unreachable(now, "io"), verifying = true, torRequired = false),
        )
    }
}
