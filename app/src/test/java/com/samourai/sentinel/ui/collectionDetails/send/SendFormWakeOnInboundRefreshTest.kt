package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #844 slice 2: the open Send form wakes on the coordinator.
 *
 * A pick of stale keys asks the coordinator for that collection alone
 * (a view trigger, window-gated); a terminal SYNCED for a collection
 * the form has an opinion about re-reads that opinion in place - the
 * record of a confirmed pick stays armed, so a second SYNCED still
 * re-checks, and a refresh that finds the picked address used says
 * swaps To to the next fresh address before compose. A refresh of another collection is
 * ignored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendFormWakeOnInboundRefreshTest {

    private lateinit var db: SentinelRoomDb
    private lateinit var coordinator: InboundCollectionRefreshCoordinator
    private val refreshed = CopyOnWriteArrayList<String>()

    /**
     * Every ViewModel here is cleared after its test: SendViewModel
     * observes the process-wide sync bus until onCleared, so an
     * uncleared one (and everything it holds) outlives the test.
     */
    private var viewModels = ViewModelStore()
    private var viewModelCount = 0

    private fun sendViewModel(): SendViewModel =
        ViewModelProvider(
            viewModels,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SendViewModel() as T
            },
        )["send-${viewModelCount++}", SendViewModel::class.java]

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
                                CollectionTxSyncResult.Fetched(1)
                            },
                        )
                    }
                },
            )
        }
        coordinator = KoinJavaComponent.get(InboundCollectionRefreshCoordinator::class.java)
        PubSyncHealth.clearAll()
        SyncStateBus.syncState.value = SyncState.Idle
        check(!SentinelState.isTestNet())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        viewModels.clear()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    /** A BIP84 deposit pub from a throwaway seed, its stored counter at [counter]. */
    private fun depositPub(seedByte: Int, counter: Int): PubKeyModel {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(0, true),
        )
        val zpub = XPUB.makeXPUB(
            XPUB.MAGIC_ZPUB, key.depth.toByte(), key.parentFingerprint,
            key.childNumber.i(), key.chainCode, key.pubKey,
        )
        return PubKeyModel(pubKey = zpub, label = "Deposit", type = AddressTypes.BIP84, account_index = counter)
    }

    /** A synced-history row paying [address], the shape a Dojo round writes. */
    private fun txPaying(pubKey: String, address: String): Tx = Tx(
        hash = "wake-0-$address",
        time = 1L,
        associatedPubKey = pubKey,
        collectionId = "desktop",
        version = 1,
        locktime = 0,
        result = 1L,
        inputs = emptyList(),
        out = listOf(Out(0, 1000L, address, null)),
        block_height = 1L,
        confirmations = 1,
    )

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
    }

    @Test
    fun `a pick of keys not proven in this process asks the coordinator for that collection alone`() {
        val pub = depositPub(seedByte = 71, counter = 0)
        val vm = sendViewModel()
        vm.dojoPaired = { true }
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertEquals(listOf("desktop"), refreshed.toList())
    }

    @Test
    fun `a pick of keys proven within the window asks for nothing`() {
        val pub = depositPub(seedByte = 72, counter = 0)
        PubSyncHealth.markSynced(pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        val vm = sendViewModel()
        vm.dojoPaired = { true }
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertTrue(refreshed.isEmpty())
    }

    @Test
    fun `a refresh of another collection leaves the form alone`() {
        val pub = depositPub(seedByte = 73, counter = 0)
        PubSyncHealth.markSynced(pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        val vm = sendViewModel()
        vm.dojoPaired = { true }
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertNull(vm.destinationFreshness.value)
        coordinator.request(listOf("elsewhere"))
        settle()
        assertNull(vm.destinationFreshness.value)
    }

    @Test
    fun `two push refreshes re-check in place and the second one sees the picked address used`() {
        val pub = depositPub(seedByte = 74, counter = 0)
        PubSyncHealth.markSynced(pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        val vm = sendViewModel()
        vm.dojoPaired = { true }
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", pub)
        waitUntil { vm.destinationWalkIndex() != null }
        val picked = vm.destinationAddress()!!
        assertNull("a confirmed pick starts with no note", vm.destinationFreshness.value)

        // first round: the history did not move
        coordinator.request(listOf("desktop"))
        settle()
        assertNull("an unchanged history keeps the note clear", vm.destinationFreshness.value)

        // the picked address is paid while the form is open
        runBlocking { db.txDao().insertAll(listOf(txPaying(pub.pubKey, picked))) }

        // second round: the wake must react to the NEW sequence
        coordinator.request(listOf("desktop"))
        waitUntil { vm.autoSwapAdvisory.value != null }
        assertNotEquals("before compose, To moves to the next fresh address", picked, vm.destinationAddress())
        assertNull(vm.destinationFreshness.value)
        val swapped = vm.destinationAddress()
        coordinator.request(listOf("desktop"))
        settle()
        assertEquals("the swapped address is confirmed, not swapped again", swapped, vm.destinationAddress())
    }
}
