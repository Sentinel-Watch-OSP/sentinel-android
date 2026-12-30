package com.samourai.sentinel.ui.collectionDetails.send

import java.util.Collections
import java.util.WeakHashMap

/**
 * #729: the fresh own addresses other open Send screens are about to
 * pay. Each screen's form registers one [Holder]; its [Holder.address]
 * is read live, so nothing has to be released: a screen that clears or
 * changes To, or is cleared itself ([unregister]), stops holding the
 * address by itself. A broadcast hands the address over to the
 * recently-paid list.
 *
 * The fresh-address walk skips whatever the other holders hold, so two
 * screens composing at the same moment do not land on the same address.
 * In memory only, nothing is persisted, and it never blocks anything:
 * it only moves a walk on to the next index.
 */
internal object OwnAddressReservations {

    internal class Holder(val address: () -> String?)

    private val holders: MutableSet<Holder> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Holder, Boolean>())
    )

    /** Held weakly: keep the returned holder in the owner for as long as it should count. */
    fun register(address: () -> String?): Holder = Holder(address).also { holders.add(it) }

    fun unregister(holder: Holder) {
        holders.remove(holder)
    }

    /** What every holder except [self] holds right now. */
    fun heldByOthers(self: Holder?): Set<String> {
        val snapshot = synchronized(holders) { holders.toList() }
        return snapshot.asSequence()
            .filter { it !== self }
            .mapNotNull { it.address() }
            .filter { it.isNotEmpty() }
            .toSet()
    }
}
