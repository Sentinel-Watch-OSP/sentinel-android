package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.entity.LabelType
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.runBlocking
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * #729 (#644 follow-up): the label typed beside To is kept on a
 * verified own-collection pick - stored once the transaction is
 * finalized (see ComposeLabelFinalizeTest for the timing), and shown on
 * the review the way an external send's label is - without marking the
 * fresh receive address as handed out. #644's guard existed because the
 * fresh walk skips a labelled address, which would burn the index.
 * These tests run the real walk (setOwnDestination) against a real
 * in-memory label store, before and after the label lands.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendOwnDestinationLabelTest {

    private lateinit var db: SentinelRoomDb
    private lateinit var labels: LabelRepository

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
                    // SentinelState's init posts a collection observer to
                    // the main looper; the drains below run it.
                    single { CollectionRepository() }
                },
            )
        }
        labels = KoinJavaComponent.get(LabelRepository::class.java)
        check(!SentinelState.isTestNet())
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

    private fun drainUntil(attempts: Int = 100, ready: () -> Boolean) {
        repeat(attempts) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ready()) return
            Thread.sleep(50)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Pick [pub] through the own-collection door and wait for the verified walk. */
    private fun pick(pub: PubKeyModel): Pair<SendViewModel, Int> {
        val vm = sendViewModel()
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", pub)
        drainUntil { vm.destinationWalkIndex() != null }
        val index = vm.destinationWalkIndex()
        assertNotNull("the walk must verify a fresh address", index)
        return vm to index!!
    }

    private fun originOf(address: String): String? = runBlocking {
        db.labelEntryDao().find(labels.currentNetwork(), LabelType.ADDR.wire, address)?.origin
    }

    @Test
    fun `a label typed on a picked own destination is not written at the compose tap`() {
        val (vm, index) = pick(depositPub(seedByte = 61, counter = 3))
        assertEquals(3, index)
        vm.setDestinationLabel("  Consolidation ")
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        // held for the review, stored only when the transaction is finalized
        assertTrue(runBlocking { labels.addrLabels() }.isEmpty())
        assertEquals(0, runBlocking { db.labelEntryDao().getAll(labels.currentNetwork()).size })
    }

    @Test
    fun `the own-compose label, once stored, does not mark the receive address as handed out, so the index does not advance`() {
        val pub = depositPub(seedByte = 62, counter = 5)
        val (first, firstIndex) = pick(pub)
        val fresh = first.destinationAddress()!!
        // the door the broadcast hook uses for a picked own destination
        runBlocking { labels.setOwnComposeAddrLabel(fresh, "Cold storage top-up") }
        assertEquals(LabelRepository.OWN_COMPOSE_ORIGIN, originOf(fresh))
        assertFalse(runBlocking { labels.labelledAddrRefs() }.contains(fresh))

        // The next pick of the same collection walks to the very same
        // address and index: nothing was burned.
        // (the first Send screen is closed: it holds no address any more)
        viewModels.clear()
        viewModels = ViewModelStore()
        val (second, secondIndex) = pick(pub)
        assertEquals(firstIndex, secondIndex)
        assertEquals(fresh, second.destinationAddress())
    }

    @Test
    fun `an unverified own destination writes no label`() {
        val vm = sendViewModel()
        val pub = depositPub(seedByte = 63, counter = 0)
        val unverified = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        val field = SendViewModel::class.java.getDeclaredField("destination")
        field.isAccessible = true
        field.set(vm, Destination.Own("desktop", pub.pubKey, unverified, false))
        vm.setDestinationLabel("Should not land")
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(runBlocking { labels.addrLabels() }.isEmpty())
    }

    @Test
    fun `a blank label on a picked own destination writes nothing`() {
        val (vm, _) = pick(depositPub(seedByte = 64, counter = 0))
        vm.setDestinationLabel("   ")
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(runBlocking { labels.addrLabels() }.isEmpty())
    }

    @Test
    fun `a label that already counted as handed out keeps counting`() {
        val address = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"
        runBlocking {
            labels.setAddrLabel(address, "Given to Bob")
            labels.setOwnComposeAddrLabel(address, "Renamed at compose")
        }
        assertEquals("Renamed at compose", runBlocking { labels.addrLabels()[address] })
        assertNull(originOf(address))
        assertTrue(runBlocking { labels.labelledAddrRefs() }.contains(address))
    }

    @Test
    fun `labelling an own-compose address through the external door makes it a handed-out mark`() {
        val address = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"
        runBlocking { labels.setOwnComposeAddrLabel(address, "Self transfer") }
        assertFalse(runBlocking { labels.labelledAddrRefs() }.contains(address))
        runBlocking { labels.setAddrLabel(address, "Pasted and labelled") }
        assertNull(originOf(address))
        assertTrue(runBlocking { labels.labelledAddrRefs() }.contains(address))
        assertEquals("Pasted and labelled", runBlocking { labels.addrLabels()[address] })
    }
}
