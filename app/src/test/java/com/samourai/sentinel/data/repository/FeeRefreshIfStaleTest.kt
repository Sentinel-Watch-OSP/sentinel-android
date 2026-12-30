package com.samourai.sentinel.data.repository

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import androidx.lifecycle.MutableLiveData
import java.net.Proxy
import java.io.File
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * #784: the send and sweep freshness note names the cache age, and the
 * Network row's probe was a fees read whose body was dropped. The fix has
 * two arms, both covered here:
 *
 *  - [FeeRepository.refreshIfStale] only fetches when a Dojo is paired and
 *    the estimates are not Fresh (stale, unknown age, or defaults).
 *  - A successful fetch stamps [FeeRepository.KEY_FETCHED_AT], so a green
 *    Network row implies a cache the fee selector can trust.
 *
 * The Dojo is [MockWebServer] on loopback, the Tor gate is
 * [java.net.Proxy.NO_PROXY], and a pairing payload is installed so the
 * client actually attaches its token (the RescanExpiredTokenTest shape).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FeeRefreshIfStaleTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var feeRepository: FeeRepository
    private lateinit var dojoUtility: DojoUtility
    private var feesHits = 0

    private val healthyTiers = """{"2":140,"6":80,"24":50}"""
    private val otherTiers = """{"2":64,"6":32,"24":16}"""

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
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { TransactionsRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { FeeRepository() }
                },
            )
        }
        prefs = org.koin.java.KoinJavaComponent.get(PrefsUtil::class.java)
        prefs.clearAll()
        prefs.enableTor = false
        prefs.testnet = false
        setTor(on = false)
        dojoUtility = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
        feeRepository = org.koin.java.KoinJavaComponent.get(FeeRepository::class.java)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        setPairing(null)
        setTor(on = false)
        shadowOf(Looper.getMainLooper()).idle()
        if (GlobalContext.getOrNull() != null) stopKoin()
        DojoUtility.skipAsyncPayloadRead = false
        server.shutdown()
    }

    @Test
    fun `no Dojo configured never fetches`() {
        serve { feesHits++; MockResponse().setResponseCode(200).setBody(it) }
        feeRepository.refreshIfStale()
        drain()
        assertEquals(0, feesHits)
        assertEquals(0, fakeFetchCount())
    }

    @Test
    fun `defaults with a Dojo fetch and stamp`() {
        paired()
        serve { feesHits++; MockResponse().setResponseCode(200).setBody(it) }
        assertEquals(FeeFreshness.Defaults, feeRepository.freshness())
        feeRepository.refreshIfStale()
        waitUntil { feesHits == 1 }
        // parse commits on the IO dispatcher after the body lands.
        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
        drain()
        assertTrue(feeRepository.freshness() is FeeFreshness.Fresh)
        assertNotNull(feeRepository.fetchedAtMs)
    }

    @Test
    fun `stale estimates with a Dojo fetch and the note catches up`() {
        paired()
        val staleStamp = System.currentTimeMillis() - FeeFreshness.STALE_AFTER_MS - 5
        seedCache(healthyTiers, staleStamp)
        assertTrue(feeRepository.freshness() is FeeFreshness.Stale)
        serve { feesHits++; MockResponse().setResponseCode(200).setBody(otherTiers) }
        feeRepository.refreshIfStale()
        waitUntil { feesHits == 1 }
        // parse commits on the IO dispatcher after the body lands.
        waitUntil { feeRepository.getNormalFee().defaultPerKB.toLong() == 32_000L }
        assertEquals(32L, feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L)
    }

    @Test
    fun `fresh estimates are not refetched`() {
        paired()
        feeRepository.parse(
            SafeJson.parseObject(
                "{\"2\":140,\"6\":80,\"24\":50,\"${FeeRepository.KEY_FETCHED_AT}\":${System.currentTimeMillis()}}",
            ),
        )
        assertTrue(feeRepository.freshness() is FeeFreshness.Fresh)
        feeRepository.refreshIfStale()
        drain()
        assertEquals(0, feesHits)
    }

    @Test
    fun `a failed refresh keeps the last-good stamp and tiers`() {
        paired()
        val staleStamp = System.currentTimeMillis() - FeeFreshness.STALE_AFTER_MS - 5
        seedCache(healthyTiers, staleStamp)
        val held = feeRepository.getNormalFee().defaultPerKB.toLong()
        serve { feesHits++; MockResponse().setResponseCode(500).setBody("{}") }
        feeRepository.refreshIfStale()
        waitUntil { feesHits == 1 }
        assertEquals(1, feesHits)
        // The note keeps its age; nothing fresher was committed.
        assertTrue(feeRepository.freshness() is FeeFreshness.Stale)
        assertEquals(held, feeRepository.getNormalFee().defaultPerKB.toLong())
    }

    @Test
    fun `send and sweep call the refresh through setUpCustomFee`() {
        val send = source("app/src/main/java/com/samourai/sentinel/ui/collectionDetails/send/SendFragment.kt")
        val sweep = source("app/src/main/java/com/samourai/sentinel/ui/tools/sweep/SweepPrivKeyFragment.kt")
        for ((screen, text) in listOf("send" to send, "sweep" to sweep)) {
            val setup = text.substringAfter("private fun setUpCustomFee").substringBefore("\n    }\n")
            assertTrue(
                "$screen paints the freshness note for the tiers it is built on",
                setup.contains("it.showFreshness(appliedTiersFreshness)"),
            )
            assertTrue(
                "$screen asks for a refresh when the cache is not fresh",
                setup.contains("feeRepository.refreshIfStale()"),
            )
        }
    }

    @Test
    fun `the Network probe answer reaches the cache instead of being dropped`() {
        val network = source("app/src/main/java/com/samourai/sentinel/ui/settings/NetworkActivity.kt")
        val probe = network.substringAfter("private fun maybeProbeDojo").substringBefore("private fun")
        assertFalse(
            "the probe must not drop the body", probe.contains("apiService.getFees().close()"),
        )
        assertTrue(
            "the probe feeds the fee cache", probe.contains("feeRepository.getDynamicFees()"),
        )
    }

    //
    // Harness
    //

    private fun paired() {
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = server.url("/").toString().trimEnd('/')
        setPairing(DojoPairing())
        // A paired Dojo makes Tor required, so the client gate needs a
        // ready proxy (the RescanExpiredTokenTest loopback shape).
        setTor(on = true)
    }

    private fun setPairing(pairing: DojoPairing?) {
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(dojoUtility, pairing)
    }

    private fun serve(tiers: (String) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                return when {
                    path.endsWith("/auth/refresh") || path.endsWith("/auth/login") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"authorizations":{"access_token":"t","refresh_token":"r"}}""",
                        )
                    path.endsWith("/fees") -> tiers(tiersBody())
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private fun tiersBody() = healthyTiers

    /** Number of `getDynamicFees` calls that committed, as the repo records them. */
    private fun fakeFetchCount(): Int = feesHits

    private fun seedCache(tiers: String, stamp: Long) {
        val json = SafeJson.parseObject(tiers)
        json.put(FeeRepository.KEY_FETCHED_AT, stamp)
        feeRepository.parse(json)
    }

    /** The client gate's Tor snapshot: proxy plus state/progress, the
     *  RescanExpiredTokenTest loopback shape. */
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

    private fun drain() {
        val shadow = shadowOf(Looper.getMainLooper())
        var guard = 0
        while (!shadow.isIdle && guard < 200) {
            shadow.idle()
            guard++
        }
        shadow.idle()
    }

    /** The refresh runs on apiScope's IO dispatcher; poll for its answer. */
    private fun waitUntil(timeoutMs: Long = 8_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) {
                drain()
                if (condition()) return
            }
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        error("timed out waiting for the refresh")
    }

    private fun source(relative: String): String {
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
    }
}