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
import com.samourai.sentinel.data.PubKeyModel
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
 * #729 (#644 follow-up): the label typed beside To is persisted ONLY
 * when the transaction is finalized, which in this watch-only app is a
 * successful broadcast of a transaction paying that address (see
 * [PendingDestinationLabel]). These tests run the real compose, the
 * real review snapshot and the real diagram against a real in-memory
 * label store, and walk every way out of a review:
 *
 *  - an abandoned compose (back out, cancel the review, dismiss the
 *    sheet, ViewModel gone as on process death, a replaced or refused
 *    compose) leaves the store exactly as it was, even if a broadcast
 *    paying that address happens afterwards;
 *  - the broadcast hook writes with the own-compose origin for a
 *    verified own pick and as a handed-out mark for an external one,
 *    and the fresh-address walk still offers the same index.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComposeLabelFinalizeTest {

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

    // --- review open: nothing stored, label still shown ---

    @Test
    fun `an open review of a picked own destination has written nothing, yet the diagram shows the label`() {
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "  Consolidation ")
        assertEquals(emptyList<LabelEntry>(), storeRows())
        assertNotNull(PendingDestinationLabel.armedFor(vm))
        val payment = build(vm).rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals("Consolidation", payment.label)
        // still nothing, after the diagram read the store
        assertEquals(emptyList<LabelEntry>(), storeRows())
    }

    @Test
    fun `an open review of a typed external destination has written nothing either`() {
        val vm = sendViewModel()
        val address = externalReview(vm, "Landlord")
        assertEquals(emptyList<LabelEntry>(), storeRows())
        assertNull(rowFor(address))
        assertEquals("Landlord", build(vm).rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.label)
    }

    @Test
    fun `a typed label shows over a stored one, and the stored one is untouched until a broadcast`() {
        val vm = sendViewModel()
        val address = externalReview(vm, "New name")
        runBlocking { labels.setAddrLabel(address, "Old name") }
        val before = storeRows()
        assertEquals("New name", build(vm).rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.label)
        assertEquals(before, storeRows())
    }

    // --- abandoned: nothing stored, even if the payment is broadcast later ---

    private fun assertAbandoned(vm: SendViewModel, scripts: List<ByteArray>, before: List<LabelEntry>) {
        assertNull("nothing may stay armed", PendingDestinationLabel.armedFor(vm))
        assertEquals(before, storeRows())
        // a broadcast paying that very address afterwards still writes nothing
        assertFalse(broadcastAccepted(scripts))
        assertEquals(before, storeRows())
    }

    @Test
    fun `backing out, cancelling the review or dismissing the sheet persists nothing`() {
        val unrelated = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"
        runBlocking { labels.setAddrLabel(unrelated, "Already there") }
        val before = storeRows()
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "Consolidation")
        val scripts = broadcastScripts(vm)
        // every close path of the review calls clearReviewedPsbt
        vm.clearReviewedPsbt()
        assertAbandoned(vm, scripts, before)
    }

    @Test
    fun `an abandoned external compose persists nothing`() {
        val before = storeRows()
        val vm = sendViewModel()
        externalReview(vm, "Landlord")
        val scripts = broadcastScripts(vm)
        vm.clearReviewedPsbt()
        assertAbandoned(vm, scripts, before)
    }

    @Test
    fun `a ViewModel that goes away takes its label with it, as on process death`() {
        val before = storeRows()
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "Consolidation")
        val scripts = broadcastScripts(vm)
        viewModels.clear()
        assertAbandoned(vm, scripts, before)
    }

    @Test
    fun `an edit that invalidates the review persists nothing`() {
        val before = storeRows()
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "Consolidation")
        val scripts = broadcastScripts(vm)
        val invalidate = SendViewModel::class.java.getDeclaredMethod("invalidateReviewedSnapshot")
        invalidate.isAccessible = true
        invalidate.invoke(vm)
        assertAbandoned(vm, scripts, before)
    }

    @Test
    fun `a new compose without a label replaces the earlier armed label`() {
        val before = storeRows()
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "First")
        val scripts = broadcastScripts(vm)
        compose(vm, fresh, "   ")
        assertAbandoned(vm, scripts, before)
    }

    @Test
    fun `a refused compose drops the label of the review it replaces`() {
        val before = storeRows()
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "First")
        val scripts = broadcastScripts(vm)
        @Suppress("UNCHECKED_CAST")
        (vm.getField("_validSpend") as MutableLiveData<Boolean>).value = false
        vm.setDestinationLabel("Second")
        assertFalse(vm.makeTx())
        assertAbandoned(vm, scripts, before)
    }

    @Test
    fun `a label typed for another address than the one reviewed is never armed`() {
        val before = storeRows()
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        // the form moved to a different destination than the one composed
        compose(vm, outside, "Not for this payment")
        assertNull(PendingDestinationLabel.armedFor(vm))
        assertFalse(broadcastAccepted(broadcastScripts(vm)))
        assertEquals(before, storeRows())
        assertNull(rowFor(fresh))
    }

    // --- finalized: written once the broadcast is accepted ---

    @Test
    fun `finalize writes an own pick's label with the own-compose origin`() {
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "  Consolidation ")
        assertEquals(emptyList<LabelEntry>(), storeRows())
        assertTrue(broadcastAccepted(broadcastScripts(vm)))
        val row = rowFor(fresh)
        assertNotNull(row)
        assertEquals("Consolidation", row!!.label)
        assertEquals(LabelRepository.OWN_COMPOSE_ORIGIN, row.origin)
        assertEquals(1, storeRows().size)
        // spent: a second broadcast writes nothing more
        assertNull(PendingDestinationLabel.armedFor(vm))
        assertFalse(broadcastAccepted(broadcastScripts(vm)))
    }

    @Test
    fun `finalize does not advance the fresh receive index`() {
        val first = sendViewModel()
        val fresh = pickOwn(first, spending)
        val index = first.destinationWalkIndex()
        compose(first, fresh, "Consolidation")
        assertTrue(broadcastAccepted(broadcastScripts(first)))
        assertFalse(runBlocking { labels.labelledAddrRefs() }.contains(fresh))

        // The label is not a handed-out mark: once the list of recently
        // paid addresses is gone (a restart), the walk lands on the same
        // index again, so the label alone moved nothing. While the
        // list holds the paid address the picker skips it
        // (RecentlyPaidPickerWalkTest).
        RecentlyPaidOwnAddresses.reset()
        // the first Send screen is closed: it holds no address any more
        viewModels.clear()
        viewModels = ViewModelStore()
        val second = sendViewModel()
        assertEquals(fresh, pickOwn(second, spending))
        assertEquals(index, second.destinationWalkIndex())
    }

    @Test
    fun `finalize writes an external label as a handed-out mark`() {
        val vm = sendViewModel()
        val address = externalReview(vm, "  Landlord ")
        assertTrue(broadcastAccepted(broadcastScripts(vm)))
        val row = rowFor(address)
        assertNotNull(row)
        assertEquals("Landlord", row!!.label)
        assertNull(row.origin)
        assertTrue(runBlocking { labels.labelledAddrRefs() }.contains(address))
    }

    @Test
    fun `a broadcast that does not pay the reviewed address writes nothing and leaves the label armed`() {
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "Consolidation")
        val unrelated = Bech32UtilGeneric.getInstance().computeScriptPubKey(outside, params)
        assertFalse(broadcastAccepted(listOf(unrelated)))
        assertEquals(emptyList<LabelEntry>(), storeRows())
        assertNotNull(PendingDestinationLabel.armedFor(vm))
        // the real one still lands afterwards
        assertTrue(broadcastAccepted(broadcastScripts(vm)))
        assertEquals("Consolidation", rowFor(fresh)!!.label)
    }

    @Test
    fun `the last compose wins, only one label is written`() {
        val vm = sendViewModel()
        val fresh = pickOwn(vm, spending)
        compose(vm, fresh, "First")
        compose(vm, fresh, "Second")
        assertTrue(broadcastAccepted(broadcastScripts(vm)))
        assertEquals(listOf("Second"), storeRows().map { it.label })
    }

    // --- the registry, on its own ---

    @Test
    fun `one owner cannot disarm another owner's label`() {
        val a = Any()
        val b = Any()
        val script = byteArrayOf(1, 2, 3)
        PendingDestinationLabel.arm(a, PendingDestinationLabel.Entry("addr-a", script, "A", false))
        PendingDestinationLabel.disarm(b)
        assertNotNull(PendingDestinationLabel.armedFor(a))
        PendingDestinationLabel.disarm(a)
        assertNull(PendingDestinationLabel.armedFor(a))
        assertNull(PendingDestinationLabel.claim(listOf(script)))
    }

    @Test
    fun `claim takes the label once, only for a matching script`() {
        val owner = Any()
        val script = byteArrayOf(9, 9)
        PendingDestinationLabel.arm(owner, PendingDestinationLabel.Entry("addr", script, "L", true))
        assertNull(PendingDestinationLabel.claim(listOf(byteArrayOf(1))))
        assertNull(PendingDestinationLabel.claim(emptyList()))
        assertEquals("L", PendingDestinationLabel.claim(listOf(byteArrayOf(1), script.copyOf()))?.label)
        assertNull(PendingDestinationLabel.claim(listOf(script)))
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
