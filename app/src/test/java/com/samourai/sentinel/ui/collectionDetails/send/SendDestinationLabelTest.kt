package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.segwit.SegwitAddress
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.ECKey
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
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #644 slice 2: the label typed beside To. #729: it is no longer
 * written at the Compose tap; it is held for the review and stored
 * when the transaction is finalized (ComposeLabelFinalizeTest). A
 * blank label notes nothing - a compose is never a delete - and the
 * finalize door updates one address entry in place.
 *
 * The Own no-write case is not fixtured here: building a verified
 * Own needs the full fresh-destination walk, far past the two-line
 * guard it covers. Guard covered by reading, device leg on the PR.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendDestinationLabelTest {

    private lateinit var db: SentinelRoomDb
    private lateinit var labels: LabelRepository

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
    }

    @After
    fun tearDown() {
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    /**
     * #644: the destination is derived from a throwaway test key,
     * never a literal - no addresses in the public tree.
     */
    private fun destinationAddress(): String = SegwitAddress(
        ECKey.fromPrivate(ByteArray(32) { 0x24 }).pubKey,
        SentinelState.getNetworkParam()!!,
    ).bech32AsString

    /**
     * Gives any stray write time to land: idle the looper, let the IO
     * hop run, then read through the store's own IO hop.
     */
    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(100)
        }
    }

    @Test
    fun composeTapWritesNothingForATypedDestinationLabel() {
        val vm = SendViewModel()
        vm.setDestinationAddress(destinationAddress())
        vm.setDestinationLabel("  Hardware wallet  ")
        settle()
        // #729: the label is held for the review and stored only when
        // the transaction is finalized (ComposeLabelFinalizeTest)
        assertTrue(runBlocking { labels.addrLabels().isEmpty() })
        assertTrue(runBlocking { db.labelEntryDao().getAll(labels.currentNetwork()).isEmpty() })
    }

    @Test
    fun blankLabelWritesNothingEvenForATypedDestination() {
        val vm = SendViewModel()
        vm.setDestinationAddress(destinationAddress())
        vm.setDestinationLabel("   ")
        settle()
        assertTrue(runBlocking { labels.addrLabels().isEmpty() })
    }

    @Test
    fun labelWithoutATypedDestinationWritesNothing() {
        val vm = SendViewModel()
        vm.setDestinationLabel("Hardware wallet")
        settle()
        assertTrue(runBlocking { labels.addrLabels().isEmpty() })
    }

    @Test
    fun relabelThroughTheFinalizeDoorUpdatesTheSameAddressEntryNotANewOne() {
        val addr = destinationAddress()
        runBlocking {
            PendingDestinationLabel.write(labels, PendingDestinationLabel.Entry(addr, byteArrayOf(1), "First", false))
            PendingDestinationLabel.write(labels, PendingDestinationLabel.Entry(addr, byteArrayOf(1), "Second", false))
        }
        val map = runBlocking { labels.addrLabels() }
        assertEquals(setOf(addr), map.keys)
        assertEquals("Second", map[addr])
    }
}
