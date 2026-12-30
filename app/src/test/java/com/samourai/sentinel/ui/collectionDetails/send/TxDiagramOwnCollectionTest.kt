package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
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
import org.junit.Assert.assertNotNull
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.net.InetAddress

/**
 * #729: the review diagram names the imported collection a payment
 * pays. End to end through SendViewModel: a real compose to a real
 * address, the reviewed snapshot, the diagram build, and the real
 * key-based matcher against fixture collections built from real
 * account keys. Only the collection list and the label store are
 * handed in through their seams.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TxDiagramOwnCollectionTest {

    private lateinit var params: NetworkParameters
    private lateinit var spending: Account
    private lateinit var savings: Account

    /**
     * Every ViewModel here is cleared after its test: SendViewModel
     * observes the process-wide sync bus until onCleared, so an
     * uncleared one (and everything it holds) outlives the test.
     */
    private val viewModels = ViewModelStore()
    private var viewModelCount = 0

    private fun sendViewModel(): SendViewModel =
        ViewModelProvider(
            viewModels,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = SendViewModel() as T
            },
        )["send-${viewModelCount++}", SendViewModel::class.java]

    @After
    fun tearDown() {
        viewModels.clear()
    }

    @Before
    fun setUp() {
        ensureRuntime(server.url("/").toString())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        params = SentinelState.getNetworkParam()!!
        spending = Account(params, seedByte = 31, receive = 2, change = 3)
        savings = Account(params, seedByte = 32, receive = 5, change = 1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val outside: String
        get() = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x29 }).pubKey, params).bech32AsString

    private fun collection(id: String, label: String, vararg pubs: PubKeyModel) =
        PubKeyCollection(collectionLabel = label, id = id, pubs = arrayListOf(*pubs))

    @Test
    fun `a pasted address of another collection is named on the payment row, change is not`() {
        val destination = savings.receiveAt(5)
        val diagram = review(
            destination,
            collections = listOf(collection("spend", "Spending", spending.pub), collection("save", "Savings", savings.pub)),
        )
        val payment = diagram.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals(listOf("Savings"), payment.collections)
        assertEquals(destination, payment.address)
        assertEquals(null, payment.label)
        val change = diagram.rows.single { it.kind == TxDiagramRow.Kind.CHANGE }
        assertEquals(emptyList<String>(), change.collections)
        assertEquals(spending.changeAt(3), change.address)
    }

    @Test
    fun `a manual label and a collection both reach the payment row`() {
        val destination = savings.receiveAt(1)
        val diagram = review(
            destination,
            collections = listOf(collection("save", "Savings", savings.pub)),
            addressLabels = mapOf(destination to "Rent"),
        )
        val payment = diagram.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals("Rent", payment.label)
        assertEquals(listOf("Savings"), payment.collections)
        // #729: the title is the label alone; the collection is a chip
        // and a self-transfer, never folded into the title.
        assertEquals("Rent", paymentRowTitle(payment.label))
        assertTrue(payment.selfTransfer)
        assertTrue(payment.collections.none { it in paymentRowTitle(payment.label)!! })
    }

    @Test
    fun `a self-send to the spending collection's own receive chain names it`() {
        val destination = spending.receiveAt(4)
        val diagram = review(destination, collections = listOf(collection("spend", "Spending", spending.pub)))
        assertEquals(
            listOf("Spending"),
            diagram.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.collections,
        )
    }

    @Test
    fun `an outside address is a plain payment`() {
        val diagram = review(
            outside,
            collections = listOf(collection("spend", "Spending", spending.pub), collection("save", "Savings", savings.pub)),
            addressLabels = mapOf(outside to "Landlord"),
        )
        val payment = diagram.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals(emptyList<String>(), payment.collections)
        assertEquals("Landlord", payment.label)
    }

    @Test
    fun `the picked collection is named first when two collections hold the address`() {
        val destination = savings.receiveAt(5)
        val collections = listOf(
            collection("phone", "Phone", savings.pub.copy()),
            collection("desktop", "Desktop", savings.pub.copy()),
        )
        // Pasted: both, in collection order.
        val pasted = review(destination, collections)
        assertEquals(
            listOf("Phone", "Desktop"),
            pasted.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.collections,
        )
        // Picked from Desktop through the own-collection picker.
        val picked = review(destination, collections) { vm ->
            vm.setField("destination", Destination.Own("desktop", savings.pub.pubKey, destination, true))
        }
        assertEquals(
            listOf("Desktop", "Phone"),
            picked.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.collections,
        )
    }

    @Test
    fun `an unreadable collection list still lands the diagram, unnamed`() {
        val destination = savings.receiveAt(5)
        val vm = reviewedViewModel(destination)
        vm.ownOutputCollections = { throw IllegalStateException("store unreadable") }
        val diagram = build(vm)
        assertEquals(
            emptyList<String>(),
            diagram.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.collections,
        )
    }

    @Test
    fun `the warm-up scan on a typed destination fills the key cache the diagram reads`() {
        // A pub never scanned before in this process, and an address it
        // does not hold, so the warm-up walks both chains' whole window.
        val fresh = Account(params, seedByte = 77, receive = 0, change = 0)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(collection("fresh", "Fresh", fresh.pub)) }
        val before = OwnKeyHashCache.shared.size()
        vm.setDestinationAddress(outside)
        waitUntil { OwnKeyHashCache.shared.size() >= before + 2 * OWN_OUTPUT_GAP }
        assertEquals(before + 2 * OWN_OUTPUT_GAP, OwnKeyHashCache.shared.size())
        // An invalid or other-network destination starts no scan.
        vm.setDestinationAddress("not an address")
        vm.setDestinationAddress("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx")
        val other = Account(params, seedByte = 78, receive = 0, change = 0)
        vm.ownOutputCollections = { listOf(collection("other", "Other", other.pub)) }
        vm.setDestinationAddress("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx")
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before + 2 * OWN_OUTPUT_GAP, OwnKeyHashCache.shared.size())
    }

    // --- #729: the Whirlpool non-Deposit advisory, end to end ---

    /** One paired wallet: Deposit plus the three Whirlpool accounts, all from one seed. */
    private fun pairedWallet(name: String, seedByte: Int): Pair<PubKeyCollection, Map<WhirlpoolAccount?, Account>> {
        val accounts = mapOf<WhirlpoolAccount?, Account>(
            null to Account(params, seedByte, receive = 3, change = 1),
            WhirlpoolAccount.PREMIX to Account(params, seedByte, receive = 3, change = 1, account = WhirlpoolAccount.PREMIX.number),
            WhirlpoolAccount.POSTMIX to Account(params, seedByte, receive = 3, change = 1, account = WhirlpoolAccount.POSTMIX.number),
            WhirlpoolAccount.BAD_BANK to Account(params, seedByte, receive = 3, change = 1, account = WhirlpoolAccount.BAD_BANK.number),
        )
        val pubs = accounts.values.map { it.pub }.toTypedArray()
        return collection(name, name, *pubs) to accounts
    }

    @Test
    fun `a pasted Premix, Postmix or Bad Bank address raises the Whirlpool advisory`() {
        val (wallet, accounts) = pairedWallet("Desktop Hardware signer", seedByte = 41)
        for (account in WhirlpoolAccount.values()) {
            val destination = accounts.getValue(account).receiveAt(2)
            val diagram = review(destination, collections = listOf(collection("spend", "Spending", spending.pub), wallet))
            assertEquals(
                "$account",
                listOf(WhirlpoolAdvisory(account, listOf("Desktop Hardware signer"))),
                diagram.whirlpoolAdvisories,
            )
            val payment = diagram.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }
            assertTrue(payment.selfTransfer)
            assertEquals(listOf("Desktop Hardware signer"), payment.collections)
        }
    }

    @Test
    fun `the Whirlpool advisory says the account and the collection`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(
            "This pays a Whirlpool Postmix address in Desktop Hardware signer. " +
                "Whirlpool accounts normally only receive through mixing.",
            whirlpoolAdvisoryText(ctx, WhirlpoolAdvisory(WhirlpoolAccount.POSTMIX, listOf("Desktop Hardware signer"))),
        )
        assertEquals(
            "This pays a Whirlpool Premix address in Phone, Desktop. " +
                "Whirlpool accounts normally only receive through mixing.",
            whirlpoolAdvisoryText(ctx, WhirlpoolAdvisory(WhirlpoolAccount.PREMIX, listOf("Phone", "Desktop"))),
        )
        assertEquals(
            "This pays a Whirlpool Bad Bank address in one of your collections. " +
                "Whirlpool accounts normally only receive through mixing.",
            whirlpoolAdvisoryText(ctx, WhirlpoolAdvisory(WhirlpoolAccount.BAD_BANK, emptyList())),
        )
    }

    @Test
    fun `a pasted Deposit address or an outside address raises no Whirlpool advisory`() {
        val (wallet, accounts) = pairedWallet("Desktop Hardware signer", seedByte = 42)
        val deposit = review(accounts.getValue(null).receiveAt(2), collections = listOf(wallet))
        assertEquals(emptyList<WhirlpoolAdvisory>(), deposit.whirlpoolAdvisories)
        assertTrue(deposit.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.selfTransfer)
        val external = review(outside, collections = listOf(wallet))
        assertEquals(emptyList<WhirlpoolAdvisory>(), external.whirlpoolAdvisories)
        assertEquals(false, external.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.selfTransfer)
    }

    @Test
    fun `a picked destination never raises the Whirlpool advisory`() {
        // The picker only walks a receive account; even an address that
        // a Whirlpool account also holds stays quiet when it was picked.
        val (wallet, accounts) = pairedWallet("Desktop Hardware signer", seedByte = 43)
        for (account in WhirlpoolAccount.values()) {
            val pub = accounts.getValue(account).pub
            val destination = accounts.getValue(account).receiveAt(2)
            val picked = review(destination, collections = listOf(wallet)) { vm ->
                vm.setField("destination", Destination.Own(wallet.id, pub.pubKey, destination, true))
            }
            assertEquals("$account", emptyList<WhirlpoolAdvisory>(), picked.whirlpoolAdvisories)
            assertTrue(picked.rows.single { it.kind == TxDiagramRow.Kind.DESTINATION }.selfTransfer)
        }
    }

    // --- harness ---

    private fun review(
        destination: String,
        collections: List<PubKeyCollection>,
        addressLabels: Map<String, String> = emptyMap(),
        prepare: (SendViewModel) -> Unit = {},
    ): TxDiagram {
        val vm = reviewedViewModel(destination, addressLabels)
        vm.ownOutputCollections = { collections }
        prepare(vm)
        return build(vm)
    }

    private fun reviewedViewModel(destination: String, addressLabels: Map<String, String> = emptyMap()): SendViewModel {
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
        val vm = sendViewModel()
        vm.setField("transactionComposer", composer)
        @Suppress("UNCHECKED_CAST")
        (vm.getField("_validSpend") as MutableLiveData<Boolean>).value = true
        vm.setField("address", destination)
        vm.diagramLabels = { emptyMap<String, String>() to addressLabels }
        assertTrue(vm.makeTx())
        return vm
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

        private fun ensureRuntime(baseUrl: String) {
            GlobalContext.getOrNull()?.let { stopKoin() }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val prefs = PrefsUtil(app)
            prefs.testnet = false
            prefs.apiEndPoint = baseUrl
            startKoin {
                androidContext(app)
                modules(
                    module {
                        single { prefs }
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
            server.shutdown()
            served.clear()
        }
    }
}
