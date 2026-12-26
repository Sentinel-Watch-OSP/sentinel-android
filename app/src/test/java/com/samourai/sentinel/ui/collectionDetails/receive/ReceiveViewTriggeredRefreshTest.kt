package com.samourai.sentinel.ui.collectionDetails.receive

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.SentinelState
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
 * #844 slice 2: opening the Receive screen is a view trigger.
 *
 * A key not proven synced within the window asks the coordinator for
 * that collection alone; a key proven within the window, or no Dojo
 * paired, asks for nothing. A waiting offer carries when the keys were
 * last proven, so the screen can say so with the Send screen's copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiveViewTriggeredRefreshTest {

    private lateinit var db: SentinelRoomDb
    private val refreshed = CopyOnWriteArrayList<String>()

    /** Holds one coordinator round mid-refresh when a test asks. */
    private val refreshGate = CompletableDeferred<Unit>()
    @Volatile
    private var holdRefresh = false

    /**
     * Every ViewModel here is cleared after its test, so its
     * coordinator collector and address reservation die with it.
     */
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
                                CollectionTxSyncResult.Fetched(1)
                            },
                        )
                    }
                },
            )
        }
        PubSyncHealth.clearAll()
        check(!SentinelState.isTestNet())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        viewModels.clear()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun desktop(): PubKeyCollection =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(receivePub()))

    private fun receivePub(): PubKeyModel =
        PubKeyModel(pubKey = "pub-key-a", label = "Desktop key", type = AddressTypes.BIP84, account_index = 0)

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    @Test
    fun `opening on never-proven keys asks the coordinator for that collection alone`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(desktop(), receivePub())
        assertEquals(listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `keys proven within the window ask for nothing`() {
        PubSyncHealth.markSynced("pub-key-a", System.currentTimeMillis(), incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(desktop(), receivePub())
        assertTrue(refreshed.isEmpty())
    }

    @Test
    fun `no Dojo paired asks for nothing`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.requestOffer(desktop(), receivePub())
        assertTrue(refreshed.isEmpty())
    }

    @Test
    fun `a waiting offer says when the keys were last proven`() {
        PubSyncHealth.markSynced("pub-key-a", 5_000L, incompleteHistory = true)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        waitUntil {
            val resolution = vm.offer.value?.resolution
            resolution is ReceiveOfferResolution.Waiting && resolution.state == FreshnessState.INCOMPLETE
        }
        val resolution = vm.offer.value?.resolution
        assertTrue("the offer must be waiting on incomplete history", resolution is ReceiveOfferResolution.Waiting)
        assertEquals(5_000L, (resolution as ReceiveOfferResolution.Waiting).lastGoodSync)
    }

    @Test
    fun `an initial waiting emission carries when the keys were last proven`() {
        PubSyncHealth.markSynced("pub-key-a", 5_000L, incompleteHistory = true)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(desktop(), receivePub())
        val first = vm.offer.value?.resolution
        assertTrue("the first emission must be waiting", first is ReceiveOfferResolution.Waiting)
        assertEquals(5_000L, (first as ReceiveOfferResolution.Waiting).lastGoodSync)
    }

    private fun coordinator(): InboundCollectionRefreshCoordinator =
        org.koin.java.KoinJavaComponent.get(InboundCollectionRefreshCoordinator::class.java)

    private fun releaseHeldRound() {
        holdRefresh = false
        refreshGate.complete(Unit)
    }

    @Test
    fun `opening after the clock moved backward asks for a fresh re-check`() {
        // Proven sync stamped 10 minutes ahead of the rolled-back clock.
        PubSyncHealth.markSynced("pub-key-a", System.currentTimeMillis() + 10 * 60_000L, incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.requestOffer(desktop(), receivePub())
        assertEquals(listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `returning after the clock moved backward asks for a fresh re-check`() {
        PubSyncHealth.markSynced("pub-key-a", System.currentTimeMillis(), incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        assertTrue("a key proven just now asks for nothing", refreshed.isEmpty())
        vm.setVisible(false)
        PubSyncHealth.clearAll()
        PubSyncHealth.markSynced("pub-key-a", System.currentTimeMillis() + 10 * 60_000L, incompleteHistory = false)
        vm.setVisible(true)
        assertEquals(listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `opening while a payment round is running keeps the payment label`() {
        holdRefresh = true
        // A payment-driven round starts first and is held mid-refresh.
        coordinator().request(listOf("desktop"))
        assertEquals(InboundCollectionRefreshCoordinator.Phase.SYNCING, coordinator().states.value["desktop"]?.phase)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("a round this screen did not start is not its own", vm.selfRefresh)
        assertTrue("the offer keeps the payment label", vm.offer.value?.paymentChecking == true)
        assertPaymentCheckKeepsAddressVisible(vm, ReceiveOfferSelection("desktop", "pub-key-a"))
        assertTrue("the address stays hidden while waiting", vm.offer.value?.resolution is ReceiveOfferResolution.Waiting)
        releaseHeldRound()
    }

    @Test
    fun `returning while a payment round is running keeps the payment label`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        // Let the screen's own open round finish, so its flag clears.
        waitUntil { coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(vm.selfRefresh)
        vm.setVisible(false)

        holdRefresh = true
        coordinator().request(listOf("desktop"))
        vm.setVisible(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("a round this screen did not start is not its own", vm.selfRefresh)
        assertTrue("the offer keeps the payment label", vm.offer.value?.paymentChecking == true)
        assertTrue("the address stays hidden while waiting", vm.offer.value?.resolution is ReceiveOfferResolution.Waiting)
        releaseHeldRound()
    }

    @Test
    fun `returning while the screen's own round is running keeps the plain re-check label`() {
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        assertTrue(vm.selfRefresh)
        vm.setVisible(false)
        vm.setVisible(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the screen's own round stays its own", vm.selfRefresh)
        assertFalse("the screen's own round is a plain re-check", vm.offer.value?.paymentChecking == true)
        releaseHeldRound()
    }

    @Test
    fun `opening with no round running shows the plain re-check label`() {
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.selfRefresh)
        assertFalse(vm.offer.value?.paymentChecking == true)
        assertRoutineCheckKeepsAddressVisible(vm, ReceiveOfferSelection("desktop", "pub-key-a"))
        releaseHeldRound()
    }

    @Test
    fun `asking again for the same selection keeps the screen's own round label`() {
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        assertTrue("the open itself must have started a self round", vm.selfRefresh)
        // A recreated view (rotation, returning from another screen)
        // asks for the same collection and key again.
        vm.requestOffer(desktop(), receivePub())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the same selection keeps the screen's own round", vm.selfRefresh)
        assertFalse("the screen's own round is a plain re-check", vm.offer.value?.paymentChecking == true)
        assertTrue("the address stays hidden while waiting", vm.offer.value?.resolution is ReceiveOfferResolution.Waiting)
        assertRoutineCheckKeepsAddressVisible(vm, ReceiveOfferSelection("desktop", "pub-key-a"))
        releaseHeldRound()
    }

    @Test
    fun `a different selection drops a leftover self-round flag and keeps the payment label`() {
        holdRefresh = true
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(desktop(), receivePub())
        assertTrue("the open itself must have started a self round", vm.selfRefresh)
        // A payment-driven round is held mid-refresh on another collection.
        val mobilePub = PubKeyModel(pubKey = "pub-key-b", label = "Mobile key", type = AddressTypes.BIP84, account_index = 0)
        val mobile = PubKeyCollection(collectionLabel = "Mobile", id = "mobile", pubs = arrayListOf(mobilePub))
        coordinator().request(listOf("mobile"))
        assertEquals(InboundCollectionRefreshCoordinator.Phase.SYNCING, coordinator().states.value["mobile"]?.phase)
        vm.requestOffer(mobile, mobilePub)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("a new selection is not this screen's own round", vm.selfRefresh)
        assertTrue("the other collection's payment round keeps its label", vm.offer.value?.paymentChecking == true)
        assertPaymentCheckKeepsAddressVisible(vm, ReceiveOfferSelection("mobile", "pub-key-b"))
        releaseHeldRound()
    }

    /**
     * #868: a payment check no longer blanks the screen. Whatever
     * address of this selection is shown stays shown, and it is not
     * copyable while the payment check runs.
     */
    private fun assertPaymentCheckKeepsAddressVisible(vm: ReceiveViewModel, selection: ReceiveOfferSelection) {
        val update = vm.offer.value
        assertTrue(update?.paymentChecking == true)
        val shown = VerifiedReceiveOffer(selection.collectionId, selection.pubKey, "shown", 0)
        val painted = ReceiveScreenState(shown, actionable = true, generation = 1, note = ReceiveNote.None)
        val state = receiveScreenState(update, selection, painted, selection)
        assertEquals("the shown address stays visible during a payment check", shown, state.offer)
        assertFalse("a payment check closes copy and share", state.actionable)
    }

    /**
     * #868: a routine re-check no longer blanks the screen. A verified
     * address of this selection stays shown and copyable.
     */
    private fun assertRoutineCheckKeepsAddressVisible(vm: ReceiveViewModel, selection: ReceiveOfferSelection) {
        val update = vm.offer.value
        assertFalse(update?.paymentChecking == true)
        assertTrue(update?.resolution is ReceiveOfferResolution.Waiting)
        val shown = VerifiedReceiveOffer(selection.collectionId, selection.pubKey, "shown", 0)
        val painted = ReceiveScreenState(shown, actionable = true, generation = 1, note = ReceiveNote.None)
        val state = receiveScreenState(update?.copy(retained = shown), selection, painted, selection)
        assertEquals("the verified address stays visible during a routine re-check", shown, state.offer)
        assertTrue("a routine re-check keeps the verified address copyable", state.actionable)
    }
}
