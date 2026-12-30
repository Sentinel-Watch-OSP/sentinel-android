package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.data.repository.LabelRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * #729 (#644 follow-up): the label typed beside To is held in memory
 * while its review is open and written only when a transaction paying
 * that address is actually broadcast.
 *
 * Why broadcast. Sentinel never signs: the review hands an unsigned
 * PSBT to a signer, and the signed transaction comes back through the
 * Broadcast screen (a PSBT is refused there, only the signed raw
 * transaction is accepted). A broadcast the node accepted is the one
 * point at which the app knows the payment left the wallet. Opening
 * the review, showing the QR, copying, sharing or saving the PSBT
 * commit nothing: the user may still walk away. Backing out of the
 * review, cancelling it, editing the form, switching account,
 * dismissing the screen and process death all leave nothing behind,
 * because the entry lives only in this process and dies with the
 * review ([disarm]).
 *
 * The write itself is [commitOnBroadcast], called by the Broadcast
 * screen after a successful broadcast. It writes only when one of the
 * broadcast transaction's outputs pays the armed script, so an
 * unrelated broadcast while a review is open leaves the entry armed.
 */
internal object PendingDestinationLabel {

    /**
     * One typed label for one reviewed destination. [ownCompose] is
     * true for a verified own-collection pick (written without marking
     * the receive address as handed out, see
     * [LabelRepository.setOwnComposeAddrLabel]) and false for a typed
     * external address ([LabelRepository.setAddrLabel]).
     */
    class Entry(
        val address: String,
        val script: ByteArray,
        val label: String,
        val ownCompose: Boolean,
    )

    private class Armed(owner: Any, val entry: Entry) {
        val owner = WeakReference(owner)
    }

    private var armed: Armed? = null

    /** Hold [entry] for [owner]'s open review, replacing any earlier one. */
    @Synchronized
    fun arm(owner: Any, entry: Entry) {
        armed = Armed(owner, entry)
    }

    /** Drop what [owner] armed. A different owner's entry is left alone. */
    @Synchronized
    fun disarm(owner: Any) {
        val held = armed ?: return
        val heldBy = held.owner.get()
        if (heldBy == null || heldBy === owner) armed = null
    }

    /** What [owner] holds right now, or null. */
    @Synchronized
    fun armedFor(owner: Any): Entry? = armed?.takeIf { it.owner.get() === owner }?.entry

    /** Test hook: forget everything. */
    @Synchronized
    fun reset() {
        armed = null
    }

    /**
     * The entry to write for a broadcast whose outputs pay
     * [outputScripts], removing it; null (and nothing removed) when
     * none of them pays the armed script.
     */
    @Synchronized
    fun claim(outputScripts: List<ByteArray>): Entry? {
        val held = armed ?: return null
        if (outputScripts.none { it.contentEquals(held.entry.script) }) return null
        armed = null
        return held.entry
    }

    /**
     * The Broadcast screen's hook, called after the node accepted a
     * transaction paying [outputScripts]: claim the armed label, if
     * any, and write it on [scope]. Returns the write, or null when
     * there was nothing to write.
     */
    fun commitOnBroadcast(
        outputScripts: List<ByteArray>,
        scope: CoroutineScope,
        labels: LabelRepository,
    ): Job? {
        val entry = claim(outputScripts) ?: return null
        return scope.launch { write(labels, entry) }
    }

    /** Write [entry] through the door its kind uses. */
    suspend fun write(labels: LabelRepository, entry: Entry) {
        if (entry.ownCompose) {
            labels.setOwnComposeAddrLabel(entry.address, entry.label)
        } else {
            labels.setAddrLabel(entry.address, entry.label)
        }
    }
}
