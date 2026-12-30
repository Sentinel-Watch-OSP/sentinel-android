package com.samourai.sentinel.ui.collectionEdit

import android.app.Application
import android.content.Intent
import android.widget.EditText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboMenuItem
import org.robolectric.shadows.ShadowLooper

/**
 * A key added on the collection edit screen reaches the Dojo only once
 * the collection that holds it has been written. Opening the screen,
 * adding a key to the draft and backing out send nothing, and a saved
 * key is registered exactly once.
 *
 * The Dojo is a [MockWebServer] on loopback that counts every request,
 * so a registration or any other call that carries the key would show
 * up here. The refresh that follows a save is recorded separately,
 * through the transactions repository's wallet fetch hook. The keys
 * are public test vectors.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CollectionEditConfirmFirstTest {

    private data class Hit(val method: String, val path: String, val body: String)

    private val activities = LiveActivities()
    private val seen = CopyOnWriteArrayList<Hit>()

    /** Ordered events: an answered registration, then any refresh. */
    private val events = CopyOnWriteArrayList<String>()

    /** When set, the Dojo holds every /xpub answer until it opens. */
    @Volatile
    private var xpubGate: CountDownLatch? = null

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var repository: CollectionRepository
    private var savedAdmitted = false

    @Before
    fun setUp() {
        seen.clear()
        events.clear()
        xpubGate = null
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += Hit(request.method.orEmpty(), request.path.orEmpty(), request.body.readUtf8())
                if (request.path.orEmpty().substringBefore("?").endsWith("/xpub")) {
                    xpubGate?.await(10, TimeUnit.SECONDS)
                    events += "xpub answered"
                }
                return MockResponse().setResponseCode(200).setBody("""{"status":"ok"}""")
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.enableTor = false
        prefs.testnet = false
        prefs.authorization = ""
        prefs.refreshToken = ""
        repository = CollectionRepository()
        val transactions = TransactionsRepository().apply {
            walletFetchOverride = { _ ->
                events += "refresh"
                throw java.io.IOException("refresh is not under test")
            }
        }
        PubKeyRequests.clear()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { repository }
                    single { transactions }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                }
            )
        }
        prefs.apiEndPoint = server.url("/").toString().trimEnd('/')
        prefs.apiEndPointTor = null
        // A fresh repository refuses to write until the payload is read
        // or reset. Reset, so a save here really lands on disk.
        repository.reset()
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            server.shutdown()
            if (GlobalContext.getOrNull() != null) {
                stopKoin()
            }
            PubKeyRequests.clear()
            val app = ApplicationProvider.getApplicationContext<Application>()
            val access = AccessFactory.getInstance(app)
            if (savedAdmitted) access.admitSession() else {
                val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
                field.isAccessible = true
                field.setBoolean(null, false)
            }
        }
    }

    @Test
    fun `opening with a new key sends nothing to the Dojo`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        settle()
        assertEquals(1, editor(activity).pendingImportCount())
        assertEquals(0, editor(activity).importsRequested)
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `opening an existing collection with a new key sends nothing to the Dojo`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        settle()
        assertEquals(1, editor(activity).pendingImportCount())
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `typing a name and waiting still sends nothing`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        activity.findViewById<EditText>(R.id.collectionEdiText).setText("Fresh wallet")
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(0, repository.collectionsSnapshot().size)
    }

    @Test
    fun `save of a new collection registers the key exactly once`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        activity.findViewById<EditText>(R.id.collectionEdiText).setText("Fresh wallet")
        assertEquals(emptyList<Hit>(), seen.toList())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("segwit=BIP84"))
        assertTrue(posts[0].body, posts[0].body.contains("type=restore"))
        assertEquals(1, editor(activity).importsRequested)
        assertEquals(0, editor(activity).pendingImportCount())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        assertEquals(1, xpubPosts().size)
    }

    @Test
    fun `save of an existing collection registers only the added key`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("xpub=" + KEY_ADDED))
        assertEquals(
            listOf("zpub-1", "zpub-2", KEY_ADDED),
            repository.findById(id)!!.pubs.map { it.pubKey }
        )
    }

    @Test
    fun `back after adding a key sends nothing and stores nothing`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val activity = controller.get()
        ShadowLooper.idleMainLooper()
        dismissSheets(activity)
        activity.onBackPressed()
        ShadowLooper.idleMainLooper()
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(listOf("zpub-1", "zpub-2"), repository.findById(id)!!.pubs.map { it.pubKey })
        assertEquals(0, editor(activity).importsRequested)
    }

    @Test
    fun `back out of a new collection sends nothing`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        val activity = controller.get()
        ShadowLooper.idleMainLooper()
        dismissSheets(activity)
        activity.onBackPressed()
        ShadowLooper.idleMainLooper()
        controller.pause().stop().destroy()
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(0, repository.collectionsSnapshot().size)
    }

    @Test
    fun `a key removed before it was stored is never sent`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val vm = editor(activity)
        assertEquals(3, vm.getPubKeys().value!!.size)
        vm.removePubKey(2)
        ShadowLooper.idleMainLooper()
        assertEquals(0, vm.pendingImportCount())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `a label edit keeps a new key in the draft and sends nothing`() {
        val id = storedCollection()
        val key = newKey(AddressTypes.BIP84)
        val token = PubKeyRequests.put(key)
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val vm = editor(activity)

        key.label = "Savings"
        vm.updateKey(2, key)
        awaitRegistrations(activity)
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(1, vm.pendingImportCount())
        assertEquals(listOf("zpub-1", "zpub-2"), repository.findById(id)!!.pubs.map { it.pubKey })
        assertEquals(listOf("zpub-1", "zpub-2", KEY_ADDED), vm.getPubKeys().value!!.map { it.pubKey })
    }

    @Test
    fun `label edit and removing a stored key then back keeps the removal and sends nothing`() {
        val id = storedCollection()
        val key = newKey(AddressTypes.BIP84)
        val token = PubKeyRequests.put(key)
        val controller = controllerFor(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val activity = controller.get()
        ShadowLooper.idleMainLooper()
        val vm = editor(activity)

        key.label = "Savings"
        vm.updateKey(2, key)
        vm.removePubKey(0)
        ShadowLooper.idleMainLooper()
        assertEquals(listOf("zpub-2"), repository.findById(id)!!.pubs.map { it.pubKey })
        assertEquals(listOf("zpub-2", KEY_ADDED), vm.getPubKeys().value!!.map { it.pubKey })

        dismissSheets(activity)
        activity.onBackPressed()
        ShadowLooper.idleMainLooper()
        controller.pause().stop().destroy()
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(listOf("zpub-2"), repository.findById(id)!!.pubs.map { it.pubKey })
        assertEquals(0, vm.importsRequested)
    }

    @Test
    fun `label edit and removing a stored key then save stores and registers the new key`() {
        val id = storedCollection()
        val key = newKey(AddressTypes.BIP84)
        val token = PubKeyRequests.put(key)
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val vm = editor(activity)
        key.label = "Savings"
        vm.updateKey(2, key)
        vm.removePubKey(0)
        ShadowLooper.idleMainLooper()
        assertEquals(emptyList<Hit>(), seen.toList())

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        assertEquals(1, xpubPosts().size)
        assertEquals(listOf("zpub-2", KEY_ADDED), repository.findById(id)!!.pubs.map { it.pubKey })
        assertEquals("Savings", repository.findById(id)!!.pubs[1].label)
        assertEquals(0, vm.pendingImportCount())
    }

    @Test
    fun `up navigation is an explicit save and registers the new key`() {
        val id = storedCollection()
        val key = newKey(AddressTypes.BIP84)
        val token = PubKeyRequests.put(key)
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        editor(activity).updateKey(2, key)
        ShadowLooper.idleMainLooper()
        assertEquals(emptyList<Hit>(), seen.toList())

        assertTrue(activity.onOptionsItemSelected(RoboMenuItem(android.R.id.home)))
        awaitRegistrations(activity)
        settle()

        assertTrue(activity.isFinishing)
        assertEquals(1, xpubPosts().size)
        assertEquals(listOf("zpub-1", "zpub-2", KEY_ADDED), repository.findById(id)!!.pubs.map { it.pubKey })
    }

    @Test
    fun `a label edit on a new collection stores nothing until save`() {
        val key = newKey(AddressTypes.BIP84)
        val token = PubKeyRequests.put(key)
        val controller = controllerFor(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        val activity = controller.get()
        ShadowLooper.idleMainLooper()

        key.label = "Savings"
        editor(activity).updateKey(0, key)
        settle()
        assertEquals(0, repository.collectionsSnapshot().size)

        dismissSheets(activity)
        activity.onBackPressed()
        ShadowLooper.idleMainLooper()
        controller.pause().stop().destroy()
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
        assertEquals(0, repository.collectionsSnapshot().size)
    }

    @Test
    fun `a key that is in the draft but not stored counts as a duplicate`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val vm = editor(activity)
        assertTrue(vm.draftHasKey(KEY_ADDED))
        assertTrue(vm.draftHasKey("zpub-1"))
        assertFalse(vm.draftHasKey("zpub-9"))
    }

    @Test
    fun `recreation before save keeps the key queued and sends nothing`() {
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(Intent().putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token))
        ShadowLooper.idleMainLooper()
        PubKeyRequests.putAt(token, newKey(AddressTypes.BIP84))
        val recreated = controller.recreate()
        ShadowLooper.idleMainLooper()
        val again = recreated.get()
        settle()

        assertEquals(1, editor(again).pendingImportCount())
        assertEquals(emptyList<Hit>(), seen.toList())

        again.findViewById<EditText>(R.id.collectionEdiText).setText("Fresh wallet")
        assertTrue(tapSave(again))
        awaitRegistrations(again)
        settle()
        assertEquals(1, xpubPosts().size)
    }

    @Test
    fun `saving a bip44 key posts an xpub import with no segwit field`() {
        val body = saveOneThroughTheScreen(PubKeyModel(pubKey = KEY_ADDED, label = "Old", type = AddressTypes.BIP44))
        assertTrue(body, body.contains("xpub=" + KEY_ADDED))
        assertFalse(body, body.contains("segwit"))
        assertTrue(body, body.contains("type=restore"))
    }

    @Test
    fun `saving a bip49 key posts an xpub import with segwit bip49`() {
        val body = saveOneThroughTheScreen(PubKeyModel(pubKey = KEY_ADDED, label = "Nested", type = AddressTypes.BIP49))
        assertTrue(body, body.contains("segwit=BIP49"))
        assertTrue(body, body.contains("type=restore"))
    }

    @Test
    fun `saving a loose address posts an address import with no segwit`() {
        val address = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        val body = saveOneThroughTheScreen(PubKeyModel(pubKey = address, label = "Addr", type = AddressTypes.ADDRESS))
        assertTrue(body, body.contains("xpub=" + address))
        assertFalse(body, body.contains("segwit"))
        assertTrue(body, body.contains("type=restore"))
    }

    @Test
    fun `nothing reaches the Dojo when the payload write is suppressed`() {
        val id = storedCollection()
        settle()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        markPayloadUnusable()

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `saving a collection that left the repository releases nothing and stays open`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        runBlocking { repository.remove(id) }

        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()

        assertFalse(activity.isFinishing)
        assertEquals(1, editor(activity).pendingImportCount())
        assertEquals(0, editor(activity).importsRequested)
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `a queued key missing from the stored list stays queued`() {
        val vm = CollectionEditViewModel()
        val sent = ArrayList<PubKeyModel>()
        vm.importSink = { key, _ -> sent += key }
        val stored = newKey(AddressTypes.BIP84)
        val notStored = PubKeyModel(pubKey = "zpub-elsewhere", label = "Other", type = AddressTypes.BIP84)
        vm.queueImport(stored)
        vm.queueImport(notStored)
        vm.setCollection(PubKeyCollection())
        vm.setPubKeys(arrayListOf(stored))
        ShadowLooper.idleMainLooper()

        assertTrue(vm.save("Fresh"))
        assertEquals(listOf(stored), sent)
        assertEquals(1, vm.pendingImportCount())
        assertEquals(1, vm.importsRequested)
    }

    @Test
    fun `destroy clears the sink and the refresh waits for the registration`() {
        val id = storedCollection()
        val token = PubKeyRequests.put(newKey(AddressTypes.BIP84))
        val controller = controllerFor(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        val activity = controller.get()
        ShadowLooper.idleMainLooper()
        val vm = editor(activity)
        val gate = CountDownLatch(1)
        xpubGate = gate

        assertTrue(tapSave(activity))
        waitUntil { xpubPosts().size == 1 }
        controller.pause().stop().destroy()
        ShadowLooper.idleMainLooper()
        assertEquals(null, vm.importSink)

        Thread.sleep(300)
        assertEquals(emptyList<String>(), events.toList())
        assertTrue(vm.registrationsInFlight().any { it.isActive })

        gate.countDown()
        waitUntil { events.contains("refresh") }
        assertEquals("xpub answered", events.first())
        assertTrue(events.indexOf("xpub answered") < events.indexOf("refresh"))

        // A save that lands after the screen is gone keeps its key queued.
        val late = PubKeyModel(pubKey = "zpub-late", label = "Late", type = AddressTypes.BIP84)
        vm.queueImport(late)
        vm.setPubKeys(ArrayList(vm.getPubKeys().value!!).apply { add(late) })
        ShadowLooper.idleMainLooper()
        assertTrue(vm.save("Cold storage"))
        settle()
        assertEquals(1, vm.pendingImportCount())
        assertEquals(1, vm.importsRequested)
        assertEquals(1, xpubPosts().size)
    }

    @Test
    fun `the refresh after registrations runs only once they finish`() {
        val vm = CollectionEditViewModel()
        val registration = Job()
        vm.trackRegistration(registration)
        val refreshed = CopyOnWriteArrayList<String>()
        val refresh = vm.refreshAfterRegistrations("collection-1") { refreshed += it }

        Thread.sleep(200)
        assertTrue(refreshed.isEmpty())
        assertTrue(refresh.isActive)

        registration.complete()
        runBlocking { refresh.join() }
        assertEquals(listOf("collection-1"), refreshed.toList())
    }

    @Test
    fun `a stored key stays queued until a sink is attached`() {
        val vm = CollectionEditViewModel()
        val key = newKey(AddressTypes.BIP84)
        vm.queueImport(key)
        vm.setCollection(PubKeyCollection())
        vm.setPubKeys(arrayListOf(key))
        ShadowLooper.idleMainLooper()
        assertTrue(vm.save("Fresh"))
        assertEquals(1, vm.pendingImportCount())
        val sent = ArrayList<PubKeyModel>()
        vm.importSink = { k, _ -> sent += k }
        assertFalse(sent.isNotEmpty())
        assertTrue(vm.save("Fresh"))
        assertEquals(listOf(key), sent)
        assertEquals(0, vm.pendingImportCount())
    }

    @Test
    fun `importXpub and importAddress outside the editor still send at once`() {
        val api = org.koin.java.KoinJavaComponent.get<ApiService>(ApiService::class.java)
        runBlocking {
            api.importXpub(KEY_ADDED, "bip84").close()
            api.importXpub(KEY_ADDED, "44").close()
            api.importAddress("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx").close()
        }
        val posts = xpubPosts()
        assertEquals(3, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("segwit=bip84"))
        assertFalse(posts[1].body, posts[1].body.contains("segwit"))
        assertFalse(posts[2].body, posts[2].body.contains("segwit"))
    }

    /** Opens a stored collection with [key] handed in, saves, and returns the one registration body. */
    private fun saveOneThroughTheScreen(key: PubKeyModel): String {
        val id = storedCollection()
        val token = PubKeyRequests.put(key)
        val activity = open(
            Intent().putExtra("collection", id).putExtra(CollectionEditActivity.EXTRA_PUBKEY_TOKEN, token)
        )
        assertEquals(emptyList<Hit>(), seen.toList())
        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertEquals("/xpub", posts[0].path.substringBefore("?"))
        assertEquals(1, seen.size)
        return posts[0].body
    }

    private fun markPayloadUnusable() {
        val field = CollectionRepository::class.java.getDeclaredField("isPayloadUsable")
        field.isAccessible = true
        field.setBoolean(repository, false)
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out")
            ShadowLooper.idleMainLooper()
            Thread.sleep(25)
        }
    }

    private fun xpubPosts(): List<Hit> =
        seen.filter { it.method == "POST" && it.path.substringBefore("?").endsWith("/xpub") }

    private fun settle() {
        ShadowLooper.idleMainLooper()
        // A refresh or any other call would be launched on the app scope;
        // give it time to reach the server before the count is read.
        Thread.sleep(400)
        ShadowLooper.idleMainLooper()
    }

    private fun awaitRegistrations(activity: CollectionEditActivity) {
        runBlocking { editor(activity).registrationsInFlight().joinAll() }
    }

    private fun newKey(type: AddressTypes) =
        PubKeyModel(pubKey = KEY_ADDED, label = "New", type = type)

    private fun storedCollection(): String {
        val collection = PubKeyCollection(
            collectionLabel = "Cold storage",
            pubs = arrayListOf(
                PubKeyModel(pubKey = "zpub-1", label = "Savings", type = AddressTypes.BIP84),
                PubKeyModel(pubKey = "zpub-2", label = "Travel", type = AddressTypes.BIP84)
            )
        )
        repository.addNew(collection)
        return collection.id
    }

    private fun controllerFor(intent: Intent): ActivityController<CollectionEditActivity> =
        activities.track(Robolectric.buildActivity(CollectionEditActivity::class.java, intent)).setup()

    private fun open(intent: Intent): CollectionEditActivity {
        val activity = controllerFor(intent).get()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.isFinishing)
        return activity
    }

    private fun editor(activity: CollectionEditActivity): CollectionEditViewModel =
        ViewModelProvider(activity)[CollectionEditViewModel::class.java]

    private fun dismissSheets(activity: CollectionEditActivity) {
        val manager = activity.supportFragmentManager
        manager.executePendingTransactions()
        manager.fragments.toList().forEach { fragment ->
            if (fragment is androidx.fragment.app.DialogFragment) {
                fragment.dismissAllowingStateLoss()
            }
        }
        ShadowLooper.idleMainLooper()
    }

    private fun tapSave(activity: CollectionEditActivity): Boolean {
        val item = shadowOf(activity).optionsMenu.findItem(R.id.saveCollectionMenuItem)
        return activity.onOptionsItemSelected(item)
    }

    private companion object {
        // A public test-vector key with no funds.
        const val KEY_ADDED =
            "xpub6CUGRUonZSQ4TWtTMmzXdrXDtypWKiKrhko4egpiMZbpiaQL2jkwSB1icqYh2cfDfVxdx4df189oLKnC5fSwqPfgyP3hooxujYzAu3fDVmz"
    }
}
