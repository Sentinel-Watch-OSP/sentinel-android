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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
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
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * #693: [ApiService.buildClient] must take one snapshot of Tor state
 * and proxy, then either attach that proxy or fail closed. A mid-build
 * flip must not produce a Tor-required client with no proxy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApiServiceBuildClientTorSnapshotTest {

    private lateinit var prefs: PrefsUtil
    private val savedEnableTor = mutableListOf<Pair<PrefsUtil, Boolean?>>()
    private val savedPayloads = mutableListOf<Pair<DojoUtility, Any?>>()
    private val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050))
    private val onion = "http://someonedoesnotexist.onion/"
    private val clearnet = "http://127.0.0.1:8080/"

    @Before
    fun setUp() {
        ensureRuntime()
        disarmTorRequirement()
    }

    @After
    fun tearDown() {
        savedEnableTor.forEach { (prefs, enabled) -> prefs.enableTor = enabled }
        if (savedPayloads.isNotEmpty()) {
            val payload = DojoUtility::class.java.getDeclaredField("dojoPayload")
            payload.isAccessible = true
            savedPayloads.forEach { (dojo, value) -> payload.set(dojo, value) }
        }
        setTor(EnumTorState.OFF, 0, proxy = null)
        GlobalContext.getOrNull()?.let { stopKoin() }
    }

    @Test
    fun onionEndpointAttachesTheSnapshottedProxyWhenTorIsReady() {
        setTor(EnumTorState.ON, 100, socks)
        val client = build(onion)
        assertEquals(socks, client.proxy)
        assertEquals(0, client.callTimeoutMillis)
        assertEquals(45_000, client.connectTimeoutMillis)
    }

    @Test
    fun onionEndpointFailsClosedWhenTorIsOff() {
        setTor(EnumTorState.OFF, 0, proxy = null)
        assertFailsClosed { build(onion) }
    }

    @Test
    fun onionEndpointFailsClosedWhenStateIsOnButProxyIsMissing() {
        // The previous check-then-use race could skip proxy attachment
        // after a second state read. A snapshot of ON without a proxy
        // must still fail closed, never return a direct client.
        setTor(EnumTorState.ON, 100, proxy = null)
        assertFailsClosed { build(onion) }
    }

    @Test
    fun onionEndpointFailsClosedDuringBootstrap() {
        setTor(EnumTorState.ON, 5, proxy = null)
        assertFailsClosed { build(onion) }
    }

    @Test
    fun torRequiredClearnetFailsClosedWhenTorIsNotReady() {
        prefsTargets().forEach { it.enableTor = true }
        setTor(EnumTorState.OFF, 0, proxy = null)
        assertFailsClosed { build(clearnet) }
    }

    @Test
    fun clearnetWithoutTorStaysDirect() {
        setTor(EnumTorState.OFF, 0, proxy = null)
        val client = build(clearnet)
        assertNull(client.proxy)
        assertEquals(60_000, client.callTimeoutMillis)
    }

    @Test
    fun clearnetAttachesTheSnapshottedProxyWhenTorIsOn() {
        setTor(EnumTorState.ON, 100, socks)
        val client = build(clearnet)
        assertEquals(socks, client.proxy)
        assertEquals(0, client.callTimeoutMillis)
    }

    private fun build(url: String) = ApiService.buildClient(
        excludeApiKey = true,
        url = url,
        apiService = null,
        authToken = null,
        excludeAuthenticator = true,
    )

    private fun assertFailsClosed(block: () -> okhttp3.OkHttpClient) {
        try {
            val client = block()
            fail("expected ApiNotConfigured, built a client with proxy=${client.proxy}")
        } catch (expected: ApiService.ApiNotConfigured) {
            assertNotNull(expected)
        }
    }

    private fun ensureRuntime() {
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.testnet = false
        prefs.enableTor = false
        prefs.apiEndPoint = clearnet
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
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun disarmTorRequirement() {
        savedEnableTor.clear()
        savedPayloads.clear()
        prefsTargets().forEach {
            savedEnableTor += it to it.enableTor
            it.enableTor = false
        }
        val dojos = linkedSetOf(org.koin.java.KoinJavaComponent.get(DojoUtility::class.java))
        stateDojo()?.let { dojos.add(it) }
        val payload = DojoUtility::class.java.getDeclaredField("dojoPayload")
        payload.isAccessible = true
        dojos.forEach {
            savedPayloads += it to payload.get(it)
            payload.set(it, null)
        }
        setTor(EnumTorState.OFF, 0, proxy = null)
    }

    private fun prefsTargets(): Set<PrefsUtil> {
        val targets = linkedSetOf(prefs)
        statePrefs()?.let { targets.add(it) }
        return targets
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

    private fun setTor(state: EnumTorState, progress: Int, proxy: Proxy?) {
        val proxyField = SentinelTorManager::class.java.getDeclaredField("proxy")
        proxyField.isAccessible = true
        proxyField.set(SentinelTorManager, proxy)

        val liveField = SentinelTorManager::class.java.getDeclaredField("torStateLiveDataPrivate")
        liveField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val live = liveField.get(SentinelTorManager) as MutableLiveData<TorState>
        live.value = TorState().apply {
            this.state = state
            progressIndicator = progress
        }
    }
}
