package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.dojo.DojoAuthTokens
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * #709: a 401 from Dojo A starts a token refresh. If the user re-pairs
 * to Dojo B while that refresh is in flight, A's answer is dropped, and
 * the retry of A's request must not carry B's access token (the token
 * B's pairing wrote meanwhile). Real ApiService, DojoUtility and
 * TokenAuthenticator against two MockWebServer Dojos; every token is a
 * synthetic placeholder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TokenAuthenticatorRepairTest {

    private lateinit var dojoA: MockWebServer
    private lateinit var dojoB: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var api: ApiService
    private lateinit var dojo: DojoUtility

    private val refreshAnswer = """{"authorizations":{"access_token":"access-a-new"}}"""

    /** Paths each mock Dojo was asked for, in order. */
    private val seenByA = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val seenByB = java.util.Collections.synchronizedList(mutableListOf<String>())

    @Before
    fun setUp() {
        dojoA = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        dojoB = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        dojoB.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenByB += request.path.orEmpty()
                return MockResponse().setResponseCode(200)
                    .setBody("""{"authorizations":{"access_token":"access-b-login"}}""")
            }
        }
        seenByA.clear()
        seenByB.clear()
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.testnet = false
        prefs.enableTor = false
        prefs.apiEndPoint = dojoA.url("/v2").toString()
        prefs.authorization = "access-a-old"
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
    }

    @After
    fun tearDown() {
        DojoReportedVersion.clear(prefs)
        GlobalContext.getOrNull()?.let { stopKoin() }
        dojoA.shutdown()
        dojoB.shutdown()
    }

    /** The 401 Dojo A answered to a wallet read made with the old token. */
    private fun unauthorizedFromA(): Response {
        val original = Request.Builder()
            .url(dojoA.url("/v2/wallet?active=synthetic-pub&at=access-a-old"))
            .build()
        return Response.Builder()
            .request(original)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .build()
    }

    private fun answerRefreshWith(body: String = refreshAnswer, duringCall: () -> Unit) {
        dojoA.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenByA += request.path.orEmpty()
                duringCall()
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
    }

    @Test
    fun `a re-pair during the refresh does not send Dojo B's token to Dojo A`() {
        // The re-pair lands in A's /auth/refresh flight, in the order the
        // pairing commit uses: new payload and endpoint, then B's login
        // tokens. A's answer is then dropped.
        answerRefreshWith {
            prefs.apiEndPoint = dojoB.url("/v2").toString()
            DojoReportedVersion.setFromPairingLogin(prefs, "1.29.3")
            dojo.applyAuthTokens(DojoAuthTokens("access-b-secret", "refresh-b"))
        }
        val retried = TokenAuthenticator(api).authenticate(null, unauthorizedFromA())
        // The call fails instead of being retried at all, and B's token
        // stays where B's pairing put it.
        assertNull("retried: ${retried?.url?.host}", retried)
        assertEquals("access-b-secret", prefs.authorization)
        assertEquals("refresh-b", prefs.refreshToken)
        // A dropped refresh does not fall through to a login: neither
        // Dojo is asked for /auth/login.
        assertEquals(listOf("/v2/auth/refresh"), seenByA.toList())
        assertEquals(emptyList<String>(), seenByB.toList())
    }

    @Test
    fun `an unpair during the refresh fails the call without a retry`() {
        answerRefreshWith { dojo.clearDojo() }
        assertNull(TokenAuthenticator(api).authenticate(null, unauthorizedFromA()))
        assertEquals("", prefs.authorization)
        assertEquals(listOf("/v2/auth/refresh"), seenByA.toList())
        assertEquals(emptyList<String>(), seenByB.toList())
    }

    @Test
    fun `a refresh in the same pairing still retries with the new token`() {
        answerRefreshWith { }
        val retried = TokenAuthenticator(api).authenticate(null, unauthorizedFromA())
        assertNotNull(retried)
        assertEquals(dojoA.port, retried!!.url.port)
        assertEquals("access-a-new", retried.url.queryParameter("at"))
        assertEquals("synthetic-pub", retried.url.queryParameter("active"))
    }

    @Test
    fun `the retry is declined when the endpoint moved after the refresh landed`() {
        // The refresh answer is current when it is written (the pairing
        // generation did not change), but the endpoint no longer names A
        // by the time the authenticator rebuilds the request. The token
        // read after the refresh must not go to A.
        answerRefreshWith {
            prefs.apiEndPoint = dojoB.url("/v2").toString()
        }
        val retried = TokenAuthenticator(api).authenticate(null, unauthorizedFromA())
        assertNull("retried: ${retried?.url?.host}", retried)
    }
}
