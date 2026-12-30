package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.collectionDetails.send.currentFreshnessState
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import com.samourai.sentinel.ui.collectionDetails.send.lastGoodSyncOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
 * #729: what the real sync write path tells Send about each key, which
 * the "couldn't confirm this address is unused" notes read. A real
 * [TransactionsRepository.fetchFromServer] against a mock Dojo: a pub
 * whose answer was applied is marked synced in this process; a failed
 * one is marked failed and not synced; a history that lost a page is
 * marked incomplete; a later success clears the failure. Dummy strings
 * only, as in DojoErrorEnvelopeRoundTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PubSyncFreshnessRecordTest {

    private val direct = Executor { it.run() }

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var repo: TransactionsRepository
    private val seen = CopyOnWriteArrayList<String>()

    /** Sees every SQL statement Room runs; a test hooks it to break a write. */
    @Volatile
    private var queryHook: (String) -> Unit = {}

    /** Make the tx or the utxo reconcile throw, as a full disk would. */
    @Volatile
    private var failTxSave = false

    @Volatile
    private var failUtxoSave = false

    /** Cancel the round as the tx reconcile starts. */
    @Volatile
    private var cancelOnTxSave = false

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
            .setQueryCallback({ sql, _ -> queryHook(sql) }, direct)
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
                    single<TxDao> {
                        val real = db.txDao()
                        object : TxDao by real {
                            override suspend fun upsertCollectionTx(
                                collectionID: String,
                                txs: List<Tx>,
                                keepHashes: Collection<String>,
                            ) {
                                if (cancelOnTxSave) throw CancellationException("round cancelled")
                                if (failTxSave) throw IllegalStateException("disk full")
                                real.upsertCollectionTx(collectionID, txs, keepHashes)
                            }
                        }
                    }
                    single<UtxoDao> {
                        val real = db.utxoDao()
                        object : UtxoDao by real {
                            override suspend fun upsertCollectionUtxos(
                                collectionId: String,
                                utxos: List<Utxo>,
                                keepIdxs: Collection<String>,
                            ) {
                                if (failUtxoSave) throw IllegalStateException("disk full")
                                real.upsertCollectionUtxos(collectionId, utxos, keepIdxs)
                            }
                        }
                    }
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
        // SentinelState posts its keychain observer on first use.
        shadowOf(android.os.Looper.getMainLooper()).idle()
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
        seen.clear()
        queryHook = {}
        failTxSave = false
        failUtxoSave = false
        cancelOnTxSave = false
    }

    /** Per-test unwind: the server, the Room instance, and Koin's graph. */
    @After
    fun tearDown() {
        server.shutdown()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }


    @After
    fun restoreNetworkSeam() {
        PubSyncHealth.isTestnet = { com.samourai.sentinel.core.SentinelState.isTestNet() }
    }

    @Before
    fun clearMarks() {
        PubSyncHealth.clearAll()
    }

    @Test(timeout = 60_000)
    fun `an applied answer marks the pub synced in this process, complete`() {
        val collection = seedCollection("ok", "xpub-a")
        server.dispatcher = dojo(wallet = { healthy() })
        assertEquals(null, PubSyncHealth.syncedAtMillis("xpub-a"))
        val before = System.currentTimeMillis()
        runBlocking { repo.fetchFromServer(collection.id) }
        val at = PubSyncHealth.syncedAtMillis("xpub-a")
        assertTrue("synced time recorded", at != null && at >= before)
        assertFalse(PubSyncHealth.hasIncompleteHistory("xpub-a"))
        assertFalse(PubSyncHealth.isHidden("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a failed pub is marked failed and not synced, and a later success clears the failure`() {
        val collection = seedCollection("down", "xpub-a")
        var failing = true
        server.dispatcher = dojo(wallet = { if (failing) null else healthy() })
        try {
            runBlocking { repo.fetchFromServer(collection.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // the round counts the failure
        }
        assertTrue(PubSyncHealth.isHidden("xpub-a"))
        assertEquals(null, PubSyncHealth.syncedAtMillis("xpub-a"))
        failing = false
        runBlocking { repo.fetchFromServer(collection.id) }
        assertFalse(PubSyncHealth.isHidden("xpub-a"))
        assertTrue(PubSyncHealth.syncedAtMillis("xpub-a") != null)
    }

    @Test(timeout = 60_000)
    fun `a history that lost a page is marked incomplete until a complete answer lands`() {
        prefs.whirlpoolAutoLabels = true
        val collection = seedCollection("paged", "xpub-a")
        var pageFails = true
        server.dispatcher = dojo(
            wallet = { healthy(nTx = 3) },
            txs = { if (pageFails) null else """{"txs":[]}""" },
        )
        runBlocking { repo.fetchFromServer(collection.id) }
        assertTrue("synced, but missing history", PubSyncHealth.syncedAtMillis("xpub-a") != null)
        assertTrue(PubSyncHealth.hasIncompleteHistory("xpub-a"))
        pageFails = false
        server.dispatcher = dojo(wallet = { healthy(nTx = 1) })
        runBlocking { repo.fetchFromServer(collection.id) }
        assertFalse(PubSyncHealth.hasIncompleteHistory("xpub-a"))
    }

    // ---- M1: a key is synced only when the whole round is proven ----

    @Test(timeout = 60_000)
    fun `a proven empty round (fee table, no txs) marks the pub synced`() {
        val collection = seedCollection("empty", "xpub-a")
        server.dispatcher = dojo(wallet = { provenEmptyRound() })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
        assertTrue(PubSyncHealth.syncedAtMillis("xpub-a") != null)
    }

    @Test(timeout = 60_000)
    fun `a 200 round with no txs and no fee table never confirms a pub that never synced`() {
        // x's PoC: Indeterminate(kind=DOJO) used to read CONFIRMED
        val collection = seedCollection("poc", "xpub-a")
        server.dispatcher = dojo(wallet = { notAWalletRound() })
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
        assertEquals(null, PubSyncHealth.syncedAtMillis("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a 200 round with no txs and no fee table demotes a pub that had synced`() {
        val collection = seedCollection("poc2", "xpub-a")
        assertDemotedBy(
            collection, listOf("xpub-a"),
            healthyDispatcher = dojo(wallet = { healthy() }),
            badDispatcher = dojo(wallet = { notAWalletRound() }),
        )
    }

    @Test(timeout = 60_000)
    fun `a partial round (one pub failed, fee table) demotes the healthy pub`() {
        val collection = seedTwo()
        var bDown = false
        val d = dojo(wallet = { path ->
            val pub = pubOf(path)
            if (pub == "xpub-b" && bDown) null else healthy(pub = pub, fees = true)
        })
        server.dispatcher = d
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a", "xpub-b"))
        bDown = true
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
        assertEquals(FreshnessState.FAILED, state("xpub-b"))
    }

    @Test(timeout = 60_000)
    fun `a partial round with no fee table also demotes the healthy pub`() {
        val collection = seedTwo()
        var bDown = false
        server.dispatcher = dojo(wallet = { path ->
            val pub = pubOf(path)
            if (pub == "xpub-b" && bDown) null else if (bDown) notAWalletRound(pub) else healthy(pub = pub)
        })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a", "xpub-b"))
        bDown = true
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a collection that leaves the snapshot mid-round does not confirm its pub`() {
        val collection = seedCollection("gone", "xpub-a")
        var dropIt = false
        val repos = org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)
        server.dispatcher = dojo(wallet = {
            if (dropIt) runBlocking { repos.remove(collection.id) }
            healthy()
        })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
        val provenAt = PubSyncHealth.syncedAtMillis("xpub-a")
        // the collection is deleted while the next round is in flight
        dropIt = true
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
        assertEquals(provenAt, PubSyncHealth.syncedAtMillis("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a tx save that finds no collection does not confirm the healthy pub`() {
        val collection = seedTwo()
        var bDown = false
        val repos = org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)
        server.dispatcher = dojo(wallet = { path ->
            val pub = pubOf(path)
            if (pub == "xpub-b" && bDown) null else healthy(pub = pub, fees = true)
        })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a", "xpub-b"))
        bDown = true
        // a partial round reads the stored utxos right before saveTx: the
        // collection is deleted there, after the snapshot check passed
        queryHook = { sql -> if (sql.contains("FROM utxos")) runBlocking { repos.remove(collection.id) } }
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a tx save that throws leaves the pub unconfirmed`() {
        val collection = seedCollection("txthrow", "xpub-a")
        server.dispatcher = dojo(wallet = { healthy(fees = true) })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
        val provenAt = PubSyncHealth.syncedAtMillis("xpub-a")
        failTxSave = true
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
        assertEquals(provenAt, PubSyncHealth.syncedAtMillis("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a utxo save that throws after the tx save leaves the pub unconfirmed`() {
        val collection = seedCollection("utxothrow", "xpub-a")
        server.dispatcher = dojo(wallet = { healthy(fees = true) })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
        failUtxoSave = true
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `an unproven round hides nothing and a later proven round confirms again`() {
        val collection = seedCollection("recover", "xpub-a")
        server.dispatcher = dojo(wallet = { notAWalletRound() })
        round(collection.id)
        assertFalse("unproven is a note, not a spend block", PubSyncHealth.isHidden("xpub-a"))
        server.dispatcher = dojo(wallet = { healthy() })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
    }

    @Test(timeout = 60_000)
    fun `a proven sync on one network confirms nothing on the other`() {
        val collection = seedCollection("nets", "xpub-a")
        server.dispatcher = dojo(wallet = { healthy() })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
        // the network seam, as a switch of the active network would flip it
        var testnet = true
        PubSyncHealth.isTestnet = { testnet }
        assertEquals(FreshnessState.NOT_SYNCED, state("xpub-a"))
        testnet = false
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a"))
    }


    @Test(timeout = 60_000)
    fun `an unproven first round does not show its own time as the last sync`() {
        // x's PoC: first round after launch is 200 with no txs and no fee table.
        // lastRefreshed may move (that write is pre-existing), but the note's
        // time must not: movedToNow is false, and the shown time is never.
        val collection = seedCollection("first", "xpub-a")
        val before = System.currentTimeMillis()
        server.dispatcher = dojo(wallet = { notAWalletRound() })
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
        assertEquals(null, PubSyncHealth.syncedAtMillis("xpub-a"))
        val shown = lastGoodSyncOf(listOf("xpub-a"))
        val movedToNow = shown >= before
        assertTrue("movedToNow must be false (shown=$shown)", !movedToNow)
        assertEquals(0L, shown)
    }

    @Test(timeout = 60_000)
    fun `a cancelled round leaves the pubs unconfirmed and still cancels`() {
        val collection = seedTwo()
        server.dispatcher = dojo(wallet = { path -> healthy(pub = pubOf(path), fees = true) })
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state("xpub-a", "xpub-b"))
        val provenA = PubSyncHealth.syncedAtMillis("xpub-a")
        val provenB = PubSyncHealth.syncedAtMillis("xpub-b")
        assertTrue(provenA != null && provenB != null)
        cancelOnTxSave = true
        val thrown = runBlocking {
            val job = launch(Dispatchers.IO) { repo.fetchFromServer(collection.id) }
            job.join()
            job
        }
        assertTrue("the cancellation still propagates", thrown.isCancelled)
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-a"))
        assertEquals(FreshnessState.INCOMPLETE, state("xpub-b"))
        assertEquals(provenA, PubSyncHealth.syncedAtMillis("xpub-a"))
        assertEquals(provenB, PubSyncHealth.syncedAtMillis("xpub-b"))
    }

    private fun seedCollection(label: String, pubKey: String): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = label,
            pubs = arrayListOf(
                PubKeyModel(pubKey = pubKey, label = "$label key", type = AddressTypes.BIP84),
            ),
        )
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java).addNew(collection)
        return collection
    }

    /** [wallet] and [txs] return a body, or null for a 500. */
    private fun dojo(wallet: (String) -> String?, txs: () -> String? = { null }): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seen.add(path)
                val body = when {
                    path.startsWith("/wallet") -> wallet(path)
                    path.startsWith("/txs") -> txs()
                    else -> """{"status":"ok"}"""
                }
                return if (body == null) MockResponse().setResponseCode(500).setBody("""{"status":"error"}""")
                else MockResponse().setResponseCode(200).setBody(body)
            }
        }

    private fun healthy(nTx: Int = 1, pub: String = "xpub-a", fees: Boolean = false): String = """
        {"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},
        "fees":${if (fees) """{"2":5}""" else "null"}},
        "addresses":[{"address":"$pub","n_tx":$nTx,"account_index":0,"change_index":0,"final_balance":123}],
        "txs":[{"hash":"tx-$pub-1","time":1700000000,"version":1,"locktime":0,
        "result":100,"inputs":[],"out":[],"block_height":90,"confirmations":11}],
        "wallet":{"final_balance":123},"unspent_outputs":null}
    """.trimIndent()

    /** x's PoC shape: a 200 /wallet with no txs and no fee table. */
    private fun notAWalletRound(pub: String = "xpub-a"): String = """
        {"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},"fees":null},
        "addresses":[{"address":"$pub","n_tx":0,"account_index":0,"change_index":0,"final_balance":0}],
        "txs":[],"wallet":{"final_balance":0},"unspent_outputs":null}
    """.trimIndent()

    private fun provenEmptyRound(pub: String = "xpub-a"): String = """
        {"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},"fees":{"2":5}},
        "addresses":[{"address":"$pub","n_tx":0,"account_index":0,"change_index":0,"final_balance":0}],
        "txs":[],"wallet":{"final_balance":0},"unspent_outputs":null}
    """.trimIndent()

    private fun state(vararg pubs: String): FreshnessState = currentFreshnessState(pubs.toList())

    private fun round(id: String) {
        try {
            runBlocking { repo.fetchFromServer(id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // a round that throws is one of the exits under test
        }
    }

    private fun pubOf(path: String): String =
        if ("xpub-b" in path) "xpub-b" else "xpub-a"

    private fun seedTwo(): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = "two",
            pubs = arrayListOf(
                PubKeyModel(pubKey = "xpub-a", label = "a", type = AddressTypes.BIP84),
                PubKeyModel(pubKey = "xpub-b", label = "b", type = AddressTypes.BIP84),
            ),
        )
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java).addNew(collection)
        return collection
    }

    /**
     * A healthy proven round first, so the key reads CONFIRMED. Then the
     * round under test must take it off CONFIRMED (to INCOMPLETE), and the
     * last proven time must not move.
     */
    private fun assertDemotedBy(
        collection: PubKeyCollection,
        pubs: List<String>,
        healthyDispatcher: Dispatcher,
        badDispatcher: Dispatcher,
    ) {
        server.dispatcher = healthyDispatcher
        round(collection.id)
        assertEquals(FreshnessState.CONFIRMED, state(*pubs.toTypedArray()))
        val provenAt = PubSyncHealth.syncedAtMillis(pubs.first())
        assertTrue(provenAt != null)
        server.dispatcher = badDispatcher
        round(collection.id)
        assertEquals(FreshnessState.INCOMPLETE, state(pubs.first()))
        assertEquals("the proven time is not moved by an unproven round", provenAt, PubSyncHealth.syncedAtMillis(pubs.first()))
    }
}
