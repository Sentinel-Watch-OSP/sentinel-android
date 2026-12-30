package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bitcoinj.params.TestNet3Params
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gap probe: ranges, batching, derivation, aggregation, cancel and
 * partial results. Transport-free: a fake source stands in for the Dojo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GapProbeTest {

    private val params = TestNet3Params.get()

    // Testnet keys of the BIP39 test mnemonic "abandon ... about",
    // account 0. Expected addresses were derived independently (embit).
    private val tpub = "tpubDC5FSnBiZDMmhiuCmWAYsLwgLYrrT9rAqvTySfuCCrgsWz8wxMXUS9Tb9iVMvcRbvFcAHGkMD5Kx8koh4GquNGNTfohfk7pgjhaPCdXpoba"
    private val upub = "upub5EFU65HtV5TeiSHmZZm7FUffBGy8UKeqp7vw43jYbvZPpoVsgU93oac7Wk3u6moKegAEWtGNF8DehrnHtv21XXEMYRUocHqguyjknFHYfgY"
    private val vpub = "vpub5Y6cjg78GGuNLsaPhmYsiw4gYX3HoQiRBiSwDaBXKUafCt9bNwWQiitDk5VZ5BVxYnQdwoTyXSs2JHRPAgjAvtbBrf8ZhDYe2jWAqvZVnsc"

    /** Synthetic addresses so runner tests need no EC math. */
    private val fakeDeriver = AddressDeriver { chain, index -> "tb1qfake${chain}x$index" }

    private fun windows(receiveNext: Int, changeNext: Int, lookahead: Int) = listOf(
        probeWindow(CHAIN_RECEIVE, receiveNext, lookahead),
        probeWindow(CHAIN_CHANGE, changeNext, lookahead),
    )

    // --- ranges -----------------------------------------------------------

    @Test
    fun `window starts at the Dojo's next index and runs LOOKAHEAD`() {
        val pub = PubKeyModel(vpub, "x", AddressTypes.BIP84, change_index = 37, account_index = 512)
        val w = probeWindows(pub)
        assertEquals(ProbeWindow(CHAIN_RECEIVE, 512, 512 + GapProbeConfig.LOOKAHEAD), w[0])
        assertEquals(ProbeWindow(CHAIN_CHANGE, 37, 37 + GapProbeConfig.LOOKAHEAD), w[1])
        assertEquals(1000, GapProbeConfig.LOOKAHEAD)
    }

    @Test
    fun `negative next index starts at zero and the end stays non-hardened`() {
        assertEquals(ProbeWindow(0, 0, 1000), probeWindow(0, -5, 1000))
        val top = probeWindow(1, Int.MAX_VALUE - 10, 1000)
        assertEquals(Int.MAX_VALUE, top.endExclusive)
        assertEquals(10, top.size)
    }

    @Test
    fun `only account keys are probeable`() {
        assertTrue(isProbeable(PubKeyModel(tpub, "a", AddressTypes.BIP44)))
        assertTrue(isProbeable(PubKeyModel(upub, "b", AddressTypes.BIP49)))
        assertTrue(isProbeable(PubKeyModel(vpub, "c", AddressTypes.BIP84)))
        assertFalse(isProbeable(PubKeyModel("tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl", "d", AddressTypes.ADDRESS)))
        assertFalse(isProbeable(PubKeyModel(vpub, "e", null)))
    }

    // --- batching ---------------------------------------------------------

    @Test
    fun `batches cover each window exactly, per chain, at most CHUNK_SIZE`() {
        val ws = windows(1000, 20, GapProbeConfig.LOOKAHEAD)
        val batches = planBatches(ws)
        assertEquals(150, GapProbeConfig.CHUNK_SIZE)
        // 1000 / 150 -> 6 full batches and one of 100, per chain.
        assertEquals(14, batches.size)
        for (w in ws) {
            val mine = batches.filter { it.chain == w.chain }
            assertEquals(7, mine.size)
            assertEquals(w.start, mine.first().start)
            assertEquals(w.endExclusive, mine.last().endExclusive)
            mine.zipWithNext().forEach { (a, b) -> assertEquals(a.endExclusive, b.start) }
            assertTrue(mine.all { it.size in 1..GapProbeConfig.CHUNK_SIZE })
            assertEquals(100, mine.last().size)
        }
        assertEquals(2000, batches.sumOf { it.size })
    }

    @Test
    fun `empty window plans no batches`() {
        assertTrue(planBatches(windows(0, 0, 0)).isEmpty())
    }

    // --- derivation -------------------------------------------------------

    @Test
    fun `BIP84 derives P2WPKH on both chains`() {
        val d = HdAddressDeriver(params, vpub, AddressTypes.BIP84)
        assertEquals("tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl", d.address(0, 0))
        assertEquals("tb1qd7spv5q28348xl4myc8zmh983w5jx32cjhkn97", d.address(0, 1))
        assertEquals("tb1q9u62588spffmq4dzjxsr5l297znf3z6j5p2688", d.address(1, 0))
        assertEquals("tb1qzp43qjl6t0yfpyjmhvlfc8h4emlf8e9tldz09s", d.address(0, 1000))
        assertEquals("tb1qvf480qca6dx9z9hjpf238f7a7w9cpuqpxfpqvv", d.address(1, 1149))
    }

    @Test
    fun `BIP49 derives P2SH-P2WPKH`() {
        val d = HdAddressDeriver(params, upub, AddressTypes.BIP49)
        assertEquals("2Mww8dCYPUpKHofjgcXcBCEGmniw9CoaiD2", d.address(0, 0))
        assertEquals("2MvdUi5o3f2tnEFh9yGvta6FzptTZtkPJC8", d.address(1, 0))
        assertEquals("2N1V6T7JCkYkFo6r9CBvF66XgbGN1AUvbkg", d.address(0, 1000))
    }

    @Test
    fun `BIP44 derives P2PKH`() {
        val d = HdAddressDeriver(params, tpub, AddressTypes.BIP44)
        assertEquals("mkpZhYtJu2r87Js3pDiWJDmPte2NRZ8bJV", d.address(0, 0))
        assertEquals("mi8nhzZgGZQthq6DQHbru9crMDerUdTKva", d.address(1, 0))
        assertEquals("mvZim38okD8XLLDK8pWNWbJVsnd51bRDUf", d.address(1, 1149))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `standalone address type is refused`() {
        HdAddressDeriver(params, vpub, AddressTypes.ADDRESS)
    }

    @Test
    fun `runner derives the planned indexes on the real key`() = runTest {
        val sent = mutableListOf<String>()
        val run = GapProbeRun(
            windows(1000, 1149, 1),
            HdAddressDeriver(params, vpub, AddressTypes.BIP84),
            GapProbeSource { a -> sent += a; a.associateWith { AddressActivity(false) } },
        )
        run.run()
        assertEquals(
            listOf("tb1qzp43qjl6t0yfpyjmhvlfc8h4emlf8e9tldz09s", "tb1qvf480qca6dx9z9hjpf238f7a7w9cpuqpxfpqvv"),
            sent,
        )
    }

    // --- aggregation ------------------------------------------------------

    private fun sourceUsing(used: Set<String>, balances: Map<String, Long?> = emptyMap()) =
        GapProbeSource { a -> a.associateWith { AddressActivity(it in used, balances[it]) } }

    @Test
    fun `nothing used reports a complete clean result`() = runTest {
        val result = GapProbeRun(windows(10, 5, 300), fakeDeriver, sourceUsing(emptySet())).run()
        assertEquals(GapProbeStatus.COMPLETE, result.status)
        assertFalse(result.anyUsed)
        assertFalse(result.isPartial)
        assertEquals(600, result.asked)
        assertNull(result.receive.highestUsedIndex)
        assertEquals(0L, result.balanceSats)
    }

    @Test
    fun `highest used index per chain and usage counts`() = runTest {
        val used = setOf("tb1qfake0x1204", "tb1qfake0x1050", "tb1qfake1x77")
        val result = GapProbeRun(windows(1000, 20, 1000), fakeDeriver, sourceUsing(used)).run()
        assertEquals(GapProbeStatus.COMPLETE, result.status)
        assertEquals(1204, result.receive.highestUsedIndex)
        assertEquals(77, result.change.highestUsedIndex)
        assertEquals(listOf(1050, 1204), result.receive.used.map { it.index })
        assertEquals(3, result.used.size)
        assertFalse(result.receive.nearEdge)
        // /seen gives no balances: the amount is unknown, not zero.
        assertNull(result.balanceSats)
    }

    @Test
    fun `balances are summed when every used address has one`() = runTest {
        val used = setOf("tb1qfake0x3", "tb1qfake1x9")
        val source = sourceUsing(used, mapOf("tb1qfake0x3" to 1500L, "tb1qfake1x9" to 2500L))
        val result = GapProbeRun(windows(0, 0, 20), fakeDeriver, source).run()
        assertEquals(4000L, result.balanceSats)
    }

    @Test
    fun `one missing balance makes the total unknown`() = runTest {
        val used = setOf("tb1qfake0x3", "tb1qfake1x9")
        val source = sourceUsing(used, mapOf("tb1qfake0x3" to 1500L))
        assertNull(GapProbeRun(windows(0, 0, 20), fakeDeriver, source).run().balanceSats)
    }

    @Test
    fun `used address near the end of the window is flagged`() = runTest {
        val result = GapProbeRun(windows(0, 0, 1000), fakeDeriver, sourceUsing(setOf("tb1qfake1x950"))).run()
        assertTrue(result.change.nearEdge)
        assertFalse(result.receive.nearEdge)
    }

    @Test
    fun `addresses missing from a reply are unknown, not unused`() = runTest {
        // Dojo swallows an indexer error and answers {} for that batch.
        var call = 0
        val source = GapProbeSource { a -> if (call++ == 1) emptyMap() else a.associateWith { AddressActivity(false) } }
        val result = GapProbeRun(windows(0, 0, 300), fakeDeriver, source).run()
        assertEquals(GapProbeStatus.COMPLETE, result.status)
        assertEquals(150, result.unknown)
        assertTrue(result.isPartial)
    }

    @Test
    fun `bech32 case in the reply does not matter`() = runTest {
        val source = GapProbeSource { a -> a.associate { it.uppercase() to AddressActivity(it == "tb1qfake0x4") } }
        val result = GapProbeRun(windows(0, 0, 10), fakeDeriver, source).run()
        assertEquals(0, result.unknown)
        assertEquals(4, result.receive.highestUsedIndex)
    }

    // --- errors, cancel, partial results ----------------------------------

    @Test
    fun `a failure mid-way keeps what was found before it`() = runTest {
        var call = 0
        val source = GapProbeSource { a ->
            if (call++ == 2) throw java.io.IOException("circuit closed")
            a.associateWith { AddressActivity(it == "tb1qfake0x160") }
        }
        val result = GapProbeRun(windows(0, 0, 1000), fakeDeriver, source).run()
        assertEquals(GapProbeStatus.FAILED, result.status)
        assertTrue(result.error is java.io.IOException)
        assertEquals(300, result.asked)
        assertEquals(160, result.receive.highestUsedIndex)
        assertTrue(result.isPartial)
    }

    @Test
    fun `unsupported Dojo stops with UNSUPPORTED`() = runTest {
        val source = GapProbeSource { throw GapProbeUnsupported(GapProbeUnsupported.Reason.NO_INDEXER) }
        val result = GapProbeRun(windows(0, 0, 10), fakeDeriver, source).run()
        assertEquals(GapProbeStatus.UNSUPPORTED, result.status)
        assertEquals(0, result.asked)
    }

    @Test
    fun `cancel stops the run and the snapshot holds the answered batches`() = runTest {
        val third = CompletableDeferred<Unit>()
        val reachedThird = CompletableDeferred<Unit>()
        var call = 0
        val source = GapProbeSource { a ->
            if (call++ == 2) {
                reachedThird.complete(Unit)
                third.await()
            }
            a.associateWith { AddressActivity(it == "tb1qfake0x42") }
        }
        val progress = mutableListOf<Int>()
        val run = GapProbeRun(windows(0, 0, 1000), fakeDeriver, source)
        val job = async(start = CoroutineStart.UNDISPATCHED) { run.run { asked, _ -> progress += asked } }
        reachedThird.await()
        job.cancel()
        assertTrue(runCatching { job.await() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        val partial = run.snapshot(GapProbeStatus.CANCELLED)
        assertEquals(listOf(150, 300), progress)
        assertEquals(300, partial.asked)
        assertEquals(2000, partial.total)
        assertEquals(42, partial.receive.highestUsedIndex)
        assertTrue(partial.isPartial)
        assertEquals(3, call)
    }

    @Test
    fun `progress is reported after every batch`() = runTest {
        val progress = mutableListOf<Pair<Int, Int>>()
        GapProbeRun(windows(0, 0, 200), fakeDeriver, sourceUsing(emptySet())).run { a, t -> progress += a to t }
        assertEquals(listOf(150 to 400, 200 to 400, 350 to 400, 400 to 400), progress)
    }
}
