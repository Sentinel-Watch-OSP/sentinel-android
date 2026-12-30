package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * [ApiService.broadcast] as the device calls it: an already-known
 * error becomes [ApiService.TransactionAlreadyKnown]; a plain pushtx
 * error stays a plain Exception; HTTP 200 without status "ok" is
 * still returned as TX_ID_NOT_FOUND (a known limit, left unchanged).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BroadcastPushTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var api: ApiService
    private val savedEnableTor = mutableListOf<Pair<PrefsUtil, Boolean?>>()
    private val savedPayloads = mutableListOf<Pair<DojoUtility, Any?>>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        ensureRuntime(server.url("/").toString().trimEnd('/'))
        disarmTorRequirement()
    }

    @After
    fun tearDown() {
        if (this::api.isInitialized) api.beforeNewCall = null
        savedEnableTor.forEach { (prefs, enabled) -> prefs.enableTor = enabled }
        if (savedPayloads.isNotEmpty()) {
            val payload = DojoUtility::class.java.getDeclaredField("dojoPayload")
            payload.isAccessible = true
            savedPayloads.forEach { (dojo, value) -> payload.set(dojo, value) }
        }
        setTor(on = false, proxy = null)
        GlobalContext.getOrNull()?.let { stopKoin() }
        server.shutdown()
    }

    @Test
    fun `a confirmed accept returns the tx id`() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"status":"ok","data":"abcd"}""")
        )
        val id = runBlocking { api.broadcast("00") }
        assertEquals("abcd", id)
    }

    @Test
    fun `an already-in-chain reply is TransactionAlreadyKnown`() {
        enqueueError(500, "Transaction already in block chain")
        try {
            runBlocking { api.broadcast("00") }
            fail("expected TransactionAlreadyKnown")
        } catch (e: ApiService.TransactionAlreadyKnown) {
            assertEquals("Transaction already in block chain", e.message)
        }
    }

    @Test
    fun `an already-in-mempool reply is TransactionAlreadyKnown`() {
        enqueueError(400, "txn-already-in-mempool")
        try {
            runBlocking { api.broadcast("00") }
            fail("expected TransactionAlreadyKnown")
        } catch (e: ApiService.TransactionAlreadyKnown) {
            assertEquals("txn-already-in-mempool", e.message)
        }
    }

    @Test
    fun `a Core 28 already-in-utxo-set reply is TransactionAlreadyKnown`() {
        enqueueError(500, "Transaction outputs already in utxo set")
        try {
            runBlocking { api.broadcast("00") }
            fail("expected TransactionAlreadyKnown")
        } catch (e: ApiService.TransactionAlreadyKnown) {
            assertEquals("Transaction outputs already in utxo set", e.message)
        }
    }

    @Test
    fun `a txn-already-known reply is TransactionAlreadyKnown`() {
        enqueueError(400, "txn-already-known")
        try {
            runBlocking { api.broadcast("00") }
            fail("expected TransactionAlreadyKnown")
        } catch (e: ApiService.TransactionAlreadyKnown) {
            assertEquals("txn-already-known", e.message)
        }
    }

    @Test
    fun `an ordinary pushtx error stays a plain Exception`() {
        enqueueError(500, "min relay fee not met")
        try {
            runBlocking { api.broadcast("00") }
            fail("expected Exception")
        } catch (e: ApiService.TransactionAlreadyKnown) {
            fail("ordinary errors must not be treated as already known")
        } catch (e: Exception) {
            assertEquals("min relay fee not met", e.message)
            assertTrue(e !is ApiService.TransactionAlreadyKnown)
        }
    }

    @Test
    fun `HTTP 200 without status ok still returns TX_ID_NOT_FOUND`() {
        // Known limit, left unchanged: a 2xx body that is not status "ok"
        // (including a 200 with status "error") is treated as a function
        // success and returned as TX_ID_NOT_FOUND. The Broadcast screen
        // then records and commits a label, as it did before this change.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"status":"error","error":{"message":"Transaction already in block chain"}}""")
        )
        val id = runBlocking { api.broadcast("00") }
        assertEquals("TX_ID_NOT_FOUND", id)
    }

    private fun enqueueError(code: Int, message: String) {
        server.enqueue(
            MockResponse()
                .setResponseCode(code)
                .setBody("""{"status":"error","error":{"message":"$message"}}""")
        )
    }

    private fun ensureRuntime(baseUrl: String) {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.testnet = false
        prefs.enableTor = false
        prefs.apiEndPoint = baseUrl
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
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun disarmTorRequirement() {
        savedEnableTor.clear()
        savedPayloads.clear()
        val prefsTargets = linkedSetOf(prefs)
        statePrefs()?.let { prefsTargets.add(it) }
        prefsTargets.forEach {
            savedEnableTor += it to it.enableTor
            it.enableTor = false
        }

        val dojos = linkedSetOf(KoinJavaComponent.get(DojoUtility::class.java))
        stateDojo()?.let { dojos.add(it) }
        val payload = DojoUtility::class.java.getDeclaredField("dojoPayload")
        payload.isAccessible = true
        dojos.forEach {
            savedPayloads += it to payload.get(it)
            payload.set(it, null)
        }
        setTor(on = false, proxy = null)
    }

    private fun statePrefs(): PrefsUtil? = stateLazy("prefsUtil\$delegate")

    private fun stateDojo(): DojoUtility? = stateLazy("dojoUtility\$delegate")

    private fun <T> stateLazy(fieldName: String): T? {
        val field = SentinelState::class.java.getDeclaredField(fieldName)
        field.isAccessible = true
        val lazy = field.get(null) as kotlin.Lazy<*>
        if (!lazy.isInitialized()) return null
        @Suppress("UNCHECKED_CAST")
        return lazy.value as T
    }

    private fun setTor(on: Boolean, proxy: java.net.Proxy?) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, if (on) proxy else null)

        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
        liveField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
    }
}
