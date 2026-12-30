package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gap probe limits and housekeeping: the per-chain cap on kept found
 * addresses, the early stop on a mostly used batch, forgetting found
 * addresses, and pruning against the written collections. Dummy key
 * strings only.
 */
class FoundBeyondLimitsTest {

    private val deriver = AddressDeriver { chain, index -> "tb1qfake${chain}x$index" }

    private fun used(chain: Int, vararg indexes: Int) =
        indexes.map { UsedAddress(chain, it, "tb1qfake${chain}x$it", null) }

    private fun entry(collection: String, pub: String, chain: Int, index: Int) =
        FoundBeyondAddress(collection, pub, chain, index, "tb1q${collection}${pub}${chain}x$index", 1)

    // --- cap ---------------------------------------------------------------

    @Test
    fun `mergeFound keeps at most the cap per chain, lowest indexes first`() {
        val found = used(CHAIN_RECEIVE, 9, 3, 7, 5, 1) + used(CHAIN_CHANGE, 4, 2)
        val merged = mergeFound(emptyList(), "c", "k", found, 1, maxPerChain = 3)

        assertEquals(listOf(1, 3, 5), merged.filter { it.chain == CHAIN_RECEIVE }.map { it.index })
        assertEquals(listOf(2, 4), merged.filter { it.chain == CHAIN_CHANGE }.map { it.index })
        assertEquals(2, notKept(merged, "c", found))
    }

    @Test
    fun `the cap counts entries already kept for the same account only`() {
        val existing = mergeFound(emptyList(), "c", "k", used(CHAIN_RECEIVE, 1, 2), 1, maxPerChain = 3)
        val other = mergeFound(existing, "c", "other", used(CHAIN_RECEIVE, 50, 51, 52), 1, maxPerChain = 3)

        val next = mergeFound(other, "c", "k", used(CHAIN_RECEIVE, 2, 10, 11), 2, maxPerChain = 3)

        assertEquals(listOf(1, 2, 10), next.filter { it.pubKey == "k" }.map { it.index })
        assertEquals(3, next.count { it.pubKey == "other" })
    }

    @Test
    fun `the default cap is two requests per chain`() {
        assertEquals(2 * GapProbeConfig.CHUNK_SIZE, GapProbeConfig.MAX_FOUND_PER_CHAIN)
        val many = used(CHAIN_RECEIVE, *IntArray(GapProbeConfig.MAX_FOUND_PER_CHAIN + 50) { it })
        val merged = mergeFound(emptyList(), "c", "k", many, 1)
        assertEquals(GapProbeConfig.MAX_FOUND_PER_CHAIN, merged.size)
        assertEquals(GapProbeConfig.MAX_FOUND_PER_CHAIN - 1, merged.maxOf { it.index })
    }

    // --- early stop --------------------------------------------------------

    @Test
    fun `implausible means more than half of a batch of at least the minimum`() {
        assertFalse(isImplausibleBatch(150, 75))
        assertTrue(isImplausibleBatch(150, 76))
        assertFalse(isImplausibleBatch(GapProbeConfig.IMPLAUSIBLE_MIN_BATCH - 1, GapProbeConfig.IMPLAUSIBLE_MIN_BATCH - 1))
        assertTrue(isImplausibleBatch(GapProbeConfig.IMPLAUSIBLE_MIN_BATCH, GapProbeConfig.IMPLAUSIBLE_MIN_BATCH))
    }

    @Test
    fun `a source that says everything is used stops the probe after the first batch`() = runTest {
        var requests = 0
        val everythingUsed = GapProbeSource { a -> requests++; a.associateWith { AddressActivity(true) } }
        val run = GapProbeRun(
            listOf(probeWindow(CHAIN_RECEIVE, 0, 1000), probeWindow(CHAIN_CHANGE, 0, 1000)),
            deriver,
            everythingUsed,
            chunkSize = 150,
        )

        val result = run.run()

        assertEquals(GapProbeStatus.IMPLAUSIBLE, result.status)
        assertEquals(1, requests)
        assertEquals(150, result.asked)
        assertTrue(result.isPartial)
    }

    @Test
    fun `a scattering of used addresses runs to the end`() = runTest {
        val scattered = (0 until 1000 step 10).map { "tb1qfake0x$it" }.toSet()
        val source = GapProbeSource { a -> a.associateWith { AddressActivity(it in scattered) } }
        val result = GapProbeRun(
            listOf(probeWindow(CHAIN_RECEIVE, 0, 1000), probeWindow(CHAIN_CHANGE, 0, 1000)),
            deriver,
            source,
        ).run()

        assertEquals(GapProbeStatus.COMPLETE, result.status)
        assertEquals(100, result.used.size)
    }

    // --- forget and prune --------------------------------------------------

    @Test
    fun `forgetFound drops the chosen keys of one collection only`() {
        val all = listOf(entry("c", "a", 0, 30), entry("c", "b", 0, 31), entry("d", "a", 0, 32))

        assertEquals(listOf(entry("c", "b", 0, 31), entry("d", "a", 0, 32)), forgetFound(all, "c", setOf("a")))
        assertEquals(listOf(entry("d", "a", 0, 32)), forgetFound(all, "c", null))
    }

    @Test
    fun `pruneFoundTo drops deleted collections and removed keys`() {
        val keep = PubKeyCollection(id = "c", pubs = arrayListOf(PubKeyModel("a", "A", AddressTypes.BIP84, account_index = 5, change_index = 5)))
        val all = listOf(
            entry("c", "a", 0, 30),
            entry("c", "a", 0, 2), // covered: Dojo's next receive index is 5
            entry("c", "removed", 0, 31),
            entry("gone", "a", 0, 32),
        )

        assertEquals(listOf(entry("c", "a", 0, 30)), pruneFoundTo(all, listOf(keep)))
        assertEquals(emptyList<FoundBeyondAddress>(), pruneFoundTo(all, emptyList()))
    }
}
