package com.samourai.sentinel.core

/**
 * #819: one automatic Dojo re-check after Tor leaves a trusted session.
 *
 * A long background pause restarts Tor. The first call after the new
 * SOCKS port is up often fails (a stalled circuit, or a Dojo error
 * from that circuit) and used to stick: hard failures wait for a tap,
 * and the port appearing does not by itself start another check.
 * While [pending] is set, the Network row may probe anyway, then wait
 * [DEFAULT_DELAYS_MS] and try again, the same two waits the Block
 * Explorer row uses. A reachable answer, or the budget ending, clears
 * it. A later interrupt starts a fresh budget.
 *
 * [PROBE_TIMEOUT_MS] stays under the Network row's 60s grace window so
 * one attempt cannot sit on "Could not confirm" while it is still running.
 */
internal class DojoRecovery(
    private val delaysMs: LongArray = DEFAULT_DELAYS_MS,
) {
    private val lock = Any()

    var pending: Boolean = false
        private set

    private var attempts: Int = 0

    fun onTorInterrupted() {
        synchronized(lock) {
            pending = true
            attempts = 0
        }
    }

    fun clear() {
        synchronized(lock) {
            pending = false
            attempts = 0
        }
    }

    fun allowsProbe(): Boolean = synchronized(lock) { pending }

    /**
     * A probe finished with [contact] and was not cancelled.
     * The delay before the next attempt, or null when recovery is over.
     */
    fun onAttemptFinished(contact: DojoContact): Long? = synchronized(lock) {
        if (!pending) return null
        if (contact is DojoContact.Reachable) {
            pending = false
            attempts = 0
            return null
        }
        if (attempts >= delaysMs.size) {
            pending = false
            return null
        }
        val delay = delaysMs[attempts]
        attempts += 1
        delay
    }

    companion object {
        val DEFAULT_DELAYS_MS = longArrayOf(10_000L, 30_000L)
        const val PROBE_TIMEOUT_MS = 45_000L
    }
}

/**
 * Process-wide [DojoRecovery]. Tor session changes arm it; the Network
 * screen reads it, including a screen opened after Tor is already back.
 */
internal object DojoRecoveryGate {
    private val recovery = DojoRecovery()

    fun onTorInterrupted() = recovery.onTorInterrupted()

    fun allowsProbe(): Boolean = recovery.allowsProbe()

    fun onAttemptFinished(contact: DojoContact): Long? = recovery.onAttemptFinished(contact)

    fun clear() = recovery.clear()
}
