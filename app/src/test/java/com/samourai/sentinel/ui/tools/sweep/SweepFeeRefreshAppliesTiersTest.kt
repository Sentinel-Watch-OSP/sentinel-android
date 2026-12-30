package com.samourai.sentinel.ui.tools.sweep

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.slider.Slider
import com.google.gson.Gson
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeFreshness
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.wallet.api.backend.beans.UnspentOutput
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #784 M1, Sweep: the sweep preview had no observer on the fee cache, so a
 * refresh that landed while it was open never reached its slider. Now the
 * preview applies the fresh tiers and re-applies Normal unless the user
 * chose a rate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SweepFeeRefreshAppliesTiersTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var feeRepository: FeeRepository
    private lateinit var dojoUtility: DojoUtility
    private val feesHits = AtomicInteger(0)
    private val release = CountDownLatch(1)
    private var activity: FragmentActivity? = null

    private val staleTiers = """{"2":140,"6":80,"24":50}"""
    private val freshTiers = """{"2":64,"6":32,"24":16}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        if (GlobalContext.getOrNull() != null) stopKoin()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                },
            )
        }
        prefs = org.koin.java.KoinJavaComponent.get(PrefsUtil::class.java)
        SweepKeyHolder.clearAll()
        prefs.clearAll()
        prefs.testnet = false
        prefs.enableTor = false
        feeRepository = org.koin.java.KoinJavaComponent.get(FeeRepository::class.java)
        dojoUtility = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
    }

    @After
    fun tearDown() {
        release.countDown()
        SweepKeyHolder.clearAll()
        activity?.finish()
        activity = null
        setPairing(null)
        setTor(on = false)
        shadowOf(Looper.getMainLooper()).idle()
        if (GlobalContext.getOrNull() != null) stopKoin()
        DojoUtility.skipAsyncPayloadRead = false
        server.shutdown()
    }

    @Test
    fun `a fresh answer after a stale cache moves the sweep preview's feeMed and applied rate`() {
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        assertEquals(80L, longField(preview, "feeMed"))
        assertEquals(80_000L, longField(preview, "selectedFee"))
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.feeFreshnessNote).visibility)
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { longField(preview, "feeMed") == 32L }

        assertEquals(16L, longField(preview, "feeLow"))
        assertEquals(64L, longField(preview, "feeHigh"))
        assertEquals(32_000L, longField(preview, "selectedFee"))
        assertEquals("32.00 sat/vB", root.findViewById<TextView>(R.id.selectedFeeRate).text.toString())
        assertEquals(310_001L, root.findViewById<Slider>(R.id.feeSlider).value.toLong())
        assertEquals(View.GONE, root.findViewById<View>(R.id.feeFreshnessNote).visibility)
    }

    @Test
    fun `a sweep rate the user chose is kept and the note stays on the old tiers`() {
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        val slider = root.findViewById<Slider>(R.id.feeSlider)
        setFlag(preview, "userChoseFeeRate", true)
        slider.value = 1_200_001F
        shadowOf(Looper.getMainLooper()).idle()
        val chosen = longField(preview, "selectedFee")
        val ceilingBefore = slider.valueTo
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(chosen, longField(preview, "selectedFee"))
        assertEquals(1_200_001F, slider.value)
        assertEquals(ceilingBefore, slider.valueTo)
        assertEquals(80L, longField(preview, "feeMed"))
        val note = root.findViewById<TextView>(R.id.feeFreshnessNote)
        assertEquals(View.VISIBLE, note.visibility)
        assertTrue(note.text.toString().contains("old"))
    }


    @Test
    fun `a sweep slider the user dragged by touch keeps its rate when a fresh answer lands`() {
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        val slider = root.findViewById<Slider>(R.id.feeSlider)
        val sliderBefore = slider.value
        dragSlider(slider)
        assertNotEquals("the touch did not move the slider", sliderBefore, slider.value)
        val chosenSlider = slider.value
        val chosen = longField(preview, "selectedFee")
        val ceilingBefore = slider.valueTo
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the user's rate was replaced", chosen, longField(preview, "selectedFee"))
        assertEquals(chosenSlider, slider.value)
        assertEquals(ceilingBefore, slider.valueTo)
        assertEquals(80L, longField(preview, "feeMed"))
        assertEquals(View.GONE, root.findViewById<View>(R.id.feeUpdatedCue).visibility)
    }

    @Test
    fun `turning Custom on in the sweep preview counts as the user's own rate`() {
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        val toggle = root.findViewById<View>(R.id.customFeeToggle)
        assertEquals(View.VISIBLE, toggle.visibility)
        toggle.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fieldOf(preview, "userChoseFeeRate").getBoolean(preview))
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(80L, longField(preview, "feeMed"))
        assertNotEquals(View.GONE, root.findViewById<View>(R.id.feeFreshnessNote).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.feeUpdatedCue).visibility)
    }

    @Test
    fun `the sweep cue is hidden on initial layout and shown when a refresh moves the slider after it`() {
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        val cue = root.findViewById<TextView>(R.id.feeUpdatedCue)
        assertTrue(root.findViewById<Slider>(R.id.feeSlider).isLaidOut)
        assertEquals(View.GONE, cue.visibility)
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { longField(preview, "feeMed") == 32L }

        assertEquals(View.VISIBLE, cue.visibility)
        assertEquals(root.context.getString(R.string.fee_updated_to_current_estimate), cue.text.toString())
        assertFalse(cue.text.toString().any { it.isDigit() })
    }

    @Test
    fun `under Street Mode the sweep cue shows and the cost stays visible`() {
        prefs.streetMode = true
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { longField(preview, "feeMed") == 32L }

        val cue = root.findViewById<TextView>(R.id.feeUpdatedCue)
        assertEquals(View.VISIBLE, cue.visibility)
        assertFalse(cue.text.toString().any { it.isDigit() })
        val cost = root.findViewById<TextView>(R.id.totalMinerFee).text.toString()
        assertNotEquals(BalanceDisplayFormatter.MASKED_TEXT, cost)
        assertTrue(cost.endsWith(" sats"))
        assertTrue(cost.any { it.isDigit() })
        val balance = root.findViewById<TextView>(R.id.amount).text.toString()
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, balance)
    }


    @Test
    fun `a sweep refresh applied before the first layout shows no cue`() {
        seedStaleAndPair()
        serveFreshFees()
        val preview = showPreview()
        val root = preview.requireView()
        val slider = root.findViewById<Slider>(R.id.feeSlider)
        val cue = root.findViewById<View>(R.id.feeUpdatedCue)
        waitUntil { feesHits.get() == 1 }
        // Hold the main thread so the fresh answer cannot be applied yet,
        // and put the slider back to its not-yet-laid-out state.
        val looper = shadowOf(Looper.getMainLooper())
        looper.pause()
        release.countDown()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!(feeRepository.freshness() is FeeFreshness.Fresh) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(feeRepository.freshness() is FeeFreshness.Fresh)
        clearLaidOut(slider)
        assertFalse(slider.isLaidOut)
        assertEquals(80L, longField(preview, "feeMed"))

        PreviewBottomSheet::class.java.getDeclaredMethod("onFeeEstimatesChanged")
            .apply { isAccessible = true }.invoke(preview)

        assertFalse(slider.isLaidOut)
        assertEquals(32L, longField(preview, "feeMed"))
        assertEquals(View.GONE, cue.visibility)
        looper.idle()
    }

    /** Clears View's PFLAG3_IS_LAID_OUT so the view reads as not yet laid out. */
    private fun clearLaidOut(v: View) {
        val f = View::class.java.getDeclaredField("mPrivateFlags3").apply { isAccessible = true }
        f.setInt(v, f.getInt(v) and 4.inv())
    }

    //
    // Harness
    //

    private fun showPreview(): PreviewBottomSheet {
        val host = Robolectric.buildActivity(SweepLoadingHostActivity::class.java).setup().get()
        activity = host
        val utxo = UnspentOutput().apply {
            tx_hash = "ab".repeat(32)
            tx_output_n = 0
            value = 5_000_000L
            addr = RECEIVE_ADDRESS
            confirmations = 3
        }
        val session = "fee-refresh-preview"
        SweepKeyHolder.put(session, "11".repeat(32))
        val preview = PreviewBottomSheet().apply {
            arguments = Bundle().apply {
                putString("sweep_preview_arg_label", "My Wallet")
                putBoolean("sweep_preview_arg_from_wallet", false)
                putParcelable(
                    "sweep_preview_arg_pubkey",
                    PubKeyModel(RECEIVE_ADDRESS, "Deposit", AddressTypes.ADDRESS),
                )
                putString("sweep_preview_arg_utxos", Gson().toJson(listOf(utxo)))
                putString("sweep_preview_arg_bip", "SEGWIT_NATIVE")
                putString(ARG_SESSION, session)
            }
        }
        preview.show(host.supportFragmentManager, "preview")
        shadowOf(Looper.getMainLooper()).idle()
        return preview
    }

    private fun seedStaleAndPair() {
        val json = SafeJson.parseObject(staleTiers)
        json.put(FeeRepository.KEY_FETCHED_AT, System.currentTimeMillis() - FeeFreshness.STALE_AFTER_MS - 60_000)
        feeRepository.parse(json)
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = server.url("/").toString().trimEnd('/')
        setPairing(DojoPairing())
        setTor(on = true)
    }

    private fun serveFreshFees() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                return when {
                    path.endsWith("/auth/refresh") || path.endsWith("/auth/login") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"authorizations":{"access_token":"t","refresh_token":"r"}}""",
                        )
                    path.endsWith("/fees") -> {
                        feesHits.incrementAndGet()
                        release.await(15, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(200).setBody(freshTiers)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    /** A real touch drag on the Material Slider: its onTouchEvent reports fromUser = true. */
    private fun dragSlider(slider: Slider) {
        val t = android.os.SystemClock.uptimeMillis()
        val y = slider.height / 2f
        val x1 = slider.width * 0.2f
        val x2 = slider.width * 0.8f
        fun ev(action: Int, x: Float) = android.view.MotionEvent.obtain(t, t, action, x, y, 0)
        slider.dispatchTouchEvent(ev(android.view.MotionEvent.ACTION_DOWN, x1))
        slider.dispatchTouchEvent(ev(android.view.MotionEvent.ACTION_MOVE, (x1 + x2) / 2))
        slider.dispatchTouchEvent(ev(android.view.MotionEvent.ACTION_MOVE, x2))
        slider.dispatchTouchEvent(ev(android.view.MotionEvent.ACTION_UP, x2))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun fieldOf(target: Any, name: String) =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }

    private fun longField(target: Any, name: String): Long = fieldOf(target, name).getLong(target)
    private fun setFlag(target: Any, name: String, value: Boolean) = fieldOf(target, name).setBoolean(target, value)

    private fun setPairing(pairing: DojoPairing?) {
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(dojoUtility, pairing)
    }

    private fun setTor(on: Boolean) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, if (on) Proxy.NO_PROXY else null)
        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
        liveField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
    }

    private fun waitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        if (!condition()) error("timed out")
    }

    companion object {
        private const val RECEIVE_ADDRESS = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
    }
}
