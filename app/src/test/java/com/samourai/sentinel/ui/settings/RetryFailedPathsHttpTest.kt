package com.samourai.sentinel.ui.settings

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Retry failed paths is the Dojo row button, and the POST goes to the
 * paired Dojo. These drive that button against a local server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RetryFailedPathsHttpTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var repository: CollectionRepository
    private lateinit var api: ApiService
    private lateinit var server: MockWebServer
    private var controller: ActivityController<NetworkActivity>? = null
    private var savedAdmitted = false
    private val posts = CopyOnWriteArrayList<String>()
    private var answer: (String) -> MockResponse = { ok() }

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        DojoUtility.skipAsyncPayloadRead = true
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.enableTor = false
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
        posts.clear()
        answer = { ok() }
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                if (request.method == "POST" && (path == "/xpub" || path.endsWith("/xpub"))) {
                    val body = request.body.readUtf8()
                    posts += body
                    return answer(body)
                }
                return ok()
            }
        }
        val endpoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPoint = endpoint
        prefs.apiEndPointTor = endpoint
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { ExplorerRepository() }
                }
            )
        }
        repository = KoinJavaComponent.get(CollectionRepository::class.java)
        api = KoinJavaComponent.get(ApiService::class.java)
        setPairing()
        setTor(on = true)
    }

    @After
    fun tearDown() {
        try {
            if (this::api.isInitialized) api.beforeNewCall = null
            controller?.pause()?.stop()?.destroy()
            controller = null
            KeyRegistrationBurst.markFinished()
            DojoReachability.reset()
            setTor(on = false)
            if (this::server.isInitialized) server.shutdown()
            if (GlobalContext.getOrNull() != null) stopKoin()
            val access = AccessFactory.getInstance(ApplicationProvider.getApplicationContext())
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        } finally {
            DojoUtility.skipAsyncPayloadRead = false
        }
    }

    @Test
    fun `a retry where every path fails does not turn the row green`() {
        addCollection("one", XPUB_A)
        addCollection("two", XPUB_B)
        answer = { body -> if (body.contains(XPUB_B)) rejected() else ok() }
        val activity = launch()
        importAll(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && KeyRegistrationBurst.hasFailedPaths() }
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 50L)
        val generation = DojoReachability.generation
        val before = posts.size
        clickRetry(activity)
        waitUntil { !KeyRegistrationBurst.inFlight }
        assertEquals(before + 1, posts.size)
        assertTrue(posts.last().contains(XPUB_B))
        assertFalse(posts.last().contains(XPUB_A))
        assertTrue(DojoReachability.current is DojoContact.DojoError)
        assertEquals(generation, DojoReachability.generation)
        // #843: the retry exhausted its attempts and registered nothing,
        // so the row must land on its final residue. The in-flight
        // "Registering paths" line the last tick painted must be gone,
        // and Retry failed paths stays offered for another round.
        val rowText = activity.statusText()
        assertFalse(rowText, rowText.contains("Registering paths"))
        assertEquals("1 of 2 registered", rowText)
        assertEquals(View.VISIBLE, retryButton(activity).visibility)
    }

    @Test
    fun `a deleted collection is not sent again`() {
        addCollection("one", XPUB_A)
        addCollection("two", XPUB_B)
        answer = { body -> if (body.contains(XPUB_B)) rejected() else ok() }
        val activity = launch()
        importAll(activity)
        waitUntil { KeyRegistrationBurst.hasFailedPaths() }
        val before = posts.size
        repository.delete(1)
        clickRetry(activity)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, posts.size)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
    }

    @Test
    fun `a changed pairing is not sent again`() {
        addCollection("one", XPUB_A)
        addCollection("two", XPUB_B)
        answer = { body -> if (body.contains(XPUB_B)) rejected() else ok() }
        val activity = launch()
        importAll(activity)
        waitUntil { KeyRegistrationBurst.hasFailedPaths() }
        val before = posts.size
        DojoReportedVersion.clear(prefs)
        clickRetry(activity)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, posts.size)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
    }

    @Test
    fun `an interrupted first pass leaves Retry for the path that was not sent`() {
        addCollection("one", XPUB_A)
        addCollection("two", XPUB_B)
        val calls = AtomicInteger()
        val activity = launch()
        api.beforeNewCall = { _, request ->
            if (request.url.encodedPath.endsWith("/xpub") && calls.incrementAndGet() >= 2) {
                throw CancellationException("stop")
            }
        }
        importAll(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && KeyRegistrationBurst.hasFailedPaths() }
        assertEquals(1, posts.size)
        assertTrue(posts.single().contains(XPUB_A))
        api.beforeNewCall = null
        answer = { ok() }
        clickRetry(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && !KeyRegistrationBurst.hasFailedPaths() }
        assertEquals(2, posts.size)
        assertTrue(posts.last().contains(XPUB_B))
        assertEquals(View.GONE, retryButton(activity).visibility)
    }

    @Test
    fun `the same xpub in two collections is one path`() {
        addCollection("one", XPUB_A)
        addCollection("two", XPUB_A)
        answer = { rejected() }
        val activity = launch()
        importAll(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && KeyRegistrationBurst.hasFailedPaths() }
        assertEquals(1, posts.size)
        answer = { ok() }
        clickRetry(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && !KeyRegistrationBurst.hasFailedPaths() }
        assertEquals(2, posts.size)
        assertFalse(activity.statusText().contains("1 of 2"))
        assertEquals(View.GONE, retryButton(activity).visibility)
    }

    @Test
    fun `importXpub does not follow a redirect and keeps its timeouts`() {
        val other = MockWebServer()
        other.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val redirectTo = other.url("/xpub").toString()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(307)
                        .setHeader("Location", redirectTo)
                        .setBody("""{"status":"error"}""")
            }
            other.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))
            api.beforeNewCall = { client, _ ->
                assertFalse(client.followRedirects)
                assertFalse(client.followSslRedirects)
                assertEquals(120_000, client.callTimeoutMillis)
                assertEquals(120_000, client.readTimeoutMillis)
                assertEquals(120_000, client.connectTimeoutMillis)
            }
            val code = runBlocking { api.importXpub(XPUB_A, "bip84").use { it.code } }
            assertEquals(307, code)
            assertEquals(1, server.requestCount)
            assertEquals(0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun `importXpub omits the segwit field for bip44 and sends it for bip49`() {
        runBlocking {
            api.importXpub(XPUB_A, "bip44").close()
            api.importXpub(XPUB_A, "44").close()
            api.importXpub(XPUB_A, "bip49").close()
        }
        assertEquals(3, posts.size)
        assertFalse(posts[0].contains("segwit"))
        assertFalse(posts[1].contains("segwit"))
        assertTrue(posts[2].contains("segwit=bip49"))
    }

    @Test
    fun `rescanPubKey omits the segwit field for bip44 and sends it for bip49`() {
        runBlocking {
            api.rescanPubKey(XPUB_A, AddressTypes.BIP44).close()
            api.rescanPubKey(XPUB_A, AddressTypes.BIP49).close()
        }
        assertFalse(posts[0].contains("segwit"))
        assertTrue(posts[1].contains("segwit=bip49"))
    }

    private fun addCollection(label: String, xpub: String) {
        repository.addNew(
            PubKeyCollection(
                collectionLabel = label,
                pubs = arrayListOf(PubKeyModel(xpub, label, AddressTypes.BIP84)),
            )
        )
    }

    private fun launch(): NetworkActivity {
        controller = Robolectric.buildActivity(NetworkActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        return controller!!.get()
    }

    private fun importAll(activity: NetworkActivity) {
        val method = NetworkActivity::class.java.getDeclaredMethod("importAllXpubs")
        method.isAccessible = true
        method.invoke(activity)
    }

    private fun clickRetry(activity: NetworkActivity) {
        retryButton(activity).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun retryButton(activity: NetworkActivity): Button =
        activity.findViewById(R.id.networking_dojo_retry_paths_btn)

    private fun NetworkActivity.statusText(): String =
        findViewById<android.widget.TextView>(R.id.network_dojo_status).text.toString()

    private fun setPairing() {
        val payload = fromJSON<DojoPairing>(
            """{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://127.0.0.1/v2"}}"""
        )!!
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(KoinJavaComponent.get(DojoUtility::class.java), payload)
    }

    private fun setTor(on: Boolean) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, if (on) Proxy.NO_PROXY else null)
        @Suppress("UNCHECKED_CAST")
        val live = SentinelTorManager.getTorStateLiveData() as MutableLiveData<TorState>
        live.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitUntil(timeoutMs: Long = 8_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("timed out, posts=${posts.size}, inFlight=${KeyRegistrationBurst.inFlight}")
    }

    private fun ok() = MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")

    private fun rejected() =
        MockResponse().setResponseCode(400).setBody("""{"status":"error","error":"no"}""")

    companion object {
        private const val XPUB_A =
            "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"
        private const val XPUB_B =
            "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8"
    }
}
