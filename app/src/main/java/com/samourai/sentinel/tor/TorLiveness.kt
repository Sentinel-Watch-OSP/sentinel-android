package com.samourai.sentinel.tor

import com.samourai.sentinel.core.DojoContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * #648: what the app knows about Tor beyond the cached daemon snapshot.
 *
 * [EnumTorState] says what the daemon last reported. After hours in the
 * background that snapshot can be hours old: the SOCKS port may be dead,
 * Tor may have gone dormant (DormantClientTimeout), or its circuits may
 * be gone. [TorLivenessPhase] is the app's own verdict on top of it.
 *
 * - [LIVE]: nothing is being verified. A cached ready snapshot is trusted
 *   (a fresh bootstrap is as good as it gets).
 * - [VERIFYING]: a foreground resume found a cached ready snapshot and is
 *   checking it. Nothing may be painted green and no probe may start.
 * - [ROTATING]: Renew sent NEWNYM and the circuits are settling.
 */
enum class TorLivenessPhase { LIVE, VERIFYING, ROTATING }

/**
 * Process-wide singleton of the gate, in its own object so callers in
 * core and api never touch the Android-bound [SentinelTorManager].
 */
internal object TorLiveness {
    val gate = TorLivenessGate()
}

/**
 * Phase plus a monotonic epoch. A probe records [epoch] when it starts.
 * Any later change of phase bumps the epoch, so a failure that comes back
 * from a call that began before the change can be told apart from a fresh
 * one and dropped ([acceptsFailure]).
 */
internal class TorLivenessGate {
    @Volatile
    var phase: TorLivenessPhase = TorLivenessPhase.LIVE
        private set

    @Volatile
    var epoch: Int = 0
        private set

    /** Enter a non-live phase. Returns the token [complete] needs. */
    @Synchronized
    fun begin(next: TorLivenessPhase): Int {
        require(next != TorLivenessPhase.LIVE) { "begin() enters a non-live phase" }
        phase = next
        epoch++
        return epoch
    }

    /**
     * Leave the phase entered with [token]. False (and no change) when
     * something else moved the gate in between: a newer phase, a reset
     * from a restart, or a completed token.
     */
    @Synchronized
    fun complete(token: Int): Boolean {
        if (epoch != token || phase == TorLivenessPhase.LIVE) return false
        phase = TorLivenessPhase.LIVE
        epoch++
        return true
    }

    /** A daemon restart or stop: back to LIVE with a fresh epoch. */
    @Synchronized
    fun reset() {
        phase = TorLivenessPhase.LIVE
        epoch++
    }

    /** True when a result from a call that started at [startedEpoch] may be recorded as a failure. */
    fun acceptsFailure(startedEpoch: Int): Boolean =
        phase == TorLivenessPhase.LIVE && epoch == startedEpoch

    /** The cached snapshot is trustworthy only outside a verify or rotate phase. */
    fun isLive(snapshotReady: Boolean): Boolean =
        snapshotReady && phase == TorLivenessPhase.LIVE
}

/** What a circuit query said. */
internal enum class CircuitResult {
    /** `status/circuit-established` was 1. */
    ESTABLISHED,

    /** The control port answered but would not say (null or an error). */
    UNKNOWN,

    /** Still 0 after the whole settle window. */
    TIMED_OUT,
}

internal object TorSocksCheck {
    const val CONNECT_TIMEOUT_MS = 2_000

