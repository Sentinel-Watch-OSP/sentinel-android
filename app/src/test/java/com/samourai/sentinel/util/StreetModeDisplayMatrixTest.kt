package com.samourai.sentinel.util

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TxLabelDetail
import com.samourai.sentinel.ui.collectionDetails.transactions.TransactionAdapter
import com.samourai.sentinel.ui.collectionDetails.transactions.TxPerspectiveLabel
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.fragments.TransactionsDetailsBottomSheet
import com.samourai.sentinel.ui.tools.sweep.SweepPreviewAmounts
import com.samourai.sentinel.ui.utxos.UtxoDetailsActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.PaymentNotificationPrivacy
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.bitcoinj.params.MainNetParams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/**
 * #741: one matrix for Street Mode amount surfaces. Balances and
 * payment sizes mask. Miner fees stay visible. Labels stay visible.
 * Receive request fields stay as typed. Detail screens re-read the
 * setting after recreation.
 *
 * Payment notifications are a separate path and stay masked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreetModeDisplayMatrixTest {

    private val direct = Executor { it.run() }
    private val txid = "ab".repeat(32)
    private val coinIdx = "$txid:0"

    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private var savedAdmitted = false
    private var controller: ActivityController<out AppCompatActivity>? = null

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.enableTor = false
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.streetMode = true
        prefs.balanceDisplayMode = BalanceDisplayMode.BTC.name
        prefs.displaySecure = false
        prefs.whirlpoolAutoLabels = true
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { ApiService() }
                    single { DojoUtility() }
                    single { LabelRepository() }
                    single { ExchangeRateRepository() }
                },
            )
        }
        forceMainnet()
    }

    @After
    fun tearDown() {
        controller?.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        if (savedAdmitted) access.admitSession() else {
            val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
            field.isAccessible = true
            field.setBoolean(null, false)
        }
    }

    @Test
    fun streetModeMasksBalancesAndLeavesFeesAndLabels() {
        val sats = 123_456_789L
        for (surface in listOf(
            StreetModeDisplay.Surface.BALANCE,
        )) {
            assertTrue(surface.name, StreetModeDisplay.masks(true, surface))
        }
        for (surface in listOf(
            StreetModeDisplay.Surface.MINER_FEE,
            StreetModeDisplay.Surface.LABEL,
            StreetModeDisplay.Surface.RECEIVE_REQUEST,
        )) {
            assertFalse(surface.name, StreetModeDisplay.masks(true, surface))
        }
        assertTrue(StreetModeDisplay.showsLabel(true))

        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, StreetModeDisplay.formatBalance(sats, "BTC", true))
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, StreetModeDisplay.formatBalance(sats, "SATS", true))
        assertEquals("1.23456789 BTC", StreetModeDisplay.formatBalance(sats, "BTC", false))

        assertEquals("1.23456789 BTC", StreetModeDisplay.formatMinerFee(sats, "BTC", true))
        assertEquals("123,456,789 sats", StreetModeDisplay.formatMinerFee(sats, "SATS", true))
        assertEquals(
            "1.23456789",
            StreetModeDisplay.formatMinerFee(sats, "BTC", true, diagramStyle = true),
        )
        // The masked display preference still hides a fee. Street Mode does not.
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            StreetModeDisplay.formatMinerFee(sats, "MASKED", true),
        )

        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, StreetModeDisplay.amountText("1.00000000 BTC", true))
        assertEquals("1.00000000 BTC", StreetModeDisplay.amountText("1.00000000 BTC", false))
        assertEquals("0.25", StreetModeDisplay.receiveRequestText("0.25", true))
    }

    @Test
    fun homeCollectionHeaderAndRowsAskTheSameHelper() {
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            StreetModeDisplay.formatBalance(50_000_000L, "BTC", streetMode = true),
        )
        val home = source("app/src/main/java/com/samourai/sentinel/ui/home/HomeActivity.kt")
        assertTrue(home.contains("StreetModeDisplay.masks"))
        assertTrue(home.contains("StreetModeDisplay.Surface.BALANCE"))
        assertTrue(home.contains("applyBalanceDisplayMode()"))
        val header = source(
            "app/src/main/java/com/samourai/sentinel/ui/collectionDetails/transactions/TransactionsFragment.kt",
        )
        assertTrue(header.contains("StreetModeDisplay.masks"))
        val rows = source("app/src/main/java/com/samourai/sentinel/ui/adapters/CollectionsAdapter.kt")
        assertTrue(rows.contains("StreetModeDisplay.masks"))
        assertTrue(rows.contains("StreetModeDisplay.Surface.BALANCE"))
    }

    @Test
    fun transactionListMasksTheAmountAndKeepsTheLabel() {
        val holder = bindListRow(result = 12_500_000L, label = "invoice")
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, holder.txAmount.text.toString())
        assertFalse(holder.txAmount.text.toString().any { it.isDigit() })
        assertEquals(View.VISIBLE, holder.txLabel.visibility)
        assertEquals("invoice", holder.txLabel.text.toString())

        prefs.streetMode = false
        val clear = bindListRow(result = 12_500_000L, label = "invoice")
        assertEquals("0.12500000 BTC", clear.txAmount.text.toString())
        assertEquals("invoice", clear.txLabel.text.toString())
    }

    @Test
    fun transactionDetailsMasksTheAmountKeepsTheLabelAndTheExplorer() {
        val sheet = showDetails()
        assertMaskedDetails(sheet)

        val restored = recreateDetails()
        assertMaskedDetails(restored)

        prefs.streetMode = false
        val clear = recreateDetails()
        val amount = clear.requireView().findViewById<TextView>(R.id.txDetailsAmount).text.toString()
        assertTrue(amount, amount.contains("BTC"))
        assertTrue(amount.any { it.isDigit() })
        assertNotEquals(BalanceDisplayFormatter.MASKED_TEXT, amount)
        assertExplorerEnabled(clear)
    }

    @Test
    fun coinDetailsMasksTheAmountKeepsTheLabelAndTheExplorer() {
        insertCoin()
        val activity = openCoin()
        assertMaskedCoin(activity)

        val recreated = controller!!.recreate()
        controller = recreated
        shadowOf(Looper.getMainLooper()).idle()
        val restored = recreated.get() as UtxoDetailsActivity
        assertMaskedCoin(restored)

        prefs.streetMode = false
        val clearHost = controller!!.recreate()
        controller = clearHost
        shadowOf(Looper.getMainLooper()).idle()
        val clear = clearHost.get() as UtxoDetailsActivity
        val amount = clear.findViewById<TextView>(R.id.utxo_details_amount).text.toString()
        assertTrue(amount, amount.contains("BTC"))
        assertTrue(amount.any { it.isDigit() })
        assertExplorerMenuEnabled(clear)
        awaitUntil {
            clear.findViewById<TextView>(R.id.utxo_details_label).text.toString() == "Tap to add label"
        }
    }

    @Test
    fun receiveLeavesTheTypedRequestAndComposeShowsTheFee() {
        assertEquals("0.5", StreetModeDisplay.receiveRequestText("0.5", streetMode = true))
        assertEquals("125000", StreetModeDisplay.receiveRequestText("125000", streetMode = true))
        val receive = source(
            "app/src/main/java/com/samourai/sentinel/ui/collectionDetails/receive/ReceiveFragment.kt",
        )
        assertTrue(receive.contains("override fun onResume()"))
        assertTrue(receive.contains("applyStreetModeToRequestAmounts()"))
        assertTrue(receive.contains("StreetModeDisplay.receiveRequestText"))
        assertFalse(receive.contains("openTransactionExplorer"))

        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            StreetModeDisplay.formatBalance(21_000L, "SATS", streetMode = true),
        )
        assertEquals("0.00021000 BTC", StreetModeDisplay.formatMinerFee(21_000L, "BTC", streetMode = true))
        assertEquals(
            "0.00021",
            StreetModeDisplay.formatMinerFee(21_000L, "BTC", streetMode = true, diagramStyle = true),
        )
        val compose = source(
            "app/src/main/java/com/samourai/sentinel/ui/collectionDetails/send/SendViewModel.kt",
        )
        assertTrue(compose.contains("StreetModeDisplay.formatMinerFee"))
        val send = source(
            "app/src/main/java/com/samourai/sentinel/ui/collectionDetails/send/SendFragment.kt",
        )
        assertTrue(send.contains("private fun feeText("))
        assertTrue(send.contains("StreetModeDisplay.formatMinerFee"))
        assertTrue(send.contains("StreetModeDisplay.formatBalance"))
        assertTrue(send.contains("val feeValue = feeText(page.feeSats)"))
    }

    @Test
    fun sweepMasksTheBalanceAndShowsTheMinerFee() {
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            SweepPreviewAmounts.balanceText(123_456L, streetMode = true),
        )
        assertEquals("2345 sats", SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "BTC"))
        assertEquals(
            BalanceDisplayFormatter.MASKED_TEXT,
            SweepPreviewAmounts.costText(2_345L, streetMode = true, balanceDisplayMode = "MASKED"),
        )
        assertEquals(
            "2345 sats",
            SweepPreviewAmounts.costText(2_345L, streetMode = false, balanceDisplayMode = "SATS"),
        )
    }

    @Test
    fun paymentNotificationsStayOnTheirOwnPath() {
        val text = PaymentNotificationPrivacy.privateText("1.00000000 BTC", streetMode = true)
        assertEquals("Amount ${BalanceDisplayFormatter.MASKED_TEXT}", text)
        val src = source("app/src/main/java/com/samourai/sentinel/util/PaymentNotificationPrivacy.kt")
        assertFalse(src.contains("StreetModeDisplay"))
    }

    private fun assertMaskedDetails(sheet: TransactionsDetailsBottomSheet) {
        val amount = sheet.requireView().findViewById<TextView>(R.id.txDetailsAmount)
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, amount.text.toString())
        assertFalse(amount.text.toString().any { it.isDigit() })
        val fee = sheet.requireView().findViewById<TextView>(R.id.txDetailsFees)
        assertNotEquals(BalanceDisplayFormatter.MASKED_TEXT, fee.text.toString())
        awaitUntil {
            sheet.requireView().findViewById<TextView>(R.id.txDetailsLabel).text.toString() == "Add label"
        }
        val label = sheet.requireView().findViewById<TextView>(R.id.txDetailsLabel)
        assertEquals(View.VISIBLE, label.visibility)
        assertExplorerEnabled(sheet)
    }

    private fun assertExplorerEnabled(sheet: TransactionsDetailsBottomSheet) {
        for (id in listOf(R.id.txDetailsOpenInExplorerBtn, R.id.txDetailsOpenInExplorerBtn2)) {
            val button = sheet.requireView().findViewById<View>(id)
            assertEquals(View.VISIBLE, button.visibility)
            assertTrue(button.isEnabled)
            assertTrue(button.hasOnClickListeners())
        }
    }

    private fun assertMaskedCoin(activity: UtxoDetailsActivity) {
        shadowOf(Looper.getMainLooper()).idle()
        val amount = activity.findViewById<TextView>(R.id.utxo_details_amount)
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, amount.text.toString())
        assertExplorerMenuEnabled(activity)
        awaitUntil {
            activity.findViewById<TextView>(R.id.utxo_details_label).text.toString() == "Tap to add label"
        }
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.utxo_details_label).visibility)
    }

    private fun assertExplorerMenuEnabled(activity: UtxoDetailsActivity) {
        val toolbar = activity.findViewById<Toolbar>(R.id.toolbar_utxo_activity)
        val explorer = toolbar.menu.findItem(R.id.utxo_details_view_in_explorer)
        assertTrue(explorer.isVisible)
        assertTrue(explorer.isEnabled)
    }

    private fun showDetails(): TransactionsDetailsBottomSheet {
        controller?.destroy()
        val host = Robolectric.buildActivity(StreetModeSheetHost::class.java).setup()
        controller = host
        val sheet = TransactionsDetailsBottomSheet.newInstance(
            sampleTx(),
            secure = true,
            perspectiveRole = TxPerspectiveLabel.Role.OTHER,
        )
        sheet.show(host.get().supportFragmentManager, "street-mode-tx")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(sheet.isAdded)
        return sheet
    }

    private fun recreateDetails(): TransactionsDetailsBottomSheet {
        val recreated = controller!!.recreate()
        controller = recreated
        shadowOf(Looper.getMainLooper()).idle()
        val sheet = recreated.get().supportFragmentManager.findFragmentByTag("street-mode-tx")
        assertTrue(sheet is TransactionsDetailsBottomSheet)
        return sheet as TransactionsDetailsBottomSheet
    }

    private fun sampleTx(): Tx = Tx(
        hash = "$txid-col-1",
        time = 1_700_000_000L,
        associatedPubKey = "zpub",
        collectionId = "col",
        version = 1,
        locktime = 0,
        result = -50_000_000L,
        inputs = emptyList(),
        out = emptyList(),
        block_height = 800_000L,
        confirmations = 6,
    )

    private fun insertCoin() {
        runBlocking {
            db.utxoDao().insert(
                Utxo(
                    idx = coinIdx,
                    addr = "bc1qexample",
                    value = 50_000L,
                    txHash = txid,
                    txOutputN = 0,
                )
            )
        }
    }

    private fun openCoin(): UtxoDetailsActivity {
        controller?.destroy()
        val host = Robolectric.buildActivity(
            UtxoDetailsActivity::class.java,
            android.content.Intent().putExtra("idx", coinIdx),
        )
        controller = host
        val activity = host.setup().get()
        assertFalse(activity.isFinishing)
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun bindListRow(result: Long, label: String): TransactionAdapter.ViewHolder {
        val tx = sampleTx().copy(result = result)
        val adapter = RowAdapter(listOf(tx))
        adapter.txLabels = mapOf(txid to TxLabelDetail(label, null))
        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, 0)
        return holder
    }

    private class RowAdapter(private val rows: List<Tx>) : TransactionAdapter() {
        override fun getItem(position: Int): Tx = rows[position]
        override fun getItemCount(): Int = rows.size
    }

    private fun awaitUntil(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(20)
        }
        assertTrue(check())
    }

    private fun forceMainnet() {
        prefs.testnet = false
        val field = SentinelState::class.java.getDeclaredField("networkParams")
        field.isAccessible = true
        field.set(null, MainNetParams.get())
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}

/** Sets the app theme before inflation so a recreated sheet can rebuild its view. */
class StreetModeSheetHost : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.AppThemeV3)
        super.onCreate(savedInstanceState)
    }
}
