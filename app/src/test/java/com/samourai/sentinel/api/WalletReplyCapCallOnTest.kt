package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.SyncFailureKind
import com.samourai.sentinel.data.repository.syncFailureKind
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.ImportTooLargeException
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
import java.io.File
import java.net.InetAddress

/**
 * #575. [com.samourai.sentinel.data.repository.DojoReplyTooLargeTest]
 * builds the exception by hand. These go through the real ApiService
 * request path ([ApiService.getWallet] and the POST /xpub calls, through
 * callOn and the capped socket read) against a local server.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WalletReplyCapCallOnTest {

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
        if (this::api.isInitialized) {
            api.client.dispatcher.executorService.shutdown()
            api.client.connectionPool.evictAll()
        }
        if (this::server.isInitialized) server.shutdown()
        shadowOf(Looper.getMainLooper()).idle()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test(timeout = 60_000)
    fun aWalletOverTheCapIsDojoReplyTooLargeThroughCallOn() {
        server.enqueue(MockResponse().setBody("x".repeat(SafeJson.WALLET_MAX_BYTES + 1)))
        try {
            runBlocking { api.getWallet("xpub-test") }
            fail("an oversized /wallet must be refused")
        } catch (e: ApiService.DojoReplyTooLarge) {
            assertEquals("Dojo reply too large", e.message)
            assertEquals(SyncFailureKind.OVERSIZE, syncFailureKind(e))
        }
        assertTrue(server.takeRequest().path!!.startsWith("/wallet?active=xpub-test"))
    }

    /** #575: a body over the old 1,000,000-byte cap is now read. */
    @Test(timeout = 60_000)
    fun aWalletOverTheOldCapButInsideTheNewOneIsRead() {
        val inside = "a".repeat(1_500_000)
        assertTrue(inside.length < SafeJson.WALLET_MAX_BYTES)
        server.enqueue(MockResponse().setBody(inside))
        val response = runBlocking { api.getWallet("xpub-test") }
        try {
            assertEquals(inside.length, response.body!!.string().length)
        } finally {
            response.close()
        }
    }

    /** The POST /xpub reply is capped at 64 KiB while the socket is read. */
    @Test(timeout = 60_000)
    fun theXpubPostReplyIsCapped() {
        server.enqueue(MockResponse().setBody("x".repeat(SafeJson.SMALL_BODY_MAX_BYTES + 1)))
        try {
            runBlocking { api.importAddress("bc1qtest") }
            fail("an oversized /xpub reply must be refused")
        } catch (e: ImportTooLargeException) {
            assertEquals(SafeJson.SMALL_BODY_MAX_BYTES.toLong(), e.limit)
        }
        assertEquals("/xpub", server.takeRequest().path)
    }
}
