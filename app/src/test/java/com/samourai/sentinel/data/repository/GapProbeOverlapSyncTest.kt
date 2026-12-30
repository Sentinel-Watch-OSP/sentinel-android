package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.gapprobe.CHAIN_RECEIVE
import com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondStore
import com.samourai.sentinel.ui.dojo.gapprobe.UsedAddress
import com.samourai.sentinel.ui.dojo.gapprobe.mergeFound
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Gap probe, end to end through [TransactionsRepository.fetchFromServer]:
 * a transaction that touches a Dojo-tracked address and a found address
 * is in BOTH `/wallet` replies. Both replies are real JSON read by Gson,
 * so the Kotlin non-null `associatedPubKey` of those txs is null. The
 * sync must still succeed, with the coin in the balance and UTXOs, and
 * the tx once.
 *
 * The scenario is the tester's: 0/0 pays own receive 0/450 and sends
 * change back to 1/0. Dummy key strings only; no real keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GapProbeOverlapSyncTest {

    private val direct = Executor { it.run() }
    private val key = "vpub-overlap"
    private val foundAddress = "tb1qfound450"

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var repo: TransactionsRepository
    private val seen = CopyOnWriteArrayList<String>()
    private var collectionId: String? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        prefs = PrefsUtil(app)
        prefs.enableTor = false
        prefs.testnet = false
        prefs.whirlpoolAutoLabels = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { FeeRepository() }
                    single { TransactionsRepository() }
                },
            )
        }
        repo = org.koin.java.KoinJavaComponent.get(TransactionsRepository::class.java)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
        seen.clear()
    }

    @After
    fun tearDown() {
        collectionId?.let { runCatching { FoundBeyondStore.shared.removeCollection(it) } }
        server.shutdown()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun collections(): CollectionRepository =
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)

    private fun seed(): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = "overlap",
            pubs = arrayListOf(
                // Dojo's next unused receive index is 1, so 0/450 is beyond it.
                PubKeyModel(key, "Deposit", AddressTypes.BIP84, balance = 0L, change_index = 1, account_index = 1),
            ),
        )
        collections().addNew(collection)
        collectionId = collection.id
        FoundBeyondStore.shared.update {
            mergeFound(it, collection.id, key, listOf(UsedAddress(CHAIN_RECEIVE, 450, foundAddress, null)), 1)
        }
        return collection
    }

    // The same tx in both replies: 30,000 in from 0/0, 25,000 to found 0/450,
    // 3,500 change to 1/0, fee 1,500. The xpub sees -26,500; the found
    // address sees +25,000; together -1,500.
    private fun sharedTx(result: Int) = """
        {"hash":"shared","time":1700000000,"version":2,"locktime":0,"result":$result,
         "inputs":[{"vin":0,"prev_out":{"txid":"prev","vout":0,"value":30000,"addr":"tb1qdojo0","xpub":{"m":"$key","path":"M/0/0"}},"sequence":4294967295}],
         "out":[{"n":0,"value":25000,"addr":"$foundAddress"},{"n":1,"value":3500,"addr":"tb1qchange10"}],
         "block_height":90}
    """.trimIndent()

    private val info = """"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},"fees":null}"""

    private fun xpubReply() = """
        {$info,"addresses":null,"txs":[${sharedTx(-26_500)}],"wallet":{"final_balance":3500},
         "unspent_outputs":[{"tx_hash":"shared","tx_output_n":1,"value":3500,"confirmations":11,"xpub":{"m":"$key","path":"M/1/0"}}]}
    """.trimIndent()

    private fun foundReply() = """
        {$info,"addresses":[{"address":"$foundAddress","final_balance":25000,"n_tx":1}],
         "txs":[${sharedTx(25_000)}],"wallet":{"final_balance":25000},
         "unspent_outputs":[{"tx_hash":"shared","tx_output_n":0,"value":25000,"confirmations":11,"addr":"$foundAddress"}]}
    """.trimIndent()

    private fun overlapping(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            seen.add(path)
            if (!path.startsWith("/wallet")) return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            return when {
                path.contains("active=$key") -> MockResponse().setResponseCode(200).setBody(xpubReply())
                path.contains("active=$foundAddress") -> MockResponse().setResponseCode(200).setBody(foundReply())
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a tx in both replies syncs once with the found coin in balance and utxos`() {
        val collection = seed()
        server.dispatcher = overlapping()

        repeat(2) {
            val result = runBlocking { repo.fetchFromServer(collection.id) }
            assertEquals(CollectionTxSyncResult.Fetched(1), result)

            val txs = runBlocking { db.txDao().getHashesForPub(collection.id, key) }
            assertEquals(listOf("shared-${collection.id}"), txs)

            val stored = collections().findById(collection.id)!!
            // Dojo's 3,500 plus the found coin's 25,000.
            assertEquals(28_500L, stored.pubs.single().balance)

            val utxos = db.utxoDao().getUTXObyCollectionAsList(collection.id).sortedBy { it.idx }
            assertEquals(listOf("shared:0", "shared:1"), utxos.map { it.idx })
            assertTrue(utxos.all { it.pubKey == key && it.collectionId == collection.id })
            assertEquals("M/0/450", utxos[0].path)
            assertEquals(25_000L, utxos[0].value)
            assertEquals("M/1/0", utxos[1].path)
            assertEquals(3_500L, utxos[1].value)
            assertEquals(1, utxos.count { it.idx == "shared:0" })
        }
        // The found address was read through /wallet, never with the key.
        assertTrue(seen.any { it.startsWith("/wallet") && it.contains("active=$foundAddress") && !it.contains(key) })
        assertFalse(seen.any { it.contains("pubkey=") })
    }

    @Test(timeout = 60_000)
    fun `the stored tx is the Dojo one with the net result and its pub set`() {
        val collection = seed()
        server.dispatcher = overlapping()

        runBlocking { repo.fetchFromServer(collection.id) }

        val rows = runBlocking { db.txDao().getAllForPub(collection.id, key) }
        val tx = rows.single()
        assertEquals(key, tx.associatedPubKey)
        assertEquals(collection.id, tx.collectionId)
        assertEquals(-1_500L, tx.result)
        assertEquals(2, tx.out.size)
        assertEquals(1, tx.inputs.size)
    }
}
