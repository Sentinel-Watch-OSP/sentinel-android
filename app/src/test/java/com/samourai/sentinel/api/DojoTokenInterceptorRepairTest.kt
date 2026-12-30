package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoAuthTokens
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #709: the first-attempt token interceptor reads the stored token per
 * request but compared the request with the endpoint captured when the
 * client was built. A re-pair between the build and the interceptor run
 * (a call that waited in the queue) then attached Dojo B's new token to
 * a request still aimed at Dojo A. The interceptor now also requires the
 * request to target the endpoint configured at that moment.
 *
 * Real ApiService and DojoUtility against two loopback mock Dojos; the
 * re-pair is timed with the beforeNewCall hook, which runs after the
 * client is built and before the call starts. Synthetic tokens only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoTokenInterceptorRepairTest {

    private lateinit var dojoA: MockWebServer
    private lateinit var dojoB: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var api: ApiService
    private lateinit var dojo: DojoUtility
    private val seenByA = CopyOnWriteArrayList<String>()
    private val seenByB = CopyOnWriteArrayList<String>()

    private fun recording(into: CopyOnWriteArrayList<String>) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            into += request.path.orEmpty()
            return MockResponse().setResponseCode(200).setBody("{}")
        }
    }

    private lateinit var payloadField: java.lang.reflect.Field
    private var savedPayload: Any? = null
    private var savedStatePayload: Any? = null
    private var stateDojo: Any? = null
    private var savedProxy: Any? = null
    private var savedTorState: TorState? = null

    @Before
    fun setUp() {
        dojoA = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        dojoB = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.testnet = false
        prefs.enableTor = false
        val urlA = dojoA.url("/v2").toString()
        prefs.apiEndPoint = urlA
        prefs.apiEndPointTor = urlA
        prefs.authorization = "access-a"
        prefs.refreshToken = "refresh-a"
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                }
            )
        }
        api = KoinJavaComponent.get(ApiService::class.java)
        dojo = KoinJavaComponent.get(DojoUtility::class.java)
        DojoReportedVersion.clear(prefs)
        shadowOf(Looper.getMainLooper()).idle()
        // A pairing is loaded, so the interceptor attaches tokens at all.
        // The loaded pairing, the proxy and the Tor state are process-wide,
        // so they are saved here and put back in tearDown. Left behind,
        // the pairing makes later test classes see Tor as required.
        payloadField = DojoUtility::class.java.getDeclaredField("dojoPayload").apply { isAccessible = true }
        savedPayload = payloadField.get(dojo)
        payloadField.set(dojo, DojoPairing())
        val lazy = SentinelState::class.java.getDeclaredField("dojoUtility\$delegate").apply { isAccessible = true }
        stateDojo = (lazy.get(null) as kotlin.Lazy<*>).takeIf { it.isInitialized() }?.value
        stateDojo?.let {
            savedStatePayload = payloadField.get(it)
            payloadField.set(it, DojoPairing())
        }
        val proxy = SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
        savedProxy = proxy.get(SentinelTorManager)
        proxy.set(SentinelTorManager, Proxy.NO_PROXY)
        @Suppress("UNCHECKED_CAST")
        val torState = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val live = torState.get(SentinelTorManager) as MutableLiveData<TorState>
        savedTorState = live.value
        live.value = TorState().apply { state = EnumTorState.ON; progressIndicator = 100 }
        dojoA.dispatcher = recording(seenByA)
        dojoB.dispatcher = recording(seenByB)
    }

    @After
    fun tearDown() {
        api.beforeNewCall = null
        payloadField.set(dojo, savedPayload)
        stateDojo?.let { payloadField.set(it, savedStatePayload) }
        SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
            .set(SentinelTorManager, savedProxy)
        @Suppress("UNCHECKED_CAST")
        val live = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
            .apply { isAccessible = true }.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = savedTorState
        DojoReportedVersion.clear(prefs)
        GlobalContext.getOrNull()?.let { stopKoin() }
        dojoA.shutdown()
        dojoB.shutdown()
    }

    /** The pairing commit order: clear tokens, move endpoint, version, new tokens. */
    private fun repairToB() {
        prefs.authorization = ""
        prefs.refreshToken = ""
        val urlB = dojoB.url("/v2").toString()
        prefs.apiEndPointTor = urlB
        prefs.apiEndPoint = urlB
        DojoReportedVersion.setFromPairingLogin(prefs, "1.29.3")
        dojo.applyAuthTokens(DojoAuthTokens("access-b-secret", "refresh-b"))
    }

    @Test
    fun `a re-pair between client build and send does not send Dojo B's token to Dojo A`() {
        var fired = false
        api.beforeNewCall = { _, _ ->
            if (!fired) {
                fired = true
                repairToB()
            }
        }
        runCatching { runBlocking { api.getWallet("synthetic-pub").close() } }
        assertTrue("the hook ran", fired)
        val leak = seenByA.any { it.contains("at=access-b-secret") }
        assertFalse("Dojo A saw: $seenByA", leak)
    }

    @Test
    fun `a request on the current pairing still carries its token`() {
        runBlocking { api.getWallet("synthetic-pub").close() }
        assertEquals(1, seenByA.size)
        assertTrue("Dojo A saw: $seenByA", seenByA[0].contains("at=access-a"))
    }
}
