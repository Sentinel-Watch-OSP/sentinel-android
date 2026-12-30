package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.slider.Slider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.dao.UtxoDao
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
import androidx.lifecycle.LiveData
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.core.ECKey
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.crypto.HDKeyDerivation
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
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #784 M1, Send: a stale fee cache is refreshed when Send opens, and when
 * the fresh answer lands the slider itself moves to the new Normal tier
 * (range, labels, block estimate, composed rate), not only the freshness
 * note. A rate the user chose (slider moved, or Custom) is left alone, and
 * the note then keeps describing the tiers the screen is using.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendFeeRefreshAppliesTiersTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var feeRepository: FeeRepository
    private lateinit var dojoUtility: DojoUtility
    private lateinit var zpub: String
    private val feesHits = AtomicInteger(0)
    private val release = CountDownLatch(1)
    private var controller: ActivityController<SendHostActivity>? = null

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
        GlobalContext.getOrNull()?.let { stopKoin() }
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.enableTor = false
        prefs.fiatDisabled = false
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        access.updatePin()

        val seed = ByteArray(32) { (it + 11).toByte() }
        val master = HDKeyDerivation.createMasterPrivateKey(seed)
        val accountKey = HDKeyDerivation.deriveChildKey(
            HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                ChildNumber(0, true),
            ),
            ChildNumber(0, true),
        )
        zpub = com.samourai.wallet.util.XPUB.makeXPUB(
            com.samourai.wallet.util.XPUB.MAGIC_ZPUB,
            accountKey.depth.toByte(),
            accountKey.parentFingerprint,
            accountKey.childNumber.i(),
            accountKey.chainCode,
            accountKey.pubKey,
        )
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
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ExchangeRateRepository() }
                    single { FeeRepository() }
                    single<UtxoDao> { utxoDao }
                },
            )
        }
        feeRepository = org.koin.java.KoinJavaComponent.get(FeeRepository::class.java)
        dojoUtility = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
    }

    @After
    fun tearDown() {
        release.countDown()
        controller?.pause()?.stop()?.destroy()
        controller = null
        setPairing(null)
        setTor(on = false)
        shadowOf(Looper.getMainLooper()).idle()
        GlobalContext.getOrNull()?.let { stopKoin() }
        DojoUtility.skipAsyncPayloadRead = false
        server.shutdown()
    }

    @Test
    fun `a fresh answer after a stale cache moves feeMed and the applied rate`() {
        seedStaleAndPair()
        serveFreshFees()
        val fragment = launchFragment()
        val root = fragment.requireView()
        assertEquals(80L, longField(fragment, "feeMed"))
        assertEquals(80_000L, selectedFee(fragment))
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.feeFreshnessNote).visibility)
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { longField(fragment, "feeMed") == 32L }

        assertEquals(16L, longField(fragment, "feeLow"))
        assertEquals(64L, longField(fragment, "feeHigh"))
        assertEquals("32 sat/vB", root.findViewById<TextView>(R.id.selectedFeeRate).text.toString())
        // The composed rate follows the slider (per-kB).
        assertEquals(32_000L, selectedFee(fragment))
        val slider = root.findViewById<Slider>(R.id.feeSlider)
        assertEquals(310_001L, slider.value.toLong())
        assertEquals(View.GONE, root.findViewById<View>(R.id.feeFreshnessNote).visibility)
    }

    @Test
    fun `a rate the user moved the slider to is kept and the note stays on the old tiers`() {
        seedStaleAndPair()
        serveFreshFees()
        val fragment = launchFragment()
        val root = fragment.requireView()
        val slider = root.findViewById<Slider>(R.id.feeSlider)
        // Stand in for a user drag: the listener sees fromUser = true.
        setFlag(fragment, "userChoseFeeRate", true)
        slider.value = 1_200_001F
        shadowOf(Looper.getMainLooper()).idle()
        val chosen = selectedFee(fragment)
        assertEquals(121_000L, chosen)
        val ceilingBefore = slider.valueTo
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the user's rate was replaced", chosen, selectedFee(fragment))
        assertEquals(1_200_001F, slider.value)
        assertEquals(ceilingBefore, slider.valueTo)
        assertEquals(80L, longField(fragment, "feeMed"))
        val note = root.findViewById<TextView>(R.id.feeFreshnessNote)
        assertEquals(View.VISIBLE, note.visibility)
        assertTrue(note.text.toString().contains("old"))
    }

    @Test
    fun `turning Custom on counts as the user's own rate`() {
        seedStaleAndPair()
        serveFreshFees()
        val fragment = launchFragment()
        val root = fragment.requireView()
        root.findViewById<View>(R.id.customFeeToggle).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(flag(fragment, "userChoseFeeRate"))
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(80L, longField(fragment, "feeMed"))
        assertNotEquals(View.GONE, root.findViewById<View>(R.id.feeFreshnessNote).visibility)
    }


    @Test
    fun `a slider the user dragged by touch keeps its rate when a fresh answer lands`() {
        seedStaleAndPair()
        serveFreshFees()
        val fragment = launchFragment()
        val root = fragment.requireView()
        val slider = root.findViewById<Slider>(R.id.feeSlider)
        val sliderBefore = slider.value
        dragSlider(slider)
        assertNotEquals("the touch did not move the slider", sliderBefore, slider.value)
        val chosenSlider = slider.value
        val chosen = selectedFee(fragment)
        val ceilingBefore = slider.valueTo
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the user's rate was replaced", chosen, selectedFee(fragment))
        assertEquals(chosenSlider, slider.value)
        assertEquals(ceilingBefore, slider.valueTo)
        assertEquals(80L, longField(fragment, "feeMed"))
        assertEquals(View.GONE, root.findViewById<View>(R.id.feeUpdatedCue).visibility)
    }

    @Test
    fun `the cue is hidden on initial layout and shown when a refresh moves the slider after it`() {
        seedStaleAndPair()
        serveFreshFees()
        val fragment = launchFragment()
        val root = fragment.requireView()
        val cue = root.findViewById<TextView>(R.id.feeUpdatedCue)
        assertTrue(root.findViewById<Slider>(R.id.feeSlider).isLaidOut)
        assertEquals(View.GONE, cue.visibility)
        waitUntil { feesHits.get() == 1 }
        release.countDown()

        waitUntil { longField(fragment, "feeMed") == 32L }

        assertEquals(View.VISIBLE, cue.visibility)
        assertEquals(root.context.getString(R.string.fee_updated_to_current_estimate), cue.text.toString())
        assertFalse(cue.text.toString().any { it.isDigit() })
    }


    @Test
    fun `a refresh applied before the first layout shows no cue`() {
        seedStaleAndPair()
        serveFreshFees()
        val fragment = launchFragment()
        val root = fragment.requireView()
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
        assertEquals(80L, longField(fragment, "feeMed"))

        SendFragment::class.java.getDeclaredMethod("onFeeEstimatesChanged")
            .apply { isAccessible = true }.invoke(fragment)

        assertFalse(slider.isLaidOut)
        assertEquals(32L, longField(fragment, "feeMed"))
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

    private fun launchFragment(): SendFragment {
        val pub = PubKeyModel(
            pubKey = zpub,
            label = "Deposit",
            type = AddressTypes.BIP84,
            change_index = 0,
            fingerPrint = "0badf00d",
            balance = 50_000_000L,
        )
        val collection = PubKeyCollection(
            collectionLabel = "Test",
            pubs = arrayListOf(pub),
            balance = 50_000_000L,
        )
        val c = Robolectric.buildActivity(SendHostActivity::class.java)
        controller = c
        c.get().setTheme(R.style.AppThemeV3)
        val activity = c.setup().get()
        val fragment = SendFragment().apply { mCollection = collection }
        activity.supportFragmentManager.beginTransaction()
            .replace(SendHostActivity.CONTAINER_ID, fragment, "send")
            .commitNow()
        shadowOf(Looper.getMainLooper()).idle()
        return fragment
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
    private fun flag(target: Any, name: String): Boolean = fieldOf(target, name).getBoolean(target)
    private fun setFlag(target: Any, name: String, value: Boolean) = fieldOf(target, name).setBoolean(target, value)

    private fun selectedFee(fragment: SendFragment): Long = longField(fragment.viewModel, "selectedFee")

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
}
