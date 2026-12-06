package com.samourai.sentinel.electrum

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** What a deep scan found on one chain (0 receive, 1 change). */
data class ChainScan(
    val chain: Int,
    /** Addresses looked up, from index 0. */
    val checked: Int,
    /** Highest index with any history, or -1 when none has. */
    val highestUsed: Int,
    /** How many addresses had any history. */
    val usedAddresses: Int,
    /** The scan stopped at the per-chain cap with its gap not yet seen. */
    val hitCap: Boolean,
)

data class DeepScanResult(
    val receive: ChainScan,
    val change: ChainScan,
    /** Distinct transactions across both chains. */
    val transactions: Int,
)

/** Reported after every batch. */
data class DeepScanProgress(
    val chain: Int,
    val checked: Int,
    val highestUsed: Int,
    val transactions: Int,
)

/**
 * Walks the receive chain, then the change chain, the way a wallet restore
 * does: from index 0 until [gap] unused addresses in a row follow the last
 * used one, or [maxIndex] is reached. Unlike a Dojo restore, the gap is the
 * caller's choice.
 *
 * [scriptHashAt] gives the Electrum script hash of an address; [histories]
 * looks up a batch of them and returns, for each, the txids in its history.
 * A batch that comes back too large is retried in halves, down to one
 * address; one address too large still fails the scan.
 */
suspend fun deepScan(
    gap: Int,
    batchSize: Int,
    maxIndex: Int,
    scriptHashAt: (chain: Int, index: Int) -> String,
    histories: suspend (scriptHashes: List<String>) -> List<List<String>>,
    onProgress: (DeepScanProgress) -> Unit = {},
): DeepScanResult {
    require(gap >= 1) { "gap must be at least 1" }
    require(batchSize >= 1) { "batchSize must be at least 1" }
    require(maxIndex >= 0) { "maxIndex must not be negative" }

    val txids = HashSet<String>()

    suspend fun lookUp(hashes: List<String>): List<List<String>> = try {
        histories(hashes)
    } catch (e: ElectrumReplyTooLarge) {
        if (hashes.size == 1) throw e
        val half = hashes.size / 2
        lookUp(hashes.subList(0, half)) + lookUp(hashes.subList(half, hashes.size))
    }

    suspend fun scanChain(chain: Int): ChainScan {
        var highestUsed = -1
        var used = 0
        var next = 0
        while (true) {
            val last = minOf(highestUsed + gap, maxIndex)
            if (next > last) break
            currentCoroutineContext().ensureActive()
            val end = minOf(next + batchSize - 1, last)
            val indices = (next..end).toList()
            val results = lookUp(indices.map { scriptHashAt(chain, it) })
            if (results.size != indices.size) {
                throw ElectrumProtocolException("Expected ${indices.size} histories, got ${results.size}")
            }
            results.forEachIndexed { i, history ->
                if (history.isNotEmpty()) {
                    used++
                    highestUsed = maxOf(highestUsed, indices[i])
                    txids.addAll(history)
                }
            }
            next = end + 1
            onProgress(DeepScanProgress(chain, next, highestUsed, txids.size))
        }
        val hitCap = next > maxIndex && highestUsed + gap > maxIndex
        return ChainScan(chain, next, highestUsed, used, hitCap)
    }

    val receive = scanChain(0)
    val change = scanChain(1)
    return DeepScanResult(receive, change, txids.size)
}
