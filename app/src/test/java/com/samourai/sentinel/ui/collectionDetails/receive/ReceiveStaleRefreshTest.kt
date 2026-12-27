package com.samourai.sentinel.ui.collectionDetails.receive

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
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
 * #875: a stale single-collection refresh keeps the Receive waiting
 * note while it runs, and selecting the Receive tab again checks
 * staleness the way returning to the screen does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiveStaleRefreshTest {

    private val xpub =
        "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"

    private lateinit var db: SentinelRoomDb
    private val refreshed = CopyOnWriteArrayList<String>()
    private val refreshGate = CompletableDeferred<Unit>()

    @Volatile
    private var holdRefresh = false

    @Volatile
    private var failRefresh = false

    private var viewModels = ViewModelStore()
    private var viewModelCount = 0

    private fun receiveViewModel(): ReceiveViewModel =
        ViewModelProvider(
            viewModels,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ReceiveViewModel() as T
            },
        )["receive-${viewModelCount++}", ReceiveViewModel::class.java]

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { CollectionRepository() }
                    single {
                        InboundCollectionRefreshCoordinator(
                            scope = CoroutineScope(Dispatchers.Unconfined),
                            awaitReady = { true },
                            refresh = { id ->
                                refreshed.add(id)
                                if (holdRefresh) refreshGate.await()
                                // A transport failure leaves the key stale.
                                if (failRefresh) CollectionTxSyncResult.Indeterminate()
                                else CollectionTxSyncResult.Fetched(1)
                            },
                            retryDelaysMs = emptyList(),
                        )
                    }
                },
            )
        }
        PubSyncHealth.clearAll()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        viewModels.clear()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun pub() =
        PubKeyModel(pubKey = xpub, label = "Desktop key", type = AddressTypes.BIP84, account_index = 0)

    private fun collection() =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(pub()))

    private fun selection() = ReceiveOfferSelection("desktop", xpub)

    private fun provenAgo(ms: Long) {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis() - ms, incompleteHistory = false)
    }

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun coordinator(): InboundCollectionRefreshCoordinator =
        org.koin.java.KoinJavaComponent.get(InboundCollectionRefreshCoordinator::class.java)

    private fun releaseHeldRound() {
        holdRefresh = false
        refreshGate.complete(Unit)
    }

    /** Lets the posted end of the start pass run, as it does before a later tab switch. */
    private fun finishStartPass() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a stale single-collection refresh keeps the waiting note until it ends`() {
        provenAgo(120_000L)
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        assertEquals(listOf("desktop"), refreshed.toList())
        assertEquals(
            InboundCollectionRefreshCoordinator.Phase.SYNCING,
            coordinator().states.value["desktop"]?.phase,
        )

        // Give the address walk time to settle while the refresh is held.
        var settled: ReceiveOfferResolution? = null
        for (attempt in 0 until 40) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
            settled = vm.offer.value?.resolution
        }
        assertTrue("the screen's own stale refresh is a plain re-check", vm.offer.value?.paymentChecking == false)
        assertTrue(
            "the waiting note stays while the single-collection refresh runs, got $settled",
            settled is ReceiveOfferResolution.Waiting &&
                (settled as ReceiveOfferResolution.Waiting).state == FreshnessState.SYNCING,
        )
        val shown = VerifiedReceiveOffer("desktop", xpub, "shown", 0)
        val painted = ReceiveScreenState(shown, actionable = true, generation = 1, note = ReceiveNote.None)
        val state = receiveScreenState(vm.offer.value?.copy(retained = shown), selection(), painted, selection())
        assertEquals("the address stays visible while the refresh runs", shown, state.offer)
        assertTrue("the waiting note is shown while the refresh runs", state.note is ReceiveNote.Waiting)

        releaseHeldRound()
        provenAgo(0L)
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        assertTrue(
            "once the refresh ends and the key is proven, the offer is confirmed",
            vm.offer.value?.resolution is ReceiveOfferResolution.Ready,
        )
    }

    @Test
    fun `selecting the Receive tab again after more than 60 seconds asks for a stale refresh`() {
        provenAgo(0L)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        // The pager starts the Receive page while Transactions is showing.
        vm.requestOffer(collection(), pub())
        vm.setVisible(true)
        vm.onReceiveResumed()
        finishStartPass()
        assertTrue("a key proven just now asks for nothing", refreshed.isEmpty())

        // The user stays on Transactions for more than 60 seconds, then
        // switches to Receive. The page was never stopped.
        provenAgo(120_000L)
        vm.onReceiveResumed()
        assertEquals(listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `selecting the Receive tab again within 60 seconds asks for nothing`() {
        provenAgo(0L)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(collection(), pub())
        vm.setVisible(true)
        vm.onReceiveResumed()
        finishStartPass()
        vm.onReceiveResumed()
        assertTrue("a key proven within the window asks for nothing", refreshed.isEmpty())
    }

    @Test
    fun `the resume right after the screen starts does not ask twice`() {
        provenAgo(120_000L)
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(collection(), pub())
        vm.setVisible(true)
        vm.onReceiveResumed()
        finishStartPass()
        releaseHeldRound()
        waitUntil { coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("starting the screen asks for one refresh", listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `returning from Home and the resume after it ask for one refresh`() {
        provenAgo(0L)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(collection(), pub())
        vm.setVisible(true)
        vm.onReceiveResumed()
        finishStartPass()
        vm.setVisible(false)

        provenAgo(120_000L)
        holdRefresh = true
        vm.setVisible(true)
        vm.onReceiveResumed()
        finishStartPass()
        releaseHeldRound()
        waitUntil { coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("returning to the screen asks for one refresh", listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `selecting the Receive tab while its own stale refresh runs does not queue another`() {
        provenAgo(120_000L)
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(collection(), pub())
        vm.setVisible(true)
        vm.onReceiveResumed()
        finishStartPass()
        assertEquals(listOf("desktop"), refreshed.toList())

        vm.onReceiveResumed()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "the waiting note stays while the running refresh is still held",
            vm.offer.value?.resolution is ReceiveOfferResolution.Waiting,
        )
        releaseHeldRound()
        waitUntil { coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a refresh already running is not queued again", listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `the resume right after a start whose refresh already failed does not ask again`() {
        provenAgo(120_000L)
        failRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        // The view asks for the offer before the page starts, as onViewCreated does.
        vm.requestOffer(collection(), pub())
        waitUntil { coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.FAILED }
        assertEquals(listOf("desktop"), refreshed.toList())

        // Start checks staleness, and that refresh also fails at once, so
        // nothing is in flight when the resume of the same pass arrives.
        vm.setVisible(true)
        // Do not idle the main looper here: idling would run the posted
        // end of the start pass before the resume of that same pass.
        for (attempt in 0 until 400) {
            if (
                refreshed.size >= 2 &&
                coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.FAILED
            ) break
            Thread.sleep(25)
        }
        assertEquals(
            "the start refresh failed and is no longer in flight",
            InboundCollectionRefreshCoordinator.Phase.FAILED,
            coordinator().states.value["desktop"]?.phase,
        )
        val afterStart = refreshed.size
        vm.onReceiveResumed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            "the resume that follows the start does not ask again after the start refresh failed",
            afterStart,
            refreshed.size,
        )
    }
}
