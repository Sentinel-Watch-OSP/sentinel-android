package com.samourai.sentinel.core

/**
 * #702: whether a sync round is in flight, for the whole process.
 *
 * HomeViewModel's rounds stamp this live where they post Syncing and
 * clear it in their finally legs. SendViewModel's block() reads it to
 * stay quiet on a cannot-compose refusal that the running round is
 * about to make stale - the round's own table writes re-run
 * prepareSpend and land the honest verdict once it ends.
 *
 * The DojoReachability shape, minus the listeners: the swallow rule
 * reads at block() time, so there is nothing to subscribe. The
 * volatile covers the clear, which happens on the round's IO thread.
 */
internal object SyncRoundSignal {

    @Volatile
    var isRoundInFlight: Boolean = false
        private set

    /** Stamped where a round posts Syncing - its fetches rewrite the pool. */
    fun begin() {
        isRoundInFlight = true
    }

    /** Stamped in the round's finally - the verdict may speak again. */
    fun end() {
        isRoundInFlight = false
    }
}
