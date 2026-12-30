package com.samourai.sentinel.tor

import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #648: the liveness gate, the resume check, Renew and its one-shot
 * escalation. Everything here is driven without a daemon: the side
 * effects are injected lambdas, and the delays are no-ops.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TorLivenessTest {

    private val noDelay: suspend (Long) -> Unit = { }

    // ---- gate ----

    @Test
    fun `the gate is live until a phase begins and a stale completion is a no-op`() {
        val gate = TorLivenessGate()
        assertTrue(gate.isLive(snapshotReady = true))
        assertFalse(gate.isLive(snapshotReady = false))

        val token = gate.begin(TorLivenessPhase.VERIFYING)
        assertEquals(TorLivenessPhase.VERIFYING, gate.phase)
        assertFalse("cached ready is not live while verifying", gate.isLive(snapshotReady = true))

        assertTrue(gate.complete(token))
        assertEquals(TorLivenessPhase.LIVE, gate.phase)
        assertTrue(gate.isLive(snapshotReady = true))
        assertFalse("a token completes once", gate.complete(token))
    }

    @Test
    fun `a newer phase or a reset makes the old token worthless`() {
        val gate = TorLivenessGate()
        val first = gate.begin(TorLivenessPhase.VERIFYING)
        val second = gate.begin(TorLivenessPhase.ROTATING)
        assertFalse(gate.complete(first))
        assertEquals(TorLivenessPhase.ROTATING, gate.phase)
        gate.reset()
        assertEquals(TorLivenessPhase.LIVE, gate.phase)
        assertFalse(gate.complete(second))
    }

    @Test
    fun `a failure from a call that started before a phase change is not accepted`() {
        val gate = TorLivenessGate()
        val startedAt = gate.epoch
        assertTrue(gate.acceptsFailure(startedAt))

        val token = gate.begin(TorLivenessPhase.VERIFYING)
        assertFalse("during the check", gate.acceptsFailure(startedAt))
        assertFalse("a call started during the check", gate.acceptsFailure(gate.epoch))

        gate.complete(token)
        assertFalse("pre-check call finishing after the check", gate.acceptsFailure(startedAt))
        assertTrue("a call started after the check", gate.acceptsFailure(gate.epoch))
    }

    @Test
    fun `a daemon restart drops in-flight failures`() {
        val gate = TorLivenessGate()
        val startedAt = gate.epoch
        gate.reset()
        assertFalse(gate.acceptsFailure(startedAt))
        assertTrue(gate.acceptsFailure(gate.epoch))
    }

    @Test
    fun `begin refuses to enter LIVE`() {
        val gate = TorLivenessGate()
        try {
            gate.begin(TorLivenessPhase.LIVE)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    // ---- DojoReachability honours the epoch ----

    @Test
    fun `a pre-check transport error never reaches the reachability state`() {
        val gate = TorLiveness.gate
        gate.reset()
        DojoReachability.reset()
        try {
            val startedAt = gate.epoch
            val token = gate.begin(TorLivenessPhase.VERIFYING)
            DojoReachability.recordTransport(IOException("SOCKS: TTL expired"), startedEpoch = startedAt)
            DojoReachability.recordHttp(500, errorEnvelope = false, startedEpoch = startedAt)
            assertEquals(DojoContact.Unknown, DojoReachability.current)

            gate.complete(token)
            DojoReachability.recordTransport(IOException("late"), startedEpoch = startedAt)
            assertEquals(DojoContact.Unknown, DojoReachability.current)

            DojoReachability.recordTransport(IOException("fresh"), startedEpoch = gate.epoch)
            assertTrue(DojoReachability.current is DojoContact.Unreachable)
        } finally {
            gate.reset()
            DojoReachability.reset()
        }
    }

    @Test
    fun `a success is recorded even when the call began before the check`() {
        val gate = TorLiveness.gate
        gate.reset()
        DojoReachability.reset()
        try {
            val startedAt = gate.epoch
            gate.begin(TorLivenessPhase.VERIFYING)
            DojoReachability.recordHttp(200, errorEnvelope = false, now = 7L, startedEpoch = startedAt)
            assertEquals(DojoContact.Reachable(7L), DojoReachability.current)
        } finally {
            gate.reset()
            DojoReachability.reset()
        }
    }

    // ---- SOCKS check ----

    @Test
    fun `a listening localhost port is accepted and a closed one is not`() {
        val server = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())
        val addr = InetSocketAddress(server.inetAddress, server.localPort)
        assertTrue(TorSocksCheck.accepts(addr, 1_000))
        server.close()
        assertFalse(TorSocksCheck.accepts(addr, 1_000))
    }

    // ---- circuit poll ----

    @Test
    fun `awaitCircuit polls until established, treats null and errors as unknown, and times out`() = runTest {
        var calls = 0
        assertEquals(
            CircuitResult.ESTABLISHED,
            awaitCircuit({ calls++ >= 2 }, 10_000, 500, noDelay),
        )
        assertEquals(3, calls)
        assertEquals(CircuitResult.UNKNOWN, awaitCircuit({ null }, 10_000, 500, noDelay))
        assertEquals(
            CircuitResult.UNKNOWN,
            awaitCircuit({ throw IOException("control closed") }, 10_000, 500, noDelay),
        )
        var polls = 0
        assertEquals(
            CircuitResult.TIMED_OUT,
            awaitCircuit({ polls++; false }, 2_000, 500, noDelay),
        )
        assertEquals(5, polls)
    }

    // ---- resume verifier ----

    private fun verifier(
        runtime: Boolean = true,
        socks: Boolean = true,
        signal: Boolean = true,
        circuit: Boolean? = true,
        order: MutableList<String> = mutableListOf(),
    ) = TorLivenessVerifier(
        runtimePresent = { order += "runtime"; runtime },
        socksAccepts = { order += "socks"; socks },
        signalActive = { order += "signal"; signal },
        circuitEstablished = { order += "circuit"; circuit },
        delayFn = noDelay,
    )

    @Test
    fun `a healthy daemon checks runtime, socks, SIGNAL ACTIVE, then the circuit`() = runTest {
        val order = mutableListOf<String>()
        val report = verifier(order = order).verify()
        assertEquals(TorLivenessVerifier.Outcome.LIVE_CIRCUIT, report.outcome)
        assertFalse(report.outcome.restart)
        assertEquals(listOf("runtime", "socks", "signal", "circuit"), order)
    }

    @Test
    fun `a missing runtime or a dead socks port asks for a cheap restart and stops there`() = runTest {
        val noRuntime = mutableListOf<String>()
        val a = verifier(runtime = false, order = noRuntime).verify()
        assertEquals(TorLivenessVerifier.Outcome.RESTART_NO_RUNTIME, a.outcome)
        assertTrue(a.outcome.restart)
        assertEquals(listOf("runtime"), noRuntime)

        val deadSocks = mutableListOf<String>()
        val b = verifier(socks = false, order = deadSocks).verify()
        assertEquals(TorLivenessVerifier.Outcome.RESTART_SOCKS_DEAD, b.outcome)
        assertTrue(b.outcome.restart)
        assertEquals(listOf("runtime", "socks"), deadSocks)
    }

    @Test
    fun `a dead control port asks for a cheap restart`() = runTest {
        val r = verifier(signal = false).verify()
        assertEquals(TorLivenessVerifier.Outcome.RESTART_CONTROL_DEAD, r.outcome)
        assertTrue(r.outcome.restart)
        assertEquals(true, r.socksOk)
        assertEquals(false, r.signalOk)
    }

    @Test
    fun `no circuit yet does not restart, and an unreadable circuit falls back to socks plus signal`() = runTest {
        val none = verifier(circuit = false).verify()
        assertEquals(TorLivenessVerifier.Outcome.LIVE_NO_CIRCUIT_YET, none.outcome)
        assertFalse("an offline phone must not be pushed into the wipe watchdog", none.outcome.restart)

        val unknown = verifier(circuit = null).verify()
        assertEquals(TorLivenessVerifier.Outcome.LIVE_CIRCUIT_UNKNOWN, unknown.outcome)
        assertFalse(unknown.outcome.restart)
    }

    // ---- Renew ----

    private class Clock(var now: Long = 1_000L) : () -> Long {
        override fun invoke() = now
    }

    @Test
    fun `an unreachable contact after the settle escalates once and never twice`() {
        val clock = Clock()
        val esc = TorRenewEscalation(windowMs = 120_000, clock = clock)
        assertFalse("not armed", esc.onContact(DojoContact.Unreachable(1L, "socks")))

        esc.arm()
        assertTrue(esc.onContact(DojoContact.Unreachable(2L, "socks")))
        assertFalse("spent: the restart's own failures cannot loop", esc.onContact(DojoContact.Unreachable(3L, "socks")))
        assertFalse(esc.isArmed())

        // The next Renew gets its own single escalation.
        esc.arm()
        assertTrue(esc.onContact(DojoContact.Unreachable(4L, "io")))
        assertFalse(esc.onContact(DojoContact.Unreachable(5L, "io")))
    }

    @Test
    fun `a Dojo answer or an expired window disarms the escalation`() {
        val clock = Clock()
        val esc = TorRenewEscalation(windowMs = 10_000, clock = clock)
        esc.arm()
        assertFalse(esc.onContact(DojoContact.Reachable(1L)))
        assertFalse(esc.isArmed())
        assertFalse(esc.onContact(DojoContact.Unreachable(2L, "io")))

        esc.arm()
        assertFalse(esc.onContact(DojoContact.DojoError(1L, 500, "http")))
        assertFalse("the host answered, the onion works", esc.onContact(DojoContact.Unreachable(2L, "io")))

        esc.arm()
        clock.now += 10_001
        assertFalse("an old failure is not this Renew's", esc.onContact(DojoContact.Unreachable(3L, "io")))
    }

    @Test
    fun `renew gates probes through the rotation, then arms the escalation`() = runTest {
        val gate = TorLivenessGate()
        val esc = TorRenewEscalation(clock = Clock())
        val phases = mutableListOf<TorLivenessPhase>()
        val sent = CompletableDeferred<Unit>()
        val settled = CompletableDeferred<Unit>()
        var sentCount = 0
        val rotation = TorRotation(
            gate = gate,
            escalation = esc,
            sendNewNym = { sentCount++; sent.await() },
            circuitEstablished = { settled.await(); true },
            onPhaseChanged = { phases += gate.phase },
            delayFn = noDelay,
        )
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).let { scope ->
            scope.launch { rotation.rotate() }
        }
        assertEquals(TorLivenessPhase.ROTATING, gate.phase)
        assertFalse("probes are gated while NEWNYM is in flight", gate.isLive(true))
        assertFalse(esc.isArmed())

        sent.complete(Unit)
        assertEquals("still settling", TorLivenessPhase.ROTATING, gate.phase)
        assertFalse(gate.isLive(true))

        settled.complete(Unit)
        job.join()
        assertEquals(TorLivenessPhase.LIVE, gate.phase)
        assertTrue(gate.isLive(true))
        assertTrue("armed for the post-settle probe", esc.isArmed())
        assertEquals(listOf(TorLivenessPhase.ROTATING, TorLivenessPhase.LIVE), phases)
        assertEquals(1, sentCount)
    }

    @Test
    fun `a NEWNYM that cannot be sent releases the gate and does not arm`() = runTest {
        val gate = TorLivenessGate()
        val esc = TorRenewEscalation(clock = Clock())
        val rotation = TorRotation(
            gate = gate,
            escalation = esc,
            sendNewNym = { throw IOException("control closed") },
            circuitEstablished = { true },
            onPhaseChanged = { },
            delayFn = noDelay,
        )
        assertFalse(rotation.rotate())
        assertEquals(TorLivenessPhase.LIVE, gate.phase)
        assertFalse(esc.isArmed())
    }

    @Test
    fun `renew, settle, one post-settle transport failure, one restart, no loop`() = runTest {
        val gate = TorLivenessGate()
        val esc = TorRenewEscalation(clock = Clock())
        var restarts = 0
        val rotation = TorRotation(gate, esc, { }, { true }, { }, noDelay)

        assertTrue(rotation.rotate())
        assertEquals(TorLivenessPhase.LIVE, gate.phase)

        // The post-settle Dojo probe fails on transport.
        if (esc.onContact(DojoContact.Unreachable(10L, "socks"))) restarts++
        // The restart bootstraps; its own probes fail too. No loop.
        repeat(3) { if (esc.onContact(DojoContact.Unreachable(11L + it, "socks"))) restarts++ }
        assertEquals(1, restarts)
    }

    @Test
    fun `a second Renew while the first is armed re-arms with a fresh single escalation`() = runTest {
        val gate = TorLivenessGate()
        val esc = TorRenewEscalation(clock = Clock())
        val rotation = TorRotation(gate, esc, { }, { true }, { }, noDelay)
        rotation.rotate()
        assertTrue(esc.onContact(DojoContact.Unreachable(1L, "io")))
        rotation.rotate()
        assertTrue(esc.onContact(DojoContact.Unreachable(2L, "io")))
        assertFalse(esc.onContact(DojoContact.Unreachable(3L, "io")))
    }

    @Test(timeout = 30_000)
    fun concurrentUnreachableContactsEscalateExactlyOnce() {
        // The armed check and the spend must be one critical section.
        // N concurrent Unreachable contacts on an armed watch may
        // produce only one restart.
        repeat(10_000) { i ->
            val esc = TorRenewEscalation(windowMs = 120_000, clock = Clock())
            esc.arm()
            val n = 16
            val start = CyclicBarrier(n)
            val done = CountDownLatch(n)
            val restarts = AtomicInteger(0)
            val threads = (1..n).map { t ->
                Thread({
                    try {
                        start.await()
                        if (esc.onContact(DojoContact.Unreachable(t.toLong(), "socks"))) {
                            restarts.incrementAndGet()
                        }
                    } finally {
                        done.countDown()
                    }
                }, "esc-$i-$t")
            }
            threads.forEach { it.start() }
            assertTrue("iteration $i did not finish", done.await(5, TimeUnit.SECONDS))
            threads.forEach { it.join() }
            assertEquals(
                "iteration $i: concurrent Unreachable contacts must escalate once",
                1,
                restarts.get(),
            )
            assertFalse(esc.isArmed())
            assertFalse(esc.onContact(DojoContact.Unreachable(99L, "socks")))
        }
    }

    // ---- foreground observer ----

    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = throw UnsupportedOperationException()
    }

    @Test
    fun `the observer reports how long the app was away and whether Tor is required`() {
        var now = 100_000L
        val calls = mutableListOf<Pair<Boolean, Long>>()
        var required = true
        val observer = TorForegroundObserver(
            torRequired = { required },
            onForeground = { r, gone -> calls += r to gone },
            clock = { now },
        )
        observer.onStateChanged(owner, Lifecycle.Event.ON_START)
        assertEquals(listOf(true to 0L), calls)

        observer.onStateChanged(owner, Lifecycle.Event.ON_STOP)
        now += 45_000
        required = false
        observer.onStateChanged(owner, Lifecycle.Event.ON_START)
        assertEquals(false to 45_000L, calls.last())

        observer.onStateChanged(owner, Lifecycle.Event.ON_RESUME)
        observer.onStateChanged(owner, Lifecycle.Event.ON_PAUSE)
        assertEquals(2, calls.size)
    }
}
