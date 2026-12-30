package com.samourai.sentinel.core

import com.samourai.sentinel.tor.TorLiveness
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Last contact with the paired Dojo, for the whole process.
 *
 * Written from the Dojo call path. Any HTTP response means the host
 * answered: a 2xx without an error envelope is [DojoContact.Reachable],
 * and a non-2xx, an error envelope, or an auth failure is
 * [DojoContact.DojoError]. An [IOException] (including SOCKS "TTL
 * expired" and a timeout) is [DojoContact.Unreachable]. Pairing
 * changes and Tor stopping reset this to [DojoContact.Unknown].
 *
 * #779: a finished registration burst that registered at least one
 * path also confirms reachability ([confirmReachable]). That replaces
 * a mid-burst [DojoContact.DojoError] or [DojoContact.Unreachable],
 * and [generation] drops late failures from calls that started before
 * the confirmation, so a racy in-flight probe cannot put the stale
 * error back.
 *
 * The transport label is a short kind. The exception message is not
 * stored: it can carry the request, and the request can carry the onion.
 *
 * #782: [lastError] is the same failure, named as Tor, Dojo, or the
 * app, with a redacted path. A successful contact clears it. [reset]
 * does not, so a Tor recovery does not wipe the explanation. A pairing
 * change calls [forgetLastError].
 */
internal sealed class DojoContact {
    data object Unknown : DojoContact()
    data class Reachable(val atMillis: Long) : DojoContact()
    data class DojoError(val atMillis: Long, val code: Int?, val kind: String) : DojoContact()
    data class Unreachable(val atMillis: Long, val transport: String) : DojoContact()
}

internal object DojoReachability {
    @Volatile
    var current: DojoContact = DojoContact.Unknown
        private set

    /**
     * #782. Null after a successful contact or [forgetLastError].
     * Not written to prefs or to a log.
     */
    @Volatile
    var lastError: DojoLastError? = null
        private set

    private val listeners = CopyOnWriteArrayList<(DojoContact) -> Unit>()

    fun subscribe(listener: (DojoContact) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun unsubscribe(listener: (DojoContact) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Bumped by [reset] and [confirmReachable]. A failure from a call
     * that captured an older value is dropped, the same way
     * [startedEpoch] drops a failure from before a Tor liveness check.
     *
     * Increment and the matching state publish share one lock, as do
     * a failure's stale check and publish, so a late old-generation
     * failure cannot pass the check, then land after a confirm. The
     * field stays volatile so [ApiService] can read it at send time
     * without taking the lock.
     */
    @Volatile
    var generation: Int = 0
        private set

    /**
     * Covers increment+publish in [confirmReachable] and [reset], and
     * stale-check+publish on a failure. Listeners are notified outside
     * this lock so a callback cannot deadlock (same idea as
     * [com.samourai.sentinel.tor.TorLivenessGate] holding its epoch
     * update on one monitor, without holding that monitor across
     * observer work).
     */
    private val lock = Any()

    @Volatile
    private var notifySeq = 0

    fun reset() {
        commitAndDispatch {
            generation++
            // Last error stays. Tor recovery and a liveness check call
            // this so the row is not stuck red, and the sheet can still
            // show why the previous attempt failed.
            DojoContact.Unknown
        }
    }

    /** A new pairing, or none. The previous node's failure is not this one's. */
    fun forgetLastError() {
        commitAndDispatch {
            if (lastError == null) {
                null
            } else {
                lastError = null
                current
            }
        }
    }

    /**
     * #779: a registration burst that registered at least one path is
     * itself a successful contact. Replaces a mid-burst error and
     * bumps [generation] so a late failure from a call that started
     * during the burst cannot overwrite it. Pairing can kick a Home
     * /wallet sync in parallel with the burst; those replies may
     * arrive after the burst has already finished.
     */
    fun confirmReachable(now: Long = System.currentTimeMillis()) {
        commitAndDispatch {
            generation++
            lastError = null
            DojoContact.Reachable(now)
        }
    }

    /**
     * [startedEpoch] is [TorLiveness.gate]'s epoch when the call began. A
     * success is always recorded: the Dojo answered. A failure from a call
     * that began before a liveness check or a Tor restart (#648) is dropped,
     * so a probe that raced a dead SOCKS port cannot paint red over state
     * that is about to be re-verified. [startedGeneration] is [generation]
     * at send time: a failure from before [confirmReachable] or [reset]
     * is dropped the same way. Null skips either check (callers that
     * cannot capture the value, such as tests).
     */
    fun recordHttp(
        code: Int,
        errorEnvelope: Boolean,
        now: Long = System.currentTimeMillis(),
        startedEpoch: Int? = null,
        startedGeneration: Int? = null,
        path: String? = null,
        tokenExpired: Boolean = false,
    ) {
        val authFailure = code == 401 || code == 403
        val contact = if (code in 200..299 && !errorEnvelope && !authFailure) {
            DojoContact.Reachable(now)
        } else {
            val kind = when {
                authFailure -> "auth"
                errorEnvelope -> "envelope"
                else -> "http"
            }
            DojoContact.DojoError(now, code, kind)
        }
        val failure = if (contact is DojoContact.DojoError) {
            remembered(classifyDojoHttp(code, errorEnvelope, tokenExpired), path, now)
        } else {
            null
        }
        commitAndDispatch {
            val stale = dropStaleFailure(startedEpoch, startedGeneration)
            if (contact !is DojoContact.Reachable && stale) {
                null
            } else if (contact is DojoContact.Reachable && stale) {
                // A green from a call that started earlier still counts
                // as contact. It must not wipe a failure recorded after
                // that call began.
                contact
            } else {
                lastError = failure
                contact
            }
        }
    }

    fun recordTransport(
        error: IOException,
        now: Long = System.currentTimeMillis(),
        startedEpoch: Int? = null,
        startedGeneration: Int? = null,
        path: String? = null,
    ) {
        if (isCanceledTransport(error)) return
        val failure = remembered(classifyDojoThrowable(error), path, now)
        commitAndDispatch {
            if (dropStaleFailure(startedEpoch, startedGeneration)) {
                null
            } else {
                lastError = failure
                DojoContact.Unreachable(now, transportKind(error))
            }
        }
    }

    /**
     * A failure that must not repaint the row. An oversized body and a
     * crash before the request is sent are the app's, and the row
     * already has its own text for the last contact. The sheet still
     * learns which layer failed. A stale call is dropped the same way
     * as [recordTransport].
     */
    fun recordLocalFailure(
        error: Throwable,
        now: Long = System.currentTimeMillis(),
        startedEpoch: Int? = null,
        startedGeneration: Int? = null,
        path: String? = null,
        unreadableReply: Boolean = false,
    ) {
        if (error is java.util.concurrent.CancellationException) return
        val failure = remembered(classifyDojoThrowable(error, unreadableReply), path, now)
        commitAndDispatch {
            if (dropStaleFailure(startedEpoch, startedGeneration)) {
                null
            } else {
                lastError = failure
                current
            }
        }
    }

    private fun remembered(
        classified: ClassifiedDojoFailure,
        path: String?,
        now: Long,
    ): DojoLastError = DojoLastError(
        layer = classified.layer,
        unreadable = classified.unreadable,
        path = redactDojoPath(path),
        result = classified.result,
        atMillis = now,
    )

    /**
     * #819: the Network probe's own clock ran out. [reachableAtStart] is
     * the [DojoContact.Reachable] instance on the row when the probe
     * began, or null. A green that was already there is replaced: it
     * does not prove this check. A [DojoContact.Reachable] recorded
     * after the probe started (a different instance), or a newer
     * generation, is left alone. A [DojoContact.DojoError] or a
     * Tor/SOCKS [DojoContact.Unreachable] recorded after the probe
     * started is left alone too, so the row keeps that layer.
     * [contactAtStart] is the contact when the probe began. The kind
     * is the fixed "timeout" label, never an exception message.
     */
    fun recordAppTimeoutIfUnconfirmed(
        startedGeneration: Int,
        reachableAtStart: DojoContact.Reachable?,
        now: Long = System.currentTimeMillis(),
        contactAtStart: DojoContact = reachableAtStart ?: DojoContact.Unknown,
    ) {
        commitAndDispatch {
            val live = current
            if (live is DojoContact.Reachable && live !== reachableAtStart) {
                return@commitAndDispatch null
            }
            if (startedGeneration < generation) return@commitAndDispatch null
            if (live !== contactAtStart && isSpecificProbeFailure(live)) {
                return@commitAndDispatch null
            }
            lastError = remembered(
                classifyDojoThrowable(SocketTimeoutException("timeout")),
                path = null,
                now = now,
            )
            DojoContact.Unreachable(now, "timeout")
        }
    }

    /** A Dojo answer or a Tor/SOCKS failure is a layer. A bare timeout is not. */
    private fun isSpecificProbeFailure(live: DojoContact): Boolean =
        live is DojoContact.DojoError ||
            (live is DojoContact.Unreachable && live.transport != "timeout")

    private fun dropStaleFailure(startedEpoch: Int?, startedGeneration: Int?): Boolean {
        if (startedEpoch != null && !TorLiveness.gate.acceptsFailure(startedEpoch)) return true
        if (startedGeneration != null && startedGeneration < generation) return true
        return false
    }

    /**
     * [block] runs under [lock] and returns the contact to publish, or
     * null to leave state unchanged. Listeners are notified after the
     * lock is released, and only while this publish is still the latest,
     * so a stale callback cannot overwrite a newer one.
     */
    private inline fun commitAndDispatch(block: () -> DojoContact?) {
        val committed = synchronized(lock) {
            val next = block() ?: return@synchronized null
            current = next
            notifySeq++
            next to notifySeq
        } ?: return
        dispatch(committed.first, committed.second)
    }

    private fun dispatch(snapshot: DojoContact, seq: Int) {
        if (seq != notifySeq) return
        listeners.forEach { listener ->
            if (seq != notifySeq) return
            listener(snapshot)
        }
    }
}

/**
 * True when the first bytes of a Dojo body are an error envelope.
 * Only the head is inspected, so a later field cannot flip a real wallet.
 */
internal fun dojoErrorEnvelope(bodyPrefix: String): Boolean {
    val head = bodyPrefix.trimStart().take(80)
    if (!head.startsWith("{")) return false
    return head.contains("\"status\":\"error\"") || head.contains("\"status\": \"error\"")
}

internal fun transportKind(error: IOException): String = when {
    error is SocketTimeoutException -> "timeout"
    error is SocketException && isSocksFailure(error) -> "socks"
    else -> "io"
}

internal fun isCanceledTransport(error: IOException): Boolean =
    error.message == "Canceled"

private fun isSocksFailure(error: SocketException): Boolean {
    val message = error.message ?: return false
    return message.contains("SOCKS") || message.contains("TTL expired")
}
