package com.samourai.sentinel.ui.settings

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.collectionEdit.CollectionEditActivity
import com.samourai.sentinel.ui.collectionEdit.CollectionEditViewModel
import com.samourai.sentinel.ui.collectionEdit.PubKeyRequests
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.PubKeyRescanner
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * #843: the registration burst, the backup import, single-key save and
 * manual rescan all leave other-network xpubs (and, where the burst rule
 * applies, loose addresses) unsent when a wallet holds keys from both
 * networks. These drive the real production paths against a local server.
 * Keys are built at runtime so no xpub literal lands in the tree.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RegistrationEligibilityPathsTest {

    private lateinit var prefs: PrefsUtil
    private lateinit var repository: CollectionRepository
    private lateinit var server: MockWebServer
    private var networkController: ActivityController<NetworkActivity>? = null
    private var backupController: ActivityController<ImportBackUpActivity>? = null
    private val editors = LiveActivities()
    private val posts = CopyOnWriteArrayList<String>()
    private var savedTestnet: Boolean? = null

    private fun key(magic: Int, seed: Int): String = XPUB.makeXPUB(
        magic, 3.toByte(), seed, 0x80000000.toInt(),
        ByteArray(32) { (it + seed).toByte() },
        ByteArray(33) { if (it == 0) 0x02 else (it + seed).toByte() },
    )

    private val main44 by lazy { key(XPUB.MAGIC_XPUB, 1) }
    private val test44 by lazy { key(XPUB.MAGIC_TPUB, 2) }
    private val main84 by lazy { key(XPUB.MAGIC_ZPUB, 5) }
    private val upub49 by lazy { key(XPUB.MAGIC_UPUB, 4) }
    private val address = "addr-fixture-not-base58"

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        DojoUtility.skipAsyncPayloadRead = true
        AccessFactory.getInstance(app).admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.enableTor = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        savedTestnet = prefs.testnet
        KeyRegistrationBurst.markFinished()
        PubKeyRequests.clear()
        posts.clear()
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                if (request.method == "POST" && path.endsWith("/xpub")) {
                    posts += request.body.readUtf8()
                }
                return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            }
        }
        val endpoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPoint = endpoint
        prefs.apiEndPointTor = endpoint
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { AccessFactory.getInstance(app) }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { ExplorerRepository() }
                    single {
                        TransactionsRepository().apply {
                            walletFetchOverride = { _ -> throw java.io.IOException("refresh is not under test") }
                        }
                    }
                }
            )
        }
        repository = KoinJavaComponent.get(CollectionRepository::class.java)
        repository.reset()
        rebindRescanner()
        val payload = fromJSON<DojoPairing>(
            """{"pairing":{"type":"dojo.api","version":"1.27.0","apikey":"k","url":"http://127.0.0.1/v2"}}"""
        )!!
        DojoUtility::class.java.getDeclaredField("dojoPayload").apply {
            isAccessible = true
            set(KoinJavaComponent.get(DojoUtility::class.java), payload)
        }
        SentinelTorManager::class.java.getDeclaredField("proxy").apply {
            isAccessible = true
            set(SentinelTorManager, Proxy.NO_PROXY)
        }
        @Suppress("UNCHECKED_CAST")
        val live = SentinelTorManager.getTorStateLiveData() as MutableLiveData<TorState>
        live.value = TorState().apply { state = EnumTorState.ON; progressIndicator = 100 }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        editors.closeAll()
        networkController?.pause()?.stop()?.destroy()
        networkController = null
        backupController?.pause()?.stop()?.destroy()
        backupController = null
        KeyRegistrationBurst.markFinished()
        forceNetwork(savedTestnet == true)
        PubKeyRequests.clear()
        server.shutdown()
        if (GlobalContext.getOrNull() != null) stopKoin()
        DojoUtility.skipAsyncPayloadRead = false
    }

    /**
     * PubKeyRescanner is a process-wide object whose Koin injections are
     * cached on first use. Each test here starts a fresh Koin, so point the
     * cached injections at this test's instances.
     */
    private fun rebindRescanner() {
        val fresh = mapOf(
            "apiService\$delegate" to KoinJavaComponent.get(ApiService::class.java),
            "prefsUtil\$delegate" to prefs,
            "transactionsRepository\$delegate" to KoinJavaComponent.get(TransactionsRepository::class.java),
        )
        for ((name, value) in fresh) {
            val delegate = PubKeyRescanner::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(PubKeyRescanner)
            delegate.javaClass.getDeclaredField("_value").apply { isAccessible = true }
                .set(delegate, value)
        }
    }

    private fun forceNetwork(testnet: Boolean) {
        prefs.testnet = testnet
        SentinelState::class.java.getDeclaredField("networkParams").apply {
            isAccessible = true
            set(SentinelState, if (testnet) TestNet3Params.get() else MainNetParams.get())
        }
    }

    private fun add(label: String, pub: String, type: AddressTypes?) {
        repository.addNew(PubKeyCollection(collectionLabel = label, pubs = arrayListOf(PubKeyModel(pub, label, type))))
    }

    private fun sent(k: String) = posts.count { it.contains(k) }

    private fun settle() {
        repeat(25) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
    }

    private fun waitUntil(timeoutMs: Long = 8_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("timed out, posts=${posts.size}, inFlight=${KeyRegistrationBurst.inFlight}")
    }

    // ---- Network screen burst ----

    private fun launchNetwork(): NetworkActivity {
        networkController = Robolectric.buildActivity(NetworkActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        return networkController!!.get()
    }

    private fun importAll(activity: NetworkActivity) {
        NetworkActivity::class.java.getDeclaredMethod("importAllXpubs").apply { isAccessible = true }.invoke(activity)
    }

    private fun retryButton(a: NetworkActivity): Button = a.findViewById(R.id.networking_dojo_retry_paths_btn)

    @Test
    fun `burst on a mainnet app sends only the mainnet paths of a mixed wallet`() {
        forceNetwork(false)
        add("m44", main44, AddressTypes.BIP44)
        add("t44", test44, AddressTypes.BIP44)
        add("m84", main84, AddressTypes.BIP84)
        add("addr", address, AddressTypes.ADDRESS)
        val activity = launchNetwork()
        importAll(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && posts.size >= 2 }
        settle()
        assertEquals(2, posts.size)
        assertEquals(1, sent(main44))
        assertEquals(1, sent(main84))
        assertEquals(0, sent(test44))
        assertEquals(0, sent(address))
        assertTrue(posts.any { it.contains(main44) && !it.contains("segwit") })
        assertTrue(posts.any { it.contains(main84) && it.contains("segwit=bip84") })
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertEquals(View.GONE, retryButton(activity).visibility)
    }

    @Test
    fun `burst on a testnet app sends only the testnet paths of a mixed wallet`() {
        forceNetwork(true)
        assertTrue(SentinelState.isTestNet())
        add("m44", main44, AddressTypes.BIP44)
        add("t44", test44, AddressTypes.BIP44)
        add("u49", upub49, AddressTypes.BIP49)
        add("addr", address, AddressTypes.ADDRESS)
        val activity = launchNetwork()
        importAll(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && posts.size >= 2 }
        settle()
        assertEquals(2, posts.size)
        assertEquals(1, sent(test44))
        assertEquals(1, sent(upub49))
        assertEquals(0, sent(main44))
        assertEquals(0, sent(address))
        assertTrue(posts.any { it.contains(test44) && !it.contains("segwit") })
        assertTrue(posts.any { it.contains(upub49) && it.contains("segwit=bip49") })
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
    }

    @Test
    fun `burst with only unregistrable pubs sends nothing and ends silently`() {
        forceNetwork(false)
        add("t44", test44, AddressTypes.BIP44)
        add("addr", address, AddressTypes.ADDRESS)
        val activity = launchNetwork()
        importAll(activity)
        settle()
        assertEquals(0, posts.size)
        assertFalse(KeyRegistrationBurst.inFlight)
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
        assertEquals(View.GONE, retryButton(activity).visibility)
        // A later burst can still start.
        assertTrue(KeyRegistrationBurst.markStarted())
        KeyRegistrationBurst.markFinished()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `retry after a failed mixed burst does not pick up the other-network key`() {
        forceNetwork(false)
        add("m84", main84, AddressTypes.BIP84)
        add("t44", test44, AddressTypes.BIP44)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                if (request.method == "POST" && path.endsWith("/xpub")) {
                    posts += request.body.readUtf8()
                    if (posts.size == 1) {
                        return MockResponse().setResponseCode(400).setBody("""{"status":"error","error":"no"}""")
                    }
                }
                return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            }
        }
        val activity = launchNetwork()
        importAll(activity)
        waitUntil { !KeyRegistrationBurst.inFlight && KeyRegistrationBurst.hasFailedPaths() }
        assertEquals(1, posts.size)
        retryButton(activity).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        waitUntil { !KeyRegistrationBurst.inFlight }
        settle()
        assertEquals(2, posts.size)
        assertEquals(2, sent(main84))
        assertEquals(0, sent(test44))
        assertFalse(KeyRegistrationBurst.hasFailedPaths())
    }

    // ---- Backup import ----

    private fun backupImport(pubs: List<PubKeyModel>?): Pair<*, *> {
        backupController = Robolectric.buildActivity(ImportBackUpActivity::class.java).setup()
        val activity = backupController!!.get()
        shadowOf(Looper.getMainLooper()).idle()
        val method = ImportBackUpActivity::class.java.declaredMethods.single {
            it.name == "importAllXpubs" && it.parameterTypes.size == 2
        }
        method.isAccessible = true
        return runBlocking {
            @Suppress("UNCHECKED_CAST")
            suspendCoroutineUninterceptedOrReturn<Any?> { cont: Continuation<Any?> ->
                method.invoke(activity, pubs, cont)
            } as Pair<*, *>
        }
    }

    @Test
    fun `backup import of every stored key skips other-network keys and addresses`() {
        forceNetwork(false)
        add("m44", main44, AddressTypes.BIP44)
        add("t44", test44, AddressTypes.BIP44)
        add("m84", main84, AddressTypes.BIP84)
        add("addr", address, AddressTypes.ADDRESS)
        val result = backupImport(null)
        assertEquals(2, posts.size)
        assertEquals(1, sent(main44))
        assertEquals(1, sent(main84))
        assertEquals(0, sent(test44))
        assertEquals(0, sent(address))
        assertEquals(2, result.first)
        assertEquals(0, result.second)
    }

    @Test
    fun `backup import of a mixed imported list on a testnet app sends only testnet keys`() {
        forceNetwork(true)
        val imported = listOf(
            PubKeyModel(main44, "m44", AddressTypes.BIP44),
            PubKeyModel(test44, "t44", AddressTypes.BIP44),
            PubKeyModel(upub49, "u49", AddressTypes.BIP49),
            PubKeyModel(address, "addr", AddressTypes.ADDRESS),
        )
        val result = backupImport(imported)
        assertEquals(2, posts.size)
        assertEquals(1, sent(test44))
        assertEquals(1, sent(upub49))
        assertEquals(0, sent(main44))
        assertEquals(0, sent(address))
        assertEquals(2, result.first)
        assertEquals(0, result.second)
    }

    @Test
    fun `backup import with only unregistrable keys sends nothing and reports no failure`() {
        forceNetwork(false)
        val imported = listOf(
            PubKeyModel(test44, "t44", AddressTypes.BIP44),
            PubKeyModel(address, "addr", AddressTypes.ADDRESS),
        )
        val result = backupImport(imported)
        assertEquals(0, posts.size)
        assertEquals(0, result.first)
        assertEquals(0, result.second)
    }

    // ---- Single-key save ----

    private fun saveThroughEditor(stored: List<PubKeyModel>, newKey: PubKeyModel) {
        val collection = PubKeyCollection(collectionLabel = "Mixed", pubs = ArrayList(stored))
        repository.addNew(collection)
        val token = PubKeyRequests.put(newKey)
        val intent = Intent()
            .putExtra("collection", collection.id)
            .putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        val activity = editors.track(Robolectric.buildActivity(CollectionEditActivity::class.java, intent)).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(posts.isEmpty())
        val item = shadowOf(activity).optionsMenu.findItem(R.id.saveCollectionMenuItem)
        assertTrue(activity.onOptionsItemSelected(item))
        val vm = ViewModelProvider(activity)[CollectionEditViewModel::class.java]
        runBlocking { vm.registrationsInFlight().joinAll() }
        settle()
    }

    @Test
    fun `saving an other-network key into a mixed wallet sends nothing to the Dojo`() {
        forceNetwork(false)
        saveThroughEditor(
            listOf(PubKeyModel(main84, "m84", AddressTypes.BIP84)),
            PubKeyModel(test44, "t44", AddressTypes.BIP44),
        )
        assertEquals(0, posts.size)
    }

    @Test
    fun `saving a mainnet key into a mixed wallet on a testnet app sends nothing`() {
        forceNetwork(true)
        saveThroughEditor(
            listOf(PubKeyModel(test44, "t44", AddressTypes.BIP44)),
            PubKeyModel(main44, "m44", AddressTypes.BIP44),
        )
        assertEquals(0, posts.size)
    }

    @Test
    fun `saving a same-network key into a mixed wallet still registers it`() {
        forceNetwork(false)
        saveThroughEditor(
            listOf(
                PubKeyModel(main84, "m84", AddressTypes.BIP84),
                PubKeyModel(test44, "t44", AddressTypes.BIP44),
            ),
            PubKeyModel(main44, "m44", AddressTypes.BIP44),
        )
        assertEquals(1, posts.size)
        assertEquals(1, sent(main44))
        assertFalse(posts[0].contains("segwit"))
    }

    @Test
    fun `saving a loose address still posts its address import`() {
        forceNetwork(false)
        saveThroughEditor(
            listOf(PubKeyModel(main84, "m84", AddressTypes.BIP84)),
            PubKeyModel(address, "addr", AddressTypes.ADDRESS),
        )
        assertEquals(1, posts.size)
        assertEquals(1, sent(address))
    }

    // ---- Manual rescan ----

    @Test
    fun `manual rescan of a mixed collection skips the other-network key and the address`() {
        forceNetwork(false)
        val keys = listOf(
            PubKeyModel(main44, "m44", AddressTypes.BIP44),
            PubKeyModel(test44, "t44", AddressTypes.BIP44),
            PubKeyModel(main84, "m84", AddressTypes.BIP84),
            PubKeyModel(address, "addr", AddressTypes.ADDRESS),
        )
        val outcome = runBlocking { PubKeyRescanner.rescanKeys(keys) }
        assertEquals(2, posts.size)
        assertEquals(1, sent(main44))
        assertEquals(1, sent(main84))
        assertEquals(0, sent(test44))
        assertEquals(0, sent(address))
        assertEquals(4, outcome.succeeded)
        assertTrue(outcome.failures.isEmpty())
    }

    @Test
    fun `manual rescan on a testnet app skips mainnet keys`() {
        forceNetwork(true)
        val keys = listOf(
            PubKeyModel(main44, "m44", AddressTypes.BIP44),
            PubKeyModel(test44, "t44", AddressTypes.BIP44),
            PubKeyModel(upub49, "u49", AddressTypes.BIP49),
        )
        val outcome = runBlocking { PubKeyRescanner.rescanKeys(keys) }
        assertEquals(2, posts.size)
        assertEquals(0, sent(main44))
        assertEquals(1, sent(test44))
        assertEquals(1, sent(upub49))
        assertEquals(3, outcome.succeeded)
        assertTrue(outcome.failures.isEmpty())
    }

    @Test
    fun `manual rescan of an other-network-only collection sends nothing and reports no failure`() {
        forceNetwork(false)
        val outcome = runBlocking {
            PubKeyRescanner.rescanKeys(listOf(PubKeyModel(test44, "t44", AddressTypes.BIP44)))
        }
        assertEquals(0, posts.size)
        assertEquals(1, outcome.succeeded)
        assertTrue(outcome.failures.isEmpty())
    }
}
