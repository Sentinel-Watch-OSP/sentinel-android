package com.samourai.sentinel.ui.dojo

import android.app.Application
import com.samourai.sentinel.helpers.SafeJson
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * #575. [PairingAuthTokensTest] calls readDojoAuthTokens on a string. This
 * drives the pairing sheet's real [PairingLoginCallback] through a real
 * OkHttp call (enqueue, dispatcher thread, capped socket read), with
 * Robolectric's AOSP org.json, the parser the device runs. Each case must
 * end in exactly one outcome: a hostile body is a rejection, never a
 * crash on the dispatcher thread (which would leave the latch unopened).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PairingLoginCallbackTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = OkHttpClient()
    }

    @After
    fun tearDown() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        server.shutdown()
    }

    @Test
    fun orgJsonIsTheDeviceParser() {
        com.samourai.sentinel.helpers.assertAospOrgJson()
    }

    @Test(timeout = 30_000)
    fun aNormalLoginReachesOnLoginWithBothTokens() {
        val outcome = run(
            MockResponse().setBody(
                """{"authorizations":{"access_token":"access-1","refresh_token":"refresh-1"}}"""
            ).addHeader("X-Dojo-Version", "1.27.0")
        )
        val login = outcome as Outcome.Login
        assertEquals("access-1", login.login.tokens.accessToken)
        assertEquals("refresh-1", login.login.tokens.refreshToken)
        assertEquals("1.27.0", login.login.versionHeader)
    }

    @Test(timeout = 30_000)
    fun aNullRefreshTokenIsAbsentNotTheWordNull() {
        val outcome = run(
            MockResponse().setBody("""{"authorizations":{"access_token":"access-1","refresh_token":null}}""")
        )
        assertNull((outcome as Outcome.Login).login.tokens.refreshToken)
    }

    @Test(timeout = 30_000)
    fun hostileOrUnusableBodiesAreRejectionsNotCrashes() {
        val bodies = listOf(
            // Deep nesting inside the authorizations object.
            """{"authorizations":""" + "[".repeat(100_000),
            """{"authorizations":{"access_token":/*"*/""" + "[".repeat(100_000) + "}}",
            """{"authorizations":{"access_token":"a"},"x":[1e400]}""",
            """{"authorizations":{"access_token":""}}""",
            """{"authorizations":{"access_token":null}}""",
            """{"authorizations":"x"}""",
            // Over the 64 KiB auth cap: refused while the socket is read.
            """{"authorizations":{"access_token":"""" + "a".repeat(SafeJson.AUTH_MAX_BYTES) + """"}}""",
        )
        for (body in bodies) {
            assertEquals(body.take(48), Outcome.Rejected, run(MockResponse().setBody(body)))
        }
    }

    @Test(timeout = 30_000)
    fun aWrongKeyIsARejection() {
        assertEquals(Outcome.Rejected, run(MockResponse().setResponseCode(401).setBody("{}")))
        assertEquals(Outcome.Rejected, run(MockResponse().setBody("""{"note":"no tokens"}""")))
        assertEquals(Outcome.Rejected, run(MockResponse().setResponseCode(500).setBody("{}")))
    }

    @Test(timeout = 30_000)
    fun aTransportFailureIsReportedAsSuch() {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
        assertEquals(Outcome.Transport, enqueue())
    }

    private fun run(response: MockResponse): Outcome {
        server.enqueue(response)
        return enqueue()
    }

    private fun enqueue(): Outcome {
        val latch = CountDownLatch(1)
        val result = AtomicReference<Outcome>()
        val calls = java.util.concurrent.atomic.AtomicInteger()
        fun settle(outcome: Outcome) {
            calls.incrementAndGet()
            result.set(outcome)
            latch.countDown()
        }
        val request = Request.Builder().url(server.url("/auth/login")).post(
            okhttp3.FormBody.Builder().add("apikey", "k").build()
        ).build()
        client.newCall(request).enqueue(
            PairingLoginCallback(
                onRejected = { settle(Outcome.Rejected) },
                onLogin = { settle(Outcome.Login(it)) },
                onTransportFailure = { settle(Outcome.Transport) },
            )
        )
        assertTrue("the callback never settled (a crash on the dispatcher thread?)", latch.await(20, TimeUnit.SECONDS))
        // Give a second, wrong settle a moment to show up.
        Thread.sleep(50)
        assertEquals("exactly one outcome", 1, calls.get())
        return result.get()
    }

    private sealed class Outcome {
        object Rejected : Outcome()
        object Transport : Outcome()
        class Login(val login: PairingLogin) : Outcome()
    }
}
