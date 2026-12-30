package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.entity.LabelEntry
import com.samourai.sentinel.data.db.entity.LabelType
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.util.XPUB
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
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
import java.math.BigInteger
import java.net.InetAddress

/**
 * An address a broadcast from this app just paid is used for the
 * fresh-address walk before the next sync shows it (see
 * [RecentlyPaidOwnAddresses]). End to end: the real picker door
 * ([SendViewModel.setOwnDestination], the same walk the device runs),
 * a real compose and review snapshot, and the Broadcast screen's
 * success path (record, then the label commit, in the screen's order),
 * against a real in-memory label store and transaction table.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecentlyPaidPickerWalkTest {

    private lateinit var params: NetworkParameters
    private lateinit var spending: Account
    private lateinit var labels: LabelRepository
    private val db: SentinelRoomDb get() = roomDb!!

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
        ensureRuntime(server.url("/").toString())
        PendingDestinationLabel.reset()
        RecentlyPaidOwnAddresses.reset()
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        params = SentinelState.getNetworkParam()!!
        spending = Account(params, seedByte = 31, receive = 2, change = 3)
        labels = KoinJavaComponent.get(LabelRepository::class.java)
        runBlocking { db.labelEntryDao().deleteAll(labels.currentNetwork()) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        viewModels.clear()
        PendingDestinationLabel.reset()
        RecentlyPaidOwnAddresses.reset()
    }

    private val outside: String
        get() = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x29 }).pubKey, params).bech32AsString

    // --- the store, as a test sees it ---

    private fun storeRows(): List<LabelEntry> = runBlocking {
        db.labelEntryDao().getAll(labels.currentNetwork())
    }

    private fun rowFor(address: String): LabelEntry? = runBlocking {
        db.labelEntryDao().find(labels.currentNetwork(), LabelType.ADDR.wire, address)
    }

    /** The scripts a broadcast of the reviewed (then signed) transaction would pay. */
    private fun broadcastScripts(vm: SendViewModel): List<ByteArray> {
        val psbt = PSBT.fromBytes(vm.getPsbtBytes()!!, params)
        return psbt.transaction!!.outputs.map { it.scriptBytes }
    }

    /** What the Broadcast screen does after the node accepted [scripts]; waits for the write. */
    private fun broadcastAccepted(scripts: List<ByteArray>): Boolean {
        RecentlyPaidOwnAddresses.recordBroadcast(scripts)
        val scope = CoroutineScope(Dispatchers.IO)
        val job = PendingDestinationLabel.commitOnBroadcast(scripts, scope, labels) ?: return false
        runBlocking { job.join() }
        return true
    }

    // --- the review, composed for real ---

    /** Pick [account]'s receive chain through the own-collection door and wait for the verified walk. */
    private fun pickOwn(vm: SendViewModel, account: Account): String {
        vm.ownOutputCollections = { emptyList() }
        vm.setOwnDestination("desktop", account.pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertNotNull("the walk must verify a fresh address", vm.destinationWalkIndex())
        return vm.destinationAddress()!!
    }

    /** Compose a real spend paying [destination] on [vm] and take its review snapshot. */
    private fun compose(vm: SendViewModel, destination: String, labelText: String, expectReview: Boolean = true): Boolean {
        val coin = spending.funded(1_000_000L, 0)
        val composer = TransactionComposer().apply { setPubKey(listOf(spending.pub)) }
        runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                assertTrue(
                    composer.compose(
                        inputUtxos = arrayListOf(coin),
                        inputAddress = destination,
                        inputFee = 1000L,
                        inputAmountSats = 50_000L,
                        explicitSelection = true,
                    )
                )
                fee.await()
            }
        }
        vm.setField("transactionComposer", composer)
        @Suppress("UNCHECKED_CAST")
        (vm.getField("_validSpend") as MutableLiveData<Boolean>).value = true
        vm.setField("address", destination)
        vm.setDestinationLabel(labelText)
        val opened = vm.makeTx()
        assertEquals(expectReview, opened)
        return opened
    }

    private fun externalReview(vm: SendViewModel, labelText: String): String {
        val address = outside
        vm.ownOutputCollections = { emptyList() }
        vm.setField("destination", Destination.External(address))
        compose(vm, address, labelText)
        return address
    }

    private fun build(vm: SendViewModel): TxDiagram {
        vm.buildTxDiagram()
        var diagram: TxDiagram? = null
        waitUntil {
            diagram = vm.txDiagram.value
            diagram != null
        }
        assertNotNull("the diagram must land", diagram)
        return diagram!!
    }

