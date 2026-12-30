package com.samourai.sentinel.service

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One lead for a Dojo push connection that we refused because the
 * socket origin did not match the paired endpoint.
 *
 * The text is fixed. It names the push connection and carries no
 * token, onion address, or endpoint URL. [reportMismatch] is true only
 * for the first report of an episode, so a reconnect loop does not
 * repeat it. [clear] ends the episode after a matching socket has
 * subscribed, and the next mismatch can be reported again.
 */
internal object DojoPushNotices {
    const val LEAD =
        "Dojo push connection could not start, so payment notifications will not arrive."

    const val LOG =
        "Dojo push connection: socket origin does not match the paired Dojo; token withheld"

    private val announced = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(String?) -> Unit>()

    @Volatile
    var current: String? = null
        private set

    fun addListener(listener: (String?) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun removeListener(listener: (String?) -> Unit) {
        listeners.remove(listener)
    }

    /** @return true only the first time in the current episode */
    fun reportMismatch(): Boolean {
        if (!announced.compareAndSet(false, true)) return false
        current = LEAD
        listeners.forEach { it(LEAD) }
        return true
    }

    fun clear() {
        if (!announced.compareAndSet(true, false)) return
        current = null
        listeners.forEach { it(null) }
    }
}
