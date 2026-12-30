package com.samourai.sentinel.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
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
import timber.log.Timber

/**
 * #769: fetchFromServer applied the /wallet answer's account_index and
 * change_index as a plain write, before the round's outcome was known. A
 * round that later turned indeterminate left an unproven answer's counters
 * behind, and a buggy or hostile Dojo could move them either way.
 *
 * The counters now move per pub, once that pub's own answer and history
 * are on disk (a failed sibling pub does not freeze the healthy ones), as
 * a monotonic max under a lock. A proven jump larger than the receive gap
 * applies at once and raises a user notice (not on the first fetch after
 * an import). These tests go through the real
 * [TransactionsRepository.fetchFromServer] against a [MockWebServer] Dojo
 * on loopback, the PubSyncIsolationTest harness shape. Synthetic keys only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnprovenIndexTest {

    private val direct = Executor { it.run() }

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var repo: TransactionsRepository
    private val logs = CopyOnWriteArrayList<String>()
    private val storedReadFailsFor = CopyOnWriteArrayList<String>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            logs += message
        }
    }

    @Before
    fun setUp() {
        Timber.plant(tree)
        logs.clear()
        storedReadFailsFor.clear()
        IndexJumpNotice.clearAll()
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        File(app.filesDir, "app_wallet/utxo.meta.payload").delete()
        File(app.filesDir, "app_wallet/utxo.meta.payload.bak").delete()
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
                    single { com.samourai.sentinel.data.db.SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single<TxDao> {
                        val real = db.txDao()
                        object : TxDao by real {
                            override suspend fun countForPub(collectionId: String, pubKey: String): Int {
                                // a pub whose stored-row read throws, after its
                                // /wallet answer was parsed and staged
                                if (pubKey in storedReadFailsFor) throw IllegalStateException("stored read")
                                return real.countForPub(collectionId, pubKey)
                            }
                        }
                    }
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
        UtxoMetaUtil.clearAll()
        DojoReachability.reset()
    }

    @After
    fun tearDown() {
        server.shutdown()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
        Timber.uproot(tree)
        DojoReachability.reset()
    }

    @Test(timeout = 60_000)
    fun `a proven round advances the counters`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(9, 12))

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        assertCounters(collection, XPUB_A, 9, 12)
        assertTrue(logs.none { it.contains("receive gap") })
    }

    @Test(timeout = 60_000)
    fun `a round where every pub fails never moves the counters`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(40, 50), failing = setOf(XPUB_A))
        try {
            runBlocking { repo.fetchFromServer(collection.id) }
            org.junit.Assert.fail("expected every pub failing to throw")
        } catch (_: ApiService.DojoApiError) {
            // One pub, one failing call: the round throws instead of
            // returning Indeterminate. Either way nothing was staged.
        }
        assertCounters(collection, XPUB_A, 5, 7)
    }

    /**
     * M1: the same shape as the review's PoC. One of two pubs fails its
     * /wallet call; the healthy pub's answer is on disk, so its counters
     * advance. The failed pub keeps what it had.
     */
    @Test(timeout = 60_000)
    fun `a failing sibling pub does not freeze the healthy pubs counters`() {
        val collection = seed(Pub(XPUB_A, 5, 7), Pub(XPUB_B, 3, 4))
        server.dispatcher = answering(
            XPUB_A to Answer(9, 12),
            XPUB_B to Answer(30, 31),
            failing = setOf(XPUB_B),
        )

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue("a partial round stays Indeterminate", result is CollectionTxSyncResult.Indeterminate)
        assertCounters(collection, XPUB_A, 9, 12)
        assertCounters(collection, XPUB_B, 3, 4)
        // the other way round: the first pub fails, the second advances
        val second = seed(Pub(XPUB_A, 5, 7), Pub(XPUB_B, 3, 4))
        server.dispatcher = answering(
            XPUB_A to Answer(9, 12),
            XPUB_B to Answer(30, 31),
            failing = setOf(XPUB_A),
        )
        runBlocking { repo.fetchFromServer(second.id) }
        assertCounters(second, XPUB_A, 5, 7)
        assertCounters(second, XPUB_B, 30, 31)
    }

    /**
     * A pub can fail after its answer was staged (here its stored-row
     * read throws). Its history is not on disk, so its counters stay,
     * while the healthy sibling advances.
     */
    @Test(timeout = 60_000)
    fun `a pub that fails after staging keeps its counters`() {
        val collection = seed(Pub(XPUB_A, 5, 7), Pub(XPUB_B, 3, 4))
        storedReadFailsFor += XPUB_B
        server.dispatcher = answering(XPUB_A to Answer(9, 12), XPUB_B to Answer(30, 31))

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Indeterminate)
        assertCounters(collection, XPUB_A, 9, 12)
        assertCounters(collection, XPUB_B, 3, 4)
    }

    /**
     * L1: the round's own proof still gates the counters. The answer
     * parses and carries counters, but has no txs and no fee table, so
     * the round is not a wallet round (nothing is written, Indeterminate)
     * and the staged counters must not move.
     */
    @Test(timeout = 60_000)
    fun `an unproven round stages counters but never applies them`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(40, 50, withTxs = false))

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Indeterminate)
        assertCounters(collection, XPUB_A, 5, 7)
        // the same answer with a transaction in it is a proven round
        server.dispatcher = answering(XPUB_A to Answer(40, 50))
        val proven = runBlocking { repo.fetchFromServer(collection.id) }
        assertTrue(proven is CollectionTxSyncResult.Fetched)
        assertCounters(collection, XPUB_A, 40, 50)
    }

    @Test(timeout = 60_000)
    fun `a lower answer never decreases the counters`() {
        val collection = seed(Pub(XPUB_A, 50, 60))
        server.dispatcher = answering(XPUB_A to Answer(5, 7))

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        assertCounters(collection, XPUB_A, 50, 60)
    }

    /** Info: one counter in the answer moves only that counter (M7). */
    @Test(timeout = 60_000)
    fun `an answer with only the account counter still advances it`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(9, null))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertCounters(collection, XPUB_A, 9, 7)

        server.dispatcher = answering(XPUB_A to Answer(null, 12))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertCounters(collection, XPUB_A, 9, 12)
    }

    /**
     * Info: exactly the receive gap raises no notice (the boundary, M4).
     * Every jump applies at once; only a larger one is announced.
     */
    @Test(timeout = 60_000)
    fun `an advance of exactly the receive gap applies without a notice`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(5 + 100, 7 + 100))

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        assertCounters(collection, XPUB_A, 105, 107)
        assertFalse(IndexJumpNotice.consume(collection.id))
        assertTrue(logs.none { it.contains("receive gap") })
    }

    /**
     * L2: a proven jump past the gap applies at once, and the user is told
     * once. The log line names the pub's position, never its key.
     */
    @Test(timeout = 60_000)
    fun `a proven jump past the receive gap applies at once and raises a notice`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(5 + 101, 7 + 1))

        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 5 + 101, 7 + 1)
        assertTrue(logs.any { it.contains("receive gap") })
        assertTrue(
            "jump logs never carry the pub key",
            logs.filter { it.contains("receive gap") }.none { it.contains(XPUB_A) },
        )
        assertTrue("the notice is raised", IndexJumpNotice.consume(collection.id))
        assertFalse("and only once", IndexJumpNotice.consume(collection.id))
    }

    @Test(timeout = 60_000)
    fun `a change counter jump alone raises the notice`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(5 + 1, 7 + 101))

        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 6, 7 + 101)
        assertTrue(IndexJumpNotice.consume(collection.id))
    }

    /**
     * M1 of the re-review, the PoC scenario: a wallet with a deep history
     * is imported (the pub starts at 0/1) and the Dojo's next index is far
     * past the gap. Receive and the change walk read these counters
     * directly, so the first proven round must apply them, with no notice
     * (a jump on the first fetch is expected), and a restart must still
     * see them.
     */
    @Test(timeout = 60_000)
    fun `the first fetch after an import applies a deep wallet at once`() {
        runBlocking { collections().read() }
        val collection = seed(Pub(XPUB_A, 0, 1))
        runBlocking { collections().syncNow() }
        server.dispatcher = answering(XPUB_A to Answer(500, 501))

        val result = runBlocking { repo.fetchFromServer(collection.id) }

        assertTrue(result is CollectionTxSyncResult.Fetched)
        assertCounters(collection, XPUB_A, 500, 501)
        assertFalse("no notice for the expected first jump", IndexJumpNotice.consume(collection.id))
        assertTrue(logs.none { it.contains("receive gap") })

        val deadline = System.currentTimeMillis() + 15_000
        while (reloadedPub(collection, XPUB_A).account_index != 500 &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        // a restart reads the same counters: Receive shows past 500 again
        val restarted = reloadedPub(collection, XPUB_A)
        assertEquals(500, restarted.account_index)
        assertEquals(501, restarted.change_index)
    }

    /**
     * L1: "first fetch" is the persisted per-pub flag, not the counters. A
     * wallet that stayed at its import counters through earlier rounds and
     * later gets a far answer still raises the notice.
     */
    @Test(timeout = 60_000)
    fun `a wallet still at its import counters raises the notice on a later jump`() {
        val collection = seed(Pub(XPUB_A, 0, 1))
        server.dispatcher = answering(XPUB_A to Answer(0, 1))
        runBlocking { repo.fetchFromServer(collection.id) }
        runBlocking { repo.fetchFromServer(collection.id) }
        assertFalse(IndexJumpNotice.consume(collection.id))
        assertEquals(true, collections().findById(collection.id)!!.pubs[0].provenRoundSeen)

        server.dispatcher = answering(XPUB_A to Answer(5000, 5001))
        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 5000, 5001)
        assertTrue(IndexJumpNotice.consume(collection.id))
    }

    /** A counter that moved past the import values on the very first round is still a first fetch. */
    @Test(timeout = 60_000)
    fun `the counters no longer decide what a first fetch is`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(5 + 300, 7))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertCounters(collection, XPUB_A, 5 + 300, 7)
        assertFalse(IndexJumpNotice.consume(collection.id))

        server.dispatcher = answering(XPUB_A to Answer(5 + 600, 7))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertTrue(IndexJumpNotice.consume(collection.id))
    }

    /** L1: the flag survives a restart, and stored data without the field reads as "not seen". */
    @Test(timeout = 60_000)
    fun `the proven round flag is persisted and absent data reads as not seen`() {
        runBlocking { collections().read() }
        val collection = seed(Pub(XPUB_A, 0, 1))
        runBlocking { collections().syncNow() }
        assertEquals(false, reloadedPub(collection, XPUB_A).provenRoundSeen ?: false)

        server.dispatcher = answering(XPUB_A to Answer(0, 1))
        runBlocking { repo.fetchFromServer(collection.id) }

        val deadline = System.currentTimeMillis() + 15_000
        while (reloadedPub(collection, XPUB_A).provenRoundSeen != true &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        assertEquals(true, reloadedPub(collection, XPUB_A).provenRoundSeen)

        // a payload written before the field existed has no provenRoundSeen key
        val legacy = com.samourai.sentinel.helpers.gson.fromJson(
            """{"pubKey":"xpub-a","label":"a","account_index":0,"change_index":1}""",
            PubKeyModel::class.java,
        )
        assertTrue(legacy.provenRoundSeen != true)
    }

    /**
     * L2: an answer that cannot be a BIP32 index is not applied, so it can
     * never pin the counter at Int.MAX_VALUE, and the refusal is announced.
     */
    @Test(timeout = 60_000)
    fun `an impossible counter answer is not applied and is announced`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(Int.MAX_VALUE, -1))

        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 5, 7)
        assertTrue(IndexJumpNotice.consume(collection.id))
        // an honest answer afterwards still applies
        server.dispatcher = answering(XPUB_A to Answer(9, 12))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertCounters(collection, XPUB_A, 9, 12)
    }

    @Test(timeout = 60_000)
    fun `a negative counter answer alone is refused and announced`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(6, -1))

        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 6, 7)
        assertTrue(IndexJumpNotice.consume(collection.id))

        // and a negative account answer on its own
        server.dispatcher = answering(XPUB_A to Answer(-1, 8))
        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 6, 8)
        assertTrue(IndexJumpNotice.consume(collection.id))
    }

    /**
     * A proven round whose answer carries no counters still marks the pub as
     * seen, so a later far answer raises the notice.
     */
    @Test(timeout = 60_000)
    fun `a proven round without counters still ends the first fetch`() {
        val collection = seed(Pub(XPUB_A, 0, 1))
        server.dispatcher = answering(XPUB_A to Answer(null, null))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertEquals(true, collections().findById(collection.id)!!.pubs[0].provenRoundSeen)

        server.dispatcher = answering(XPUB_A to Answer(5000, 5001))
        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 5000, 5001)
        assertTrue(IndexJumpNotice.consume(collection.id))
    }

    @Test(timeout = 60_000)
    fun `the highest usable derivation index is still applied`() {
        val collection = seed(Pub(XPUB_A, Int.MAX_VALUE - 2, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(Int.MAX_VALUE - 1, 7))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertCounters(collection, XPUB_A, Int.MAX_VALUE - 1, 7)
    }

    /** L2: a counter far beyond normal use is announced even when the step is small. */
    @Test(timeout = 60_000)
    fun `a counter above the sanity limit raises the notice on a small step`() {
        val collection = seed(Pub(XPUB_A, 1_000_000, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(1_000_001, 7))
        runBlocking { repo.fetchFromServer(collection.id) }
        assertCounters(collection, XPUB_A, 1_000_001, 7)
        assertTrue(IndexJumpNotice.consume(collection.id))

        val atLimit = seed(Pub(XPUB_B, 999_999, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_B to Answer(1_000_000, 7))
        runBlocking { repo.fetchFromServer(atLimit.id) }
        assertFalse(IndexJumpNotice.consume(atLimit.id))
    }

    /** A notice names its own collection, not another one. */
    @Test(timeout = 60_000)
    fun `a notice is raised for the collection that jumped only`() {
        val jumper = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        val other = seed(Pub(XPUB_B, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(5 + 200, 7), XPUB_B to Answer(6, 8))

        runBlocking { repo.fetchFromServer(jumper.id) }
        runBlocking { repo.fetchFromServer(other.id) }

        assertFalse(IndexJumpNotice.consume(other.id))
        assertTrue(IndexJumpNotice.consume(jumper.id))
    }

    /** An unproven round applies nothing and raises no notice. */
    @Test(timeout = 60_000)
    fun `an unproven round with a far answer raises no notice`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        seenProvenRound()
        server.dispatcher = answering(XPUB_A to Answer(5 + 300, 7 + 300, withTxs = false))

        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 5, 7)
        assertFalse(IndexJumpNotice.consume(collection.id))
    }

    /** A lower answer after a jump never walks the counters back. */
    @Test(timeout = 60_000)
    fun `a lower answer after a jump keeps the jump`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(5 + 300, 7 + 300))
        runBlocking { repo.fetchFromServer(collection.id) }
        server.dispatcher = answering(XPUB_A to Answer(6, 8))
        runBlocking { repo.fetchFromServer(collection.id) }

        assertCounters(collection, XPUB_A, 5 + 300, 7 + 300)
    }

    /** A key stored twice in one collection is one wallet: every copy advances. */
    @Test(timeout = 60_000)
    fun `a key stored twice advances every copy`() {
        val collection = seed(Pub(XPUB_A, 5, 7), Pub(XPUB_A, 5, 7))
        server.dispatcher = answering(XPUB_A to Answer(9, 12))

        runBlocking { repo.fetchFromServer(collection.id) }

        val pubs = collections().findById(collection.id)!!.pubs
        assertEquals(listOf(9, 9), pubs.map { it.account_index })
        assertEquals(listOf(12, 12), pubs.map { it.change_index })
    }

    /**
     * L4: the advance reaches the payload. A brand-new repository
     * reading the same file, as after a restart, sees it.
     */
    @Test(timeout = 60_000)
    fun `an applied advance is persisted for a restart`() {
        runBlocking { collections().read() }
        val collection = seed(Pub(XPUB_A, 5, 7))
        runBlocking { collections().syncNow() }
        assertEquals(5, reloadedPub(collection, XPUB_A).account_index)

        server.dispatcher = answering(XPUB_A to Answer(9, 12))
        runBlocking { repo.fetchFromServer(collection.id) }

        val deadline = System.currentTimeMillis() + 15_000
        while (reloadedPub(collection, XPUB_A).account_index != 9 &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        val onDisk = reloadedPub(collection, XPUB_A)
        assertEquals(9, onDisk.account_index)
        assertEquals(12, onDisk.change_index)
    }

    /**
     * L3: concurrent applies never lose the higher value. Many threads
     * race ascending and descending answers at the live pub; the stored
     * counter ends at the highest answer and is never seen going down.
     */
    @Test(timeout = 120_000)
    fun `concurrent applies keep the highest counter`() {
        val collection = seed(Pub(XPUB_A, 0, 0))
        val live = collections().findById(collection.id)!!.pubs[0]
        val failure = AtomicBoolean(false)
        val start = CountDownLatch(1)
        val workers = (0 until 8).map { worker ->
            thread {
                start.await()
                var last = 0
                for (step in 1..3000) {
                    val answer = if (worker % 2 == 0) step else 3001 - step
                    repo.applyProvenIndexes(collection.id, listOf(Triple(XPUB_A, answer, answer)))
                    val seen = live.account_index
                    if (seen < last || live.change_index < 0) failure.set(true)
                    last = seen
                }
            }
        }
        start.countDown()
        workers.forEach { it.join() }

        assertFalse("a counter went backwards", failure.get())
        assertEquals(3000, live.account_index)
        assertEquals(3000, live.change_index)
    }

    /**
     * L3: the read-compare-write runs under the live pub's monitor. A
     * thread holding that monitor blocks an apply until it lets go.
     */
    @Test(timeout = 60_000)
    fun `an apply waits for the live pub's monitor`() {
        val collection = seed(Pub(XPUB_A, 5, 7))
        val live = collections().findById(collection.id)!!.pubs[0]
        val applier = thread(start = false) {
            repo.applyProvenIndexes(collection.id, listOf(Triple(XPUB_A, 9, 12)))
        }
        synchronized(live) {
            applier.start()
            applier.join(500)
            assertTrue("the apply must wait for the monitor", applier.isAlive)
            assertEquals(5, live.account_index)
        }
        applier.join()
        assertEquals(9, live.account_index)
        assertEquals(12, live.change_index)
    }

    //
    // Harness
    //

    private data class Pub(val key: String, val account: Int, val change: Int)

    /** One pub's /wallet answer. A null counter is left out of the body. */
    private data class Answer(val account: Int?, val change: Int?, val withTxs: Boolean = true)

    private fun seed(vararg pubs: Pub): PubKeyCollection {
        val collection = PubKeyCollection(
            collectionLabel = "one",
            pubs = ArrayList(
                pubs.map {
                    PubKeyModel(
                        pubKey = it.key,
                        label = "pub",
                        type = AddressTypes.BIP84,
                        balance = 100L,
                        account_index = it.account,
                        change_index = it.change,
                    )
                },
            ),
        )
        collections().addNew(collection)
        return collection
    }

    private fun assertCounters(collection: PubKeyCollection, key: String, account: Int, change: Int) {
        val pub = collections().findById(collection.id)!!.pubs.first { it.pubKey == key }
        assertEquals("account_index of $key", account, pub.account_index)
        assertEquals("change_index of $key", change, pub.change_index)
    }

    /** Marks every stored pub as having completed a proven round already. */
    private fun seenProvenRound() {
        for (collection in collections().collectionsSnapshot()) {
            for (pub in collection.pubs) pub.provenRoundSeen = true
        }
    }

    private fun reloadedPub(collection: PubKeyCollection, key: String): PubKeyModel {
        val fresh = CollectionRepository()
        runBlocking { fresh.read() }
        return fresh.findById(collection.id)!!.pubs.first { it.pubKey == key }
    }

    /**
     * Each /wallet call is answered from [answers] by the pub it asks
     * for. A pub in [failing] gets a Dojo status=error instead, so it
     * fails alone. Every other route answers ok.
     */
    private fun answering(
        vararg answers: Pair<String, Answer>,
        failing: Set<String> = emptySet(),
    ): Dispatcher {
        val byPub = answers.toMap()
        return object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/wallet")) {
                    val key = byPub.keys.first { path.contains("active=$it") }
                    if (key in failing) {
                        return MockResponse().setResponseCode(500).setBody(
                            """{"status":"error","error":{"message":"rejected"}}""",
                        )
                    }
                    return MockResponse().setResponseCode(200).setBody(walletJson(key, byPub.getValue(key)))
                }
                return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            }
        }
    }

    private fun walletJson(key: String, answer: Answer): String {
        val counters = listOfNotNull(
            answer.account?.let { """"account_index":$it""" },
            answer.change?.let { """"change_index":$it""" },
        ).joinToString(",")
        val txs = if (answer.withTxs) {
            """[{"hash":"new-$key","time":1700000000,"version":1,"locktime":0,
            "result":100,"inputs":[],"out":[],"block_height":90}]"""
        } else {
            "[]"
        }
        val utxos = if (answer.withTxs) {
            """[{"tx_hash":"new-$key","tx_output_n":0,"value":100}]"""
        } else {
            "[]"
        }
        return """
            {"info":{"latest_block":{"hash":"tip","height":100,"time":1700000000},"fees":null},
            "addresses":[{"address":"$key",${if (counters.isEmpty()) "" else "$counters,"}"final_balance":100,"n_tx":1}],
            "txs":$txs,
            "wallet":{"final_balance":100},
            "unspent_outputs":$utxos}
        """.trimIndent()
    }

    private fun collections(): CollectionRepository =
        org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)

    private companion object {
        const val XPUB_A = "xpub-a"
        const val XPUB_B = "xpub-b"
    }
}
