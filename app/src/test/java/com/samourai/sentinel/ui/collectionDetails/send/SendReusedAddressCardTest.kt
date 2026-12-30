package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.core.TransactionOutPoint
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Coin
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/**
 * #729 item 3 on the real [SendFragment] and `fragment_spend.xml`: the
 * used own address card under To (the used and the fresh address side
 * by side, keep or swap), the label the user typed surviving a swap
 * (and only a swap), and the review's amber line for a kept address.
 * With REUSE_SHOTS_DIR set, each state is also saved as a PNG of the
 * real screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SendReusedAddressCardTest {

    private lateinit var db: SentinelRoomDb
    private lateinit var deposit: PubKeyModel
    private var controller: ActivityController<SendHostActivity>? = null
    private val params get() = SentinelState.getNetworkParam()!!

    private fun accountPub(seedByte: Int, purpose: Int, account: Int): String {
        val master = HDKeyDerivation.createMasterPrivateKey(ByteArray(32) { (it + seedByte).toByte() })
        val key = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(account, true),
        )
        return XPUB.makeXPUB(XPUB.MAGIC_ZPUB, key.depth.toByte(), key.parentFingerprint, key.childNumber.i(), key.chainCode, key.pubKey)
    }

    private fun receiveAt(pub: String, index: Int): String =
        SegwitAddress(HD_Account(params, pub, "", 0).getChain(0).getAddressAt(index).ecKey.pubKey, params).bech32AsString

    private val outside: String
        get() = SegwitAddress(ECKey.fromPrivate(ByteArray(32) { 0x29 }).pubKey, params).bech32AsString

    @Before
    fun setUp() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java).allowMainThreadQueries().build()
        val utxoDao = object : UtxoDao {
            override fun getUTXObyIdx(idx: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollection(collectionId: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAsList(collectionId: String): List<Utxo> = emptyList()
            override fun getUTXObyCollectionAndPubKey(collectionId: String, pubKey: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyCollectionAndPubKeys(collectionId: String, pubKeys: List<String>): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUtxoWithPubKey(pubKey: String): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override fun getUTXObyPubKeys(pubKeys: List<String>): LiveData<List<Utxo>> = MutableLiveData(emptyList())
            override suspend fun insert(utxo: Utxo) {}
            override suspend fun insertAll(utxos: List<Utxo>) {}
            override suspend fun delete() {}
            override suspend fun delete(txHash: String, outputN: Int) {}
            override suspend fun deleteByPubKey(pubKey: String) {}
            override suspend fun deleteByCollection(collectionId: String) {}
            override suspend fun deleteByCollectionNotIn(collectionId: String, idxs: List<String>) {}
        }
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                }
            )
        }
        PubSyncHealth.clearAll()
        SyncStateBus.syncState.value = SyncState.Idle
        RecentlyPaidOwnAddresses.reset()
        deposit = PubKeyModel(
            pubKey = accountPub(41, 84, 0), label = "Deposit", type = AddressTypes.BIP84,
            account_index = 12, change_index = 3, fingerPrint = "0badf00d", balance = 50_000_000L,
        )
        // by default the key has synced in this process; the freshness tests undo that
        PubSyncHealth.markSynced(deposit.pubKey, 1_764_900_000_000L, incompleteHistory = false)
    }

    @After
    fun tearDown() {
        controller?.pause()?.stop()?.destroy()
        controller = null
        PubSyncHealth.clearAll()
        RecentlyPaidOwnAddresses.reset()
        GlobalContext.getOrNull()?.let { stopKoin() }
        if (this::db.isInitialized) db.close()
    }

    private fun desktop() = PubKeyCollection(
        collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(deposit), balance = 50_000_000L,
    ).also { it.lastRefreshed = 1_764_900_000_000L }

    private fun launch(watched: List<PubKeyCollection> = listOf(desktop())): SendFragment {
        val c = Robolectric.buildActivity(SendHostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SendFragment().apply { mCollection = watched.first() }
        activity.supportFragmentManager.beginTransaction()
            .replace(SendHostActivity.CONTAINER_ID, fragment, "send")
            .commitNow()
        fragment.viewModel.ownOutputCollections = { watched }
        idle()
        return fragment
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitUntil(condition: () -> Boolean) {
        for (attempt in 0 until 400) {
            idle()
            if (condition()) return
            Thread.sleep(25)
        }
    }

    private fun binding(fragment: SendFragment): FragmentSpendBinding = FragmentSpendBinding.bind(fragment.requireView())

    private fun typeTo(b: FragmentSpendBinding, address: String) {
        b.btcAddress.setText(address)
        idle()
    }

    private fun cardShown(b: FragmentSpendBinding) = b.reusedAddressCard.visibility == View.VISIBLE

    // --- screenshots of the real screen ---

    private val shotsDir: File? = System.getenv("REUSE_SHOTS_DIR")?.let { File(it).apply { mkdirs() } }

    /** The screen from the top down to [bottomOf]'s bottom plus a margin; the whole screen when null. */
    private fun shot(fragment: SendFragment, name: String, bottomOf: View? = null) {
        val dir = shotsDir ?: return
        val root = fragment.requireActivity().window.decorView
        root.measure(
            View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.width, root.height)
        val full = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(full))
        val bmp = if (bottomOf == null) full else {
            val at = IntArray(2)
            bottomOf.getLocationInWindow(at)
            val margin = (24 * root.resources.displayMetrics.density).toInt()
            Bitmap.createBitmap(full, 0, 0, full.width, (at[1] + bottomOf.height + margin).coerceAtMost(full.height))
        }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // --- the card ---

    @Test
    fun `a pasted used address shows the card with both addresses, and the swap keeps the typed label`() {
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        assertTrue("the card shows for a used own address", cardShown(b))
        assertTrue(b.reusedAddressBody.text.contains("already handed out"))
        assertTrue(b.reusedAddressBody.text.contains("Desktop (receive #7)"))
        assertEquals("Fresh in Desktop (receive #12, never used)", b.reusedAddressFreshCaption.text.toString())
        assertEquals(receiveAt(deposit.pubKey, 12), b.reusedAddressFresh.text.toString())
        assertEquals(used, b.reusedAddressUsed.text.toString())
        assertEquals(View.VISIBLE, b.reusedAddressSwapBtn.visibility)
        assertEquals(View.GONE, b.reusedAddressSyncNote.visibility)

        b.destinationLabelEditText.setText("Rent, December")
        idle()
        shot(fragment, "A-card-before-swap", b.reusedAddressCard)

        b.reusedAddressSwapBtn.performClick()
        waitUntil { b.btcAddress.text.toString() == receiveAt(deposit.pubKey, 12) }
        assertEquals(receiveAt(deposit.pubKey, 12), b.btcAddress.text.toString())
        assertEquals("the label survives a swap", "Rent, December", b.destinationLabelEditText.text.toString())
        waitUntil { !cardShown(b) }
        assertTrue("the card goes after a swap", !cardShown(b))
        assertEquals(12, fragment.viewModel.destinationWalkIndex())
        shot(fragment, "A-card-after-swap", b.destinationLabelLayout)

        // a pick through Send to my wallet is not a swap: it drops the label
        b.destinationLabelEditText.setText("Not for the pick")
        idle()
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { b.destinationLabelEditText.text.toString().isEmpty() }
        assertEquals("", b.destinationLabelEditText.text.toString())
        assertTrue(!fragment.viewModel.lastConfirmedWasSwap())

        // any other To change still drops the label
        b.destinationLabelEditText.setText("Typed again")
        idle()
        typeTo(b, outside)
        assertEquals("", b.destinationLabelEditText.text.toString())
    }

    @Test
    fun `a received-funds address says so, and keep hides the card`() {
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 13)
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptForAddress(used, params)))
        typeTo(b, used)
        waitUntil { cardShown(b) }
        assertTrue(b.reusedAddressBody.text.contains("has received funds before"))
        // the walk skips the used index too: 12 is fresh, 13 is the used one
        assertEquals(receiveAt(deposit.pubKey, 12), b.reusedAddressFresh.text.toString())
        b.reusedAddressKeepBtn.performClick()
        idle()
        assertTrue(!cardShown(b))
        assertEquals(used, b.btcAddress.text.toString())
    }

    @Test
    fun `a failed last sync keeps the swap and names the last good sync`() {
        PubSyncHealth.markFailed(deposit.pubKey, SyncFailureKind.TRANSPORT)
        val fragment = launch()
        val b = binding(fragment)
        typeTo(b, receiveAt(deposit.pubKey, 2))
        waitUntil { cardShown(b) }
        assertEquals(View.VISIBLE, b.reusedAddressSyncNote.visibility)
        assertTrue(
            b.reusedAddressSyncNote.text.toString(),
            b.reusedAddressSyncNote.text.startsWith(
                "Sentinel couldn't confirm this address is unused: the last sync of Desktop collection failed. Last synced: "
            ),
        )
        assertTrue(!b.reusedAddressSyncNote.text.contains("never"))
        // "never used" is only said when the sync can back it up
        assertEquals("Fresh in Desktop (receive #12, no known use)", b.reusedAddressFreshCaption.text.toString())
        assertEquals(View.VISIBLE, b.reusedAddressSwapBtn.visibility)
        shot(fragment, "A-card-failed-sync", b.reusedAddressCard)
    }

    @Test
    fun `a used address with no deposit to swap to shows the card without a swap`() {
        val postmix = PubKeyModel(
            pubKey = accountPub(41, 84, 2147483646), label = "my postmix", type = AddressTypes.BIP84,
            account_index = 9,
        )
        val mix = PubKeyCollection(collectionLabel = "Mix watch", id = "mix", pubs = arrayListOf(postmix))
        val fragment = launch(listOf(desktop(), mix))
        val b = binding(fragment)
        typeTo(b, receiveAt(postmix.pubKey, 4))
        waitUntil { cardShown(b) }
        assertTrue(b.reusedAddressBody.text.contains("Mix watch (Postmix receive #4)"))
        assertEquals(View.GONE, b.reusedAddressSwapBtn.visibility)
        assertEquals(View.GONE, b.reusedAddressFresh.visibility)
        assertTrue(b.reusedAddressNote.text.contains("has no Deposit account of this address type"))
        shot(fragment, "A-card-no-fresh-address", b.reusedAddressCard)
    }

    @Test
    fun `a used single watched address shows the card without a swap`() {
        val single = receiveAt(accountPub(43, 84, 0), 0)
        val paper = PubKeyCollection(
            collectionLabel = "Paper", id = "paper",
            pubs = arrayListOf(PubKeyModel(pubKey = single, label = "paper", type = AddressTypes.ADDRESS)),
        )
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptForAddress(single, params)))
        val fragment = launch(listOf(desktop(), paper))
        val b = binding(fragment)
        typeTo(b, single)
        waitUntil { cardShown(b) }
        assertTrue(b.reusedAddressBody.text.contains("Paper (a single watched address)"))
        assertEquals(View.GONE, b.reusedAddressSwapBtn.visibility)
        assertTrue(b.reusedAddressNote.text.contains("single watched address"))
        shot(fragment, "A-card-single-address", b.reusedAddressCard)
    }

    // --- #729: when Sentinel cannot confirm an address is unused ---

    @Test
    fun `picking before any sync in this process shows the one freshness note under To`() {
        PubSyncHealth.clearAll()
        val fragment = launch()
        val b = binding(fragment)
        assertEquals(View.GONE, b.destinationFreshnessNote.visibility)
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { b.destinationFreshnessNote.visibility == View.VISIBLE }
        assertEquals(View.VISIBLE, b.destinationFreshnessNote.visibility)
        val text = b.destinationFreshnessNote.text.toString()
        assertTrue(text, text.startsWith("Sentinel couldn't confirm this address is unused yet: Desktop collection has not synced since the app started. Last synced: "))
        assertTrue("nothing was proven in this process, so the time is never", text.endsWith("Last synced: never."))
        assertEquals("the pick still lands, advice only", receiveAt(deposit.pubKey, 12), b.btcAddress.text.toString())
        // the toast never says "confirmed, unused" next to a note that says it could not be
        assertEquals(
            "Fresh address found - receive index 12, no known use, not confirmed",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),
        )
        assertEquals(View.GONE, b.reusedAddressCard.visibility)
        shot(fragment, "picker-unverified", b.destinationFreshnessNote)

        // a finished sync that confirms the same address clears it
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        SyncStateBus.syncState.value = SyncState.Syncing(0, 1)
        idle()
        assertTrue(b.destinationFreshnessNote.text.toString().contains("is syncing now"))
        SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
        waitUntil { b.destinationFreshnessNote.visibility == View.GONE }
        assertEquals(View.GONE, b.destinationFreshnessNote.visibility)
    }

    @Test
    fun `a confirmed pick shows no freshness note`() {
        val fragment = launch()
        val b = binding(fragment)
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { fragment.viewModel.destinationWalkIndex() != null }
        idle()
        assertEquals(View.GONE, b.destinationFreshnessNote.visibility)
        assertEquals(
            "Fresh address confirmed - receive index 12, unused, no label",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `the swap card says syncing while a round runs, and refreshes when it ends`() {
        val fragment = launch()
        val b = binding(fragment)
        SyncStateBus.syncState.value = SyncState.Syncing(0, 1)
        idle()
        typeTo(b, receiveAt(deposit.pubKey, 7))
        waitUntil { cardShown(b) }
        assertEquals(View.VISIBLE, b.reusedAddressSyncNote.visibility)
        assertTrue(b.reusedAddressSyncNote.text.toString(), b.reusedAddressSyncNote.text.startsWith(
            "Sentinel couldn't confirm this address is unused yet: Desktop collection is syncing now. Last synced: "
        ))
        assertEquals("Fresh in Desktop (receive #12, no known use)", b.reusedAddressFreshCaption.text.toString())
        assertEquals(View.VISIBLE, b.reusedAddressSwapBtn.visibility)
        shot(fragment, "card-syncing", b.reusedAddressCard)

        SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
        waitUntil { b.reusedAddressSyncNote.visibility == View.GONE }
        assertEquals(View.GONE, b.reusedAddressSyncNote.visibility)
        assertEquals("Fresh in Desktop (receive #12, never used)", b.reusedAddressFreshCaption.text.toString())
    }

    @Test
    fun `an unconfirmed pick says so on the review, neutral not amber`() {
        PubSyncHealth.clearAll()
        val fragment = launch()
        val b = binding(fragment)
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { b.destinationFreshnessNote.visibility == View.VISIBLE }
        val picked = receiveAt(deposit.pubKey, 12)
        assertEquals(picked, b.btcAddress.text.toString())
        // the production diagram builder, over a real PSBT: own outputs, the
        // picker's collection, the note the form holds
        val diagram = reviewWithBuilder(fragment, picked, outside)
        assertEquals(
            listOf(FreshnessNote(FreshnessState.NOT_SYNCED, "Desktop", 0L)),
            diagram.unconfirmedFreshness,
        )
        val sheet = b.fragmentBroadcastTx
        val footer = sheet.txDiagramFooter
        assertEquals(View.VISIBLE, footer.visibility)
        assertTrue(footer.text.toString(), footer.text.startsWith("Sentinel couldn't confirm this address is unused yet: Desktop collection has not synced since the app started."))
        assertEquals(
            "unknown is not found: the line is the quiet grey, not the warning amber",
            ContextCompat.getColor(fragment.requireContext(), R.color.md_grey_500),
            footer.currentTextColor,
        )
        assertTrue(sheet.txDiagramCard.contentDescription.contains("couldn't confirm"))
        val payment = diagram.rows.first { it.kind == TxDiagramRow.Kind.DESTINATION }
        assertEquals("the builder names the collection it pays", listOf("Desktop"), payment.collections)
        assertTrue("and draws it as a self-transfer", payment.selfTransfer)
        shot(fragment, "review-unverified", sheet.txDiagramCard)
    }

    /**
     * What the Review tap leaves in the view model (the snapshot of a real
     * PSBT paying [destination] 250,000 sats and [other] the rest), then
     * the production [SendViewModel.buildTxDiagram] on it, shown in the sheet.
     */
    private fun reviewWithBuilder(fragment: SendFragment, destination: String, other: String): TxDiagram {
        val vm = fragment.viewModel
        val prev = "ab".repeat(32)
        val tx = Transaction(params)
        tx.addInput(TransactionInput(params, tx, byteArrayOf(), TransactionOutPoint(params, 0L, Sha256Hash.wrap(prev))))
        tx.addOutput(TransactionOutput(params, tx, Coin.valueOf(250_000L), scriptForAddress(destination, params)))
        tx.addOutput(TransactionOutput(params, tx, Coin.valueOf(749_000L), scriptForAddress(other, params)))
        val psbt = PSBT(tx)
        // the unsigned-tx record, then one empty map per input and per output
        psbt.addGlobalSeparator()
        psbt.addInputSeparator()
        psbt.addOutputSeparator()
        psbt.addOutputSeparator()
        val raw = psbt.toBytes()
        val snapshotClass = Class.forName("com.samourai.sentinel.ui.collectionDetails.send.SendViewModel\$ReviewedPsbt")
        val ctor = snapshotClass.declaredConstructors.first().apply { isAccessible = true }
        val snapshot = ctor.newInstance(raw, setOf("$prev:0"), destination, null, null)
        SendViewModel::class.java.getDeclaredField("reviewedPsbt").apply { isAccessible = true }.set(vm, snapshot)
        SendViewModel::class.java.getDeclaredField("lastRawUtxos").apply { isAccessible = true }
            .set(vm, listOf(Utxo(idx = "$prev:0", txHash = prev, txOutputN = 0, value = 1_000_000L)))
        vm.buildTxDiagram()
        waitUntil { vm.txDiagram.value != null }
        val diagram = vm.txDiagram.value ?: throw AssertionError("the diagram must land")
        val sheet = binding(fragment).fragmentBroadcastTx
        sheet.root.visibility = View.VISIBLE
        idle()
        return diagram
    }

    private fun seedHistory(address: String) = kotlinx.coroutines.runBlocking {
        db.txDao().insertAll(
            listOf(
                Tx(
                    hash = "h-$address", time = 1L, associatedPubKey = deposit.pubKey,
                    collectionId = "desktop", version = 1, locktime = 0, result = 1L,
                    inputs = emptyList(), out = listOf(Out(0, 1000L, address, null)),
                    block_height = 1L, confirmations = 1,
                )
            )
        )
    }

    @Test
    fun `a partial manual edit of a picked own address is not overwritten by a later sync`() {
        PubSyncHealth.clearAll()
        val fragment = launch()
        val b = binding(fragment)
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { fragment.viewModel.destinationWalkIndex() != null }
        idle()
        val picked = receiveAt(deposit.pubKey, 12)
        assertEquals(picked, b.btcAddress.text.toString())

        // the user backspaces into a non-empty partial address
        val partial = picked.dropLast(4)
        b.btcAddress.setText(partial)
        idle()
        assertEquals(partial, b.btcAddress.text.toString())
        assertFalse("Compose stays disabled for the partial address", b.composeBtn.isEnabled)

        // a sync finishes and shows the picked address was used
        seedHistory(picked)
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        SyncStateBus.syncState.value = SyncState.Syncing(0, 1)
        idle()
        SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
        for (i in 0 until 40) {
            idle()
            Thread.sleep(25)
        }
        assertEquals("the partial edit stays in To", partial, b.btcAddress.text.toString())
        assertFalse("Compose is not re-enabled by a swap", b.composeBtn.isEnabled)
        assertNull(fragment.viewModel.autoSwapAdvisory.value)
    }

    @Test
    fun `an automatic swap still lands in To and keeps its advisory`() {
        PubSyncHealth.clearAll()
        val fragment = launch()
        val b = binding(fragment)
        fragment.viewModel.setOwnDestination("desktop", deposit)
        waitUntil { fragment.viewModel.destinationWalkIndex() != null }
        idle()
        val picked = receiveAt(deposit.pubKey, 12)
        assertEquals(picked, b.btcAddress.text.toString())
        seedHistory(picked)
        PubSyncHealth.markSynced(deposit.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        SyncStateBus.syncState.value = SyncState.Syncing(0, 1)
        idle()
        SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
        waitUntil { fragment.viewModel.autoSwapAdvisory.value != null }
        idle()
        val swapped = fragment.viewModel.destinationAddress()
        assertTrue("To moved off the used address", swapped != null && swapped != picked)
        assertEquals("the programmatic swap lands in To", swapped, b.btcAddress.text.toString())
        assertEquals("Desktop", fragment.viewModel.autoSwapAdvisory.value)
    }

    // --- the review line ---

    @Test
    fun `the review says in amber when the payment still goes to a used own address`() {
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        seedHistory(used)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        b.reusedAddressKeepBtn.performClick()
        idle()
        val change = SegwitAddress(
            HD_Account(params, deposit.pubKey, "", 0).getChain(1).getAddressAt(3).ecKey.pubKey, params,
        ).bech32AsString
        val diagram = reviewWithBuilder(fragment, used, change)
        assertEquals(1, diagram.reusedAddresses.size)
        assertEquals(7, diagram.reusedAddresses.single().index)
        val sheet = b.fragmentBroadcastTx
        val footer = sheet.txDiagramFooter
        assertEquals(View.VISIBLE, footer.visibility)
        assertTrue(
            footer.text.toString(),
            footer.text.contains("This pays an address in Desktop that has received funds before (receive #7)."),
        )
        assertEquals(ContextCompat.getColor(fragment.requireContext(), R.color.md_amber_500), footer.currentTextColor)
        assertTrue(sheet.txDiagramCard.contentDescription.contains("has received funds before"))
        shot(fragment, "B-review-line", sheet.txDiagramCard)
    }

    // --- the card's own controls ---

    @Test
    fun `the card's buttons ignore touches while another window covers them`() {
        val fragment = launch()
        val b = binding(fragment)
        assertTrue(b.reusedAddressKeepBtn.filterTouchesWhenObscured)
        assertTrue(b.reusedAddressSwapBtn.filterTouchesWhenObscured)
    }

    @Test
    fun `a card that appears is announced to TalkBack once, and a refresh in place is not`() {
        val a11y = org.robolectric.Shadows.shadowOf(
            fragmentContext().getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        )
        a11y.setEnabled(true)
        a11y.setTouchExplorationEnabled(true)
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        seedHistory(used)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        idle()
        fun announcements() = a11y.sentAccessibilityEvents.filter { event ->
            // the live-region event carries the card's content description
            event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                event.contentDescription?.toString()?.contains("received funds before") == true
        }
        assertTrue(
            "the appearance is spoken (events=${a11y.sentAccessibilityEvents.map { it.eventType to (it.contentDescription ?: it.text) }})",
            announcements().isNotEmpty(),
        )
        val first = announcements().size
        // a sync starts and ends under the open card, still inside the
        // clear delay: no second announcement
        SyncStateBus.syncState.value = SyncState.Syncing(0, 1)
        idle()
        SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
        idle()
        assertEquals("a refresh in place is not spoken again", first, announcements().size)
        advanceAnnounceClear()
        val afterClear = announcements().size
        SyncStateBus.syncState.value = SyncState.Syncing(0, 1)
        idle()
        SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
        idle()
        assertEquals("a refresh after the clear is not spoken again", afterClear, announcements().size)
    }

    @Test
    fun `after the appearance is announced the card is not a separate TalkBack stop`() {
        val a11y = org.robolectric.Shadows.shadowOf(
            fragmentContext().getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        )
        a11y.setEnabled(true)
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        seedHistory(used)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        idle()
        // the helper view is gone; before the clear delay the card is
        // still the polite live region with the appearance description
        assertEquals(
            "the announcement helper is no longer in the layout",
            0,
            fragment.requireView().resources.getIdentifier(
                "reusedAddressAnnouncement", "id", fragment.requireView().context.packageName,
            ),
        )
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, b.reusedAddressCard.accessibilityLiveRegion)
        assertTrue(
            b.reusedAddressCard.contentDescription.toString(),
            b.reusedAddressCard.contentDescription.toString().contains("received funds before"),
        )
        advanceAnnounceClear()
        // after the delay the card is a plain container again
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, b.reusedAddressCard.accessibilityLiveRegion)
        assertTrue(b.reusedAddressCard.contentDescription.isNullOrEmpty())
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, b.reusedAddressCard.importantForAccessibility)
        assertFalse("a plain container is not a swipe stop of its own", b.reusedAddressCard.isImportantForAccessibility)
        // the heading and the buttons stay stops of their own
        assertTrue(b.reusedAddressTitle.isAccessibilityHeading)
        assertTrue(b.reusedAddressTitle.isImportantForAccessibility)
        assertTrue(b.reusedAddressKeepBtn.isImportantForAccessibility)
        assertTrue(b.reusedAddressSwapBtn.isImportantForAccessibility)
    }

    @Test
    fun `hiding the card during the announcement delay cancels the pending clear`() {
        val a11y = org.robolectric.Shadows.shadowOf(
            fragmentContext().getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        )
        a11y.setEnabled(true)
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        seedHistory(used)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        idle()
        val card = b.reusedAddressCard
        val handler = card.handler
        val first = card.getTag(R.id.reuse_announce_clear) as Runnable
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, card.accessibilityLiveRegion)
        assertTrue(
            card.contentDescription.toString(),
            card.contentDescription.toString().contains("received funds before"),
        )
        assertTrue("the appearance clear is queued", handler.hasCallbacks(first))
        typeTo(b, outside)
        waitUntil { !cardShown(b) }
        assertFalse("hide removes the pending clear", handler.hasCallbacks(first))
        assertNull(card.getTag(R.id.reuse_announce_clear))
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, card.accessibilityLiveRegion)
        assertTrue(card.contentDescription.isNullOrEmpty())
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, card.importantForAccessibility)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        idle()
        val second = card.getTag(R.id.reuse_announce_clear) as Runnable
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, card.accessibilityLiveRegion)
        assertTrue(
            card.contentDescription.toString(),
            card.contentDescription.toString().contains("received funds before"),
        )
        assertTrue(second !== first)
        assertTrue(handler.hasCallbacks(second))
        assertFalse("the first clear must not still be queued", handler.hasCallbacks(first))
        advanceAnnounceClear()
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, card.accessibilityLiveRegion)
        assertTrue(card.contentDescription.isNullOrEmpty())
        assertFalse(card.isImportantForAccessibility)
        assertFalse(handler.hasCallbacks(second))
    }

    @Test
    fun `detaching the card during the announcement delay leaves a plain container after re-attach`() {
        val a11y = org.robolectric.Shadows.shadowOf(
            fragmentContext().getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        )
        a11y.setEnabled(true)
        val fragment = launch()
        val b = binding(fragment)
        val used = receiveAt(deposit.pubKey, 7)
        seedHistory(used)
        typeTo(b, used)
        waitUntil { cardShown(b) }
        idle()
        val card = b.reusedAddressCard
        val handler = card.handler
        val pending = card.getTag(R.id.reuse_announce_clear) as Runnable
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, card.accessibilityLiveRegion)
        assertTrue(
            card.contentDescription.toString(),
            card.contentDescription.toString().contains("received funds before"),
        )
        assertTrue(handler.hasCallbacks(pending))
        val parent = card.parent as ViewGroup
        val index = parent.indexOfChild(card)
        val params = card.layoutParams
        parent.removeView(card)
        idle()
        assertFalse("detach cancels the pending clear", handler.hasCallbacks(pending))
        assertNull(card.getTag(R.id.reuse_announce_clear))
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, card.accessibilityLiveRegion)
        assertTrue(card.contentDescription.isNullOrEmpty())
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, card.importantForAccessibility)
        parent.addView(card, index, params)
        idle()
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, card.accessibilityLiveRegion)
        assertTrue(card.contentDescription.isNullOrEmpty())
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, card.importantForAccessibility)
        assertFalse("a re-attached card is not a swipe stop of its own", card.isImportantForAccessibility)
        advanceAnnounceClear()
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, card.accessibilityLiveRegion)
        assertTrue(card.contentDescription.isNullOrEmpty())
        assertFalse(card.isImportantForAccessibility)
    }

    private fun advanceAnnounceClear() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(REUSE_ANNOUNCE_CLEAR_DELAY_MS))
    }


    private fun fragmentContext(): android.content.Context = ApplicationProvider.getApplicationContext()
}
