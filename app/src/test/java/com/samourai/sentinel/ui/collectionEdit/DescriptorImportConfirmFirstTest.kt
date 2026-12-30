package com.samourai.sentinel.ui.collectionEdit

import android.app.Application
import android.content.Intent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.fragments.AddNewPubKeyBottomSheet
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.DescriptorImport
import com.samourai.sentinel.util.DescriptorImportParser
import com.samourai.sentinel.util.SparrowDescriptorFixtures as F
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.registry.CryptoOutput
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bitcoinj.params.TestNet3Params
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/**
 * #617: a descriptor pasted or scanned on the add-key sheet reaches the
 * Dojo only after the user has confirmed it and saved the collection,
 * through the same queue as a pasted xpub. The Dojo is a
 * [MockWebServer] on loopback that counts every request. The keys are
 * throwaway testnet keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DescriptorImportConfirmFirstTest {

    private data class Hit(val method: String, val path: String, val body: String)

    private val activities = LiveActivities()
    private val seen = CopyOnWriteArrayList<Hit>()

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var repository: CollectionRepository
    private var savedAdmitted = false
    private var savedNetworkParams: Any? = null

    private fun networkParamsField() =
        SentinelState::class.java.getDeclaredField("networkParams").apply { isAccessible = true }

    @Before
    fun setUp() {
        seen.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += Hit(request.method.orEmpty(), request.path.orEmpty(), request.body.readUtf8())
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
        prefs.testnet = true
        prefs.authorization = ""
        prefs.refreshToken = ""
        repository = CollectionRepository()
        PubKeyRequests.clear()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { repository }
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
        // SentinelState keeps its network in a static field, and earlier
        // tests may leave it on mainnet with an established wallet. These
        // keys are testnet, so pin it for the test and put it back after.
        savedNetworkParams = networkParamsField().get(null)
        networkParamsField().set(null, TestNet3Params.get())
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            server.shutdown()
            networkParamsField().set(null, savedNetworkParams)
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
    fun `a pasted Sparrow descriptor is confirmed, queued and sent only on save`() {
        val id = storedCollection()
        val activity = open(id)
        val sheet = openSheet(activity)

        assertTrue(validate(sheet, F.BIP84_SETTINGS_DESCRIPTOR))
        ShadowLooper.idleMainLooper()
        val dialog = latestDialog()
        val message = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertTrue(message, message.contains("Master fingerprint: 59cf6b58"))
        assertTrue(message, message.contains("Derivation path: m/84h/1h/0h"))
        assertTrue(message, message.contains(F.BIP84_FIRST_RECEIVE))
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        val added = editor(activity).getPubKeys().value!!.last()
        assertEquals(vpub(F.BIP84_ACCOUNT_XPUB), added.pubKey)
        assertEquals(AddressTypes.BIP84, added.type)
        assertEquals(F.MASTER_FINGERPRINT, added.fingerPrint)
        assertEquals(1, editor(activity).pendingImportCount())
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())

        dismissDialogs()
        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("xpub=" + vpub(F.BIP84_ACCOUNT_XPUB)))
        assertTrue(posts[0].body, posts[0].body.contains("segwit=BIP84"))
        assertTrue(posts[0].body, posts[0].body.contains("type=restore"))
        val stored = repository.findById(id)!!.pubs.last()
        assertEquals(F.MASTER_FINGERPRINT, stored.fingerPrint)
    }

    @Test
    fun `cancel on the descriptor confirm adds and sends nothing`() {
        val id = storedCollection()
        val activity = open(id)
        val sheet = openSheet(activity)

        assertTrue(validate(sheet, F.BIP84_EXPORT_TXT))
        ShadowLooper.idleMainLooper()
        latestDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        settle()

        assertEquals(listOf("zpub-1", "zpub-2"), editor(activity).getPubKeys().value!!.map { it.pubKey })
        assertEquals(0, editor(activity).pendingImportCount())
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `Sparrow's Show QR takes the same confirm-first route`() {
        val id = storedCollection()
        val activity = open(id)
        val sheet = openSheet(activity)
        val decoder = URDecoder()
        decoder.receivePart(F.BIP49_SHOW_QR_UR)
        val output = decoder.result.ur.decodeFromRegistry() as CryptoOutput

        AddNewPubKeyBottomSheet::class.java
            .getDeclaredMethod("showDescriptorImport", DescriptorImport::class.java)
            .apply { isAccessible = true }
            .invoke(sheet, DescriptorImportParser.fromCryptoOutput(output, true))
        ShadowLooper.idleMainLooper()
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())
        latestDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        settle()

        val added = editor(activity).getPubKeys().value!!.last()
        assertTrue(added.pubKey.startsWith("upub"))
        assertEquals(AddressTypes.BIP49, added.type)
        assertEquals(F.MASTER_FINGERPRINT, added.fingerPrint)
        assertEquals(1, editor(activity).pendingImportCount())
        assertEquals(emptyList<Hit>(), seen.toList())

        dismissDialogs()
        assertTrue(tapSave(activity))
        awaitRegistrations(activity)
        settle()
        val posts = xpubPosts()
        assertEquals(1, posts.size)
        assertTrue(posts[0].body, posts[0].body.contains("segwit=BIP49"))
    }

    @Test
    fun `a refused or empty descriptor payload sends nothing and adds nothing`() {
        val id = storedCollection()
        val activity = open(id)
        val sheet = openSheet(activity)

        assertTrue(validate(sheet, F.BIP86_SETTINGS_DESCRIPTOR))
        ShadowLooper.idleMainLooper()
        val dialog = latestDialog()
        val message = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertTrue(message, message.contains("taproot is not supported"))
        assertFalse(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isShown)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        settle()

        assertEquals(listOf("zpub-1", "zpub-2"), editor(activity).getPubKeys().value!!.map { it.pubKey })
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `a Core listdescriptors payload imports the trackable accounts as one collection`() {
        // The import refuses to write until the stored collections were read.
        runBlocking { repository.read() }
        val id = storedCollection()
        val activity = open(id)
        val sheet = openSheet(activity)

        assertTrue(validate(sheet, F.CORE_LISTDESCRIPTORS_JSON))
        ShadowLooper.idleMainLooper()
        val dialog = latestDialog()
        val message = dialog.findViewById<TextView>(android.R.id.message)!!.text.toString()
        assertTrue(message, message.contains("This payload carries 3 accounts"))
        assertTrue(message, message.contains("taproot is not supported"))
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        ShadowLooper.idleMainLooper()
        settle()

        val imported = repository.collectionsSnapshot().first { it.collectionLabel == "Descriptor import" }
        assertEquals(
            listOf(AddressTypes.BIP44, AddressTypes.BIP49, AddressTypes.BIP84).sorted(),
            imported.pubs.map { it.type!! }.sorted()
        )
        imported.pubs.forEach { assertEquals(F.MASTER_FINGERPRINT, it.fingerPrint) }
        assertEquals(emptyList<Hit>(), xpubPosts())
    }

    @Test
    fun `a wrong-network descriptor is refused on a wallet with no keys`() {
        val empty = PubKeyCollection(collectionLabel = "Empty", pubs = arrayListOf())
        repository.addNew(empty)
        val activity = open(empty.id)
        val sheet = openSheet(activity)
        val x = XPUB(F.BIP84_ACCOUNT_XPUB).also { it.decode() }
        val zpub = XPUB.makeXPUB(XPUB.MAGIC_XPUB, x.depth, x.fingerprint, x.child, x.chain, x.pubkey)
        val body = "wpkh([59cf6b58/84h/0h/0h]" + zpub + "/<0;1>/*)"

        assertTrue(validate(sheet, body + "#" + DescriptorImportParser.checksum(body)))
        ShadowLooper.idleMainLooper()
        assertEquals("Can't track Mainnet public keys in Testnet", ShadowToast.getTextOfLatestToast())
        assertTrue(ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().none { it.isShowing })
        settle()
        assertEquals(emptyList<Hit>(), seen.toList())
    }

    @Test
    fun `the sheet does not keep the raw payload text`() {
        val id = storedCollection()
        val activity = open(id)
        val sheet = openSheet(activity)
        val field = AddNewPubKeyBottomSheet::class.java.getDeclaredField("pubKeyString").apply { isAccessible = true }

        assertTrue(validate(sheet, F.BIP84_EXPORT_TXT))
        ShadowLooper.idleMainLooper()
        assertEquals("", field.get(sheet))
        dismissDialogs()

        assertTrue(validate(sheet, "  " + F.BIP44_ACCOUNT_XPUB + "\n"))
        ShadowLooper.idleMainLooper()
        assertEquals(F.BIP44_ACCOUNT_XPUB, field.get(sheet))
    }

    private fun validate(sheet: AddNewPubKeyBottomSheet, payload: String): Boolean =
        AddNewPubKeyBottomSheet::class.java.getDeclaredMethod("validate", String::class.java)
            .apply { isAccessible = true }
            .invoke(sheet, payload) as Boolean

    private fun openSheet(activity: CollectionEditActivity): AddNewPubKeyBottomSheet {
        CollectionEditActivity::class.java.getDeclaredMethod("showPubKeyBottomSheet")
            .apply { isAccessible = true }
            .invoke(activity)
        ShadowLooper.idleMainLooper()
        return activity.supportFragmentManager.fragments.filterIsInstance<AddNewPubKeyBottomSheet>().first()
    }

    private fun latestDialog(): AlertDialog =
        ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().lastOrNull { it.isShowing }
            ?: throw AssertionError("no confirm dialog is showing")

    private fun dismissDialogs() {
        ShadowDialog.getShownDialogs().toList().forEach { if (it.isShowing) it.dismiss() }
        ShadowLooper.idleMainLooper()
    }

    private fun vpub(tpub: String): String {
        val x = XPUB(tpub).also { it.decode() }
        return XPUB.makeXPUB(XPUB.MAGIC_VPUB, x.depth, x.fingerprint, x.child, x.chain, x.pubkey)
    }

    private fun xpubPosts(): List<Hit> =
        seen.filter { it.method == "POST" && it.path.substringBefore("?").endsWith("/xpub") }

    private fun settle() {
        ShadowLooper.idleMainLooper()
        Thread.sleep(400)
        ShadowLooper.idleMainLooper()
    }

    private fun awaitRegistrations(activity: CollectionEditActivity) {
        runBlocking { editor(activity).registrationsInFlight().joinAll() }
    }

    private fun editor(activity: CollectionEditActivity): CollectionEditViewModel =
        ViewModelProvider(activity)[CollectionEditViewModel::class.java]

    private fun tapSave(activity: CollectionEditActivity): Boolean {
        val item = shadowOf(activity).optionsMenu.findItem(R.id.saveCollectionMenuItem)
        return activity.onOptionsItemSelected(item)
    }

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

    private fun open(id: String): CollectionEditActivity {
        val intent = Intent().putExtra("collection", id)
        val activity = activities.track(Robolectric.buildActivity(CollectionEditActivity::class.java, intent)).setup().get()
        ShadowLooper.idleMainLooper()
        assertFalse(activity.isFinishing)
        return activity
    }
}
