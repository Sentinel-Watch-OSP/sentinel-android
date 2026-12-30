package com.samourai.sentinel.tor

import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * #648 through the real [SentinelTorManager]: isTorReady() keeps its
 * meaning, isTorLive() adds the verify/rotate gate, and the foreground
 * hook only verifies a ready daemon after a real background trip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SentinelTorManagerLivenessTest {

    private val manager = SentinelTorManager

    @Before
    fun setUp() {
        TorLiveness.gate.reset()
        manager.verifierOverride = null
        manager.onRecoveryRestart = null
        setTor(EnumTorState.ON, 100, proxy = true)
    }

    @After
    fun tearDown() {
        manager.verifierOverride = null
        manager.onRecoveryRestart = null
        TorLiveness.gate.reset()
        setTor(EnumTorState.OFF, 0, proxy = false)
    }

    @Test
    fun `ready snapshot is live until a phase begins`() {
        assertTrue(manager.isTorReady())
        assertTrue(manager.isTorLive())
        val token = TorLiveness.gate.begin(TorLivenessPhase.VERIFYING)
        assertTrue("isTorReady keeps meaning the cached snapshot", manager.isTorReady())
        assertFalse(manager.isTorLive())
        TorLiveness.gate.complete(token)
        assertTrue(manager.isTorLive())
    }

    @Test
    fun `a not ready snapshot is never live`() {
        setTor(EnumTorState.ON, 60, proxy = true)
        assertFalse(manager.isTorLive())
        setTor(EnumTorState.ON, 100, proxy = false)
        assertFalse(manager.isTorLive())
    }

    @Test
    fun `a short trip to the background does not touch the gate`() {
        manager.onAppForegrounded(torRequired = true, backgroundedMs = 5_000)
        assertEquals(TorLivenessPhase.LIVE, manager.getLivenessPhase())
        assertTrue(manager.isTorLive())
    }

    @Test
    fun `Tor not required skips the check`() {
        manager.onAppForegrounded(torRequired = false, backgroundedMs = 3_600_000)
        assertEquals(TorLivenessPhase.LIVE, manager.getLivenessPhase())
    }

    @Test
    fun `a bootstrap in progress is left to its own rows`() {
        setTor(EnumTorState.ON, 60, proxy = true)
        manager.onAppForegrounded(torRequired = true, backgroundedMs = 3_600_000)
        assertEquals(TorLivenessPhase.LIVE, manager.getLivenessPhase())
    }

    @Test
    fun `a long background closes the gate, awaitTorLive waits, and a live verdict reopens it`() {
        val release = CompletableDeferred<TorLivenessVerifier.Report>()
        manager.verifierOverride = { release.await() }

        manager.onAppForegrounded(torRequired = true, backgroundedMs = 3_600_000)
        assertEquals(TorLivenessPhase.VERIFYING, manager.getLivenessPhase())
        assertTrue("cached snapshot still says ready", manager.isTorReady())
        assertFalse("but nothing may probe on it", manager.isTorLive())
        // Robolectric freezes SystemClock, so wait without a deadline and
        // watch the result from a plain thread.
        val waiter = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            .async { manager.awaitTorLive() }
        Thread.sleep(600)
        assertFalse("awaitTorLive waits out the verification", waiter.isCompleted)

        release.complete(
            TorLivenessVerifier.Report(
                TorLivenessVerifier.Outcome.LIVE_CIRCUIT,
                socksOk = true, signalOk = true, circuit = CircuitResult.ESTABLISHED,
            ),
        )
        assertTrue(runBlocking { withTimeout(10_000) { waiter.await() } })
        assertEquals(TorLivenessPhase.LIVE, manager.getLivenessPhase())
        assertTrue(manager.isTorLive())
    }

    @Test
    fun `a dead verdict hands off to the cheap restart and never leaves the gate closed`() {
        val release = CompletableDeferred<TorLivenessVerifier.Report>()
        manager.verifierOverride = { release.await() }
        val before = manager.livenessEpoch()

        manager.onAppForegrounded(torRequired = true, backgroundedMs = 3_600_000)
        assertEquals(TorLivenessPhase.VERIFYING, manager.getLivenessPhase())
        release.complete(
            TorLivenessVerifier.Report(
                TorLivenessVerifier.Outcome.RESTART_SOCKS_DEAD,
                socksOk = false, signalOk = null, circuit = null,
            ),
        )
        runBlocking {
            withTimeout(5_000) {
                while (manager.getLivenessPhase() != TorLivenessPhase.LIVE) {
                    kotlinx.coroutines.delay(20)
                }
            }
        }
        assertTrue("the epoch moved, in-flight results are stale", manager.livenessEpoch() > before)
    }

    @Test
    fun `OFF is not restarted on a cold start or when Tor is not required`() {
        var starts = 0
        manager.onManualStart = { starts++ }
        try {
            setTor(EnumTorState.OFF, 0, proxy = false)
            manager.onAppForegrounded(torRequired = true, backgroundedMs = 0)
            assertEquals("a cold start is the Application's job", 0, starts)
            manager.onAppForegrounded(torRequired = false, backgroundedMs = 60_000)
            assertEquals(0, starts)
        } finally {
            manager.onManualStart = null
        }
    }

    @Test
    fun `stop cancels an in-flight verify and never restarts Tor`() {
        val release = CompletableDeferred<TorLivenessVerifier.Report>()
        manager.verifierOverride = { release.await() }
        var restarts = 0
        manager.onRecoveryRestart = { restarts++ }

        manager.onAppForegrounded(torRequired = true, backgroundedMs = 3_600_000)
        assertEquals(TorLivenessPhase.VERIFYING, manager.getLivenessPhase())

        manager.stop()
        assertEquals(
            "a cancelled check must not stay VERIFYING",
            TorLivenessPhase.LIVE,
            manager.getLivenessPhase(),
        )

        // If cancel did not take, this dead-SOCKS verdict would restart Tor.
        release.complete(
            TorLivenessVerifier.Report(
                TorLivenessVerifier.Outcome.RESTART_SOCKS_DEAD,
                socksOk = false, signalOk = null, circuit = null,
            ),
        )
        Thread.sleep(400)
        assertEquals(0, restarts)
        assertEquals(TorLivenessPhase.LIVE, manager.getLivenessPhase())
        assertEquals(
            "no runtime in this test, so stop is a no-op on the daemon snapshot",
            EnumTorState.ON,
            manager.getTorState().state,
        )
    }

    private fun setTor(state: EnumTorState, progress: Int, proxy: Boolean) {
        val cls = manager.javaClass
        val live = cls.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
            .get(manager)
        val tor = TorState().apply {
            this.state = state
            this.progressIndicator = progress
        }
        @Suppress("UNCHECKED_CAST")
        (live as MutableLiveData<Any>).value = tor
        cls.getDeclaredField("proxy").apply { isAccessible = true }.set(
            manager,
            if (proxy) Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)) else null,
        )
    }
}
