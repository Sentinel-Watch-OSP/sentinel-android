package com.samourai.sentinel.service

import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.data.repository.syncFailureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Process-lived, collection-scoped refreshes triggered by inbound payments
 * and by view triggers on the Receive and Send screens.
 *
 * One worker exists per affected collection. While that worker is active,
 * further hints collapse into one Boolean request. Retry delays belong to
 * that collection alone and cannot delay another collection's refresh.
 *
 * #877: each collection's published state records whether the round in
 * flight, or a follow-up round already requested behind it, came from a
 * payment. Receive reads that record instead of guessing from which
 * screen started the round, so a payment that arrives while a view
 * refresh runs is still shown as a payment check, even when the end of
 * the first round and the start of the follow-up are conflated.
 */
internal class InboundCollectionRefreshCoordinator(
    private val scope: CoroutineScope,
    private val awaitReady: suspend () -> Boolean,
    private val refresh: suspend (String) -> CollectionTxSyncResult,
    private val retryDelaysMs: List<Long> = listOf(10_000L, 30_000L),
) {
    init {
        require(retryDelaysMs.all { it >= 0L }) {
            "Retry delays cannot be negative"
        }
    }

    enum class Phase {
        QUEUED,
        SYNCING,
        SYNCED,
        FAILED,
    }

    data class State(
        val phase: Phase,
        val failure: SyncFailureKind? = null,
        val retryScheduled: Boolean = false,
        /**
         * Per collection, advanced on every published update. Phase
         * alone cannot tell two SYNCED completions apart when QUEUED
         * and SYNCING were conflated away before a collector ran.
         */
        val sequence: Long = 0,
        /**
         * #877: a payment asked for the round now queued or running, or
         * for a follow-up round requested behind the round now running.
         * It stays set from the moment the payment hint arrives until
         * the payment's round ends, so it does not depend on a collector
         * seeing every intermediate phase.
         */
        val paymentOutstanding: Boolean = false,
    )

    private class Entry {
        var requested = false
        var running = false
        var retryIndex = 0
        /** #877: the round queued or running now was asked for by a payment. */
        var roundPayment = false
        /** #877: a follow-up round requested behind the running round includes a payment. */
        var followUpPayment = false
    }

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private val mutableStates = MutableStateFlow<Map<String, State>>(emptyMap())

    /**
     * Latest state by exact collection id. No address, transaction, or
     * endpoint data is exposed. Receive/Send use QUEUED and SYNCING as
     * invalidation boundaries and only SYNCED as successful completion.
     */
    val states: StateFlow<Map<String, State>> = mutableStates.asStateFlow()

    /** Requests the authoritative collection refresh for an inbound payment. */
    fun request(collectionIds: Collection<String>) {
        request(collectionIds, payment = true)
    }

    /**
     * #877: requests the same refresh for a view trigger, such as
     * opening Receive or picking a key on Send. It is not a payment, so
     * it does not mark the round as payment-originated. A payment that
     * joins the same round still marks it.
     */
    fun requestViewRefresh(collectionIds: Collection<String>) {
        request(collectionIds, payment = false)
    }

    private fun request(collectionIds: Collection<String>, payment: Boolean) {
        val ids = collectionIds
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        if (ids.isEmpty()) return

        ids.forEach { id ->
            synchronized(lock) {
                val entry = entries.getOrPut(id) { Entry() }
                val before = mutableStates.value[id]
                val wasOutstanding = before?.paymentOutstanding == true
                // #877: record where this request belongs. While a round
                // is syncing, a new request becomes the follow-up round.
                // Otherwise the request joins the round queued to start,
                // the retry waiting after a failure, or starts a new one.
                if (!entry.running) {
                    entry.roundPayment = payment
                    entry.followUpPayment = false
                } else if (before?.phase == Phase.SYNCING) {
                    if (payment) entry.followUpPayment = true
                } else if (payment) {
                    entry.roundPayment = true
                }
                entry.requested = true
                if (before?.phase != Phase.SYNCING) {
                    publishLocked(id, State(Phase.QUEUED))
                } else if (paymentOutstandingLocked(id, Phase.SYNCING) != wasOutstanding) {
                    // Publish again so a payment that arrives mid-round is
                    // seen straight away, while its follow-up is pending.
                    publishLocked(id, before)
                }
                if (!entry.running) {
                    entry.running = true
                    entry.retryIndex = 0
                    // Register state and the running flag before allowing an
                    // immediate dispatcher to execute the worker.
                    scope.launch(start = CoroutineStart.LAZY) {
                        runCollection(id, entry)
                    }.start()
                }
            }
        }
    }

    private suspend fun runCollection(id: String, entry: Entry) {
        var retryFromTimer = false
        try {
            while (currentCoroutineContext().isActive) {
                val shouldRun = synchronized(lock) {
                    if (!entry.requested) {
                        entry.running = false
                        entry.retryIndex = 0
                        false
                    } else {
                        entry.requested = false
                        if (!retryFromTimer) entry.retryIndex = 0
                        // #877: a request that arrived after this round
                        // was queued belongs to a later round only if it
                        // arrived while this round was syncing.
                        entry.followUpPayment = false
                        publishLocked(id, State(Phase.SYNCING))
                        true
                    }
                }
                if (!shouldRun) return
                retryFromTimer = false

                val result = attempt(id)
                if (result == null) {
                    // The key was cleared mid-fetch. The session already
                    // holds the pending refresh. Do not burn retries.
                    synchronized(lock) {
                        entry.requested = false
                        entry.retryIndex = 0
                        entry.roundPayment = false
                        entry.followUpPayment = false
                        publishLocked(id, State(Phase.FAILED, retryScheduled = false))
                    }
                    return
                }
                if (result is CollectionTxSyncResult.Fetched ||
                    result is CollectionTxSyncResult.ProvenEmpty
                ) {
                    synchronized(lock) {
                        entry.retryIndex = 0
                        // #877: this round proved the state after any
                        // payment it carried. Only a payment follow-up
                        // requested behind it stays outstanding.
                        entry.roundPayment = entry.requested && entry.followUpPayment
                        entry.followUpPayment = false
                        publishLocked(id, State(Phase.SYNCED))
                    }
                    continue
                }

                val failure =
                    (result as CollectionTxSyncResult.Indeterminate).kind
                val nextDelay = synchronized(lock) {
                    if (entry.requested) {
                        // A fresh hint starts a fresh bounded retry budget.
                        entry.retryIndex = 0
                        // #877: a failed payment round has not proved the
                        // post-payment state, so a follow-up queued behind
                        // it still counts as a payment check.
                        entry.roundPayment = entry.roundPayment || entry.followUpPayment
                        entry.followUpPayment = false
                        publishLocked(id, State(Phase.QUEUED))
                        null
                    } else if (entry.retryIndex < retryDelaysMs.size) {
                        val delayMs = retryDelaysMs[entry.retryIndex]
                        entry.retryIndex += 1
                        publishLocked(
                            id,
                            State(
                                phase = Phase.FAILED,
                                failure = failure,
                                retryScheduled = true,
                            ),
                        )
                        delayMs
                    } else {
                        entry.retryIndex = 0
                        entry.roundPayment = false
                        entry.followUpPayment = false
                        publishLocked(
                            id,
                            State(
                                phase = Phase.FAILED,
                                failure = failure,
                            ),
                        )
                        null
                    }
                }

                if (nextDelay == null) {
                    if (synchronized(lock) { entry.requested }) continue
                    // The next loop releases the idle worker unless another
                    // hint arrived before it reacquired the lock.
                    continue
                }

                Timber.w(
                    "Inbound refresh retry: collection=%s kind=%s delay=%d",
                    id,
                    failure,
                    nextDelay,
                )
                delay(nextDelay)

                // Timeout-driven retry. An inbound hint received during the
                // wait is already marked requested and is handled by the same
                // next iteration without creating another worker.
                synchronized(lock) {
                    if (!entry.requested) {
                        entry.requested = true
                        retryFromTimer = true
                    }
                }
            }
        } finally {
            synchronized(lock) {
                entry.running = false
                entry.requested = false
                entry.retryIndex = 0
                entry.roundPayment = false
                entry.followUpPayment = false
            }
        }
    }

    private suspend fun attempt(id: String): CollectionTxSyncResult? {
        return try {
            if (!awaitReady()) {
                CollectionTxSyncResult.Indeterminate(SyncFailureKind.TRANSPORT)
            } else {
                refresh(id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.samourai.sentinel.core.access.PayloadLockedException) {
            com.samourai.sentinel.core.access.AccessFactory.getInstance(null)
                .payloadSession.noteRefreshPending()
            null
        } catch (e: Exception) {
            // Do not retain or log endpoint-bearing transport messages.
            CollectionTxSyncResult.Indeterminate(syncFailureKind(e))
        }
    }

    private fun paymentOutstandingLocked(id: String, phase: Phase): Boolean {
        val entry = entries[id] ?: return false
        return when (phase) {
            Phase.QUEUED, Phase.SYNCING -> entry.roundPayment || entry.followUpPayment
            // Between a finished round and its follow-up, a payment
            // follow-up already requested stays outstanding.
            Phase.SYNCED -> entry.requested && entry.roundPayment
            Phase.FAILED -> false
        }
    }

    private fun publishLocked(id: String, state: State) {
        val sequence = (mutableStates.value[id]?.sequence ?: 0L) + 1L
        val outstanding = paymentOutstandingLocked(id, state.phase)
        mutableStates.value = mutableStates.value +
            (id to state.copy(sequence = sequence, paymentOutstanding = outstanding))
    }
}
