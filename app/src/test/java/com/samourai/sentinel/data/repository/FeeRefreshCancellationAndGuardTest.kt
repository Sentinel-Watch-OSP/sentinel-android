package com.samourai.sentinel.data.repository

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #784 follow-up:
 *  - L1: getDynamicFees must let a CancellationException through unchanged,
 *    so refreshIfStale and the Network probe can tell a cancel from a
 *    failed fee fetch.
 *  - Info: refreshIfStale starts no second fetch while one is in flight.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FeeRefreshCancellationAndGuardTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var feeRepository: FeeRepository
    private lateinit var dojoUtility: DojoUtility
    private val feesHits = AtomicInteger(0)
    private var release = CountDownLatch(1)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        if (GlobalContext.getOrNull() != null) stopKoin()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { SentinelCollectionStore() }
                    single { CollectionRepository() }
                    single { TransactionsRepository() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { FeeRepository() }
                },
            )
        }
        prefs = org.koin.java.KoinJavaComponent.get(PrefsUtil::class.java)
        prefs.clearAll()
        prefs.enableTor = false
        prefs.testnet = false
        dojoUtility = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
        feeRepository = org.koin.java.KoinJavaComponent.get(FeeRepository::class.java)
        paired()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        release.countDown()
        setPairing(null)
        setTor(on = false)
        shadowOf(Looper.getMainLooper()).idle()
        if (GlobalContext.getOrNull() != null) stopKoin()
        DojoUtility.skipAsyncPayloadRead = false
        server.shutdown()
    }

    @Test
    fun `cancelling a fee fetch propagates CancellationException`() {
        serveFees(hold = true)
        val scope = CoroutineScope(Dispatchers.IO + Job())
        var caught: Throwable? = null
        val job = scope.launch {
            try {
                feeRepository.getDynamicFees()
            } catch (e: Throwable) {
                caught = e
                throw e
            }
        }
        waitUntil { feesHits.get() == 1 }
        job.cancel()
        release.countDown()
        waitUntil { job.isCompleted }
        assertTrue(
            "expected CancellationException, got ${caught?.javaClass?.name}",
            caught is CancellationException,
        )
        assertTrue(job.isCancelled)

        // Info: the in-flight guard of refreshIfStale is released when the
        // refresh is cancelled, so a later open can fetch again.
        makeStale()
        // The first release opened the held answer; hold the next one again.
        release = CountDownLatch(1)
        val refreshScope = CoroutineScope(Dispatchers.IO + Job())
        feeRepository.refreshIfStale(refreshScope)
        waitUntil { feesHits.get() == 2 }
        assertTrue("guard held while the refresh is in flight", guardHeld())
        refreshScope.cancel()
        waitUntil { !guardHeld() }
        assertFalse("guard released after cancel", guardHeld())
        // And a later refresh really starts a new fetch.
        feeRepository.refreshIfStale(CoroutineScope(Dispatchers.IO + Job()))
        waitUntil { feesHits.get() == 3 }
    }

    private fun guardHeld(): Boolean =
        (FeeRepository::class.java.getDeclaredField("refreshInFlight").apply { isAccessible = true }
            .get(feeRepository) as java.util.concurrent.atomic.AtomicBoolean).get()

    private fun makeStale() {
        val field = FeeRepository::class.java.getDeclaredField("fetchedAtMs").apply { isAccessible = true }
        field.set(feeRepository, System.currentTimeMillis() - FeeFreshness.STALE_AFTER_MS - 5)
    }

    @Test
    fun `a second refresh while one is in flight starts no second fetch`() {
        serveFees(hold = true)
        val scope = CoroutineScope(Dispatchers.IO + Job())
        feeRepository.refreshIfStale(scope)
        waitUntil { feesHits.get() == 1 }
        // Repeated Send or Sweep opens while the first fetch is still out.
        repeat(3) { feeRepository.refreshIfStale(scope) }
        Thread.sleep(300)
        assertEquals(1, feesHits.get())
        release.countDown()
        waitUntil { feeRepository.freshness() is FeeFreshness.Fresh }
    }

    @Test
    fun `the guard is released once the refresh finishes`() {
        serveFees(hold = false)
        val scope = CoroutineScope(Dispatchers.IO + Job())
        feeRepository.refreshIfStale(scope)
        waitUntil { feesHits.get() == 1 && feeRepository.freshness() is FeeFreshness.Fresh }
        // Make the cache stale again: a later open may fetch again.
        val stale = System.currentTimeMillis() - FeeFreshness.STALE_AFTER_MS - 5
        val field = FeeRepository::class.java.getDeclaredField("fetchedAtMs").apply { isAccessible = true }
        field.set(feeRepository, stale)
        assertTrue(feeRepository.freshness() is FeeFreshness.Stale)
        feeRepository.refreshIfStale(scope)
        waitUntil { feesHits.get() == 2 }
        assertEquals(2, feesHits.get())
    }

    @Test
    fun `the guard is released when the refresh fails`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                return when {
                    path.endsWith("/auth/refresh") || path.endsWith("/auth/login") -> authOk()
                    path.endsWith("/fees") -> {
                        feesHits.incrementAndGet()
                        MockResponse().setResponseCode(500).setBody("{}")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val scope = CoroutineScope(Dispatchers.IO + Job())
        feeRepository.refreshIfStale(scope)
        waitUntil { feesHits.get() == 1 }
        waitUntil {
            feeRepository.refreshIfStale(scope)
            feesHits.get() >= 2
        }
        assertTrue(feesHits.get() >= 2)
        assertFalse(feeRepository.freshness() is FeeFreshness.Fresh)
    }

    //
    // Harness
    //

    private fun authOk() = MockResponse().setResponseCode(200).setBody(
        """{"authorizations":{"access_token":"t","refresh_token":"r"}}""",
    )

    private fun serveFees(hold: Boolean) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                return when {
                    path.endsWith("/auth/refresh") || path.endsWith("/auth/login") -> authOk()
                    path.endsWith("/fees") -> {
                        feesHits.incrementAndGet()
                        if (hold) release.await(10, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(200).setBody("""{"2":64,"6":32,"24":16}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    private fun paired() {
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = server.url("/").toString().trimEnd('/')
        setPairing(DojoPairing())
        setTor(on = true)
    }

    private fun setPairing(pairing: DojoPairing?) {
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(dojoUtility, pairing)
    }

    private fun setTor(on: Boolean) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, if (on) Proxy.NO_PROXY else null)
        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
        liveField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = TorState().apply {
            state = if (on) EnumTorState.ON else EnumTorState.OFF
            progressIndicator = if (on) 100 else 0
        }
    }

    private fun waitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        error("timed out")
    }
}