    /** Opens and cleanly closes one TCP connection. Never blocks past [timeoutMs]. */
    fun accepts(address: InetSocketAddress, timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean =
        try {
            Socket().use { it.connect(address, timeoutMs) }
            true
        } catch (_: IOException) {
            false
        }
}

/**
 * Polls [query] every [pollMs] until it answers true, throws or returns
 * null (the control port cannot say), or [windowMs] passes.
 */
internal suspend fun awaitCircuit(
    query: suspend () -> Boolean?,
    windowMs: Long,
    pollMs: Long,
    delayFn: suspend (Long) -> Unit = { delay(it) },
): CircuitResult {
    var waited = 0L
    while (true) {
        val answer = try {
            query()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return CircuitResult.UNKNOWN
        if (answer) return CircuitResult.ESTABLISHED
        if (waited >= windowMs) return CircuitResult.TIMED_OUT
        delayFn(pollMs)
        waited += pollMs
    }
}

/**
 * The resume check, with every side effect injected so the order and the
 * outcomes are testable without a daemon.
 *
 * Order: runtime present, localhost SOCKS accepts, `SIGNAL ACTIVE` (wakes
 * a dormant client and cancels the DormantClientTimeout clock), then the
 * circuit query. A missing runtime, a dead SOCKS port or a dead control
 * port ask for a cheap restart. A circuit that does not appear inside the
 * window does NOT restart: an offline phone would otherwise be pushed
 * into the boot=0 wipe watchdog. Tor already woke, and the probes that
 * follow report the honest result.
 */
internal class TorLivenessVerifier(
    private val runtimePresent: () -> Boolean,
    private val socksAccepts: suspend () -> Boolean,
    private val signalActive: suspend () -> Boolean,
    private val circuitEstablished: suspend () -> Boolean?,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    enum class Outcome(val restart: Boolean) {
        LIVE_CIRCUIT(false),
        LIVE_CIRCUIT_UNKNOWN(false),
        LIVE_NO_CIRCUIT_YET(false),
        RESTART_NO_RUNTIME(true),
        RESTART_SOCKS_DEAD(true),
        RESTART_CONTROL_DEAD(true),
    }

    data class Report(
        val outcome: Outcome,
        val socksOk: Boolean?,
        val signalOk: Boolean?,
        val circuit: CircuitResult?,
    )

    suspend fun verify(): Report {
        if (!runtimePresent()) return Report(Outcome.RESTART_NO_RUNTIME, null, null, null)
        if (!socksAccepts()) return Report(Outcome.RESTART_SOCKS_DEAD, false, null, null)
        if (!signalActive()) return Report(Outcome.RESTART_CONTROL_DEAD, true, false, null)
        val circuit = awaitCircuit(circuitEstablished, CIRCUIT_WINDOW_MS, CIRCUIT_POLL_MS, delayFn)
        val outcome = when (circuit) {
            CircuitResult.ESTABLISHED -> Outcome.LIVE_CIRCUIT
            CircuitResult.UNKNOWN -> Outcome.LIVE_CIRCUIT_UNKNOWN
            CircuitResult.TIMED_OUT -> Outcome.LIVE_NO_CIRCUIT_YET
        }
        return Report(outcome, true, true, circuit)
    }

    companion object {
        const val CIRCUIT_WINDOW_MS = 20_000L
        const val CIRCUIT_POLL_MS = 500L
    }
}

/**
 * Renew's stale-onion escalation. NEWNYM marks circuits dirty but cannot
 * repair a stale hidden-service descriptor or intro set, so a Dojo probe
 * that fails on transport after the circuits settled asks for ONE cheap
 * restart. [arm] is called once per Renew attempt. The escalation is
 * spent when it fires, so the restart's own failures cannot loop.
 */
internal class TorRenewEscalation(
    private val windowMs: Long = WATCH_MS,
    private val clock: () -> Long,
) {
    private val lock = Any()
    private var armedUntil = 0L
    private var spent = false

    fun arm() {
        synchronized(lock) {
            armedUntil = clock() + windowMs
            spent = false
        }
    }

    fun disarm() {
        synchronized(lock) {
            armedUntil = 0L
        }
    }

    fun isArmed(): Boolean = synchronized(lock) { isArmedLocked() }

    /**
     * True when this contact should trigger the one restart.
     *
     * The armed check and the [armedUntil]/[spent] writes share [lock],
     * so concurrent dispatches cannot fire two restarts. The caller
     * invokes the restart after this returns, never while holding the
     * lock. A Reachable or DojoError disarms without restarting. Unknown
     * leaves the watch in place.
     */
    fun onContact(contact: DojoContact): Boolean = synchronized(lock) {
        if (!isArmedLocked()) return@synchronized false
        when (contact) {
            is DojoContact.Reachable, is DojoContact.DojoError -> {
                // The Dojo answered: the onion works, nothing to repair.
                armedUntil = 0L
                false
            }
            is DojoContact.Unreachable -> {
                spent = true
                armedUntil = 0L
                true
            }
            DojoContact.Unknown -> false
        }
    }

    private fun isArmedLocked(): Boolean =
        !spent && armedUntil != 0L && clock() <= armedUntil

    companion object {
        /** How long after the settle a transport failure still counts as the Renew's. */
        const val WATCH_MS = 120_000L
    }
}

/**
 * Renew: `SIGNAL NEWNYM`, a bounded settle with probes gated, then the
 * escalation watch. Side effects are injected.
 */
internal class TorRotation(
    private val gate: TorLivenessGate,
    private val escalation: TorRenewEscalation,
    private val sendNewNym: suspend () -> Unit,
    private val circuitEstablished: suspend () -> Boolean?,
    private val onPhaseChanged: () -> Unit,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    /** False when NEWNYM could not be sent. The gate is released either way. */
    suspend fun rotate(): Boolean {
        val token = gate.begin(TorLivenessPhase.ROTATING)
        escalation.disarm()
        onPhaseChanged()
        try {
            sendNewNym()
        } catch (e: CancellationException) {
            if (gate.complete(token)) onPhaseChanged()
            throw e
        } catch (_: Exception) {
            if (gate.complete(token)) onPhaseChanged()
            return false
        }
        try {
            delayFn(SETTLE_MIN_MS)
            awaitCircuit(circuitEstablished, SETTLE_MAX_MS, SETTLE_POLL_MS, delayFn)
        } catch (e: CancellationException) {
            // Cancelled mid-settle: release the gate, but do not arm.
            if (gate.complete(token)) onPhaseChanged()
            throw e
        }
        if (gate.complete(token)) {
            escalation.arm()
            onPhaseChanged()
        }
        return true
    }

    companion object {
        const val SETTLE_MIN_MS = 3_000L
        const val SETTLE_MAX_MS = 15_000L
        const val SETTLE_POLL_MS = 500L
    }
}

internal suspend fun <T> withTimeoutOrFalse(timeoutMs: Long, block: suspend () -> T): Boolean =
    try {
        withTimeout(timeoutMs) { block() }
        true
    } catch (_: TimeoutCancellationException) {
        false
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
