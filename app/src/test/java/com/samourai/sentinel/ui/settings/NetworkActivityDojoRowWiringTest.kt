package com.samourai.sentinel.ui.settings

import android.app.Application
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoRecoveryGate
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import java.net.InetSocketAddress
import java.net.Proxy
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.sentinel.helpers.fromJSON
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import java.io.File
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

/**
 * #720 through NetworkActivity's own wiring, not DojoRowLayout called by
 * hand (#598 review L1): KeyRegistrationBurst events and setDojoStatus on
 * the real activity keep the Dojo status line under the title for a
 * burst label, same as at rest. Forcing either placeDojoStatus call in
 * the activity to wide = true fails this test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NetworkActivityDojoRowWiringTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var dojo: DojoUtility
    private var controller: ActivityController<NetworkActivity>? = null
    private var savedAdmitted = false

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        // setPairing writes the in-memory field only. read() in
        // DojoUtility.init launches an async disk load that can later
        // overwrite that field with null, so isDojoEnabled() goes false
        // mid-test and a Progress tick rewrites the text but leaves the
        // red rest dot (CI on 1a3b6d94).
        DojoUtility.skipAsyncPayloadRead = true
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        KeyRegistrationBurst.markFinished()
        DojoReachability.reset()
        DojoRecoveryGate.clear()
        setTor(EnumTorState.OFF, 0, proxy = false)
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
        dojo = org.koin.java.KoinJavaComponent.get(DojoUtility::class.java)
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
            setTor(EnumTorState.OFF, 0, proxy = false)
            if (GlobalContext.getOrNull() != null) stopKoin()
            val access = AccessFactory.getInstance(ApplicationProvider.getApplicationContext<Application>())
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        } finally {
            DojoUtility.skipAsyncPayloadRead = false
        }
    }

    private fun setPairing(pairing: DojoPairing?) {
        val field = DojoUtility::class.java.getDeclaredField("dojoPayload")
        field.isAccessible = true
        field.set(dojo, pairing)
    }

    private fun launch(): NetworkActivity {
        controller = Robolectric.buildActivity(NetworkActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        return controller!!.get()
    }

    private fun NetworkActivity.status(): TextView = findViewById(R.id.network_dojo_status)
    private fun NetworkActivity.parentOfStatus(): View = status().parent as View
    private fun NetworkActivity.titleBlock(): View = findViewById(R.id.network_dojo_title_block)

    @Test
    fun `burst progress stays under the title and Finished keeps it there`() {
        val activity = launch()
        assertSame(activity.titleBlock(), activity.parentOfStatus())

        // The burst publishes from its worker; the activity renders on the main thread.
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.onItemStarted(1)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(activity.titleBlock(), activity.parentOfStatus())
        assertEquals(KeyRegistrationBurst.progressText(1, 3), activity.status().text.toString())

        // A full pass, no Dojo paired: the rest label stays under the title.
        KeyRegistrationBurst.complete(3, 0, 3)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(activity.titleBlock(), activity.parentOfStatus())
        assertEquals(activity.getString(R.string.disabled), activity.status().text.toString())
        // Exactly one status view, still the one the activity writes to.
        assertSame(activity.dojoConnectionStatus, activity.status())
    }

    @Test
    fun `a cleared round takes the Registering paths line off the Dojo row`() {
        val activity = launch()
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(4)
        KeyRegistrationBurst.onItemStarted(1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(KeyRegistrationBurst.progressText(1, 4), activity.status().text.toString())

        KeyRegistrationBurst.discardFailedPaths()
        KeyRegistrationBurst.complete(1, 0, 4)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(activity.status().text.toString().contains("Registering paths"))
        assertEquals(activity.getString(R.string.disabled), activity.status().text.toString())
        assertFalse(KeyRegistrationBurst.inFlight)
    }

    @Test
    fun `a paired Dojo's residue label stays under the title, like its rest label`() {
        val activity = launch()
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)

        // A partial round leaves its residue on the row: setDojoStatus (via
        // Finished) keeps it in the title column.
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.complete(1, 2, 3)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(KeyRegistrationBurst.residueText(1, 3), activity.status().text.toString())
        assertSame(activity.titleBlock(), activity.parentOfStatus())
        // No path was recorded, so there is nothing to retry.
        assertEquals(View.GONE, activity.findViewById<View>(R.id.networking_dojo_retry_paths_btn).visibility)

        // Residue cleared: setDojoStatus's rest label sits under the title.
        KeyRegistrationBurst.markFinished()
        activity.setDojoStatus()
        assertSame(activity.titleBlock(), activity.parentOfStatus())
    }

    @Test
    fun `the activity passes the burst state so the dot holds amber mid-round`() {
        // #719: the tone hold lives in DojoStatusRow.present (pinned in
        // DojoStatusRowTest); this pins the wiring - setDojoStatus feeds
        // KeyRegistrationBurst.inFlight into present, so a transient
        // reachability event cannot repaint the dot while paths tick.
        val source = sequenceOf(
            File("src/main/java"),
            File("app/src/main/java"),
        ).firstOrNull { it.isDirectory }?.resolve(
            "com/samourai/sentinel/ui/settings/NetworkActivity.kt"
        ) ?: error("missing src/main/java")
        val text = source.readText()
        val call = text.substringAfter("val row = DojoStatusRow.present(").substringBefore(")")
        assertTrue(
            "setDojoStatus feeds the burst state into the row",
            "registrationInFlight = KeyRegistrationBurst.inFlight" in call,
        )
    }

    @Test
    fun `a progress tick paints the dot amber through present, even on a red contact`() {
        // #719: Progress used to rewrite only the text, so the dot kept
        // its pre-burst colour until the next setDojoStatus. A tick now
        // goes through present(), and the hold applies at once.
        setTor(EnumTorState.ON, 100, proxy = true)
        DojoReachability.recordTransport(java.io.IOException("socks"), now = 10L)
        assertTrue(DojoReachability.current is DojoContact.Unreachable)
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)
        val activity = launch()
        shadowOf(Looper.getMainLooper()).idle()
        // Paired, Tor up, Unreachable: the rest row is red before the burst.
        assertEquals(DojoStatusRow.APP_LAYER, activity.status().text.toString())
        assertEquals(
            PorterDuffColorFilter(activity.disabledColor, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )

        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.onItemStarted(1)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(KeyRegistrationBurst.progressText(1, 3), activity.status().text.toString())
        assertEquals(
            "the first progress tick holds the dot amber, not red",
            PorterDuffColorFilter(activity.waiting, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )
        assertSame(activity.titleBlock(), activity.parentOfStatus())
    }

    @Test
    fun `tor down mid-burst keeps the quiet not-checked row, with no progress overlay`() {
        // #719: present() already lets Tor down win the tone. The
        // activity must not then overlay "Registering paths..." on that
        // quiet not-checked text.
        setTor(EnumTorState.ON, 100, proxy = true)
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)
        val activity = launch()
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(3)
        KeyRegistrationBurst.onItemStarted(1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(KeyRegistrationBurst.progressText(1, 3), activity.status().text.toString())
        assertEquals(
            PorterDuffColorFilter(activity.waiting, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )

        setTor(EnumTorState.OFF, 0, proxy = false)
        assertEquals(
            "the activity reads the new Tor snapshot",
            EnumTorState.OFF,
            SentinelTorManager.getTorState().state,
        )
        // The production path: the Tor LiveData observer calls setDojoStatus.
        // A later progress tick must not put the progress line back.
        KeyRegistrationBurst.onItemStarted(2)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(DojoStatusRow.NOT_CHECKED, activity.status().text.toString())
        assertTrue(
            "the in-flight progress line is not overlaid on the quiet row",
            "Registering paths" !in activity.status().text.toString(),
        )
        assertEquals(
            PorterDuffColorFilter(activity.quietColor, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )
    }

    @Test
    fun `a mid-burst DojoError does not survive a successful complete`() {
        // #779: while paths register, a transient DojoError can land in
        // memory and is held amber. Once every path has registered,
        // complete() confirms reachability so the row goes green, not
        // "Dojo returned an error / Tap to retry".
        setTor(EnumTorState.ON, 100, proxy = true)
        DojoReachability.recordHttp(500, errorEnvelope = false, now = 10L)
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)
        val activity = launch()
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(20)
        KeyRegistrationBurst.onItemStarted(20)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(KeyRegistrationBurst.progressText(20, 20), activity.status().text.toString())
        assertEquals(
            PorterDuffColorFilter(activity.waiting, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )

        KeyRegistrationBurst.complete(20, 0, 20)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(DojoReachability.current is DojoContact.Reachable)
        assertEquals(DojoStatusRow.CONNECTED, activity.status().text.toString())
        assertEquals(
            PorterDuffColorFilter(activity.activeColor, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )
        assertTrue(DojoStatusRow.DOJO_ERROR !in activity.status().text.toString())
    }

    @Test
    fun `a fully failed burst still paints the Dojo error`() {
        setTor(EnumTorState.ON, 100, proxy = true)
        DojoReachability.recordHttp(400, errorEnvelope = false, now = 10L)
        val activity = launch()
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(20)
        KeyRegistrationBurst.complete(0, 20, 20)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(DojoReachability.current is DojoContact.DojoError)
        assertEquals(KeyRegistrationBurst.residueText(0, 20), activity.status().text.toString())
        assertEquals(
            PorterDuffColorFilter(activity.waiting, PorterDuff.Mode.SRC_ATOP),
            activity.dojoConnectionIcon!!.colorFilter,
        )
    }

    @Test
    fun `Retry failed paths shows after a partial burst and clears on a full pass`() {
        setTor(EnumTorState.ON, 100, proxy = true)
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)
        val activity = launch()
        val button = activity.findViewById<android.widget.Button>(R.id.networking_dojo_retry_paths_btn)
        assertEquals(View.GONE, button.visibility)

        val failed = (0 until 10).map { DerivationPathRef("path-$it", "bip84") }
        KeyRegistrationBurst.markStarted()
        KeyRegistrationBurst.begin(20)
        failed.forEach {
            KeyRegistrationBurst.noteFailed(it, RegistrationLayer.DOJO, 400)
        }
        KeyRegistrationBurst.complete(10, 10, 20)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(KeyRegistrationBurst.residueText(10, 20), activity.status().text.toString())
        assertEquals(View.VISIBLE, button.visibility)
        assertEquals(KeyRegistrationBurst.RETRY_FAILED_PATHS, button.text.toString())
        assertEquals(activity.getString(R.string.retry_failed_paths), button.text.toString())

        val paths = KeyRegistrationBurst.claimRetry()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(failed, paths)
        assertEquals(View.GONE, button.visibility)
        assertTrue(activity.status().text.toString().endsWith("10 of 20 registered"))

        KeyRegistrationBurst.noteRetrySuccess(paths!!.first())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "the row count moves as a retried path succeeds",
            activity.status().text.toString().endsWith("11 of 20 registered"),
        )

        paths.drop(1).forEach { KeyRegistrationBurst.noteRetrySuccess(it) }
        KeyRegistrationBurst.completeRetry()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(View.GONE, button.visibility)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertEquals(DojoStatusRow.CONNECTED, activity.status().text.toString())
        assertFalse(activity.status().text.toString().contains("registered"))
    }

    @Test
    fun `an all-fail retry does not cancel an active Dojo probe`() {
        setTor(EnumTorState.ON, 100, proxy = true)
        setPairing(fromJSON<DojoPairing>("""{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://dojo.example/v2"}}""")!!)
        val activity = launch()
        val seen = mutableListOf<BurstEvent>()
        val listener: (BurstEvent) -> Unit = { seen.add(it) }
        KeyRegistrationBurst.subscribe(listener)
        try {
            KeyRegistrationBurst.markStarted()
            KeyRegistrationBurst.begin(2)
            KeyRegistrationBurst.noteFailed(DerivationPathRef("left", "bip84"), RegistrationLayer.DOJO, 400)
            KeyRegistrationBurst.complete(1, 1, 2)
            shadowOf(Looper.getMainLooper()).idle()

            val probe = Job()
            val field = NetworkActivity::class.java.getDeclaredField("dojoProbe")
            field.isAccessible = true
            field.set(activity, probe)

            assertEquals(listOf("left"), KeyRegistrationBurst.claimRetry()?.map { it.pubKey })
            KeyRegistrationBurst.completeRetry()
            shadowOf(Looper.getMainLooper()).idle()

            val finished = seen.filterIsInstance<BurstEvent.Finished>().last()
            assertTrue(finished.registered > 0)
            assertFalse(finished.confirmedReachable)
            assertTrue(probe.isActive)
            assertFalse(probe.isCancelled)
        } finally {
            KeyRegistrationBurst.unsubscribe(listener)
        }
    }

    private fun setTor(state: EnumTorState, progress: Int, proxy: Boolean) {
        // setValue on the main thread delivers the snapshot at once, so a
        // mid-activity change is visible to getTorState() and observers
        // without a postValue flush. getTorStateLiveData() is the public
        // handle to the same MutableLiveData; proxy has only a getter, so
        // the field is still set by reflection (no production hook added).
        // Idle afterwards only to drain observer side-effects, which can
        // otherwise leak into the next test in this class.
        @Suppress("UNCHECKED_CAST")
        (SentinelTorManager.getTorStateLiveData() as MutableLiveData<TorState>).value =
            TorState().apply { this.state = state; progressIndicator = progress }
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy").apply { isAccessible = true }
        proxyField.set(
            SentinelTorManager,
            if (proxy) Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9)) else null,
        )
        shadowOf(Looper.getMainLooper()).idle()
    }
}
