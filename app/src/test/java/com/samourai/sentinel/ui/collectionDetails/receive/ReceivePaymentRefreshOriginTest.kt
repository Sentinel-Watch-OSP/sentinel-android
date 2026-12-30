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
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
 * #877: a payment hint that arrives while Receive's own stale refresh is
 * running queues a follow-up round. That follow-up is a payment check:
 * the payment advisory stays up while the payment is pending and while
 * the follow-up runs, and the shown address stays copyable and
 * shareable. A failed follow-up keeps that advisory. A plain stale
 * refresh stays a plain re-check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReceivePaymentRefreshOriginTest {

    private lateinit var db: SentinelRoomDb
    private val xpub =
        "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"

    private val calls = AtomicInteger(0)
    private val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
    @Volatile
    private var holdRefresh = false
    private val failingCalls = CopyOnWriteArrayList<Int>()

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
                                val call = calls.incrementAndGet()
                                if (holdRefresh) {
                                    val gate = CompletableDeferred<Unit>()
                                    gates.add(gate)
                                    gate.await()
                                }
                                if (call in failingCalls) CollectionTxSyncResult.Indeterminate()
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
        gates.forEach { it.complete(Unit) }
        viewModels.clear()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    private fun pub() =
        PubKeyModel(pubKey = xpub, label = "Desktop key", type = AddressTypes.BIP84, account_index = 0)

    private fun collection() =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(pub()))

    private fun selection() = ReceiveOfferSelection("desktop", xpub)

    private fun coordinator(): InboundCollectionRefreshCoordinator =
        org.koin.java.KoinJavaComponent.get(InboundCollectionRefreshCoordinator::class.java)

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun releaseCall(index: Int) {
        waitUntil { gates.size > index }
        gates[index].complete(Unit)
    }

    private fun painted(vm: ReceiveViewModel, previous: ReceiveScreenState?): ReceiveScreenState =
        receiveScreenState(vm.offer.value, selection(), previous, if (previous == null) null else selection())

    /**
     * Shows a verified address, then lets the key go stale and returns to
     * Receive so the screen starts its own stale refresh, held mid-run.
     */
    private fun staleSelfRefreshHeld(vm: ReceiveViewModel): Pair<VerifiedReceiveOffer, ReceiveScreenState> {
        PubSyncHealth.markSynced(xpub, System.currentTimeMillis(), incompleteHistory = false)
        vm.dojoPaired = { true }
        vm.setVisible(true)
        vm.requestOffer(collection(), pub())
        waitUntil { vm.offer.value?.resolution is ReceiveOfferResolution.Ready }
        val verified = (vm.offer.value?.resolution as ReceiveOfferResolution.Ready).offer
        val shown = painted(vm, null)
        assertTrue(shown.actionable)
        assertEquals(0, calls.get())

        PubSyncHealth.clearAll()
        holdRefresh = true
        vm.setVisible(false)
        vm.setVisible(true)
        waitUntil { calls.get() == 1 && gates.size == 1 }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("a plain stale refresh is not a payment check", vm.offer.value?.paymentChecking == true)
        val during = painted(vm, shown)
        assertEquals(verified, during.offer)
        assertTrue("a plain stale refresh keeps the address copyable", during.actionable)
        assertTrue("a plain stale refresh shows the waiting advisory", during.note is ReceiveNote.Waiting)
        assertFalse(
            "a plain stale refresh does not show the payment advisory",
            (during.note as? ReceiveNote.Waiting)?.paymentChecking == true,
        )
        return verified to during
    }

    @Test
    fun `a payment during the screen's own stale refresh shows the payment advisory and keeps the address copyable`() {
        val vm = receiveViewModel()
        val (verified, duringStale) = staleSelfRefreshHeld(vm)

        coordinator().request(listOf("desktop"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "a payment pending behind the stale refresh is a payment check straight away",
            vm.offer.value?.paymentChecking == true,
        )
        val pending = painted(vm, duringStale)
        assertEquals("the shown address stays visible while the payment is pending", verified, pending.offer)
        assertTrue("copy and share stay open while the payment follow-up is pending", pending.actionable)
        assertTrue(
            "the payment advisory shows while the follow-up is pending",
            (pending.note as? ReceiveNote.Waiting)?.paymentChecking == true,
        )

        // The stale round ends and the payment's follow-up starts right after it.
        releaseCall(0)
        waitUntil { calls.get() == 2 && gates.size == 2 }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(InboundCollectionRefreshCoordinator.Phase.SYNCING, coordinator().states.value["desktop"]?.phase)
        assertTrue(
            "the payment's follow-up round stays a payment check",
            vm.offer.value?.paymentChecking == true,
        )
        val followUp = painted(vm, pending)
        assertEquals("the watched address stays visible during the follow-up", verified, followUp.offer)
        assertTrue("copy and share stay open during the payment follow-up", followUp.actionable)
        assertTrue(
            "the payment advisory stays up during the follow-up",
            (followUp.note as? ReceiveNote.Waiting)?.paymentChecking == true,
        )
        assertEquals("the payment queues exactly one follow-up round", 2, calls.get())

        releaseCall(1)
        waitUntil {
            coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED &&
                vm.offer.value?.paymentChecking == false &&
                vm.offer.value?.resolution !is ReceiveOfferResolution.Waiting
        }
        shadowOf(Looper.getMainLooper()).idle()
        val settled = painted(vm, followUp)
        assertEquals(verified, settled.offer)
        assertTrue("after the follow-up the shown address stays copyable", settled.actionable)
        // This harness does not record the payment in local history, so
        // the follow-up cannot prove the watched address unused. The
        // advisory stays, and Copy and Share stay open.
        assertEquals(
            "the follow-up leaves the watched address marked unconfirmed",
            verified.address,
            vm.offer.value?.unconfirmedPaid,
        )
        assertTrue(
            "an unconfirmed payment keeps the warning advisory",
            (settled.note as? ReceiveNote.Waiting)?.paymentChecking == true,
        )
    }

    @Test
    fun `a failed payment follow-up after the screen's own stale refresh keeps the warning advisory`() {
        val vm = receiveViewModel()
        val (verified, duringStale) = staleSelfRefreshHeld(vm)

        coordinator().request(listOf("desktop"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.offer.value?.paymentChecking == true)
        val pending = painted(vm, duringStale)

        failingCalls.add(2)
        releaseCall(0)
        waitUntil { calls.get() == 2 && gates.size == 2 }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(vm.offer.value?.paymentChecking == true)
        val duringFollowUp = painted(vm, pending)
        assertTrue(duringFollowUp.actionable)
        assertTrue((duringFollowUp.note as? ReceiveNote.Waiting)?.paymentChecking == true)

        releaseCall(1)
        waitUntil {
            coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.FAILED &&
                vm.offer.value?.paymentChecking == false &&
                vm.offer.value?.resolution !is ReceiveOfferResolution.Waiting
        }
        shadowOf(Looper.getMainLooper()).idle()
        val settled = vm.offer.value
        assertEquals("the failed payment follow-up keeps the watched address marked unconfirmed", verified.address, settled?.unconfirmedPaid)
        val state = painted(vm, pending)
        assertEquals(verified, state.offer)
        assertTrue("a failed payment follow-up keeps the watched address copyable", state.actionable)
        assertTrue(
            "a failed payment follow-up keeps the warning advisory",
            (state.note as? ReceiveNote.Waiting)?.paymentChecking == true,
        )
    }

    @Test
    fun `a plain stale refresh with no payment keeps the address visible and copyable`() {
        val vm = receiveViewModel()
        val (verified, duringStale) = staleSelfRefreshHeld(vm)
        assertFalse(coordinator().states.value["desktop"]?.paymentOutstanding == true)

        releaseCall(0)
        waitUntil { coordinator().states.value["desktop"]?.phase == InboundCollectionRefreshCoordinator.Phase.SYNCED }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(vm.offer.value?.paymentChecking == true)
        assertEquals(1, calls.get())
        val state = painted(vm, duringStale)
        assertEquals(verified, state.offer)
        assertTrue(state.actionable)
    }
}
