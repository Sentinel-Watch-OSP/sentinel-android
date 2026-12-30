package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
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
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * #709: an /auth/refresh or /auth/login answer that is still in flight
 * when the user unpairs must not persist the previous Dojo's
 * credentials. The window is the one DojoVersionHeaderTest pins for the
 * reported version: the request left under one pairing, clearDojo() or
 * a re-pair ran before the answer landed, and the pairing recheck
 * (DojoReportedVersion.withPairingCurrent, the same lock observe()
 * already takes) drops it. Placeholder values only; the answer bodies
 * are synthetic tokens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoAuthUnpairWindowTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var api: ApiService
    private lateinit var dojo: DojoUtility

    private val REFRESH = "refresh-window"
    private val API_KEY = "synthetic-node-key"

    private fun authBody(refresh: String?): String =
        if (refresh == null) """{"authorizations":{"access_token":"access-late"}}"""
        else """{"authorizations":{"access_token":"access-late","refresh_token":"$refresh"}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.testnet = false
        prefs.enableTor = false
        prefs.apiEndPoint = server.url("/v2").toString()
        prefs.authorization = ""
        prefs.refreshToken = ""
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
        server.shutdown()
    }

    /** Requests the mock Dojo has seen, in order, as "METHOD /path". */
    private val seen = java.util.Collections.synchronizedList(mutableListOf<String>())

    /**
     * One /auth/refresh whose answer is held until [duringCall] has
     * run, so the unpair or re-pair lands inside the request's flight.
     * Returns what refreshDojoAuth reported.
     */
    private fun refreshWhile(body: String, duringCall: () -> Unit): Boolean {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen.add("${request.method} ${request.path}")
                duringCall()
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        return runBlocking { api.refreshDojoAuth() }
    }

    /**
     * Puts the API key straight onto the field: the payload cannot be
     * stored here (the URL is not an onion), the same reflection
     * DojoVersionHeaderTest uses for payloads, so no store write.
     */
    private fun setApiKey() {
        val keyField = DojoUtility::class.java.getDeclaredField("apiKey")
        keyField.isAccessible = true
        keyField.set(dojo, API_KEY)
    }

    @Test
    fun `an in-flight refresh answer after clearDojo writes no tokens`() {
        prefs.refreshToken = REFRESH
        // The answer returns while the unpair runs; it must be dropped.
        val refreshed = refreshWhile(authBody(REFRESH)) {
            dojo.clearDojo()
        }
        // A dropped answer is not a refresh: callers must not retry
        // with whatever token is stored now (#709).
        assertFalse(refreshed)
        // And it does not fall through to a login under the new pairing.
        assertEquals(listOf("POST /v2/auth/refresh"), seen.toList())
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `a same-pairing refresh answer still writes`() {
        prefs.refreshToken = REFRESH
        assertTrue(refreshWhile(authBody(REFRESH)) { })
        assertEquals("access-late", prefs.authorization)
        assertEquals(REFRESH, prefs.refreshToken)
    }

    @Test
    fun `an in-flight refresh answer after a re-pair writes nothing of the old Dojo`() {
        prefs.authorization = "access-old"
        prefs.refreshToken = "refresh-old"
        val oldGeneration = DojoReportedVersion.pairingGeneration()
        // A re-pair (not an unpair) bumps the generation inside the old
        // Dojo's flight; its late answer targets the previous pairing
        // and is dropped. The tokens the old pairing had stay as they
        // were: the new pairing's own login writes them on its commit.
        val refreshed = refreshWhile(authBody("refresh-rotated")) {
            DojoReportedVersion.setFromPairingLogin(prefs, "1.29.3")
        }
        assertFalse(refreshed)
        assertEquals(oldGeneration + 1, DojoReportedVersion.pairingGeneration())
        assertEquals("access-old", prefs.authorization)
        assertEquals("refresh-old", prefs.refreshToken)
        assertEquals("1.29.3", prefs.dojoReportedVersion)
    }

    @Test
    fun `the fallback login answer after clearDojo writes no tokens`() {
        // No refresh token: performDojoRefresh falls back to /auth/login
        // with the API key, and the answer lands inside the unpair.
        setApiKey()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                dojo.clearDojo()
                return MockResponse().setResponseCode(200).setBody(authBody(null))
            }
        }
        // The login answered 200 but its pairing is gone: the answer is
        // dropped, and the refresh reports that instead of success.
        assertFalse(runBlocking { api.refreshDojoAuth() })
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `the fallback login answer after a re-pair is dropped and reported`() {
        setApiKey()
        prefs.authorization = "access-old"
        val refreshed = runLoginWhile { DojoReportedVersion.setFromPairingLogin(prefs, "1.29.3") }
        assertFalse(refreshed)
        assertEquals("access-old", prefs.authorization)
    }

    @Test
    fun `a same-pairing fallback login answer writes and reports success`() {
        setApiKey()
        assertTrue(runLoginWhile { })
        assertEquals("access-late", prefs.authorization)
    }

    private fun runLoginWhile(duringCall: () -> Unit): Boolean {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                duringCall()
                return MockResponse().setResponseCode(200).setBody(authBody(null))
            }
        }
        return runBlocking { api.refreshDojoAuth() }
    }

    /**
     * authenticateDojo(): the Job the WebSocket reconnect drives. Its
     * login answer goes through the same pairing check (#709).
     */
    private fun runJobWhile(duringCall: () -> Unit) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen.add("${request.method} ${request.path}")
                duringCall()
                return MockResponse().setResponseCode(200).setBody(authBody("refresh-job"))
            }
        }
        runBlocking { api.authenticateDojo().join() }
    }

    @Test
    fun `the authenticateDojo job answer after clearDojo writes no tokens`() {
        setApiKey()
        runJobWhile { dojo.clearDojo() }
        assertEquals(listOf("POST /v2/auth/login"), seen.toList())
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `the authenticateDojo job answer after a re-pair writes nothing of the old Dojo`() {
        setApiKey()
        prefs.authorization = "access-old"
        prefs.refreshToken = "refresh-old"
        runJobWhile { DojoReportedVersion.setFromPairingLogin(prefs, "1.29.3") }
        assertEquals(listOf("POST /v2/auth/login"), seen.toList())
        assertEquals("access-old", prefs.authorization)
        assertEquals("refresh-old", prefs.refreshToken)
    }

    @Test
    fun `a same-pairing authenticateDojo job answer still writes both tokens`() {
        setApiKey()
        runJobWhile { }
        assertEquals("access-late", prefs.authorization)
        assertEquals("refresh-job", prefs.refreshToken)
    }
}
