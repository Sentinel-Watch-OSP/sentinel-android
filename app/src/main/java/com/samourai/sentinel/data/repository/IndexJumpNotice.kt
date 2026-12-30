package com.samourai.sentinel.data.repository

import java.util.concurrent.ConcurrentHashMap

/**
 * #769: collections whose receive or change counters advanced by more
 * than the receive gap in one proven round (not counting the first fetch
 * after an import, which is expected to jump).
 *
 * The counters apply at once, so Receive never shows an address the Dojo
 * already reported as used. A restore from seed only searches a limited
 * gap, so the user is told once, on the collection screen, and can
 * widen the gap when restoring. In memory only; a notice names a
 * collection id, never a key or an address.
 */
internal object IndexJumpNotice {
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun record(collectionId: String) {
        if (collectionId.isNotEmpty()) pending.add(collectionId)
    }

    /** True once per recorded jump: the caller shows the notice. */
    fun consume(collectionId: String): Boolean = pending.remove(collectionId)

    fun clearAll() = pending.clear()
}
