package com.samourai.sentinel.ui.tools.sweep

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.fragment.app.Fragment
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.textfield.TextInputLayout
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.api.backend.beans.UnspentOutput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Sweep collection race. The collection picker used to appear as soon
 * as the first address format returned UTXOs, while the other formats were
 * still being checked and before the preview had the key. Picking a wallet
 * collection then closed the preview without a word, and the pager was
 * moved from an IO thread. Here the second format's lookup is held open
 * to stand in for a slow Tor round trip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h800dp-mdpi")
class SweepCollectionRaceTest {

    private val activities = LiveActivities()

    private lateinit var api: GatedSweepApi

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PrefsUtil(app)
        prefs.testnet = false
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single<ApiService> { GatedSweepApi() }
                    single { SentinelCollectionStore() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                    // #784: the sweep fee selector asks the fee cache to
                    // refresh when not fresh; that check reads DojoUtility.
                    single { DojoUtility() }
                }
            )
        }
        // Built inside Koin: ApiService reads prefs while it is constructed.
        api = GlobalContext.get().get<ApiService>() as GatedSweepApi
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            if (::api.isInitialized) api.release.countDown()
            idleMain()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    @Test
    fun pickerWaitsForEveryFormat_movesOnMain_andAWalletPickOpensThePreview() {
        val (activity, sheet) = showSweep()
        val pager = sheet.requireView().findViewById<ViewPager2>(R.id.pager)
        val selectedOnMain = Collections.synchronizedList(mutableListOf<Boolean>())
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (position == 1) selectedOnMain.add(Looper.myLooper() == Looper.getMainLooper())
            }
        })

        pressNext(sheet)

        // The first format has answered with a UTXO; the second is still out.
        assertTrue("second lookup never started", api.secondCallStarted.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        idleMain()
        assertEquals("the collection picker showed while formats were still being checked", 0, pager.currentItem)
        val loadingCard = sheet.requireView().findViewById<View>(R.id.sweepLoadingCard)
        assertEquals(View.VISIBLE, loadingCard.visibility)

        api.release.countDown()
        waitUntil { api.calls.get() == 4 && pager.currentItem == 1 }

        assertEquals(1, pager.currentItem)
        assertEquals(listOf(true), selectedOnMain.toList())
        assertEquals(View.GONE, loadingCard.visibility)

        // Pick a wallet collection the moment the picker is there.
        val picker = sheet.childFragmentManager.findFragmentByTag("f1") as ChooseCollectionFragment
        val wallet = PubKeyCollection(
            collectionLabel = "My Wallet",
            pubs = arrayListOf(PubKeyModel(RECEIVE_ADDRESS, "Deposit", AddressTypes.ADDRESS)),
            isImportFromWallet = true
        )
        selectListener(picker).invoke(wallet)
        idleMain()

        val preview = activity.supportFragmentManager.fragments.filterIsInstance<PreviewBottomSheet>().singleOrNull()
        assertNotNull("the preview closed without a word", preview)
        assertTrue(preview!!.isAdded)
        assertTrue(preview.dialog?.isShowing == true)
        val root = preview.requireView()
        assertEquals(RECEIVE_ADDRESS, root.findViewById<android.widget.TextView>(R.id.receiveAddress).text.toString())
        assertEquals("My Wallet, Deposit", root.findViewById<android.widget.TextView>(R.id.collectionAndPubkey).text.toString())
    }

    @Test
    fun noUtxosOnAnyFormat_closesOnMainWithTheToast() {
        api.release.countDown()
        api.firstHasUtxo = false
        val (_, sheet) = showSweep()
        pressNext(sheet)
        waitUntil { api.calls.get() == 4 && !sheet.isAdded }
        assertFalse(sheet.isAdded)
        assertEquals("This private key doesn't have any UTXOs", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    private fun showSweep(): Pair<SweepLoadingHostActivity, SweepPrivKeyFragment> {
        val activity = activities.track(Robolectric.buildActivity(SweepLoadingHostActivity::class.java)).setup().get()
        val sheet = SweepPrivKeyFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, sheet, "sweep")
            .commitNow()
        idleMain()
        SentinelState.getNetworkParam()
        idleMain()
        return activity to sheet
    }

    private fun pressNext(sheet: SweepPrivKeyFragment) {
        val page = sheet.childFragmentManager.findFragmentByTag("f0") as SweepKeyEntryFragment
        val root = page.requireView()
        root.findViewById<TextInputLayout>(R.id.textPrivateKey).editText!!.setText(TEST_KEY)
        val next = root.findViewById<Button>(R.id.sweepStartBtn)
        next.alpha = 1f
        next.performClick()
    }

    @Suppress("UNCHECKED_CAST")
    private fun selectListener(fragment: Fragment): (PubKeyCollection?) -> Unit {
        val field = ChooseCollectionFragment::class.java.getDeclaredField("onSelect")
        field.isAccessible = true
        return field.get(fragment) as (PubKeyCollection?) -> Unit
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            idleMain()
            if (condition()) return
            Thread.sleep(10)
        }
        idleMain()
    }

    /** First format answers with one UTXO, the second waits on [release], the rest are empty. */
    class GatedSweepApi : ApiService() {
        val calls = AtomicInteger(0)
        val secondCallStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var firstHasUtxo = true

        override suspend fun fetchAddressForSweep(address: String): MutableList<UnspentOutput> {
            when (calls.incrementAndGet()) {
                1 -> if (firstHasUtxo) return mutableListOf(utxo(address))
                2 -> {
                    secondCallStarted.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
            }
            return mutableListOf()
        }

        private fun utxo(address: String) = UnspentOutput().apply {
            tx_hash = "ab".repeat(32)
            tx_output_n = 0
            value = 50_000L
            addr = address
            confirmations = 3
        }
    }

    companion object {
        /** A throwaway test key, recognized on mainnet and testnet. */
        private val TEST_KEY = "11".repeat(32)
        private const val RECEIVE_ADDRESS = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
    }
}
