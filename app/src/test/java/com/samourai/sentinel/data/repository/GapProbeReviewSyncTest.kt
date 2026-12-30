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
import com.samourai.sentinel.ui.dojo.gapprobe.CHAIN_CHANGE
import com.samourai.sentinel.ui.dojo.gapprobe.FoundReadHealth
import com.samourai.sentinel.ui.dojo.gapprobe.GapProbeDialogs
import org.junit.Assert.assertNull
import org.junit.Assert.fail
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
 * Gap probe review follow-ups, end to end through the repositories: a
 * failed found-address read, forgetting found addresses, retiring
 * entries the Dojo now covers, the plain-address check on the found
 * read, and pruning on collection edit and delete. Dummy key strings
 * only; no real keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GapProbeReviewSyncTest {

    private val direct = Executor { it.run() }
    private val key = "vpub-review"
    private val key2 = "vpub-review-2"
    private val foundAddress = "tb1qfound450"
    private val coveredAddress = "tb1qfound3"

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
        collectionId?.let { id -> runCatching { FoundBeyondStore.shared.removeCollection(id) }; FoundReadHealth.clear(id, key) }
        server.shutdown()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun collections(): CollectionRepository =
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)


    private val info = """"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},"fees":null}"""

    // Dojo's next unused receive index is 5: 0/3 is covered, 0/450 is not.
    private fun seed(withCovered: Boolean = false): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = "review",
            pubs = arrayListOf(
                PubKeyModel(key, "Deposit", AddressTypes.BIP84, balance = 0L, change_index = 1, account_index = 5),
            ),
        )
        collections().addNew(collection)
        collectionId = collection.id
        val used = listOf(UsedAddress(CHAIN_RECEIVE, 450, foundAddress, null)) +
            if (withCovered) listOf(UsedAddress(CHAIN_RECEIVE, 3, coveredAddress, null)) else emptyList()
        FoundBeyondStore.shared.update { mergeFound(it, collection.id, key, used, 1) }
        return collection
    }

    private fun ownTx() = """
        {"hash":"own","time":1700000000,"version":2,"locktime":0,"result":4000,
         "inputs":[{"vin":0,"prev_out":{"txid":"prev","vout":0,"value":5000,"addr":"tb1qother"},"sequence":4294967295}],
         "out":[{"n":0,"value":4000,"addr":"tb1qown0","xpub":{"m":"$key","path":"M/0/0"}}],
         "block_height":90}
    """.trimIndent()

    private fun foundTx() = """
        {"hash":"found","time":1700000001,"version":2,"locktime":0,"result":25000,
         "inputs":[{"vin":0,"prev_out":{"txid":"prev2","vout":0,"value":26000,"addr":"tb1qother"},"sequence":4294967295}],
         "out":[{"n":0,"value":25000,"addr":"$foundAddress"}],
         "block_height":91}
    """.trimIndent()

    private fun xpubReply() = """
        {$info,"addresses":[{"address":"$key","final_balance":4000,"account_index":5,"change_index":1,"n_tx":1}],
         "txs":[${ownTx()}],"wallet":{"final_balance":4000},
         "unspent_outputs":[{"tx_hash":"own","tx_output_n":0,"value":4000,"confirmations":11,"xpub":{"m":"$key","path":"M/0/0"}}]}
    """.trimIndent()

    private fun foundReply() = """
        {$info,"addresses":[{"address":"$foundAddress","final_balance":25000,"n_tx":1}],
         "txs":[${foundTx()}],"wallet":{"final_balance":25000},
         "unspent_outputs":[{"tx_hash":"found","tx_output_n":0,"value":25000,"confirmations":10,"addr":"$foundAddress"}]}
    """.trimIndent()

    @Volatile private var foundCode = 200

    private fun dojo(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            seen.add(path)
            if (!path.startsWith("/wallet")) return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            return when {
                path.contains("active=$key") -> MockResponse().setResponseCode(200).setBody(xpubReply())
                path.contains("active=") -> MockResponse().setResponseCode(foundCode)
                    .setBody(if (foundCode == 200) foundReply() else "<html>bad gateway</html>")
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun balance(id: String) = collections().findById(id)!!.pubs.single().balance

    private fun utxoIds(id: String) = db.utxoDao().getUTXObyCollectionAsList(id).map { it.idx }.sorted()

    private fun txHashes(id: String) = runBlocking { db.txDao().getHashesForPub(id, key) }.sorted()

    // --- a failed found read ------------------------------------------------

    @Test(timeout = 60_000)
    fun `a failed found read keeps the account's own data and marks only the found part`() {
        val collection = seed()
        server.dispatcher = dojo()

        runBlocking { repo.fetchFromServer(collection.id) }
        assertEquals(29_000L, balance(collection.id))
        assertFalse(FoundReadHealth.isUnavailable(collection.id, key))

        foundCode = 502
        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        assertEquals(4_000L, balance(collection.id))
        assertEquals(listOf("own:0"), utxoIds(collection.id))
        assertTrue(txHashes(collection.id).contains("own-${collection.id}"))
        assertTrue(FoundReadHealth.isUnavailable(collection.id, key))
        // The entry is kept, so the next good read brings the coin back.
        assertEquals(listOf(foundAddress), FoundBeyondStore.shared.load().filter { it.collectionId == collection.id }.map { it.address })

        foundCode = 200
        runBlocking { repo.fetchFromServer(collection.id) }
        assertEquals(29_000L, balance(collection.id))
        assertEquals(listOf("found:0", "own:0"), utxoIds(collection.id))
        assertFalse(FoundReadHealth.isUnavailable(collection.id, key))
    }

    @Test(timeout = 60_000)
    fun `an unreadable found reply is treated like a failed one`() {
        val collection = seed()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("active=$key") -> MockResponse().setResponseCode(200).setBody(xpubReply())
                    path.contains("active=") -> MockResponse().setResponseCode(200).setBody("not json")
                    else -> MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
                }
            }
        }

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        assertEquals(4_000L, balance(collection.id))
        assertTrue(FoundReadHealth.isUnavailable(collection.id, key))
    }

    // --- forgetting ---------------------------------------------------------

    @Test(timeout = 60_000)
    fun `forgetting found addresses drops them and the next refresh leaves the coin out`() {
        val collection = seed()
        server.dispatcher = dojo()
        runBlocking { repo.fetchFromServer(collection.id) }
        assertEquals(29_000L, balance(collection.id))

        GapProbeDialogs.forget(collection.id, setOf(key))
        seen.clear()
        runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(FoundBeyondStore.shared.load().none { it.collectionId == collection.id })
        assertEquals(4_000L, balance(collection.id))
        assertEquals(listOf("own:0"), utxoIds(collection.id))
        assertFalse(seen.any { it.contains("active=$foundAddress") })
    }

    // --- retiring covered entries --------------------------------------------

    @Test(timeout = 60_000)
    fun `an entry the Dojo now covers is retired from the store and not read`() {
        val collection = seed(withCovered = true)
        server.dispatcher = dojo()

        runBlocking { repo.fetchFromServer(collection.id) }

        val kept = FoundBeyondStore.shared.load().filter { it.collectionId == collection.id }
        assertEquals(listOf(foundAddress), kept.map { it.address })
        val foundReads = seen.filter { it.startsWith("/wallet") && !it.contains(key) }
        assertEquals(1, foundReads.size)
        assertTrue(foundReads.single().contains(foundAddress))
        assertFalse(foundReads.single().contains(coveredAddress))
    }

    // --- the plain-address check -------------------------------------------

    @Test(timeout = 60_000)
    fun `getWalletForAddresses refuses anything but plain addresses before any request`() {
        server.dispatcher = dojo()
        val api = org.koin.java.KoinJavaComponent.get<ApiService>(ApiService::class.java)
        for (bad in listOf("tb1qok&new=1", "tb1q ok", "tb1q|x", "")) {
            try {
                runBlocking { api.getWalletForAddresses(listOf("tb1qfine", bad)) }
                fail("accepted $bad")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
        try {
            runBlocking { api.getWalletForAddresses(emptyList()) }
            fail("accepted an empty list")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals(0, server.requestCount)

        runBlocking { api.getWalletForAddresses(listOf("tb1qaaa", "tb1qbbb")).close() }
        assertEquals(1, server.requestCount)
        val path = server.takeRequest().path.orEmpty()
        assertTrue(path, path.startsWith("/wallet") && path.contains("active=tb1qaaa%7Ctb1qbbb") || path.contains("active=tb1qaaa|tb1qbbb"))
    }

    // --- collection delete and key removal -----------------------------------

    private fun awaitStore(timeoutMs: Long = 10_000, check: (List<com.samourai.sentinel.ui.dojo.gapprobe.FoundBeyondAddress>) -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check(FoundBeyondStore.shared.load())) return
            Thread.sleep(20)
        }
        fail("found store did not reach the expected state")
    }

    @Test(timeout = 60_000)
    fun `removing a key from a collection drops that key's found addresses`() {
        // Writes are held until the payload has been read once.
        runBlocking { collections().read() }
        val collection = PubKeyCollection(
            collectionLabel = "two",
            pubs = arrayListOf(
                PubKeyModel(key, "A", AddressTypes.BIP84, change_index = 1, account_index = 1),
                PubKeyModel(key2, "B", AddressTypes.BIP84, change_index = 1, account_index = 1),
            ),
        )
        collections().addNew(collection)
        collectionId = collection.id
        runBlocking { collections().syncNow() }
        FoundBeyondStore.shared.update {
            val a = mergeFound(it, collection.id, key, listOf(UsedAddress(CHAIN_RECEIVE, 40, "tb1qa40", null)), 1)
            mergeFound(a, collection.id, key2, listOf(UsedAddress(CHAIN_CHANGE, 41, "tb1qb41", null)), 1)
        }

        val edited = collections().findById(collection.id)!!
        edited.pubs = arrayListOf(edited.pubs.first { it.pubKey == key })
        collections().update(edited)

        awaitStore { list -> list.none { it.pubKey == key2 } }
        assertEquals(listOf("tb1qa40"), FoundBeyondStore.shared.load().filter { it.collectionId == collection.id }.map { it.address })
    }

    @Test(timeout = 60_000)
    fun `deleting a collection drops its found addresses`() {
        runBlocking { collections().read() }
        val collection = seed()
        runBlocking { collections().syncNow() }
        assertTrue(FoundBeyondStore.shared.load().any { it.collectionId == collection.id })

        runBlocking { collections().remove(collection.id) }

        awaitStore { list -> list.none { it.collectionId == collection.id } }
        assertNull(collections().findById(collection.id))
    }
}
