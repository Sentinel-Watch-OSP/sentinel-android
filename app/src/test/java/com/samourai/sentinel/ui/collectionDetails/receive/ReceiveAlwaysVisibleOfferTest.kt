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
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.db.entity.LabelEntry
import com.samourai.sentinel.ui.collectionDetails.send.derivedReceiveAddress
import kotlinx.coroutines.runBlocking
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * #868: the Receive screen shows an address from its first frame and
 * keeps a verified address on screen through routine re-checks and
 * payment checks, instead of blanking it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceiveAlwaysVisibleOfferTest {

    private val xpub =
        "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"
    private val otherXpub =
        "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8"

    private lateinit var db: SentinelRoomDb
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
                            refresh = {
                                if (holdRefresh) refreshGate.await()
                                // A transport failure that leaves the
                                // pre-payment freshness CONFIRMED.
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

    private fun pub(key: String = xpub) =
        PubKeyModel(pubKey = key, label = "Desktop key", type = AddressTypes.BIP84, account_index = 0)

    private fun collection(key: String = xpub) =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(pub(key)))

    private fun selection(key: String = xpub) = ReceiveOfferSelection("desktop", key)

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun coordinator(): InboundCollectionRefreshCoordinator =
        org.koin.java.KoinJavaComponent.get(InboundCollectionRefreshCoordinator::class.java)

    @Test
    fun `opening on unconfirmed keys carries a local preview address from the first emission`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        // The local derivation runs off the main thread, once per request.
        waitUntil { vm.offer.value?.preview != null }
        val first = vm.offer.value
        assertTrue(first?.resolution is ReceiveOfferResolution.Waiting)
        val preview = first?.preview
        assertNotNull("the first emission carries an address to show", preview)
        assertTrue(preview!!.address.startsWith("bc1"))
        assertEquals(0, preview.index)
        val state = receiveScreenState(first, selection(), null, null)
        assertEquals(preview, state.offer)
        assertTrue("a locally checked address is copyable with an advisory", state.actionable)
    }

    @Test
    fun `a routine re-check after a verified offer keeps that offer as retained`() {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis(), incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        val ready = vm.offer.value?.resolution as? ReceiveOfferResolution.Ready
        assertNotNull("the confirmed keys resolve a verified offer", ready)
        val verified = ready!!.offer
        val painted = receiveScreenState(vm.offer.value, selection(), null, null)
        assertTrue(painted.actionable)

        // Asking again for the same selection, as a recreated view does,
        // starts with a waiting emission that keeps the verified offer.
        vm.requestOffer(collection(), pub())
        val recheck = vm.offer.value
        assertTrue(recheck?.resolution is ReceiveOfferResolution.Waiting)
        assertEquals(verified, recheck?.retained)
        val state = receiveScreenState(recheck, selection(), painted, selection())
        assertEquals("the verified address stays on screen during the re-check", verified, state.offer)
        assertTrue(state.actionable)
    }

    @Test
    fun `a payment round keeps the verified offer on screen and copyable`() {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis(), incompleteHistory = false)
        val vm = receiveViewModel()
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        val verified = (vm.offer.value?.resolution as ReceiveOfferResolution.Ready).offer
        val painted = receiveScreenState(vm.offer.value, selection(), null, null)
        shadowOf(Looper.getMainLooper()).idle()

        holdRefresh = true
        coordinator().request(listOf("desktop"))
        shadowOf(Looper.getMainLooper()).idle()
        val checking = vm.offer.value
        assertTrue("a payment round labels the check", checking?.paymentChecking == true)
        assertEquals("a payment check forgets the verified offer", null, checking?.retained)
        // The pre-payment state is never resolved while the refresh is held.
        Thread.sleep(150)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.offer.value?.paymentChecking == true)
        assertTrue(vm.offer.value?.resolution is ReceiveOfferResolution.Waiting)
        val state = receiveScreenState(checking, selection(), painted, selection())
        assertEquals("the address stays visible during the payment check", verified, state.offer)
        assertTrue("copy and share stay open while the payment is checked", state.actionable)

        holdRefresh = false
        refreshGate.complete(Unit)
    }

    @Test
    fun `switching to another key never carries the previous key preview`() {
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.preview != null }
        val firstPreview = vm.offer.value?.preview
        assertNotNull(firstPreview)
        vm.requestOffer(collection(otherXpub), pub(otherXpub))
        waitUntil { vm.offer.value?.preview != null }
        val switched = vm.offer.value
        assertEquals(selection(otherXpub), switched?.selection)
        assertEquals(null, switched?.retained)
        val otherPreview = switched?.preview
        assertNotNull(otherPreview)
        assertTrue(otherPreview!!.address != firstPreview!!.address)
        // The fragment clears its painted state on a selection change.
        val state = receiveScreenState(switched, selection(otherXpub), null, selection(otherXpub))
        assertEquals(otherPreview, state.offer)
        // A late result for the old key cannot repaint the new selection.
        val late = receiveScreenState(
            switched?.copy(selection = selection(), preview = firstPreview),
            selection(otherXpub),
            state,
            selection(otherXpub),
        )
        assertEquals(otherPreview, late.offer)
    }

    private fun twoKeyCollection() = PubKeyCollection(
        collectionLabel = "Desktop",
        id = "desktop",
        pubs = arrayListOf(pub(xpub), pub(otherXpub)),
    )

    /** Verified offer shown, payment round held, then the round fails unproven. */
    private fun failedPaymentLock(vm: ReceiveViewModel): Pair<VerifiedReceiveOffer, ReceiveScreenState> {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis(), incompleteHistory = false)
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(twoKeyCollection(), pub())
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        val verified = (vm.offer.value?.resolution as ReceiveOfferResolution.Ready).offer
        var painted = receiveScreenState(vm.offer.value, selection(), null, null)
        assertTrue(painted.actionable)
        shadowOf(Looper.getMainLooper()).idle()

        holdRefresh = true
        coordinator().request(listOf("desktop"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.offer.value?.paymentChecking == true)
        painted = receiveScreenState(vm.offer.value, selection(), painted, selection())
        assertTrue(painted.actionable)

        failRefresh = true
        holdRefresh = false
        refreshGate.complete(Unit)
        waitUntil {
            coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.FAILED &&
                vm.offer.value?.paymentChecking == false &&
                vm.offer.value?.resolution !is ReceiveOfferResolution.Waiting
        }
        shadowOf(Looper.getMainLooper()).idle()
        return verified to painted
    }

    @Test
    fun `a failed payment refresh keeps the watched address copyable with an advisory`() {
        val vm = receiveViewModel()
        val (verified, painted) = failedPaymentLock(vm)
        val settled = vm.offer.value
        assertEquals(InboundCollectionRefreshCoordinator.Phase.FAILED, coordinator().states.value["desktop"]?.phase)
        assertEquals("the failed payment check keeps the watched address marked unconfirmed", verified.address, settled?.unconfirmedPaid)
        val state = receiveScreenState(settled, selection(), painted, selection())
        assertEquals(verified, state.offer)
        assertTrue("a failed payment refresh keeps the watched address copyable", state.actionable)
        assertTrue(
            "a failed payment refresh keeps the payment advisory",
            (state.note as? ReceiveNote.Waiting)?.paymentChecking == true,
        )
    }

    @Test
    fun `returning or asking again keeps the failed payment advisory`() {
        val vm = receiveViewModel()
        val (verified, paintedStart) = failedPaymentLock(vm)
        var painted = receiveScreenState(vm.offer.value, selection(), paintedStart, selection())
        assertTrue(painted.actionable)

        vm.setVisible(false)
        vm.setVisible(true)
        val returned = vm.offer.value
        assertEquals(verified.address, returned?.unconfirmedPaid)
        painted = receiveScreenState(returned, selection(), painted, selection())
        assertEquals(verified, painted.offer)
        assertTrue("returning to the screen keeps the address copyable", painted.actionable)

        vm.requestOffer(twoKeyCollection(), pub())
        val asked = vm.offer.value
        assertEquals(verified.address, asked?.unconfirmedPaid)
        painted = receiveScreenState(asked, selection(), painted, selection())
        assertTrue("asking again for the same selection keeps the address copyable", painted.actionable)

        waitUntil { vm.offer.value?.resolution !is ReceiveOfferResolution.Waiting }
        shadowOf(Looper.getMainLooper()).idle()
        painted = receiveScreenState(vm.offer.value, selection(), painted, selection())
        assertTrue("the settled re-check keeps the address copyable", painted.actionable)
    }

    @Test
    fun `switching to another key and back keeps the failed payment advisory`() {
        val vm = receiveViewModel()
        val (verified, paintedStart) = failedPaymentLock(vm)
        val locked = receiveScreenState(vm.offer.value, selection(), paintedStart, selection())
        assertTrue(locked.actionable)

        PubSyncHealth.markSynced(otherXpub, System.currentTimeMillis(), incompleteHistory = false)
        vm.requestOffer(twoKeyCollection(), pub(otherXpub))
        waitUntil {
            vm.offer.value?.selection == selection(otherXpub) &&
                vm.offer.value?.resolution is ReceiveOfferResolution.Ready
        }
        val other = receiveScreenState(vm.offer.value, selection(otherXpub), null, selection(otherXpub))
        assertTrue("the other key verifies normally", other.actionable)

        vm.requestOffer(twoKeyCollection(), pub())
        val back = vm.offer.value
        assertEquals("key A keeps its unconfirmed payment mark on the first emission back", verified.address, back?.unconfirmedPaid)
        var painted = receiveScreenState(back, selection(), null, selection())
        // The first emission back has not derived an address yet, so
        // there is nothing to copy until the address is shown again.
        assertEquals("the first emission back shows no address yet", null, painted.offer)
        assertFalse("there is nothing to copy until the address is shown again", painted.actionable)
        waitUntil {
            vm.offer.value?.selection == selection() &&
                vm.offer.value?.resolution !is ReceiveOfferResolution.Waiting
        }
        shadowOf(Looper.getMainLooper()).idle()
        val settled = vm.offer.value
        assertEquals(verified.address, settled?.unconfirmedPaid)
        painted = receiveScreenState(settled, selection(), painted, selection())
        assertEquals(verified, painted.offer)
        assertTrue("switching away and back keeps key A copyable", painted.actionable)
    }

    @Test
    fun `the local preview skips a labelled address`() {
        val first = derivedReceiveAddress(xpub, AddressTypes.BIP84, 0)!!
        runBlocking {
            db.labelEntryDao().upsert(
                LabelEntry(
                    network = "mainnet", type = "addr", ref = first,
                    label = "Handed out", origin = "manual",
                    createdAt = 1L, updatedAt = 1L,
                )
            )
        }
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.preview != null }
        val preview = vm.offer.value?.preview
        assertNotNull(preview)
        assertTrue("the labelled address is skipped", preview!!.address != first)
        assertEquals(1, preview.index)
    }

    @Test
    fun `the local preview never returns a used standalone address`() {
        val standalone = derivedReceiveAddress(xpub, AddressTypes.BIP84, 0)!!
        runBlocking {
            db.txDao().insertAll(
                listOf(
                    Tx(
                        hash = "used-standalone", time = 1L, associatedPubKey = standalone,
                        collectionId = "desktop", version = 1, locktime = 0, result = 1L,
                        inputs = emptyList(), out = listOf(Out(0, 1000L, standalone, null)),
                        block_height = 1L, confirmations = 1,
                    )
                )
            )
        }
        val addressPub = PubKeyModel(pubKey = standalone, label = "Single", type = AddressTypes.ADDRESS, account_index = 0)
        val vm = receiveViewModel()
        vm.dojoPaired = { false }
        vm.setVisible(true)
        vm.requestOffer(
            PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(addressPub)),
            addressPub,
        )
        waitUntil { vm.offer.value?.resolution !is ReceiveOfferResolution.Waiting || vm.offer.value?.preview != null }
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a used standalone address is never previewed", null, vm.offer.value?.preview)
    }
}
