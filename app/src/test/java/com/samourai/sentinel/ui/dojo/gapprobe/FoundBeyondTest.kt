package com.samourai.sentinel.ui.dojo.gapprobe

import android.app.Application
import com.samourai.sentinel.data.Address
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Info
import com.samourai.sentinel.data.LatestBlock
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.Wallet
import com.samourai.sentinel.data.WalletResponse
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.helpers.fromUntrustedJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import timber.log.Timber
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Found addresses: merge, "Dojo now covers it", the account merge with
 * its dedupe by address and txid:vout, the look-ahead the operator
 * needs, the report text, and the store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FoundBeyondTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pubA = "vpubA"
    private val a1204 = "tb1qaaaa1204"
    private val a1300 = "tb1qaaaa1300"
    private val c77 = "tb1qcccc77"

    private fun pub(receiveNext: Int = 1000, changeNext: Int = 20) =
        PubKeyModel(pubA, "Deposit", AddressTypes.BIP84, balance = 5_000, change_index = changeNext, account_index = receiveNext)

    private fun collection(receiveNext: Int = 1000, changeNext: Int = 20) =
        PubKeyCollection(collectionLabel = "Cold", id = "col1", pubs = arrayListOf(pub(receiveNext, changeNext)))

    private fun used() = listOf(
        UsedAddress(CHAIN_RECEIVE, 1204, a1204, null),
        UsedAddress(CHAIN_RECEIVE, 1300, a1300, null),
        UsedAddress(CHAIN_CHANGE, 77, c77, null),
    )

    private fun tx(hash: String, result: Long) = Tx(
        hash = hash, time = 1, version = 2, locktime = 0, result = result,
        inputs = emptyList(), out = emptyList(), block_height = 10,
    )

    private fun utxo(hash: String, n: Int, value: Long, addr: String?) =
        Utxo(txHash = hash, txOutputN = n, value = value, addr = addr, script = "0014", confirmations = 3)

    private fun wallet(
        addresses: List<Address> = emptyList(),
        utxos: List<Utxo> = emptyList(),
        txs: List<Tx> = emptyList(),
        balance: Long = 0,
    ) = WalletResponse(
        info = Info(LatestBlock("h", 100, 0), null),
        addresses = addresses,
        txs = txs,
        wallet = Wallet(balance),
        unspent_outputs = utxos,
    )

    private fun live() = liveFor(mergeFound(emptyList(), "col1", pubA, used(), 1), "col1", pub())

    @Test
    fun `merge adds each address once per collection`() {
        val once = mergeFound(emptyList(), "col1", pubA, used(), now = 1)
        val twice = mergeFound(once, "col1", pubA, used() + UsedAddress(0, 1204, a1204.uppercase(), null), now = 2)
        assertEquals(3, twice.size)
        assertEquals(6, mergeFound(twice, "col2", pubA, used(), now = 3).size)
    }

    @Test
    fun `Dojo covers an entry once its next index for that chain is past it`() {
        val e = FoundBeyondAddress("col1", pubA, CHAIN_RECEIVE, 1204, a1204, 1)
        assertFalse(dojoCovers(e, receiveNext = 1204, changeNext = 0))
        assertTrue(dojoCovers(e, receiveNext = 1205, changeNext = 0))
        assertFalse(dojoCovers(e.copy(chain = CHAIN_CHANGE), receiveNext = 5000, changeNext = 0))
    }

    @Test
    fun `prune retires covered entries and keys no longer in the collection`() {
        val found = mergeFound(emptyList(), "col1", pubA, used(), 1) +
            mergeFound(emptyList(), "col1", "gone", listOf(UsedAddress(0, 5, "tb1qbbbb5", null)), 1) +
            mergeFound(emptyList(), "col9", pubA, used(), 1)
        val pruned = pruneFound(found, collection(receiveNext = 1250))
        assertEquals(setOf(a1300, c77), pruned.filter { it.collectionId == "col1" }.map { it.address }.toSet())
        assertEquals(3, pruned.count { it.collectionId == "col9" })
    }

    @Test
    fun `found utxos carry the account key and their own path`() {
        val reply = wallet(
            addresses = listOf(Address(address = a1204, finalBalance = 12_000), Address(address = c77, finalBalance = 3_000)),
            utxos = listOf(utxo("f1", 0, 12_000, a1204), utxo("f2", 1, 3_000, c77)),
            txs = listOf(tx("f1", 12_000), tx("f2", 3_000)),
        )
        val merge = foundMerge(pubA, live(), wallet(), listOf(reply))
        assertEquals(15_000L, merge.extraBalanceSats)
        val byHash = merge.utxos.associateBy { it.txHash }
        assertEquals("M/0/1204", byHash.getValue("f1").path)
        assertEquals("M/1/77", byHash.getValue("f2").path)
        assertEquals(pubA, byHash.getValue("f1").pubKey)
        assertEquals(pubA, byHash.getValue("f1").xpub!!.m)
        assertEquals("M/0/1204", byHash.getValue("f1").xpub!!.path)
        assertEquals(2, merge.txs.size)
    }

    /** A /wallet reply the way production reads it: through Gson, so non-null Kotlin fields can be null. */
    private fun gsonWallet(json: String): WalletResponse =
        fromUntrustedJson<WalletResponse>(json.trimIndent())!!

    private val sharedTxJson = """
        {"hash":"%s","time":1700000000,"version":2,"locktime":0,"result":%d,
         "inputs":[{"vin":0,"prev_out":{"txid":"prev","vout":0,"value":30000,"addr":"tb1qdojo0","xpub":{"m":"vpubA","path":"M/0/0"}},"sequence":4294967295}],
         "out":[{"n":0,"value":25000,"addr":"tb1qaaaa1204"},{"n":1,"value":3500,"addr":"tb1qchange"}],
         "block_height":90}
    """

    @Test
    fun `a gson tx in both replies merges without copy on a null field`() {
        val dojo = gsonWallet(
            """{"info":{"latest_block":{"hash":"h","height":100,"time":0},"fees":null},"addresses":null,
               "txs":[${sharedTxJson.format("shared", -26_500)}],"wallet":{"final_balance":3500},
               "unspent_outputs":[{"tx_hash":"shared","tx_output_n":1,"value":3500,"xpub":{"m":"vpubA","path":"M/1/0"}}]}"""
        )
        val reply = gsonWallet(
            """{"info":{"latest_block":{"hash":"h","height":100,"time":0},"fees":null},
               "addresses":[{"address":"$a1204","final_balance":25000,"n_tx":1}],
               "txs":[${sharedTxJson.format("SHARED", 25_000)}],"wallet":{"final_balance":25000},
               "unspent_outputs":[{"tx_hash":"shared","tx_output_n":0,"value":25000,"addr":"$a1204"}]}"""
        )
        // The trap: Gson built these without running the Kotlin initialisers.
        val dojoTx = dojo.txs.single()
        assertEquals(null, dojoTx.javaClass.getDeclaredField("associatedPubKey").also { it.isAccessible = true }.get(dojoTx))

        val merge = foundMerge(pubA, live(), dojo, listOf(reply))
        // foundMerge holds the found reply's txs; the repository merges them into the Dojo's.
        val txs = mergeTxs(dojo.txs, merge.txs)
        assertEquals(1, txs.size)
        // The Dojo-reported tx is kept, with the found share added to its net result.
        assertEquals(-1_500L, txs.single().result)
        assertEquals("shared", txs.single().hash)
        assertEquals("", txs.single().associatedPubKey)
        assertEquals(2, txs.single().out.size)
        assertEquals(1, txs.single().inputs.size)
        assertEquals(25_000L, merge.extraBalanceSats)
        assertEquals(listOf("shared:0"), merge.utxos.map { "${it.txHash}:${it.txOutputN}" })
        assertEquals("M/0/1204", merge.utxos.single().path)
    }

    @Test
    fun `gson txs with unset fields and no hash do not throw or duplicate`() {
        val base = gsonWallet(
            """{"info":{"latest_block":{"hash":"h","height":1,"time":0},"fees":null},"addresses":null,
               "txs":[{"hash":"t1","time":1,"version":1,"locktime":0,"result":-5,"block_height":9}],
               "wallet":{"final_balance":0},"unspent_outputs":null}"""
        ).txs
        val extra = gsonWallet(
            """{"info":{"latest_block":{"hash":"h","height":1,"time":0},"fees":null},"addresses":null,
               "txs":[{"hash":"T1","time":1,"version":1,"locktime":0,"result":7,"block_height":9},
                      {"time":2,"version":1,"locktime":0,"result":99},
                      {"hash":"t2","time":2,"version":1,"locktime":0,"result":3,"block_height":10}],
               "wallet":{"final_balance":0},"unspent_outputs":null}"""
        ).txs
        val merged = mergeTxs(base, extra)
        assertEquals(listOf("t1", "t2"), merged.map { it.hash })
        assertEquals(2L, merged[0].result)
        assertEquals(emptyList<Any>(), merged[0].inputs)
        assertEquals(emptyList<Any>(), merged[0].out)
    }

    @Test
    fun `a gson utxo with an explicit null idx still gets the account key and path`() {
        val reply = gsonWallet(
            """{"info":{"latest_block":{"hash":"h","height":1,"time":0},"fees":null},
               "addresses":[{"address":"$a1204","final_balance":1000}],"txs":[],"wallet":{"final_balance":1000},
               "unspent_outputs":[{"idx":null,"collectionId":null,"tx_hash":"f9","tx_output_n":0,"value":1000,"addr":"$a1204"}]}"""
        )
        val merge = foundMerge(pubA, live(), wallet(), listOf(reply))
        val u = merge.utxos.single()
        assertEquals(pubA, u.pubKey)
        assertEquals("M/0/1204", u.path)
        assertEquals(pubA, u.xpub!!.m)
        assertEquals("", u.idx)
        assertEquals("", u.collectionId)
    }

    @Test
    fun `an outpoint Dojo already reports is not counted twice`() {
        val dojo = wallet(utxos = listOf(utxo("shared", 0, 12_000, null)), txs = listOf(tx("shared", 500)), balance = 12_000)
        val reply = wallet(
            addresses = listOf(Address(address = a1204, finalBalance = 12_000)),
            utxos = listOf(utxo("shared", 0, 12_000, a1204)),
        )
        val merge = foundMerge(pubA, live(), dojo, listOf(reply, reply))
        assertTrue(merge.utxos.isEmpty())
        assertEquals(0L, merge.extraBalanceSats)
    }

    @Test
    fun `an address answered by two requests counts once`() {
        val reply = wallet(addresses = listOf(Address(address = a1204, finalBalance = 1_000)), utxos = listOf(utxo("f1", 0, 1_000, a1204)))
        val merge = foundMerge(pubA, live(), wallet(), listOf(reply, reply))
        assertEquals(1_000L, merge.extraBalanceSats)
        assertEquals(1, merge.utxos.size)
    }

    @Test
    fun `addresses outside the live set are ignored`() {
        val reply = wallet(addresses = listOf(Address(address = "tb1qstranger", finalBalance = 9_999)), utxos = listOf(utxo("x", 0, 9_999, "tb1qstranger")))
        val merge = foundMerge(pubA, live(), wallet(), listOf(reply))
        assertEquals(0L, merge.extraBalanceSats)
        assertTrue(merge.utxos.isEmpty())
    }

    @Test
    fun `a transaction in both replies appears once with both shares`() {
        val merged = mergeTxs(listOf(tx("t1", -20_000), tx("t2", 5)), listOf(tx("T1", 12_000), tx("t3", 7)))
        assertEquals(listOf("t1", "t2", "t3"), merged.map { it.hash })
        assertEquals(-8_000L, merged[0].result)
    }

    @Test
    fun `required look-ahead is the largest step between used indexes`() {
        // Dojo's last used is 999. Found 1204 and 1300: steps 205 and 96.
        assertEquals(205, requiredLookahead(1000, listOf(1300, 1204)))
        assertEquals(1, requiredLookahead(0, listOf(0)))
        assertEquals(50, requiredLookahead(20, listOf(69)))
    }

    @Test
    fun `the report includes the account key with its own chain numbers`() {
        val gaps = chainGaps(pub(), live())
        assertEquals(2, gaps.size)
        assertEquals(ChainGap(0, 1000, 1300, listOf(1204, 1300), 205), gaps[0])
        assertEquals(ChainGap(1, 20, 77, listOf(77), 58), gaps[1])
        assertEquals(205, neededLookahead(gaps))
        assertEquals("Dojo look-ahead needed (205)", gapMenuTitle(gaps))
        assertEquals("Dojo look-ahead needed (205)", gapMenuTitle(205))
        assertFalse(gapMenuTitle(gaps).contains("and more"))
        val text = gapReportText(pub(), gaps)
        assertTrue(text.contains("Account key: $pubA"))
        val keyAt = text.indexOf("Account key: $pubA")
        val receiveAt = text.indexOf("Dojo's next unused index: 1000")
        val highestAt = text.indexOf("Highest used index found past it: 1300")
        val changeAt = text.indexOf("Dojo's next unused index: 20")
        assertTrue(keyAt >= 0 && receiveAt > keyAt && highestAt > receiveAt && changeAt > highestAt)
        assertTrue(text.contains("Used indexes found: 1204, 1300"))
        assertTrue(text.contains("at least 205"))
        // The on-screen warning is not part of the copied text.
        assertFalse(text.contains(GAP_REPORT_KEY_WARNING))
        assertFalse(GAP_REPORT_KEY_WARNING.contains(pubA))
    }

    @Test
    fun `on the All tab each account key stays with its own numbers`() {
        val deposit = pub(receiveNext = 1000, changeNext = 20)
        val savings = PubKeyModel("vpubSavingsKey", "Savings", AddressTypes.BIP84, change_index = 5, account_index = 40)
        val depositFound = mergeFound(emptyList(), "col1", deposit.pubKey, used(), 1)
        val savingsFound = mergeFound(emptyList(), "col1", savings.pubKey, listOf(UsedAddress(CHAIN_RECEIVE, 90, "tb1qsav90", null)), 1)
        val joined = listOf(
            deposit to chainGaps(deposit, liveFor(depositFound, "col1", deposit)),
            savings to chainGaps(savings, liveFor(savingsFound, "col1", savings)),
        ).joinToString("\n\n") { (pub, gaps) -> gapReportText(pub, gaps) }
        val first = joined.indexOf("Account key: ${deposit.pubKey}")
        val firstN = joined.indexOf("Highest used index found past it: 1300")
        val second = joined.indexOf("Account key: ${savings.pubKey}")
        val secondN = joined.indexOf("Highest used index found past it: 90")
        assertTrue(first >= 0 && firstN > first && second > firstN && secondN > second)
        // The first account's numbers must not appear after the second key.
        assertTrue(joined.lastIndexOf("Highest used index found past it: 1300") < second)
        assertFalse(joined.contains(GAP_REPORT_KEY_WARNING))
    }

    @Test
    fun `building the report does not log the account key`() {
        val logs = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logs += listOfNotNull(tag, message, t?.message, t?.stackTraceToString())
            }
        }
        Timber.plant(tree)
        try {
            gapReportText(pub(), chainGaps(pub(), live()))
        } finally {
            Timber.uproot(tree)
        }
        assertTrue(logs.none { it.contains(pubA) })
    }

    @Test
    fun `no gap once Dojo covers every found index`() {
        assertTrue(chainGaps(pub(receiveNext = 1301, changeNext = 78), live()).isEmpty())
    }

    private fun store(): Pair<FoundBeyondStore, PayloadRecord> {
        val record = PayloadRecord(tmp.root.absolutePath, "found.beyond.payload")
        return FoundBeyondStore { record } to record
    }

    @Test
    fun `store round-trips through its payload`() {
        val (s1, _) = store()
        s1.update { mergeFound(it, "col1", pubA, used(), 1) }
        val (s2, _) = store()
        assertEquals(3, s2.load().size)
        assertTrue(s2.hasEntriesFor("col1"))
        s2.removeCollection("col1")
        assertFalse(store().first.hasEntriesFor("col1"))
    }

    @Test
    fun `an unreadable payload is never overwritten`() {
        val (s, record) = store()
        record.file.parentFile!!.mkdirs()
        record.file.writeText("not a payload {")
        try {
            s.update { mergeFound(it, "col1", pubA, used(), 1) }
            fail("update should refuse")
        } catch (_: Exception) {
        }
        assertEquals("not a payload {", record.file.readText())
    }

    @Test
    fun `picker lists every probeable account and names the collection when needed`() {
        val deposit = PubKeyModel(pubA, "Deposit", AddressTypes.BIP84)
        val other = PubKeyModel("vpubB", "Savings", AddressTypes.BIP84)
        val loose = PubKeyModel("tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl", "Watch", AddressTypes.ADDRESS)
        val one = GapProbeDialogs.targetsFrom(listOf(PubKeyCollection("Cold", id = "c1", pubs = arrayListOf(deposit, loose))))
        assertEquals(listOf("Deposit"), one.map { it.label })
        assertEquals("c1", one.single().collectionId)

        val two = GapProbeDialogs.targetsFrom(
            listOf(
                PubKeyCollection("Cold", id = "c1", pubs = arrayListOf(deposit)),
                PubKeyCollection("Hot", id = "c2", pubs = arrayListOf(other)),
            )
        )
        assertEquals(listOf("Cold / Deposit", "Hot / Savings"), two.map { it.label })
        assertTrue(GapProbeDialogs.targetsFrom(emptyList()).isEmpty())
        assertTrue(GapProbeDialogs.targetsFrom(listOf(PubKeyCollection("Empty", id = "c3", pubs = arrayListOf(loose)))).isEmpty())
    }
}
