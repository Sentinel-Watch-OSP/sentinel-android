package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.tor.TorLiveness
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #779: [ApiService] captures [DojoReachability.generation] inside
 * callOn at send time. A failure from a request that left before
 * [DojoReachability.confirmReachable] is dropped; a failure from one
 * that left after is recorded. This goes through the real getFees
 * path, not a source-text check.
 *
 * MockWebServer is already a test dependency.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CallOnConfirmGenerationTest {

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
        TorLiveness.gate.reset()
        val prefs = PrefsUtil(app)
        prefs.enableTor = false
        prefs.testnet = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        val base = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
        prefs.apiEndPoint = base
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
        if (this::api.isInitialized) {
            api.client.dispatcher.executorService.shutdown()
            api.client.connectionPool.evictAll()
        }
        if (this::server.isInitialized) server.shutdown()
        shadowOf(Looper.getMainLooper()).idle()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test(timeout = 30_000)
    fun aCallOnFailureSentBeforeConfirmIsDroppedAndOneSentAfterIsRecorded() = runBlocking {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                assertTrue("release timed out", release.await(8, TimeUnit.SECONDS))
                return MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"status":"error","error":{"message":"no"}}""")
            }
        }

        val first = async(Dispatchers.IO) { api.getFees() }
        assertTrue("getFees did not reach the server", arrived.await(8, TimeUnit.SECONDS))
        // callOn has already captured generation at send time.
        DojoReachability.confirmReachable(now = 20L)
        assertEquals(DojoContact.Reachable(20L), DojoReachability.current)
        release.countDown()
        first.await().close()
        assertEquals(
            "a failure from a call sent before confirm must be dropped",
            DojoContact.Reachable(20L),
            DojoReachability.current,
        )

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse()
                    .setResponseCode(500)
                    .setBody("fail")
            }
        }
        api.getFees().close()
        val after = DojoReachability.current
        assertTrue(
            "a failure from a call sent after confirm must be recorded: $after",
            after is DojoContact.DojoError,
        )
        assertEquals(500, (after as DojoContact.DojoError).code)
        assertEquals("http", after.kind)
    }
}
