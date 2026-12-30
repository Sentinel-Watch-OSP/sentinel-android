package com.samourai.sentinel.service

import android.app.Application
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * #809. These drive [WebSocketHandler] against a local Dojo, including
 * a handshake that answers with a redirect. The token in the subscribe
 * frame is synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoPushHandlerTest {

    private val token = "synthetic-push-token"
    private lateinit var prefs: PrefsUtil
    private var handler: WebSocketHandler? = null

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        if (GlobalContext.getOrNull() == null) {
            startKoin {
                androidContext(app)
                modules(
                    module {
                        single { PrefsUtil(app) }
                        single { SentinelCollectionStore() }
                        single { CollectionRepository() }
                        single { DojoUtility() }
                        single { ApiService() }
                    },
                )
            }
        }
        prefs = org.koin.java.KoinJavaComponent.get(PrefsUtil::class.java)
        prefs.clearAll()
        prefs.enableTor = false
        prefs.authorization = token
        setTor(on = false)
        setPairing(null)
        DojoPushNotices.clear()
    }

    @After
    fun tearDown() {
        handler?.dispose()
        handler = null
        setTor(on = false)
        if (GlobalContext.getOrNull() != null) {
            setPairing(null)
            prefs.apiEndPoint = null
            prefs.apiEndPointTor = null
        }
        DojoPushNotices.clear()
    }

    companion object {
        @AfterClass
        @JvmStatic
        fun stopGraph() {
            if (GlobalContext.getOrNull() != null) stopKoin()
            DojoUtility.skipAsyncPayloadRead = false
        }
    }

    @Test
    fun `the handler connects on the configured port and subscribes there`() {
        val messages = java.util.concurrent.ArrayBlockingQueue<String>(4)
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.offer(text)
            }
        }))
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            assertNotEquals(80, server.port)
            assertNotEquals(443, server.port)
            pair(server.url("/v2").toString())
            assertTrue(SentinelState.isDojoEnabled())
            handler = WebSocketHandler()
            handler!!.connect(reason = "test")
            val recorded = checkNotNull(server.takeRequest(8, TimeUnit.SECONDS))
            assertEquals(server.port, recorded.requestUrl!!.port)
            assertEquals("/v2/inv", recorded.path)
            assertNull(recorded.requestUrl!!.query)
            assertNull(recorded.getHeader("Authorization"))
            val text = checkNotNull(messages.poll(8, TimeUnit.SECONDS))
            val body = JSONObject(text)
            assertEquals("blocks_sub", body.getString("op"))
            assertEquals(token, body.getString("at"))
            assertEquals(WebSocketHandler.Status.CONNECTED, status())
        } finally {
            handler?.dispose()
            server.shutdown()
        }
    }

    @Test
    fun `a handshake redirect is not followed and no token is sent`() {
        val server1 = MockWebServer()
        val server2 = MockWebServer()
        val secondHit = AtomicBoolean(false)
        server1.start(InetAddress.getByName("127.0.0.1"), 0)
        server2.start(InetAddress.getByName("127.0.0.1"), 0)
        val elsewhere = server2.url("/v2/inv").toString()
        server1.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", elsewhere)
            }
        }
        server2.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                secondHit.set(true)
                return MockResponse().setResponseCode(404)
            }
        }
        try {
            pair(server1.url("/v2").toString())
            handler = WebSocketHandler()
            handler!!.connect(reason = "test")
            val recorded = checkNotNull(server1.takeRequest(8, TimeUnit.SECONDS))
            assertEquals(server1.port, recorded.requestUrl!!.port)
            assertEquals("/v2/inv", recorded.path)
            assertNull(recorded.getHeader("Authorization"))
            assertFalse(recorded.path!!.contains("at="))
            assertFalse(recorded.body.readUtf8().contains(token))
            assertFalse(secondHit.get())
            // Long enough for a followed redirect to reach the second server.
            val waited = CountDownLatch(1).await(2, TimeUnit.SECONDS)
            assertFalse(waited)
            assertFalse(secondHit.get())
            assertEquals(WebSocketHandler.Status.DISCONNECTED, status())
        } finally {
            handler?.dispose()
            server1.shutdown()
            server2.shutdown()
        }
    }

    @Test
    fun `a stored endpoint that does not parse does not crash or get logged`() {
        prefs.apiEndPoint = "not-a-url"
        prefs.apiEndPointTor = "not-a-url"
        setTor(on = false)
        setPairing(null)
        handler = WebSocketHandler()
        val lines = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                lines += message
                t?.message?.let { lines += it }
            }
        }
        Timber.plant(tree)
        try {
            val job = handler!!.connect(reason = "test")
            assertNull(job)
            assertEquals(WebSocketHandler.Status.DISCONNECTED, status())
            assertTrue(lines.any { it.contains("Dojo push connection") && it.contains("not usable") })
            assertTrue(lines.none { it.contains("not-a-url") })
            assertTrue(lines.none { it.contains(token) })
        } finally {
            Timber.uproot(tree)
        }
    }

    private fun pair(endpoint: String) {
        prefs.apiEndPoint = endpoint
        prefs.apiEndPointTor = endpoint
        prefs.authorization = token
        setPairing(DojoPairing())
        setTor(on = true)
    }

    private fun setPairing(pairing: DojoPairing?) {
        val targets = linkedSetOf<DojoUtility>()
        if (GlobalContext.getOrNull() != null) {
            targets.add(org.koin.java.KoinJavaComponent.get(DojoUtility::class.java))
        }
        // SentinelState keeps the first DojoUtility it resolved. A later
        // Koin restart does not replace that instance, so the flag has to
        // be written there too.
        stateDojo()?.let { targets.add(it) }
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        targets.forEach { field.set(it, pairing) }
    }

    private fun stateDojo(): DojoUtility? {
        val field = SentinelState::class.java.getDeclaredField("dojoUtility\$delegate")
        field.isAccessible = true
        val lazy = field.get(null) as kotlin.Lazy<*>
        if (!lazy.isInitialized()) return null
        return lazy.value as DojoUtility
    }

    private fun setTor(on: Boolean) {
        SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
            .set(SentinelTorManager, if (on) Proxy.NO_PROXY else null)
        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
        liveField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
    }

    private fun status(): WebSocketHandler.Status {
        val field = WebSocketHandler::class.java.getDeclaredField("socketStatus")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(handler) as WebSocketHandler.Status
    }
}
