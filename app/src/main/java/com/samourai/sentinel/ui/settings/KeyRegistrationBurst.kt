package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoReachability
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #409: what the holder announces, and when. Progress fires per item
 * (attempts counted - the #158 option B vocabulary); Finished fires once
 * per completed round with its tally. The empty-wallet silent reset
 * (#98's silence leg) publishes nothing by design. A round that was
 * already on screen and is then dropped publishes [BurstEvent.Cleared]
 * so the row can leave the in-flight line.
 */
sealed interface BurstEvent {
    /** A round is running; done counts attempts, failures included. */
    data class Progress(val done: Int, val total: Int) : BurstEvent

    /**
     * The in-flight line should come down. Reachability was not confirmed
     * and no tally is reported.
     */
    object Cleared : BurstEvent

    /**
     * A round completed; every round reports its own delta (#158 leg 2).
     * [retryFailureNote] is empty on the first pass. A retry that is still
     * partial names the layer (Dojo, transport, or not sent) without a body.
     */
    data class Finished(
        val registered: Int,
        val failed: Int,
        val total: Int,
        val retryFailureNote: String = "",
        /** True only when this round registered at least one path. */
        val confirmedReachable: Boolean = false,
    ) : BurstEvent
}

/**
 * #158: burst state + vocabulary for the dojo derivation-path
 * registration burst (NetworkActivity.importAllXpubs).
 *
 * The holder outlives the screen: the burst runs on apiScope and survives
 * the activity (#85 containment semantics, untouched), so a re-entered
 * NetworkActivity renders from here instead of a dead activity's last view
 * write.
 *
 * #409: it also SPEAKS now. Progress used to reach the row only through
 * the launching activity instance's view writes; once that instance was
 * destroyed behind the pairing sheet, its destroy-guarded writes no-op'd
 * and a re-created screen showed a frozen counter until its next onResume
 * re-snapshot. Ticks and completions now publish from here to whoever is
 * subscribed (subscribe/unsubscribe) - the subscriber owns all
 * main-thread and view discipline, so this stays pure Kotlin.
 *
 * Single-flight (#158 leg 3 / #159): one live burst at a time. The pairing
 * sheet can fire its onDismiss listener more than once per pairing; a
 * second launch while one is live is skipped, never interleaved onto the
 * same row.
 *
 * Every round reports (#158 leg 2 + the maintainer's every-time condition):
 * completions land in a finally, and the gate re-arms on completion - each
 * registration round, retries included, states its own delta so "did it
 * finish, was a derivation path left behind?" is never left open. A
 * partial round's residue stays on the row until a full pass or a newer
 * round displaces it.
 *
 * Pure Kotlin - no Android imports: the unit seam for the vocabulary
 * (#158 leg 1's test).
 */
object KeyRegistrationBurst {

    @Volatile
    var inFlight: Boolean = false
        private set

    @Volatile
    var done: Int = 0
        private set

    @Volatile
    var total: Int = 0
        private set

    @Volatile
    private var registered: Int = 0

    @Volatile
    private var failed: Int = 0

    @Volatile
    private var hasResidue: Boolean = false

    /** True while a retry of the failed set is the live round (#780). */
    @Volatile
    private var retrying: Boolean = false

    /** Attempts in the live round. The session [total] stays the original size. */
    @Volatile
    private var attemptTotal: Int = 0

    /**
     * Paths that have not registered. Only these are sent on retry.
     * Keys are xpubs. They stay in memory for this process and are not
     * logged. Cleared on a full success, a fresh burst, or [markFinished].
     */
    private val failedPaths = LinkedHashMap<DerivationPathRef, PathFailure>()

    /** Lock-free snapshot for the row. The map itself stays on [this]. */
    @Volatile
    private var failedPathCount: Int = 0

    /**
     * Pairing generation captured when the failed set was built.
     * A retry whose generation does not match is dropped.
     */
    private var boundGeneration: Long = 0L

    /** Successes in the live retry only. A round that adds none does not confirm reachability. */
    private var retryRoundRegistered: Int = 0

    /**
     * Set when the failed set is cleared because the wallet, the
     * collections, or the pairing changed. An in-flight round must not
     * put those paths back or confirm reachability when it finishes.
     */
    @Volatile
    private var invalidated: Boolean = false

    /**
     * True after this round has published progress. An empty-wallet
     * finish must not treat a previous round's counters as its own.
     */
    @Volatile
    private var progressShown: Boolean = false

    /** Button label. The completion toast uses the same words. */
    const val RETRY_FAILED_PATHS = "Retry failed paths"

    // #409: the observer seam. CopyOnWrite because ticks arrive from the
    // apiScope worker while subscribe/unsubscribe arrive from the main
    // thread.
    private val listeners = CopyOnWriteArrayList<(BurstEvent) -> Unit>()

    /**
     * #409: subscribe for live ticks. A mid-burst subscriber immediately
     * receives the current progress as its first event, so a screen that
     * appears mid-burst renders the real count at once - no blank row
     * waiting for the first new tick.
     */
    @Synchronized
    fun subscribe(listener: (BurstEvent) -> Unit) {
        listeners.add(listener)
        val shownTotal = if (retrying) attemptTotal else total
        if (inFlight && shownTotal > 0) {
            listener(BurstEvent.Progress(done, shownTotal))
        }
    }

    /** #409: detach. The burst itself keeps running - only delivery stops. */
    fun unsubscribe(listener: (BurstEvent) -> Unit) {
        listeners.remove(listener)
    }

    private fun publish(event: BurstEvent) {
        listeners.forEach { it(event) }
    }

    /**
     * Single-flight gate. True = the caller owns the burst and MUST run it
     * to a completion call (complete/markFinished); false = a burst is
     * already live, skip the launch entirely.
     */
    @Synchronized
    fun markStarted(): Boolean {
        if (inFlight) {
            return false
        }
        inFlight = true
        // A discard after this gate, and before begin(), must stay visible.
        // Clearing the flag here, not in begin(), is what makes that window fail closed.
        invalidated = false
        progressShown = false
        return true
    }

    /**
     * Items known; zeroes the counters for the round about to run.
     * [pairingGeneration] is the pairing this set belongs to.
     * False when [discardFailedPaths] ran after [markStarted]: the caller
     * must not send the list it already snapshotted.
     */
    @Synchronized
    fun begin(totalCount: Int, pairingGeneration: Long = 0L): Boolean {
        if (invalidated) {
            return false
        }
        total = totalCount
        attemptTotal = totalCount
        done = 0
        registered = 0
        failed = 0
        retrying = false
        retryRoundRegistered = 0
        boundGeneration = pairingGeneration
        failedPaths.clear()
        failedPathCount = 0
        progressShown = true
        publish(BurstEvent.Progress(0, totalCount))
        return true
    }

    /** The attempt counter advances before each item's call (option B). */
    @Synchronized
    fun onItemStarted(attemptsDone: Int) {
        done = attemptsDone
        val shownTotal = if (retrying) attemptTotal else total
        publish(BurstEvent.Progress(done, shownTotal))
    }

    /** Remember a path that did not register, so a retry can send it again. */
    @Synchronized
    internal fun noteFailed(path: DerivationPathRef, layer: RegistrationLayer, httpCode: Int?) {
        failedPaths[path] = PathFailure(layer, httpCode)
        failedPathCount = failedPaths.size
    }

    /**
     * A retried path registered. Drops it from the failed set and bumps
     * the cumulative registered count. A path that was not failed is
     * ignored, so a success cannot be counted twice.
     */
    @Synchronized
    internal fun noteRetrySuccess(path: DerivationPathRef) {
        if (failedPaths.remove(path) == null) return
        registered++
        failed = failedPaths.size
        failedPathCount = failed
        if (retrying) {
            retryRoundRegistered++
            publish(BurstEvent.Progress(done, attemptTotal))
        }
    }

    fun hasFailedPaths(): Boolean = failedPathCount > 0

    /** True after [discardFailedPaths] until this round finishes or a new one begins. */
    fun isInvalidated(): Boolean = invalidated

    /**
     * Single-flight start of a retry. Returns only failed paths that are
     * still in [stillPresent] and that belong to [pairingGeneration].
     * Null when a burst is already live, the pairing changed, or nothing
     * left is still on the device. The caller must run the list to
     * [completeRetry]. Does not clear pairing credentials.
     */
    @Synchronized
    internal fun claimRetry(
        pairingGeneration: Long = boundGeneration,
        stillPresent: (DerivationPathRef) -> Boolean = { true },
    ): List<DerivationPathRef>? {
        if (invalidated || pairingGeneration != boundGeneration) {
            finishCleared()
            return null
        }
        if (inFlight || failedPaths.isEmpty()) return null
        val dropped = failedPaths.keys.filterNot(stillPresent)
        dropped.forEach { failedPaths.remove(it) }
        failedPathCount = failedPaths.size
        if (dropped.isNotEmpty()) {
            total = (total - dropped.size).coerceAtLeast(registered)
            failed = failedPaths.size
            hasResidue = failed > 0 || registered < total
        }
        if (failedPaths.isEmpty()) {
            if (!hasResidue || registered >= total) {
                finishCleared()
            }
            return null
        }
        inFlight = true
        retrying = true
        retryRoundRegistered = 0
        attemptTotal = failedPaths.size
        done = 0
        val paths = failedPaths.keys.toList()
        progressShown = true
        publish(BurstEvent.Progress(0, attemptTotal))
        return paths
    }

    /**
     * Drop the failed set. Called when collections change, the wallet
     * is erased, or the pairing changes. An in-flight round is marked
     * so its completion cannot confirm reachability or keep the paths.
     */
    @Synchronized
    fun discardFailedPaths() {
        failedPaths.clear()
        failedPathCount = 0
        invalidated = true
        if (!inFlight) {
            registered = 0
            failed = 0
            total = 0
            done = 0
            attemptTotal = 0
            hasResidue = false
            retrying = false
        }
    }

    /**
     * Round finished: latch the outcome - partial rounds keep their
     * residue, full passes clear it - and re-arm the gate so the NEXT
     * retry round can run and report again. Every round fires; none is
     * swallowed. #409: the tally also publishes, so the completion report
     * lands on whichever screen is live, not only the launcher.
     *
     * #779: if at least one path registered, confirm reachability here
     * (process-wide, before Finished is published) so a mid-burst
     * DojoError does not survive the round, even if no activity is
     * subscribed when it finishes. A fully failed round leaves the
     * last real contact in place.
     */
    @Synchronized
    fun complete(
        registeredCount: Int,
        failedCount: Int,
        totalCount: Int,
        pairingGeneration: Long = boundGeneration,
    ) {
        if (invalidated || pairingGeneration != boundGeneration) {
            finishCleared()
            return
        }
        registered = registeredCount
        failed = failedCount
        total = totalCount
        hasResidue = failedCount > 0 || registeredCount < totalCount
        retrying = false
        inFlight = false
        done = 0
        attemptTotal = 0
        if (!hasResidue) {
            failedPaths.clear()
            failedPathCount = 0
        }
        val confirmed = registeredCount > 0
        if (confirmed) {
            DojoReachability.confirmReachable()
        }
        publish(
            BurstEvent.Finished(
                registeredCount,
                failedCount,
                totalCount,
                confirmedReachable = confirmed,
            )
        )
    }

    /**
     * A retry round finished. Reachability is confirmed only when this
     * round registered at least one path. Earlier successes do not count.
     * A full success clears the failed set and the residue. A partial
     * retry names the layer on the Finished event.
     */
    @Synchronized
    fun completeRetry(pairingGeneration: Long = boundGeneration) {
        val registeredThisRound = retryRoundRegistered
        if (invalidated || pairingGeneration != boundGeneration) {
            finishCleared()
            return
        }
        failed = failedPaths.size
        hasResidue = failed > 0 || registered < total
        val note = if (failedPaths.isEmpty()) "" else retryFailureNote(failedPaths.values)
        retrying = false
        inFlight = false
        done = 0
        attemptTotal = 0
        retryRoundRegistered = 0
        if (!hasResidue) {
            failedPaths.clear()
            failedPathCount = 0
        } else {
            failedPathCount = failedPaths.size
        }
        val confirmed = registeredThisRound > 0
        if (confirmed) {
            DojoReachability.confirmReachable()
        }
        publish(
            BurstEvent.Finished(
                registered,
                failed,
                total,
                note,
                confirmedReachable = confirmed,
            )
        )
    }

    /** Drop residue and the failed set without confirming reachability. */
    @Synchronized
    private fun finishCleared() {
        val redraw = registrationLineVisible()
        clearRound()
        if (redraw) publish(BurstEvent.Cleared)
    }

    /** Empty-wallet launch: silent reset, no residue (the #98 silence leg). */
    @Synchronized
    fun markFinished() {
        val redraw = registrationLineVisible()
        clearRound()
        if (redraw) publish(BurstEvent.Cleared)
    }

    /** True while this round has put the in-flight line on screen. */
    private fun registrationLineVisible(): Boolean = inFlight && progressShown

    @Synchronized
    private fun clearRound() {
        inFlight = false
        retrying = false
        invalidated = false
        retryRoundRegistered = 0
        done = 0
        total = 0
        attemptTotal = 0
        registered = 0
        failed = 0
        hasResidue = false
        progressShown = false
        failedPaths.clear()
        failedPathCount = 0
    }

    /**
     * The row's text from burst state: in-flight renders the re-entry
     * marker, a partial last round renders its residue, otherwise the
     * caller's rest-state label.
     */
    fun statusText(restLabel: String): String = when {
        inFlight && retrying -> retryProgressText(done, attemptTotal, registered, total)
        inFlight -> progressText(done, total)
        hasResidue -> residueText(registered, total)
        else -> restLabel
    }

    /**
     * Attempt-counted progress - failures advance it too (option B).
     * #720: drop the redundant "with Dojo" so the copy fits under
     * "Dojo Full Node" in the title column. #488: the counter stays
     * on its own line so a tick cannot reflow the label.
     */
    fun progressText(attemptsDone: Int, totalCount: Int): String =
        "Registering paths\u2026\n$attemptsDone of $totalCount"

    /**
     * Retry progress. The last line is the cumulative registered count
     * and moves as retried paths succeed. The middle line is this round's
     * attempts, so a run of failures still moves.
     */
    fun retryProgressText(
        attemptsDone: Int,
        attemptCount: Int,
        registeredCount: Int,
        totalCount: Int,
    ): String =
        "Registering paths\u2026\n$attemptsDone of $attemptCount\n" +
            "$registeredCount of $totalCount registered"

    /**
     * Completion vocabulary, delta stated out loud (option B): the partial
     * note names the failed count when there is one; the erase-skip shape
     * (registered < total, failed == 0) gets the retry note without a
     * "0 failed" wart. The note points at [RETRY_FAILED_PATHS].
     * [retryFailureNote] is the layer line from a retry that failed again.
     */
    fun resultText(
        registeredCount: Int,
        failedCount: Int,
        totalCount: Int,
        retryFailureNote: String = "",
    ): String {
        val partial = failedCount > 0 || registeredCount < totalCount
        return if (partial) {
            val failedNote = if (failedCount > 0) ", $failedCount failed" else ""
            val layer = if (retryFailureNote.isBlank()) "" else ". $retryFailureNote"
            "Dojo connected ($registeredCount of $totalCount derivation paths " +
                "registered$failedNote - $RETRY_FAILED_PATHS$layer)"
        } else {
            "Dojo connected ($registeredCount derivation paths registered)"
        }
    }

    /** Shown when Retry failed paths is tapped with no pairing endpoint. */
    fun retryUnavailableText(): String =
        "Dojo is not connected. $RETRY_FAILED_PATHS once it is."

    /**
     * #720: compact enough to sit under the title beside Details and
     * Disable, with no reparenting jump. The snackbar already states
     * the longer retry note.
     */
    fun residueText(registeredCount: Int, totalCount: Int): String =
        "$registeredCount of $totalCount registered"
}
