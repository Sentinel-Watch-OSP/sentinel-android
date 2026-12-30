package com.samourai.sentinel.data.repository

import androidx.annotation.VisibleForTesting
import com.samourai.sentinel.core.SentinelState
import java.util.concurrent.ConcurrentHashMap

/**
 * Why one collection's sync did not land.
 *
 * Transport: the Dojo host never answered (socket, SOCKS, timeout).
 * Dojo: the host answered with an error, a non-2xx, or an unusable body.
 * Oversize: the host answered and the body was over the socket cap.
 * Local: a gate miss or bookkeeping, with no Dojo verdict for that collection.
 */
internal enum class SyncFailureKind {
    TRANSPORT,
    DOJO,
    LOCAL,
    OVERSIZE,
}

/**
 * Pubs whose last sync failed. Send hides their kept UTXOs until that
 * pub's next successful sync clears the mark. A pairing change clears
 * every mark: the failure belonged to the Dojo that was just removed.
 */
internal object PubSyncHealth {
    /**
     * #729: which network the active wallet is on. Every mark is kept
     * under the key AND the network, so a mark made on one network can
     * never speak for the same key string on the other.
     */
    @VisibleForTesting
    @Volatile
    internal var isTestnet: () -> Boolean = { SentinelState.isTestNet() }

    private fun slot(pubKey: String): String = (if (isTestnet()) "t:" else "m:") + pubKey

    private val failed = ConcurrentHashMap<String, SyncFailureKind>()

    /**
     * #729: pubs whose Dojo answer was applied since this process
     * started, with the time it was applied (in memory only, nothing
     * is persisted). Together with [failed] this is what Send reads to
     * say whether an address can be confirmed unused: a pub that has
     * not synced since launch has only the last session's data.
     */
    private val syncedAt = ConcurrentHashMap<String, Long>()

    /** #729: pubs whose last applied answer did not carry all of their history. */
    private val incomplete: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun markFailed(pubKey: String, kind: SyncFailureKind) {
        if (pubKey.isEmpty()) return
        failed[slot(pubKey)] = kind
    }

    fun clear(pubKey: String) {
        if (pubKey.isEmpty()) return
        failed.remove(slot(pubKey))
    }

    /**
     * #729: [pubKey]'s Dojo answer was applied at [atMillis]. [incompleteHistory]
     * is true when the history walk lost a page or hit the row cap.
     */
    fun markSynced(pubKey: String, atMillis: Long, incompleteHistory: Boolean) {
        if (pubKey.isEmpty()) return
        val key = slot(pubKey)
        syncedAt[key] = atMillis
        if (incompleteHistory) incomplete.add(key) else incomplete.remove(key)
    }

    /**
     * #729: a round applied [pubKey]'s answer but did not prove the
     * collection's outcome (Indeterminate, or a save that threw). The
     * stored history was not refreshed to match, so the key reads as
     * incomplete until a proven round replaces the mark. Its last
     * synced time is left as it was.
     */
    fun markUnconfirmed(pubKey: String) {
        if (pubKey.isEmpty()) return
        incomplete.add(slot(pubKey))
    }

    /** #729: when [pubKey] last synced in this process, or null if it has not. */
    fun syncedAtMillis(pubKey: String): Long? = syncedAt[slot(pubKey)]

    /** #729: true when [pubKey]'s last applied answer was missing part of its history. */
    fun hasIncompleteHistory(pubKey: String): Boolean = incomplete.contains(slot(pubKey))

    fun clearAll() {
        failed.clear()
        // A pairing change: what this process synced came from the Dojo
        // that was just removed, so it confirms nothing about the new one.
        syncedAt.clear()
        incomplete.clear()
    }

    fun isHidden(pubKey: String): Boolean = pubKey.isNotEmpty() && failed.containsKey(slot(pubKey))

    fun kindOf(pubKey: String): SyncFailureKind? = failed[slot(pubKey)]
}

internal fun combineSyncFailures(kinds: List<SyncFailureKind>): SyncFailureKind = when {
    kinds.isEmpty() -> SyncFailureKind.LOCAL
    kinds.all { it == SyncFailureKind.TRANSPORT } -> SyncFailureKind.TRANSPORT
    kinds.all { it == SyncFailureKind.DOJO } -> SyncFailureKind.DOJO
    kinds.all { it == SyncFailureKind.LOCAL } -> SyncFailureKind.LOCAL
    kinds.all { it == SyncFailureKind.OVERSIZE } -> SyncFailureKind.OVERSIZE
    kinds.any { it == SyncFailureKind.DOJO } -> SyncFailureKind.DOJO
    kinds.any { it == SyncFailureKind.TRANSPORT } -> SyncFailureKind.TRANSPORT
    else -> SyncFailureKind.LOCAL
}
