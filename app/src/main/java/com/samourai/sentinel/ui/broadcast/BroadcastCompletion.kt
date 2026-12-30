package com.samourai.sentinel.ui.broadcast

import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.isAlreadyKnownBroadcastMessage
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * What the Broadcast screen does after a pushtx job finishes: whether
 * to remember the paid outputs, and whether to treat the push as a
 * visible success (compose-label commit and the success sheet).
 *
 * A job with no error is a confirmed accept. An "already known" reply
 * (the node already has the transaction) and a timeout after the
 * request was sent can also mean the node accepted it, so the outputs
 * are recorded (over-skipping an address is always safe). Those two
 * still surface as a failure: a compose label is not committed and
 * the success sheet is not shown. The failure toast for those two
 * cases tells the user the transaction may already be on the
 * network. Any other error, and a genuine cancellation, leave the
 * list alone.
 */
internal val BROADCAST_MAY_ALREADY_BE_ON_THE_NETWORK =
    R.string.broadcast_may_already_be_on_the_network

internal val BROADCAST_UNABLE_TO_SEND =
    R.string.broadcast_unable_to_send

/**
 * #768: the raw error text never reaches the UI. The toast is a
 * fixed sentence. The full throwable is logged at debug priority so
 * MaskingDebugTree still masks it in a debug build, while
 * CrashReportingTree (which writes any throwable at INFO or above
 * to cacheDir/error_dump.log) drops it on a release build.
 */
internal fun logBroadcastFailure(error: Throwable) {
    Timber.d(error, "pushtx failed")
}

internal data class BroadcastCompletionOutcome(
    val recordRecentlyPaid: Boolean,
    val commitLabelAndShowSuccess: Boolean,
    val mayAlreadyBeOnTheNetwork: Boolean,
)

internal object BroadcastCompletion {

    fun outcomeFor(error: Throwable?): BroadcastCompletionOutcome {
        if (error == null) {
            return BroadcastCompletionOutcome(
                recordRecentlyPaid = true,
                commitLabelAndShowSuccess = true,
                mayAlreadyBeOnTheNetwork = false,
            )
        }
        if (error is CancellationException) {
            return BroadcastCompletionOutcome(
                recordRecentlyPaid = false,
                commitLabelAndShowSuccess = false,
                mayAlreadyBeOnTheNetwork = false,
            )
        }
        val alreadyOrTimedOut =
            isAlreadyKnownBroadcastError(error) || isPossiblyAcceptedTimeout(error)
        return BroadcastCompletionOutcome(
            recordRecentlyPaid = alreadyOrTimedOut,
            commitLabelAndShowSuccess = false,
            mayAlreadyBeOnTheNetwork = alreadyOrTimedOut,
        )
    }

    /**
     * The Broadcast screen's failure toast. Both arguments are resolved
     * strings (the activity calls getString): [alreadyOnTheNetworkMessage]
     * is [BROADCAST_MAY_ALREADY_BE_ON_THE_NETWORK], and
     * [unableToBroadcastMessage] is [BROADCAST_UNABLE_TO_SEND]. An
     * already-known or timed-out push is not a visible success, but the
     * node may already hold the transaction. #768: any other failure is
     * a fixed sentence - the raw server error text is logged at
     * debug priority by [logBroadcastFailure], never toasted, and
     * never written to the release crash dump.
     */
    fun failureToastMessage(
        outcome: BroadcastCompletionOutcome,
        alreadyOnTheNetworkMessage: String,
        unableToBroadcastMessage: String,
    ): String =
        if (outcome.mayAlreadyBeOnTheNetwork) {
            alreadyOnTheNetworkMessage
        } else {
            unableToBroadcastMessage
        }

    /**
     * Applies the recently-paid list update the Broadcast screen uses
     * after [error] finishes the pushtx job. The only production door
     * that fills the list.
     */
    fun onFinished(error: Throwable?, outputScripts: Collection<ByteArray>): BroadcastCompletionOutcome {
        val outcome = outcomeFor(error)
        if (outcome.recordRecentlyPaid) {
            RecentlyPaidOwnAddresses.recordBroadcast(outputScripts)
        }
        return outcome
    }
}

internal fun isAlreadyKnownBroadcastError(error: Throwable): Boolean {
    var t: Throwable? = error
    val seen = HashSet<Throwable>()
    while (t != null && seen.add(t)) {
        if (t is ApiService.TransactionAlreadyKnown) return true
        if (isAlreadyKnownBroadcastMessage(t.message)) return true
        t = t.cause
    }
    return false
}

/**
 * A connect or read timeout can mean the node accepted the
 * transaction and the reply never arrived. Over-skip is safe.
 * A generic I/O failure (connection refused, unknown host) is not
 * treated as a possible accept.
 */
internal fun isPossiblyAcceptedTimeout(error: Throwable): Boolean {
    var t: Throwable? = error
    val seen = HashSet<Throwable>()
    while (t != null && seen.add(t)) {
        if (t is SocketTimeoutException) return true
        if (t is InterruptedIOException) {
            val msg = t.message
            if (msg != null && msg.contains("timeout", ignoreCase = true)) return true
        }
        t = t.cause
    }
    return false
}
