package com.samourai.sentinel.ui.settings

import android.app.Application
import android.os.Looper
import android.widget.TextView
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoRecovery
import com.samourai.sentinel.core.DojoRecoveryGate
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * #819 review: the Network screen's own probe, not a source grep.
 * Time is the main looper, so the 10s, 30s and 45s bounds run without
 * waiting them out on the wall clock. The fees call is a real
 * [FeeRepository.getDynamicFees] against a loopback Dojo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NetworkActivityDojoRecoveryTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var dojo: DojoUtility
    private var controller: ActivityController<NetworkActivity>? = null
    private var savedAdmitted = false
    private val feesHits = AtomicInteger(0)

    @Volatile
    private var feesMode = FeesMode.ERROR

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                if (path.endsWith("/auth/refresh") || path.endsWith("/auth/login")) {
                    return MockResponse().setResponseCode(200).setBody(
                        """{"authorizations":{"access_token":"t","refresh_token":"r"}}""",
                    )
                }
                if (!path.endsWith("/fees")) return MockResponse().setResponseCode(404)
                feesHits.incrementAndGet()
                return when (feesMode) {
                    FeesMode.ERROR -> MockResponse().setResponseCode(500).setBody("{}")
                    FeesMode.OK -> MockResponse().setResponseCode(200).setBody("""{"2":1,"6":1,"24":1}""")
                    FeesMode.HANG -> MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
            }
        }
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        DojoUtility.skipAsyncPayloadRead = true
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.enableTor = false
        val base = server.url("/").toString().trimEnd('/')
        prefs.apiEndPoint = base
        prefs.apiEndPointTor = base
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
        DojoRecoveryGate.clear()
        setTor(on = false)
        // Delayed work left on the main looper by an earlier test would
        // otherwise run inside the 10s and 30s windows.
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
                    single { FeeRepository() }
                    single { ExplorerRepository() }
                },
            )
        }
        dojo = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
    }

    @After
    fun tearDown() {
        try {
            controller?.pause()?.stop()?.destroy()
            controller = null
            KeyRegistrationBurst.markFinished()
            setPairing(null)
            DojoReachability.reset()
            DojoRecoveryGate.clear()
            setTor(on = false)
            if (GlobalContext.getOrNull() != null) stopKoin()
            val access = AccessFactory.getInstance(ApplicationProvider.getApplicationContext<Application>())
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        } finally {
            DojoUtility.skipAsyncPayloadRead = false
            // Drop delayed tasks from this activity before the next test,
            // which shares the main looper.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))
            server.shutdown()
        }
    }

    @Test(timeout = 30_000)
    fun aStalledFeeReadReplacesAGreenThatPredatesTheProbe() {
        feesMode = FeesMode.HANG
        DojoReachability.recordHttp(200, errorEnvelope = false, now = 10L)
        val older = DojoReachability.current as DojoContact.Reachable
        DojoRecoveryGate.onTorInterrupted()
        val activity = launch(torOn = true)
        awaitFees(1)
        assertTrue(DojoReachability.current === older)

        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()

        val after = DojoReachability.current
        assertTrue("a pre-existing green must not survive the stall: $after", after is DojoContact.Unreachable)
        assertEquals("timeout", (after as DojoContact.Unreachable).transport)
        assertTrue(
            "the stall must not be counted as a successful recovery",
            DojoRecoveryGate.allowsProbe(),
        )
        assertFalse(activity.status().text.toString() == DojoStatusRow.CONNECTED)
    }

    @Test(timeout = 30_000)
    fun aReachableThatArrivesDuringAStalledFeeReadIsKept() {
        feesMode = FeesMode.HANG
        DojoReachability.recordHttp(200, errorEnvelope = false, now = 10L)
        val older = DojoReachability.current as DojoContact.Reachable
        DojoRecoveryGate.onTorInterrupted()
        val activity = launch(torOn = true)
        awaitFees(1)
        assertTrue(DojoReachability.current === older)

        DojoReachability.recordHttp(200, errorEnvelope = false, now = 20L)
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()

        assertEquals(DojoContact.Reachable(20L), DojoReachability.current)
        assertFalse(DojoRecoveryGate.allowsProbe())
        assertEquals(DojoStatusRow.CONNECTED, activity.status().text.toString())
    }

    @Test(timeout = 30_000)
    fun aFastDojoErrorShowsOnTheRowAfterTheThirtySecondWait() {
        // A fees read is not an attempt. In the full suite an extra
        // read arrived while the 30s wait was still open (two attempts
        // finished, the budget still pending), so counting reads made
        // the test look for the Dojo error while the row was still
        // "Checking…". The attempt counter is the budget.
        feesMode = FeesMode.ERROR
        setPairing(DojoPairing())
        val activity = launch(torOn = false)
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 5L)
        assertTrue(DojoReachability.current is DojoContact.DojoError)

        SentinelTorManager.publish(EnumTorState.STARTING, 0)
        idle()
        setTor(on = true)
        awaitAttempts(1)
        assertEquals(DojoStatusRow.CHECKING, activity.status().text.toString())
        assertTrue(DojoReachability.current is DojoContact.DojoError)

        advance(9_000L)
        idle()
        assertEquals("the 10s wait has not elapsed", 1, recoveryAttempts())
        advance(2_000L)
        awaitAttempts(2)
        assertEquals(DojoStatusRow.CHECKING, activity.status().text.toString())
        assertTrue(DojoRecoveryGate.allowsProbe())

        advance(29_000L)
        idle()
        assertEquals("the 30s wait has not elapsed", 2, recoveryAttempts())
        assertTrue(DojoRecoveryGate.allowsProbe())
        advance(2_000L)
        awaitText(activity, DojoStatusRow.DOJO_ERROR)
        assertFalse(DojoRecoveryGate.allowsProbe())
        assertTrue(DojoReachability.current is DojoContact.DojoError)
        assertEquals(
            activity.getString(R.string.explorer_status_tap_to_retry),
            activity.detail().text.toString(),
        )
    }

    @Test(timeout = 30_000)
    fun aTapDuringAHungReplyStaysCheckingInsideTheCap() {
        feesMode = FeesMode.HANG
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 5L)
        val activity = launch(torOn = true)
        assertEquals(DojoStatusRow.DOJO_ERROR, activity.status().text.toString())

        activity.status().performClick()
        idle()
        awaitFees(1)
        advance(40_000L)
        idle()
        assertEquals(
            "40s is inside the 45s cap, so the row is still checking",
            DojoStatusRow.CHECKING,
            activity.status().text.toString(),
        )
        advance(DojoRecovery.PROBE_TIMEOUT_MS - 40_000L + 1_000L)
        idle()
        assertEquals(DojoStatusRow.TIMEOUT_LAYER, activity.status().text.toString())
        assertEquals(
            activity.getString(R.string.explorer_status_tap_to_retry),
            activity.detail().text.toString(),
        )
        val contact = DojoReachability.current
        assertTrue(contact is DojoContact.Unreachable)
        assertEquals("timeout", (contact as DojoContact.Unreachable).transport)
    }

    @Test(timeout = 30_000)
    fun aDojoErrorDuringAStallStaysOnTheRowAtTheCap() {
        feesMode = FeesMode.HANG
        val activity = launch(torOn = true)
        awaitFees(1)
        DojoReachability.recordHttp(401, errorEnvelope = false, now = 50L)
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()
        assertEquals(DojoStatusRow.DOJO_ERROR, activity.status().text.toString())
        assertEquals(DojoContact.DojoError(50L, 401, "auth"), DojoReachability.current)
    }

    @Test(timeout = 30_000)
    fun aSocksFailureDuringAStallStaysOnTheRowAtTheCap() {
        feesMode = FeesMode.HANG
        val activity = launch(torOn = true)
        awaitFees(1)
        DojoReachability.recordTransport(SocketException("SOCKS connection failed"), now = 60L)
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()
        assertEquals(DojoStatusRow.TOR_LAYER, activity.status().text.toString())
        val contact = DojoReachability.current
        assertTrue(contact is DojoContact.Unreachable)
        assertEquals("socks", (contact as DojoContact.Unreachable).transport)
    }

    @Test(timeout = 30_000)
    fun aRegisteredBurstCancelsTheRecoveryWait() {
        feesMode = FeesMode.ERROR
        DojoRecoveryGate.onTorInterrupted()
        launch(torOn = true)
        awaitAttempts(1)
        val afterFailure = feesHits.get()
        KeyRegistrationBurst.complete(1, 0, 1)
        idle()
        advance(31_000L)
        idle()
        assertEquals(
            "a registered burst must cancel the recovery wait",
            afterFailure,
            feesHits.get(),
        )
    }

    @Test(timeout = 30_000)
    fun aTorRestartRechecksAHardFailureThenWaitsCapsAndAcceptsATap() {
        // The same restart with a hung reply, so the 45s cap is what
        // ends each attempt and the tap afterwards can still go green.
        feesMode = FeesMode.HANG
        setPairing(DojoPairing())
        val activity = launch(torOn = false)
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 5L)
        assertTrue(DojoReachability.current is DojoContact.DojoError)

        SentinelTorManager.publish(EnumTorState.STARTING, 0)
        idle()
        // Wait for this probe's own read, not an earlier one: the timeout
        // is armed before the request reaches the server, so a fresh hit
        // means the virtual-time advance below fires it.
        val hitsBeforeProbe = feesHits.get()
        setTor(on = true)
        awaitFees(hitsBeforeProbe + 1)
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()
        assertEquals("timeout", (DojoReachability.current as DojoContact.Unreachable).transport)
        assertTrue(DojoRecoveryGate.allowsProbe())
        assertFalse(activity.status().text.toString() == DojoStatusRow.CONNECTED)
        val afterFirstCap = feesHits.get()

        // The 10s wait was armed when the cap fired, partway through the
        // advance above, so most of that wait is still ahead.
        advance(7_000L)
        idle()
        assertEquals("the 10s wait has not elapsed", afterFirstCap, feesHits.get())
        advance(4_000L)
        awaitFees(afterFirstCap + 1)
        val afterTen = feesHits.get()
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()
        assertTrue(DojoRecoveryGate.allowsProbe())

        advance(20_000L)
        idle()
        assertEquals("the 30s wait has not elapsed", afterTen, feesHits.get())
        advance(15_000L)
        awaitFees(afterTen + 1)
        // The attempt may already have started during the advance above,
        // so run a full cap from here. That is past 45s either way.
        advance(DojoRecovery.PROBE_TIMEOUT_MS + 1_000L)
        idle()
        assertFalse(DojoRecoveryGate.allowsProbe())
        assertEquals(DojoStatusRow.TIMEOUT_LAYER, activity.status().text.toString())
        assertEquals(
            activity.getString(R.string.explorer_status_tap_to_retry),
            activity.detail().text.toString(),
        )

        feesMode = FeesMode.OK
        activity.status().performClick()
        idle()
        awaitText(activity, DojoStatusRow.CONNECTED)
        assertTrue(DojoReachability.current is DojoContact.Reachable)
    }

    private fun launch(torOn: Boolean): NetworkActivity {
        setPairing(DojoPairing())
        setTor(on = torOn)
        controller = Robolectric.buildActivity(NetworkActivity::class.java).setup()
        idle()
        return controller!!.get()
    }

    private fun setPairing(pairing: DojoPairing?) {
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(dojo, pairing)
        // SentinelState resolves DojoUtility lazily from whichever Koin
        // instance existed first, so a restarted Koin leaves it on a
        // stale, unpaired DojoUtility and isTorRequired() goes false.
        // Patch the same payload onto that instance too.
        stateDojo()?.let { stale ->
            if (stale !== dojo) field.set(stale, pairing)
        }
    }

    private fun stateDojo(): DojoUtility? {
        val field = SentinelState::class.java.getDeclaredField("dojoUtility\$delegate")
        field.isAccessible = true
        val lazy = field.get(null) as kotlin.Lazy<*>
        if (!lazy.isInitialized()) return null
        return lazy.value as? DojoUtility
    }

    private fun setTor(on: Boolean) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, if (on) Proxy.NO_PROXY else null)
        @Suppress("UNCHECKED_CAST")
        (SentinelTorManager.getTorStateLiveData() as MutableLiveData<TorState>).value =
            TorState().apply {
                state = if (on) EnumTorState.ON else EnumTorState.OFF
                progressIndicator = if (on) 100 else 0
            }
        idle()
    }

    private fun NetworkActivity.status(): TextView = findViewById(R.id.network_dojo_status)

    private fun NetworkActivity.detail(): TextView = findViewById(R.id.network_dojo_detail)

    /**
     * Run tasks that are already due. [ShadowLooper.idle] also runs
     * delayed tasks, which would skip the 10s and 30s waits.
     */
    private fun idle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ZERO)
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    private fun awaitFees(atLeast: Int) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            idle()
            if (feesHits.get() >= atLeast) return
            Thread.sleep(20)
        }
        error("wanted $atLeast fee reads, saw ${feesHits.get()}, contact=${DojoReachability.current}")
    }

    private fun awaitText(activity: NetworkActivity, text: String) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            idle()
            if (activity.status().text.toString() == text) return
            Thread.sleep(20)
        }
        error(
            "status stayed '${activity.status().text}', wanted '$text', " +
                "contact=${DojoReachability.current} attempts=${recoveryAttempts()} " +
                "pending=${DojoRecoveryGate.allowsProbe()}",
        )
    }

    private fun awaitAttempts(count: Int) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < deadline) {
            idle()
            if (recoveryAttempts() >= count && DojoRecoveryGate.allowsProbe()) return
            Thread.sleep(20)
        }
        error("attempts stayed ${recoveryAttempts()}, wanted $count, contact=${DojoReachability.current}")
    }

    /** Finished failures so far. The closing failure does not increment. */
    private fun recoveryAttempts(): Int {
        val recField = DojoRecoveryGate::class.java.getDeclaredField("recovery")
        recField.isAccessible = true
        val recovery = recField.get(DojoRecoveryGate)
        val attemptsField = recovery.javaClass.getDeclaredField("attempts")
        attemptsField.isAccessible = true
        return attemptsField.getInt(recovery)
    }

    private enum class FeesMode { ERROR, OK, HANG }
}
