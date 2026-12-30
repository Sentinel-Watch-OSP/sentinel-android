package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoFailureLayer
import com.samourai.sentinel.core.DojoLastErrorFormat
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.tor.TorLiveness
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * The last error is recorded from the real Dojo call path. The path
 * stored is the endpoint only, and the exception text is not kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoLastErrorCallOnTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ApiService

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        DojoReachability.reset()
        DojoReachability.forgetLastError()
        TorLiveness.gate.reset()
        val prefs = PrefsUtil(app)
        prefs.enableTor = false
        prefs.testnet = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        prefs.apiEndPointTor = null
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                },
            )
        }
        api = KoinJavaComponent.get(ApiService::class.java)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        DojoUtility.skipAsyncPayloadRead = false
        DojoReachability.reset()
        DojoReachability.forgetLastError()
        if (this::api.isInitialized) {
            api.client.dispatcher.executorService.shutdown()
            api.client.connectionPool.evictAll()
        }
        if (this::server.isInitialized) server.shutdown()
        shadowOf(Looper.getMainLooper()).idle()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test(timeout = 30_000)
    fun aRejectedFeesCallRecordsTheDojoLayerAndDropsTheQuery() = runBlocking {
        val token = "access-token-value-should-not-appear"
        val prefs = KoinJavaComponent.get(PrefsUtil::class.java)
        prefs.authorization = token
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"status":"error","error":"Invalid JSON Web Token"}"""),
        )
        api.getFees().close()
        val error = DojoReachability.lastError
        assertEquals(DojoFailureLayer.DOJO, error?.layer)
        assertEquals("/fees", error?.path)
        assertEquals("401 (token expired)", error?.result)
        val shown = DojoLastErrorFormat.line(error)!!
        assertFalse(shown.contains(token))
        assertFalse(shown.contains("?"))
        assertTrue(DojoReachability.current is DojoContact.DojoError)
    }

    @Test(timeout = 30_000)
    fun aDroppedConnectionRecordsTorAndNotTheExceptionText() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val thrown = try {
            api.getFees()
            null
        } catch (e: IOException) {
            e
        }
        assertTrue(thrown is IOException)
        val error = DojoReachability.lastError
        assertEquals(DojoFailureLayer.TOR, error?.layer)
        assertEquals("/fees", error?.path)
        val shown = DojoLastErrorFormat.line(error)!!
        val message = thrown!!.message.orEmpty()
        if (message.length > 8) assertFalse(shown, shown.contains(message))
        assertFalse(shown.contains("127.0.0.1"))
        assertTrue(DojoReachability.current is DojoContact.Unreachable)
    }

    @Test(timeout = 60_000)
    fun anOversizedWalletRecordsTheAppAndKeepsTheEarlierContact() = runBlocking {
        val secret = "xpub" + "6".repeat(80)
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        api.getFees().close()
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        assertNull(DojoReachability.lastError)

        server.enqueue(MockResponse().setBody("x".repeat(SafeJson.WALLET_MAX_BYTES + 1)))
        try {
            api.getWallet(secret)
            fail("an oversized /wallet must be refused")
        } catch (e: ApiService.DojoReplyTooLarge) {
            assertEquals("Dojo reply too large", e.message)
        }
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        val error = DojoReachability.lastError
        assertEquals(DojoFailureLayer.APP, error?.layer)
        assertEquals(true, error?.unreadable)
        assertEquals("/wallet", error?.path)
        val shown = DojoLastErrorFormat.line(error)!!
        assertFalse(shown.contains(secret))
        assertFalse(shown.contains("?"))
        server.takeRequest(2, TimeUnit.SECONDS)
        val wallet = server.takeRequest(2, TimeUnit.SECONDS)
        assertTrue(wallet!!.path!!.contains(secret))
    }
}