// --- the gap: picker after a broadcast, before any sync ---

    private fun scriptOf(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    @Test
    fun `after a self-transfer is broadcast the picker walks past that address, with no label typed`() {
        val first = sendViewModel()
        val paid = pickOwn(first, spending)
        val index = first.destinationWalkIndex()!!
        compose(first, paid, "")
        // nothing is armed or written, so before the fix nothing at all marked it used
        assertEquals(emptyList<LabelEntry>(), storeRows())
        assertFalse(broadcastAccepted(broadcastScripts(first)))

        val second = sendViewModel()
        val next = pickOwn(second, spending)
        assertEquals(spending.receiveAt(index + 1), next)
        assertEquals(index + 1, second.destinationWalkIndex())
        assertTrue(paid != next)
    }

    @Test
    fun `a typed own-compose label still does not mark the address, yet the paid address is skipped`() {
        val first = sendViewModel()
        val paid = pickOwn(first, spending)
        val index = first.destinationWalkIndex()!!
        compose(first, paid, "Consolidation")
        assertTrue(broadcastAccepted(broadcastScripts(first)))
        // the label keeps its own-compose origin and is not a handed-out mark
        assertEquals(LabelRepository.OWN_COMPOSE_ORIGIN, rowFor(paid)!!.origin)
        assertFalse(runBlocking { labels.labelledAddrRefs() }.contains(paid))

        val second = sendViewModel()
        assertEquals(spending.receiveAt(index + 1), pickOwn(second, spending))
    }

    @Test
    fun `the stored receive counter is not advanced and nothing is labelled by the list`() {
        val first = sendViewModel()
        val paid = pickOwn(first, spending)
        compose(first, paid, "")
        broadcastAccepted(broadcastScripts(first))
        assertEquals(2, spending.pub.account_index)
        assertEquals(3, spending.pub.change_index)
        assertEquals(emptyList<LabelEntry>(), storeRows())
        assertTrue(RecentlyPaidOwnAddresses.size() > 0)
    }

    @Test
    fun `an abandoned or unbroadcast compose records nothing, the same address is offered again`() {
        val first = sendViewModel()
        val fresh = pickOwn(first, spending)
        val index = first.destinationWalkIndex()
        compose(first, fresh, "Consolidation")
        first.clearReviewedPsbt()
        assertEquals(0, RecentlyPaidOwnAddresses.size())
        // the first Send screen is closed: it holds no address any more
        viewModels.clear()
        viewModels = ViewModelStore()
        val second = sendViewModel()
        assertEquals(fresh, pickOwn(second, spending))
        assertEquals(index, second.destinationWalkIndex())
    }

    @Test
    fun `a broadcast paying several own addresses marks every one of them`() {
        val vm = sendViewModel()
        val a = spending.receiveAt(2)
        val b = spending.receiveAt(3)
        val c = spending.receiveAt(4)
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(a), scriptOf(b), scriptOf(c)))
        assertEquals(spending.receiveAt(5), pickOwn(vm, spending))
        assertEquals(5, vm.destinationWalkIndex())
    }

    @Test
    fun `a gap in the paid addresses is still filled by the first unpaid one`() {
        val vm = sendViewModel()
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(spending.receiveAt(3))))
        assertEquals(spending.receiveAt(2), pickOwn(vm, spending))
    }

    @Test
    fun `an unrelated or outside script in the list changes nothing`() {
        val vm = sendViewModel()
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(outside), byteArrayOf(1, 2, 3)))
        assertEquals(spending.receiveAt(2), pickOwn(vm, spending))
    }

    @Test
    fun `a script paid on the other network does not mark the address on this one`() {
        val vm = sendViewModel()
        RecentlyPaidOwnAddresses.record("testnet", listOf(scriptOf(spending.receiveAt(2))))
        assertEquals(spending.receiveAt(2), pickOwn(vm, spending))
    }

    @Test
    fun `process death forgets the list, the walk then relies on the synced history`() {
        val first = sendViewModel()
        val paid = pickOwn(first, spending)
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(paid)))
        RecentlyPaidOwnAddresses.reset()
        // the first Send screen is closed: it holds no address any more
        viewModels.clear()
        viewModels = ViewModelStore()
        val second = sendViewModel()
        assertEquals(paid, pickOwn(second, spending))
    }

    @Test
    fun `once the history shows the address the entry is pruned and the walk still skips it`() {
        val vm = sendViewModel()
        val paid = spending.receiveAt(2)
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(paid), scriptOf(outside)))
        assertEquals(2, RecentlyPaidOwnAddresses.size())
        runBlocking {
            db.txDao().insertAll(
                listOf(
                    Tx(
                        hash = "aa-desktop", time = 1L, associatedPubKey = spending.pub.pubKey,
                        collectionId = "desktop", version = 1, locktime = 0, result = 1L,
                        inputs = emptyList(), out = listOf(Out(0, 1000L, paid, null)),
                        block_height = 1L, confirmations = 1,
                    )
                )
            )
        }
        assertEquals(spending.receiveAt(3), pickOwn(vm, spending))
        // the redundant entry is gone, the one the history does not show stays
        assertFalse(RecentlyPaidOwnAddresses.contains(RecentlyPaidOwnAddresses.activeNetwork(), scriptOf(paid)))
        assertTrue(RecentlyPaidOwnAddresses.contains(RecentlyPaidOwnAddresses.activeNetwork(), scriptOf(outside)))
    }

    @Test
    fun `a swap-style second walk for a second output sees the first output's address`() {
        // the same list serves item 3's swap and batching: a broadcast records every
        // output at once, and each later walk skips all of them
        val one = sendViewModel()
        val paidOne = pickOwn(one, spending)
        compose(one, paidOne, "")
        broadcastAccepted(broadcastScripts(one))
        val two = sendViewModel()
        val paidTwo = pickOwn(two, spending)
        compose(two, paidTwo, "")
        broadcastAccepted(broadcastScripts(two))
        val three = sendViewModel()
        val next = pickOwn(three, spending)
        assertEquals(setOf(paidOne, paidTwo, next).size, 3)
        assertEquals(spending.receiveAt(4), next)
    }


    // --- harness ---

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun SendViewModel.setField(name: String, value: Any?) {
        val field = SendViewModel::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(this, value)
    }

    private fun SendViewModel.getField(name: String): Any? {
        val field = SendViewModel::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(this)
    }

    /** A BIP84 account built from a seed, with the app's own derivation for its addresses. */
    private class Account(
        val params: NetworkParameters,
        seedByte: Int,
        receive: Int,
        change: Int,
        account: Int = 0,
    ) {
        val pub: PubKeyModel

        init {
            val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
            val key = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                    ChildNumber(0, true),
                ),
                ChildNumber(account, true),
            )
            val zpub = XPUB.makeXPUB(
                XPUB.MAGIC_ZPUB, key.depth.toByte(), key.parentFingerprint,
                key.childNumber.i(), key.chainCode, key.pubKey,
            )
            pub = PubKeyModel(
                pubKey = zpub,
                label = "Deposit",
                type = AddressTypes.BIP84,
                account_index = receive,
                change_index = change,
                fingerPrint = "0badf00d",
            )
        }

        private fun at(chain: Int, index: Int): String {
            val key = HD_Account(params, pub.pubKey, "", 0).getChain(chain).getAddressAt(index).ecKey
            return SegwitAddress(key.pubKey, params).bech32AsString
        }

        fun receiveAt(index: Int) = at(0, index)

        fun changeAt(index: Int) = at(1, index)

        fun funded(value: Long, index: Int): Utxo {
            val address = receiveAt(index)
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            val funding = Transaction(params)
            // One dummy OP_TRUE input keeps the legacy serialization unambiguous.
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51)))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val txid = funding.hash.toString()
            served[txid] = Hex.toHexString(funding.bitcoinSerialize())
            return Utxo(
                idx = txid,
                addr = address,
                confirmations = 1,
                script = Hex.toHexString(script),
                txHash = txid,
                txOutputN = 0,
                value = value,
                path = "m/0/$index",
                pubKey = pub.pubKey,
            )
        }
    }

    companion object {
        private lateinit var server: MockWebServer
        private val served = HashMap<String, String>()
        private var roomDb: SentinelRoomDb? = null

        private fun ensureRuntime(baseUrl: String) {
            GlobalContext.getOrNull()?.let { stopKoin() }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val prefs = PrefsUtil(app)
            prefs.testnet = false
            prefs.apiEndPoint = baseUrl
            val db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
                .allowMainThreadQueries()
                .build()
            roomDb = db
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
                        single { ApiService() }
                        single {
                            InboundCollectionRefreshCoordinator(
                                scope = CoroutineScope(Dispatchers.Unconfined),
                                awaitReady = { false },
                                refresh = { CollectionTxSyncResult.Indeterminate() },
                            )
                        }
                        single { SentinelCollectionStore() }
                        single { DojoUtility() }
                    }
                )
            }
            check(!SentinelState.isTestNet()) { "fixture is mainnet" }
            shadowOf(Looper.getMainLooper()).idle()
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val txid = request.path!!.substringAfter("/tx/").removeSuffix("/hex")
                    val hex = served[txid]
                        ?: return MockResponse().setResponseCode(404).setBody("""{"status":"error"}""")
                    return MockResponse().setBody("""{"status":"ok","data":"$hex"}""")
                }
            }
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            GlobalContext.getOrNull()?.let { stopKoin() }
            roomDb?.close()
            server.shutdown()
            served.clear()
        }
    }
}
