package com.samourai.sentinel.electrum

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepScanTest {

    /** A wallet: for each chain, the txids at each used index. */
    private class FakeWallet(val used: Map<Int, Map<Int, List<String>>>) {
        val batches = mutableListOf<List<String>>()
        var tooLargeAbove = Int.MAX_VALUE

        fun hashAt(chain: Int, index: Int) = "$chain/$index"

        suspend fun histories(hashes: List<String>): List<List<String>> {
            batches += hashes
            if (hashes.size > tooLargeAbove) throw ElectrumReplyTooLarge(0)
            return hashes.map { hash ->
                val (chain, index) = hash.split('/').map { it.toInt() }
                used[chain]?.get(index).orEmpty()
            }
        }
    }

    private fun scan(
        wallet: FakeWallet,
        gap: Int,
        batchSize: Int = 50,
        maxIndex: Int = 9_999,
        onProgress: (DeepScanProgress) -> Unit = {},
    ) = runBlocking {
        deepScan(gap, batchSize, maxIndex, wallet::hashAt, wallet::histories, onProgress)
    }

    @Test
    fun `an empty wallet checks one gap per chain`() {
        val result = scan(FakeWallet(emptyMap()), gap = 20)
        assertEquals(ChainScan(0, 20, -1, 0, false), result.receive)
        assertEquals(ChainScan(1, 20, -1, 0, false), result.change)
        assertEquals(0, result.transactions)
    }

    @Test
    fun `a used address past the gap is missed with a small gap and found with a larger one`() {
        val wallet = mapOf(0 to mapOf(0 to listOf("a"), 3 to listOf("b"), 12 to listOf("c")))

        val small = scan(FakeWallet(wallet), gap = 5)
        assertEquals(ChainScan(0, 9, 3, 2, false), small.receive)
        assertEquals(2, small.transactions)

        val large = scan(FakeWallet(wallet), gap = 10)
        assertEquals(ChainScan(0, 23, 12, 3, false), large.receive)
        assertEquals(3, large.transactions)
    }

    @Test
    fun `the gap extends as used addresses are found, across batches`() {
        val wallet = FakeWallet(mapOf(1 to (0..200 step 7).associateWith { listOf("t$it") }))
        val result = scan(wallet, gap = 10, batchSize = 4)
        assertEquals(196, result.change.highestUsed)
        assertEquals(207, result.change.checked)
        assertEquals(29, result.change.usedAddresses)
        assertTrue(wallet.batches.all { it.size <= 4 })
    }

    @Test
    fun `stops at the cap and says so`() {
        val result = scan(FakeWallet(mapOf(0 to mapOf(5 to listOf("a")))), gap = 100, maxIndex = 9)
        assertEquals(ChainScan(0, 10, 5, 1, true), result.receive)
        assertEquals(ChainScan(1, 10, -1, 0, true), result.change)
    }

    @Test
    fun `a gap that ends exactly at the cap has not hit it`() {
        val result = scan(FakeWallet(emptyMap()), gap = 5, maxIndex = 4)
        assertEquals(ChainScan(0, 5, -1, 0, false), result.receive)
    }

    @Test
    fun `a transaction on both chains counts once`() {
        val wallet = mapOf(0 to mapOf(0 to listOf("spend", "fund")), 1 to mapOf(0 to listOf("spend")))
        assertEquals(2, scan(FakeWallet(wallet), gap = 3).transactions)
    }

    @Test
    fun `a batch too large is retried in halves`() {
        val wallet = FakeWallet(mapOf(0 to mapOf(6 to listOf("a"))))
        wallet.tooLargeAbove = 3
        val result = scan(wallet, gap = 10, batchSize = 10)
        assertEquals(ChainScan(0, 17, 6, 1, false), result.receive)
        val asked = wallet.batches.filter { it.size <= 3 }.flatten().filter { it.startsWith("0/") }
        assertEquals((0 until 17).map { "0/$it" }, asked)
    }

    @Test
    fun `one address too large fails the scan`() {
        val wallet = FakeWallet(emptyMap())
        wallet.tooLargeAbove = 0
        assertThrows(ElectrumReplyTooLarge::class.java) { scan(wallet, gap = 4) }
    }

    @Test
    fun `a reply with the wrong count is a protocol error`() {
        assertThrows(ElectrumProtocolException::class.java) {
            runBlocking { deepScan(5, 5, 100, { c, i -> "$c/$i" }, { listOf(emptyList()) }) }
        }
    }

    @Test
    fun `progress is reported after every batch`() {
        val steps = mutableListOf<DeepScanProgress>()
        scan(FakeWallet(mapOf(0 to mapOf(1 to listOf("a")))), gap = 4, batchSize = 2) { steps += it }
        assertEquals(
            listOf(
                DeepScanProgress(0, 2, 1, 1),
                DeepScanProgress(0, 4, 1, 1),
                DeepScanProgress(0, 6, 1, 1),
                DeepScanProgress(1, 2, -1, 1),
                DeepScanProgress(1, 4, -1, 1),
            ),
            steps
        )
    }

    @Test
    fun `bad arguments are refused`() {
        listOf(Triple(0, 1, 1), Triple(1, 0, 1), Triple(1, 1, -1)).forEach { (gap, batch, max) ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { deepScan(gap, batch, max, { _, _ -> "" }, { emptyList() }) }
            }
        }
    }
}
