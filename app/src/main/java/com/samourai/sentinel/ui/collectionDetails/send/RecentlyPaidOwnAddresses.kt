package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.SentinelState
import kotlinx.coroutines.CancellationException
import org.bitcoinj.core.NetworkParameters

/**
 * The addresses a transaction broadcast from this app just paid, held
 * in memory until a picker walk sees them in that collection's synced
 * history, or until the process dies.
 *
 * The gap it closes. The fresh-address walk (the "Send to my wallet"
 * picker, #635) treats an address as used when the synced history
 * pays it, or when a handed-out label marks it. A self-transfer to a
 * fresh own address, once broadcast, is neither until the Dojo syncs
 * again: the Broadcast screen starts no sync, and a compose label
 * typed for an own pick is deliberately not a handed-out mark (#729,
 * so a label never moves the receive index). Until that sync the
 * picker offered the very same address again.
 *
 * What it holds. Only the output scripts of a transaction the node
 * accepted or may already have (a confirmed success, an "already
 * known" reply, or a timed-out push), filled by
 * [com.samourai.sentinel.ui.broadcast.BroadcastCompletion] and by
 * nothing else. Every output is recorded, not only the ones the
 * wallet recognises: a recorded script is only ever consulted for an
 * address the walk derived from the wallet's own keys, so a script
 * that is not ours is never read, and recording needs no collection
 * scan on the Broadcast screen (a scan that failed there would leave
 * the gap open; recording everything fails towards "used").
 *
 * What it is not. Not persisted: it dies with the process, by which
 * time the app has started and synced (and a wallet that was closed or
 * locked keeps nothing the chain does not already show: these are
 * public output scripts, no keys, labels or amounts). A wallet wipe
 * and a network switch clear it in this process; a lock does not. It
 * never advances a stored counter and never writes a label, so the
 * stored receive index and the own-compose label origin are untouched.
 *
 * Network. Entries are keyed by network (mainnet or testnet, the same
 * names the label store uses), so a switch never lets a script from
 * one network mark an address on the other.
 *
 * Redundant entries. A walk prunes an entry once that collection's
 * synced history shows the script ([pruneSeen]). There is no hook at
 * sync completion; pruning happens during the picker walk that reads
 * the history. That is harmless (the walk skips such an address
 * anyway, history first). Scripts that pay an outside address are
 * never seen in that history and leave only when the set hits
 * [MAX_ENTRIES] (oldest first) or the process restarts (or a wipe
 * or network switch clears it). Dropping an entry early can only
 * re-open the old gap for that address, never mark an unused one as
 * used for good.
 *
 * Reuse. Callers ask per script ([contains]) or per address
 * ([containsAddress]), so a swap to a fresh address (#729 item 3) and
 * a batched transaction (#722, several outputs per broadcast) use the
 * same list: a broadcast records every output at once, and a walk for
 * a second output sees the first one's address.
 */
internal object RecentlyPaidOwnAddresses {

    /** The most scripts held; past this the oldest are dropped first. */
    const val MAX_ENTRIES = 2048

    private val entries = LinkedHashMap<String, ByteArray>()

    private fun keyOf(network: String, script: ByteArray) = "$network|${ownScriptKey(script)}"

    /** The name this list uses for the active network (the label store's names). */
    fun activeNetwork(): String = networkName(SentinelState.isTestNet())

    /** The name this list uses for a network. */
    fun networkName(isTestnet: Boolean): String = if (isTestnet) "testnet" else "mainnet"

    /**
     * The Broadcast screen's hook, called after a push the node
     * accepted, already has, or may have accepted (a timeout), paying
     * [outputScripts] on the active network.
     */
    fun recordBroadcast(outputScripts: Collection<ByteArray>) {
        record(activeNetwork(), outputScripts)
    }

    /** Remember every script in [scripts] as paid on [network]; the newest are kept. */
    @Synchronized
    fun record(network: String, scripts: Collection<ByteArray>) {
        for (script in scripts) {
            val key = keyOf(network, script)
            entries.remove(key)
            entries[key] = script.copyOf()
        }
        val over = entries.size - MAX_ENTRIES
        if (over > 0) {
            val doomed = entries.keys.take(over)
            doomed.forEach { entries.remove(it) }
        }
    }

    /** True when [script] was paid by a broadcast on [network] and is still held. */
    @Synchronized
    fun contains(network: String, script: ByteArray): Boolean =
        entries.containsKey(keyOf(network, script))

    /**
     * True when [address] pays a held script on [network]. Compared as
     * scripts, so bech32 case and encoding quirks cannot hide a hit.
     * An address that has no script reads as not held (the walk's own
     * byte-for-byte check refuses such an address anyway).
     */
    fun containsAddress(network: String, address: String, params: NetworkParameters): Boolean {
        val script = try {
            scriptForAddress(address, params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        return contains(network, script)
    }

    /** Drop the held scripts on [network] for which [isSeen] says the history now shows them. */
    fun pruneSeen(network: String, isSeen: (ByteArray) -> Boolean) {
        val candidates = synchronized(this) {
            entries.entries.filter { it.key.startsWith("$network|") }.map { it.key to it.value }
        }
        val seen = candidates.filter { (_, script) -> isSeen(script) }.map { it.first }
        if (seen.isEmpty()) return
        synchronized(this) { seen.forEach { entries.remove(it) } }
    }

    @Synchronized
    fun size(): Int = entries.size

    /** Forget everything, as a process restart, a wallet wipe, or a network switch does. */
    @Synchronized
    fun reset() {
        entries.clear()
    }
}
