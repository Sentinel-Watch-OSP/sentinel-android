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
import com.samourai.sentinel.R
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.Out
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.repository.SyncFailureKind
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
import org.junit.Assert.assertNotEquals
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
 * #729 item 3, end to end on the device's own code paths: a typed or
 * pasted destination that is one of our used addresses raises the card
 * with the fresh address previewed by the same walk the swap runs
 * ([SendViewModel.swapToFreshOwnAddress] reuses the picker's walk and
 * its verification); the swap lands on exactly the previewed address,
 * past history, handed-out labels, the counter and the recently-paid
 * list; a kept address shows on the review; nothing ever blocks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReusedAddressSwapTest {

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
        // every test seeds its own history for the same key
        runBlocking { db.txDao().delete() }
        PubSyncHealth.clearAll()
        // by default the key has synced in this process and no round runs;
        // the freshness tests undo that one thing at a time
        PubSyncHealth.markSynced(spending.pub.pubKey, 1_764_000_000_000L, incompleteHistory = false)
        SyncStateBus.syncState.value = SyncState.Idle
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

// --- the card ---

    private fun scriptOf(address: String): ByteArray =
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)

    /** The collection the matcher and the walk see: [spending]'s key as "Desktop". */
    private fun desktop(lastRefreshed: Long = 0L) =
        PubKeyCollection(collectionLabel = "Desktop", id = "desktop", pubs = arrayListOf(spending.pub)).also {
            it.lastRefreshed = lastRefreshed
        }

    private fun seedHistory(vararg addresses: String) = runBlocking {
        db.txDao().insertAll(
            addresses.mapIndexed { i, addr ->
                Tx(
                    hash = "h-$i-$addr", time = 1L, associatedPubKey = spending.pub.pubKey,
                    collectionId = "desktop", version = 1, locktime = 0, result = 1L,
                    inputs = emptyList(), out = listOf(Out(0, 1000L, addr, null)),
                    block_height = 1L, confirmations = 1,
                )
            }
        )
    }

    /** Type [address] into To the way the screen does, and wait for the warm scan's card. */
    private fun paste(vm: SendViewModel, address: String, expectCard: Boolean = true): SendViewModel.ReuseCard? {
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setDestinationAddress(address)
        if (expectCard) waitUntil { vm.reusedAddress.value != null } else waitFor(600)
        return vm.reusedAddress.value
    }

    /** The swap button: commits the fresh address the card shows. */
    private fun swap(vm: SendViewModel) {
        val card = vm.reusedAddress.value!!
        vm.swapToFreshOwnAddress(card.freshAddress!!, card.freshIndex!!)
    }

    /** Pick [spending] as "Desktop" through the picker's door, with its stored last refresh. */
    private fun pickDesktop(vm: SendViewModel): String {
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setOwnDestination("desktop", spending.pub)
        waitUntil { vm.destinationWalkIndex() != null }
        assertNotNull("the walk must verify a fresh address", vm.destinationWalkIndex())
        return vm.destinationAddress()!!
    }

    /** What a sync round does to Send: starts, applies the key's answer, ends. */
    private fun syncRound(start: Boolean = true, finish: Boolean = true, apply: () -> Unit = {
        PubSyncHealth.markSynced(spending.pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
    }) {
        if (start) {
            SyncStateBus.syncState.value = SyncState.Syncing(done = 0, total = 1)
            shadowOf(Looper.getMainLooper()).idle()
        }
        if (finish) {
            apply()
            SyncStateBus.syncState.value = SyncState.Success(System.currentTimeMillis())
            waitFor(400)
        }
    }

    private fun waitFor(ms: Long) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
    }

    @Test
    fun `a pasted address with history raises the card with the previewed fresh address, and the swap lands on it`() {
        // counter 2: index 2 is in the history, 3 carries a handed-out
        // label, 4 was just paid by a broadcast; 5 is the first fresh one.
        val used = spending.receiveAt(0)
        seedHistory(used, spending.receiveAt(2))
        runBlocking { labels.setAddrLabel(spending.receiveAt(3), "Given to Bob") }
        RecentlyPaidOwnAddresses.recordBroadcast(listOf(scriptOf(spending.receiveAt(4))))
        val vm = sendViewModel()
        val card = paste(vm, used)!!
        assertEquals(ReuseReason.RECEIVED_FUNDS, card.verdict.reason)
        assertEquals(0, card.verdict.chain)
        assertEquals(0, card.verdict.index)
        assertEquals("Desktop", card.verdict.collectionLabel)
        assertEquals(spending.receiveAt(5), card.freshAddress)
        assertEquals(5, card.freshIndex)
        assertEquals(FreshnessState.CONFIRMED, card.verdict.freshness)

        swap(vm)
        waitUntil { vm.destinationWalkIndex() != null }
        assertEquals(5, vm.destinationWalkIndex())
        assertEquals(card.freshAddress, vm.destinationAddress())
        assertTrue(vm.lastConfirmedWasSwap())
        waitFor(300)
        assertNull("a swapped destination is fresh by construction", vm.reusedAddress.value)
    }

    @Test
    fun `below the counter with no history the card says already handed out`() {
        val vm = sendViewModel()
        val card = paste(vm, spending.receiveAt(1))!!
        assertEquals(ReuseReason.HANDED_OUT, card.verdict.reason)
        assertEquals(spending.receiveAt(2), card.freshAddress)
    }

    @Test
    fun `a fresh own address or an outside address raises no card`() {
        val vm = sendViewModel()
        assertNull(paste(vm, spending.receiveAt(2), expectCard = false))
        assertNull(paste(vm, outside, expectCard = false))
    }

    @Test
    fun `a failed last sync keeps the swap available and says so`() {
        PubSyncHealth.markFailed(spending.pub.pubKey, SyncFailureKind.TRANSPORT)
        try {
            val vm = sendViewModel()
            val card = paste(vm, spending.receiveAt(0))!!
            assertEquals(FreshnessState.FAILED, card.verdict.freshness)
            assertEquals(1_764_000_000_000L, card.verdict.lastGoodSync)
            assertEquals(spending.receiveAt(2), card.freshAddress)
            swap(vm)
            waitUntil { vm.destinationWalkIndex() != null }
            assertEquals(2, vm.destinationWalkIndex())
        } finally {
            PubSyncHealth.clear(spending.pub.pubKey)
        }
    }

    @Test
    fun `the swap also skips a batch's other outputs`() {
        val vm = sendViewModel()
        val card = paste(vm, spending.receiveAt(0))!!
        assertEquals(spending.receiveAt(2), card.freshAddress)
        // #722: a second output already pays index 2, so the card the batch shows
        // previews index 3 and the swap must walk past index 2 to land on it
        @Suppress("UNCHECKED_CAST")
        (vm.getField("_reusedAddress") as MutableLiveData<SendViewModel.ReuseCard?>).value =
            SendViewModel.ReuseCard(card.verdict, spending.receiveAt(3), 3, exclude = setOf(spending.receiveAt(2)))
        vm.swapToFreshOwnAddress(spending.receiveAt(3), 3)
        waitUntil { vm.destinationWalkIndex() != null }
        assertEquals(3, vm.destinationWalkIndex())
    }

    @Test
    fun `a stale card never swaps once To moved on`() {
        val vm = sendViewModel()
        val card = paste(vm, spending.receiveAt(0))!!
        @Suppress("UNCHECKED_CAST")
        val live = vm.getField("_reusedAddress") as MutableLiveData<SendViewModel.ReuseCard?>
        vm.setField("destination", Destination.External(outside))
        live.value = card
        vm.swapToFreshOwnAddress(card.freshAddress!!, card.freshIndex!!)
        waitFor(400)
        assertNull(vm.destinationWalkIndex())
        assertEquals(Destination.External(outside), vm.getField("destination"))
    }

    @Test
    fun `keeping the address clears the card for good, and the review says it pays a used address`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        assertNotNull(paste(vm, used))
        vm.keepUsedAddress()
        assertNull(vm.reusedAddress.value)
        assertNull("no second nag for the same address", paste(vm, used, expectCard = false))
        compose(vm, used, "")
        val diagram = build(vm)
        val line = diagram.reusedAddresses.single()
        assertEquals(used, line.address)
        assertEquals(ReuseReason.RECEIVED_FUNDS, line.reason)
        assertEquals("Desktop", line.collectionLabel)
    }

    @Test
    fun `a picked own destination raises no card and no review line`() {
        val vm = sendViewModel()
        val picked = pickOwn(vm, spending)
        vm.ownOutputCollections = { listOf(desktop()) }
        waitFor(400)
        assertNull(vm.reusedAddress.value)
        compose(vm, picked, "")
        assertTrue(build(vm).reusedAddresses.isEmpty())
    }

    @Test
    fun `an outside destination has no review line`() {
        val vm = sendViewModel()
        externalReview(vm, "")
        assertTrue(build(vm).reusedAddresses.isEmpty())
    }

    // --- #729: when Sentinel cannot confirm an address is unused ---

    @Test
    fun `a pick before any sync in this process says it could not be confirmed, and walks anyway`() {
        // the process-death gap: the recently-paid list is empty again and the
        // key has not synced since launch
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertEquals(spending.receiveAt(2), picked)
        val note = vm.destinationFreshness.value!!
        assertEquals(FreshnessState.NOT_SYNCED, note.state)
        assertEquals("Desktop", note.collectionLabel)
        assertEquals("nothing was proven in this process, so the time is never", 0L, note.lastGoodSync)
    }

    @Test
    fun `a confirmed pick has no note and no review line`() {
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertNull(vm.destinationFreshness.value)
        compose(vm, picked, "")
        assertTrue(build(vm).unconfirmedFreshness.isEmpty())
    }

    @Test
    fun `a pick while a sync runs says syncing, and the note clears once the finished sync confirms the same address`() {
        syncRound(finish = false)
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value!!.state)
        // the round ends with this key applied and nothing new seen
        syncRound(start = false)
        waitUntil { vm.destinationFreshness.value == null }
        assertNull("the same address came out again: confirmed", vm.destinationFreshness.value)
        assertEquals(picked, vm.destinationAddress())
    }

    @Test
    fun `a sync that finishes and shows the picked address was used swaps To to the next fresh address before compose`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        assertEquals(FreshnessState.NOT_SYNCED, vm.destinationFreshness.value!!.state)
        // the first sync of the session shows the picked index already received funds
        syncRound(finish = false)
        seedHistory(picked)
        syncRound(start = false)
        waitUntil { vm.autoSwapAdvisory.value != null }
        assertNotEquals("To moves to the next fresh address", picked, vm.destinationAddress())
        assertEquals(spending.receiveAt(3), vm.destinationAddress())
        assertEquals("Desktop", vm.autoSwapAdvisory.value)
        assertEquals(R.string.send_freshness_autoswapped, vm.destinationNotice.value)
        assertNull("no stale-address note beside the swapped address", vm.destinationFreshness.value)
        // a later round confirms the swapped address: no second swap, no loop
        val swapped = vm.destinationAddress()
        syncRound()
        assertEquals(swapped, vm.destinationAddress())
        assertEquals("Desktop", vm.autoSwapAdvisory.value)
        // typing another destination drops the advisory
        vm.setDestinationAddress(outside)
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `before compose, a used picked address with no verified fresh address keeps To and says it may have been used since`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        // the re-walk finds a next address, but it cannot be re-derived
        vm.walkAddressVerified = { _, _, _ -> false }
        syncRound(finish = false)
        seedHistory(picked)
        syncRound(start = false)
        waitUntil { vm.destinationFreshness.value?.state == FreshnessState.CHANGED }
        assertEquals(FreshnessState.CHANGED, vm.destinationFreshness.value!!.state)
        assertEquals("no verified fresh address: To stays", picked, vm.destinationAddress())
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `after compose, a full sync that finds the reviewed address used warns on the review and never swaps`() {
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        compose(vm, picked, "")
        val reviewed = vm.getPsbtBytes()!!.copyOf()
        assertNotEquals("no warning before the payment is seen", OfferReviewState.STALE, vm.offerReview.value)
        seedHistory(picked)
        syncRound()
        waitUntil { vm.offerReview.value == OfferReviewState.STALE }
        assertEquals(OfferReviewState.STALE, vm.offerReview.value)
        assertEquals("the reviewed destination stays", picked, vm.destinationAddress())
        assertTrue("the composed PSBT is untouched", reviewed.contentEquals(vm.getPsbtBytes()))
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `a sync that fails refreshes the note to failed rather than clearing it`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        pickDesktop(vm)
        syncRound(finish = false)
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value!!.state)
        syncRound(start = false) {
            PubSyncHealth.markFailed(spending.pub.pubKey, SyncFailureKind.TRANSPORT)
        }
        assertEquals(FreshnessState.FAILED, vm.destinationFreshness.value!!.state)
    }

    @Test
    fun `typing another destination or picking again drops the note`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        pickDesktop(vm)
        assertNotNull(vm.destinationFreshness.value)
        vm.setDestinationAddress(outside)
        assertNull(vm.destinationFreshness.value)
        // (the walked index of the first pick still stands, so wait on the note itself)
        vm.setOwnDestination("desktop", spending.pub)
        waitUntil { vm.destinationFreshness.value != null }
        assertNotNull(vm.destinationFreshness.value)
        PubSyncHealth.markSynced(spending.pub.pubKey, System.currentTimeMillis(), incompleteHistory = false)
        vm.setOwnDestination("desktop", spending.pub)
        assertNull("a new pick drops the old note at once", vm.destinationFreshness.value)
        waitFor(500)
        assertNull("a fresh walk against a synced key has nothing to say", vm.destinationFreshness.value)
    }

    @Test
    fun `an unconfirmed pick says so on the review`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        compose(vm, picked, "")
        val line = build(vm).unconfirmedFreshness.single()
        assertEquals(FreshnessState.NOT_SYNCED, line.state)
        assertEquals("Desktop", line.collectionLabel)
    }

    @Test
    fun `an unconfirmed swap says so, and a history page lost in the last sync counts too`() {
        PubSyncHealth.markSynced(spending.pub.pubKey, 1L, incompleteHistory = true)
        val vm = sendViewModel()
        val card = paste(vm, spending.receiveAt(0))!!
        assertEquals(FreshnessState.INCOMPLETE, card.verdict.freshness)
        swap(vm)
        waitUntil { vm.destinationWalkIndex() != null }
        assertEquals(FreshnessState.INCOMPLETE, vm.destinationFreshness.value!!.state)
    }

    @Test
    fun `the card re-reads in place when a sync starts and when it finishes`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val card = paste(vm, spending.receiveAt(0))!!
        assertEquals(FreshnessState.NOT_SYNCED, card.verdict.freshness)
        syncRound(finish = false)
        waitUntil { vm.reusedAddress.value?.verdict?.freshness == FreshnessState.SYNCING }
        assertEquals(FreshnessState.SYNCING, vm.reusedAddress.value!!.verdict.freshness)
        syncRound(start = false)
        waitUntil { vm.reusedAddress.value?.verdict?.freshness == FreshnessState.CONFIRMED }
        val after = vm.reusedAddress.value!!
        assertEquals(FreshnessState.CONFIRMED, after.verdict.freshness)
        assertEquals("the preview is walked again against the fresh data", spending.receiveAt(2), after.freshAddress)
    }

    @Test
    fun `a kept address is not brought back by a sync`() {
        val vm = sendViewModel()
        assertNotNull(paste(vm, spending.receiveAt(0)))
        vm.keepUsedAddress()
        syncRound()
        assertNull(vm.reusedAddress.value)
    }

    // --- L1: the swap commits what the card showed ---

    @Test
    fun `a swap whose preview went stale aborts, keeps the typed address, says so and re-previews`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val card = paste(vm, used)!!
        assertEquals(2, card.freshIndex)
        // index 2 is handed out after the card was shown; the card has not re-read yet
        runBlocking { labels.setAddrLabel(spending.receiveAt(2), "Given to Bob") }
        vm.swapToFreshOwnAddress(card.freshAddress!!, card.freshIndex!!)
        waitUntil { vm.reusedAddress.value?.freshIndex == 3 }
        assertEquals("To keeps the typed address", Destination.External(used), vm.getField("destination"))
        assertNull("nothing was walked into To", vm.destinationWalkIndex())
        assertEquals(R.string.send_reuse_swap_changed, vm.destinationNotice.value)
        assertEquals("the card re-previews the new address", spending.receiveAt(3), vm.reusedAddress.value?.freshAddress)
        // the next tap commits what the card now shows
        swap(vm)
        waitUntil { vm.destinationWalkIndex() != null }
        assertEquals(3, vm.destinationWalkIndex())
        assertEquals(spending.receiveAt(3), vm.destinationAddress())
    }

    @Test
    fun `a swap that carries an address other than the card's aborts without walking`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val card = paste(vm, used)!!
        vm.swapToFreshOwnAddress(spending.receiveAt(7), 7)
        waitFor(400)
        assertEquals(Destination.External(used), vm.getField("destination"))
        assertNull(vm.destinationWalkIndex())
        assertEquals(R.string.send_reuse_swap_changed, vm.destinationNotice.value)
        assertEquals("the card is still the same preview", card.freshAddress, vm.reusedAddress.value?.freshAddress)
    }

    @Test
    fun `a swap that carries the right address at the wrong index aborts`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val card = paste(vm, used)!!
        vm.swapToFreshOwnAddress(card.freshAddress!!, card.freshIndex!! + 1)
        waitFor(400)
        assertEquals(Destination.External(used), vm.getField("destination"))
        assertNull(vm.destinationWalkIndex())
    }

    // --- L2: stale-card guard, pre-walk freshness ---

    @Test
    fun `a card computed for an address that left To is dropped on the main thread`() {
        // X2: the scan finishes while To changes, before its card is posted
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setDestinationAddress(used)
        // the main looper stays paused: the card's post is queued, not run
        Thread.sleep(700)
        vm.setField("destination", Destination.External(outside))
        shadowOf(Looper.getMainLooper()).idle()
        waitFor(300)
        assertNull("a card for a destination that is gone must not show", vm.reusedAddress.value)
    }

    @Test
    fun `an account switch while the card is being worked out leaves no card on the empty To`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm.setDestinationAddress(used)
        Thread.sleep(700)
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
        }
        vm.setPublicKey(spending.pub, owner, desktop())
        shadowOf(Looper.getMainLooper()).idle()
        waitFor(300)
        assertNull(vm.reusedAddress.value)
        assertEquals(Destination.External(""), vm.getField("destination"))
    }

    @Test
    fun `a round that was running when the walk began still counts after it ended`() {
        // X5: before = syncing, after = confirmed (the round ended mid-walk)
        var reads = 0
        val vm = sendViewModel()
        vm.walkFreshnessState = { if (reads++ == 0) FreshnessState.SYNCING else FreshnessState.CONFIRMED }
        pickDesktop(vm)
        waitUntil { vm.destinationFreshness.value != null }
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value?.state)
    }

    @Test
    fun `a round that started during the walk counts too`() {
        var reads = 0
        val vm = sendViewModel()
        vm.walkFreshnessState = { if (reads++ == 0) FreshnessState.CONFIRMED else FreshnessState.SYNCING }
        pickDesktop(vm)
        waitUntil { vm.destinationFreshness.value != null }
        assertEquals(FreshnessState.SYNCING, vm.destinationFreshness.value?.state)
    }

    @Test
    fun `the note's last synced time is the last proven sync, not a stored time an unproven round moved`() {
        // the round applied the key (lastRefreshed moved) but could not prove it
        PubSyncHealth.markUnconfirmed(spending.pub.pubKey)
        val vm = sendViewModel()
        vm.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_765_500_000_000L)) }
        vm.setDestinationAddress(spending.receiveAt(0))
        waitUntil { vm.reusedAddress.value != null }
        val card = vm.reusedAddress.value!!
        assertEquals(FreshnessState.INCOMPLETE, card.verdict.freshness)
        assertEquals(1_764_000_000_000L, card.verdict.lastGoodSync)
    }

    // --- I7: two Send screens do not land on one fresh address ---

    @Test
    fun `a second screen's pick walks past the address the first screen holds`() {
        val vm1 = sendViewModel()
        val vm2 = sendViewModel()
        val first = pickDesktop(vm1)
        assertEquals(spending.receiveAt(2), first)
        val second = pickDesktop(vm2)
        assertEquals("the held address is skipped", spending.receiveAt(3), second)
        assertEquals(3, vm2.destinationWalkIndex())
    }

    @Test
    fun `two picks at the same moment do not land on one address`() {
        val vm1 = sendViewModel()
        val vm2 = sendViewModel()
        vm1.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm2.ownOutputCollections = { listOf(desktop(lastRefreshed = 1_764_000_000_000L)) }
        vm1.setOwnDestination("desktop", spending.pub)
        vm2.setOwnDestination("desktop", spending.pub)
        waitUntil { vm1.destinationWalkIndex() != null && vm2.destinationWalkIndex() != null }
        assertNotNull(vm1.destinationAddress())
        assertNotNull(vm2.destinationAddress())
        assertNotEquals(vm1.destinationAddress(), vm2.destinationAddress())
    }

    @Test
    fun `a screen that leaves the address lets the next screen have it`() {
        val vm1 = sendViewModel()
        val vm2 = sendViewModel()
        assertEquals(spending.receiveAt(2), pickDesktop(vm1))
        vm1.setField("destination", Destination.External(outside))
        assertEquals(spending.receiveAt(2), pickDesktop(vm2))
    }

    @Test
    fun `a screen's own re-pick is not blocked by its own hold`() {
        val vm = sendViewModel()
        assertEquals(spending.receiveAt(2), pickDesktop(vm))
        vm.setOwnDestination("desktop", spending.pub)
        waitFor(500)
        assertEquals(spending.receiveAt(2), vm.destinationAddress())
    }

    @Test
    fun `a holder that is unregistered or has nothing in To holds nothing`() {
        var held: String? = "addr-1"
        val a = OwnAddressReservations.register { held }
        val b = OwnAddressReservations.register { null }
        assertEquals(setOf("addr-1"), OwnAddressReservations.heldByOthers(b))
        assertEquals(emptySet<String>(), OwnAddressReservations.heldByOthers(a))
        held = null
        assertEquals(emptySet<String>(), OwnAddressReservations.heldByOthers(b))
        held = "addr-2"
        OwnAddressReservations.unregister(a)
        assertEquals(emptySet<String>(), OwnAddressReservations.heldByOthers(b))
    }


    // --- L3: a swap that cannot land leaves the typed address alone ---

    @Test
    fun `a swap whose walk cannot be re-derived keeps the typed address and re-previews`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val card = paste(vm, used)!!
        val typed = Destination.External(used)
        vm.walkAddressVerified = { _, _, _ -> false }
        vm.swapToFreshOwnAddress(card.freshAddress!!, card.freshIndex!!)
        waitUntil { vm.destinationNotice.value == R.string.send_destination_unverified }
        waitUntil { vm.reusedAddress.value?.freshAddress != null }
        assertEquals("To keeps the typed address", typed, vm.getField("destination"))
        assertNull("nothing was walked into To", vm.destinationWalkIndex())
        assertEquals(used, vm.reusedAddress.value?.verdict?.address)
        assertEquals("the card still previews a fresh address", card.freshAddress, vm.reusedAddress.value?.freshAddress)
    }

    @Test
    fun `a swap that finds no fresh address keeps the typed address and shows no swap`() {
        val used = spending.receiveAt(0)
        seedHistory(used)
        val vm = sendViewModel()
        val card = paste(vm, used)!!
        assertNotNull(card.freshAddress)
        // every remaining receive index is now handed out, so the walk has nowhere to go
        runBlocking {
            for (index in 0 until RECEIVE_WALK_CEILING + 8) {
                labels.setAddrLabel(spending.receiveAt(index), "handed-$index")
            }
        }
        vm.swapToFreshOwnAddress(card.freshAddress!!, card.freshIndex!!)
        waitUntil { vm.destinationNotice.value == R.string.send_destination_none_fresh }
        waitUntil { vm.reusedAddress.value != null && vm.reusedAddress.value?.freshAddress == null }
        assertEquals("To keeps the typed address", Destination.External(used), vm.getField("destination"))
        assertNull(vm.destinationWalkIndex())
        val after = vm.reusedAddress.value
        assertNotNull("the card stays up", after)
        assertEquals(used, after!!.verdict.address)
        assertNull("and shows there is no fresh address to swap to", after.freshAddress)
    }

    @Test
    fun `freshness sentences name a collection as name collection, without doubling it`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        assertEquals("w collection", freshnessCollectionName(ctx, "w"))
        assertEquals("Desktop collection", freshnessCollectionName(ctx, " Desktop "))
        assertEquals("Savings Collection", freshnessCollectionName(ctx, "Savings Collection"))
        assertEquals("my collections", freshnessCollectionName(ctx, "my collections"))
        assertEquals("collection", freshnessCollectionName(ctx, "collection"))
        assertEquals("one of your collections", freshnessCollectionName(ctx, "  "))
        assertEquals("the reuse card keeps the plain label", "w", reuseCollectionName(ctx, "w"))
        val changed = freshnessNoteText(ctx, FreshnessNote(FreshnessState.CHANGED, "w", 0L)) { "never" }
        assertTrue(changed, changed.startsWith("A sync of w collection finished after this address was picked"))
        val blank = freshnessNoteText(ctx, FreshnessNote(FreshnessState.SYNCING, "", 0L)) { "never" }
        assertTrue(blank, blank.contains("one of your collections is syncing now"))
    }

    @Test
    fun `a partial manual edit disarms the picked own destination, so a later sync does not swap it`() {
        PubSyncHealth.clearAll()
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        // the screen reports To was edited into a non-empty partial address
        vm.disarmOwnFreshnessForPartialEdit()
        assertNull("the walk record is disarmed", vm.getField("ownWalkRecord"))
        syncRound(finish = false)
        seedHistory(picked)
        syncRound(start = false)
        waitFor(600)
        assertEquals("no swap after the partial edit", picked, vm.destinationAddress())
        assertNull(vm.autoSwapAdvisory.value)
    }

    @Test
    fun `a full sync finishing while a recompose is in flight leaves the review checking`() {
        val vm = sendViewModel()
        val picked = pickDesktop(vm)
        compose(vm, picked, "")
        seedHistory(picked)
        syncRound()
        waitUntil { vm.offerReview.value == OfferReviewState.STALE }
        assertEquals(OfferReviewState.STALE, vm.offerReview.value)

        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        vm.walkAddressVerified = { address, pub, index ->
            entered.countDown()
            release.await(20, java.util.concurrent.TimeUnit.SECONDS)
            walkAddressMatches(address, pub.pubKey, pub.type, index)
        }
        vm.recomposeStaleOffer()
        waitUntil { entered.count == 0L }
        assertEquals(OfferReviewState.CHECKING, vm.offerReview.value)
        // a full sync round ends while the recompose walk is held
        syncRound()
        waitFor(600)
        assertEquals("the recompose keeps CHECKING until it finishes", OfferReviewState.CHECKING, vm.offerReview.value)
        release.countDown()
        waitUntil { vm.offerReview.value != OfferReviewState.CHECKING }
        assertNotEquals(OfferReviewState.CHECKING, vm.offerReview.value)
    }

    @Test
    fun `a collection word after a tab, line break or non-breaking space is not doubled`() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        assertEquals("Savings\tCollection", freshnessCollectionName(ctx, "Savings\tCollection"))
        assertEquals("Savings\ncollections", freshnessCollectionName(ctx, "Savings\ncollections"))
        assertEquals("Savings\u00A0Collection", freshnessCollectionName(ctx, "Savings\u00A0Collection"))
        assertEquals("my  collections", freshnessCollectionName(ctx, "my  collections"))
        assertEquals("w collection", freshnessCollectionName(ctx, "w"))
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
