package com.samourai.sentinel.service

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.CollectionTxSyncResult
import com.samourai.sentinel.ui.collectionDetails.CollectionDetailsActivity
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.PaymentNotifications
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

/**
 * #870: Dojo pushes plain xpub/tpub in xpub.m, while BIP84/BIP49 accounts
 * are stored as zpub/vpub/ypub/upub. A push must still name the stored
 * collection, and bech32 addresses must match regardless of case.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebSocketXpubMatchTest {

    private val requested = mutableListOf<String>()
    private var handler: WebSocketHandler? = null
    private var locktime = 10

    // BIP84 specification, account 0 of the "abandon ... about" seed.
    private val bip84Zpub =
        "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"
    private val bip84Xpub =
        "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V"

    // BIP49 specification, account 0 of the same seed.
    private val bip49Ypub =
        "ypub6Ww3ibxVfGzLrAH1PNcjyAWenMTbbAosGNB6VvmSEgytSER9azLDWCxoJwW7Ke7icmizBMXrzBx9979FfaHxHcrArf3zbeJJJUZPf663zsP"
    @Before
    fun setUp() {
        requested.clear()
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        manager.createNotificationChannel(
            NotificationChannel(
                PaymentNotifications.CHANNEL_ID,
                "Payments",
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { MonetaryUtil.getInstance() }
                    single { CollectionRepository() }
                    single {
                        InboundCollectionRefreshCoordinator(
                            scope = CoroutineScope(Dispatchers.Unconfined),
                            awaitReady = { true },
                            refresh = { id ->
                                requested.add(id)
                                CollectionTxSyncResult.Fetched(1)
                            },
                        )
                    }
                },
            )
        }
        val prefs = org.koin.java.KoinJavaComponent.get(PrefsUtil::class.java)
        prefs.clearAll()
        prefs.hideAsTasks = false
        prefs.streetMode = false
    }

    @After
    fun tearDown() {
        handler?.dispose()
        handler = null
        AccessFactory.resetProcessStateForTest()
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    @Test
    fun `a BIP84 zpub matches the plain xpub Dojo pushes`() {
        assertEquals(bip84Xpub, reserialize(bip84Zpub, XPUB.MAGIC_XPUB))
        assertEquals(bip84Xpub, canonicalDojoPushKey(bip84Zpub))
        assertEquals(bip84Xpub, canonicalDojoPushKey(bip84Xpub))
    }

    @Test
    fun `a BIP84 zpub collection refreshes on a plain xpub push`() {
        val id = collectionHolding(bip84Zpub)
        show(
            frame(
                outputs = listOf(output(addr = "bc1qnotours", value = 50_000, xpub = bip84Xpub)),
            ),
        )
        assertEquals(listOf(id), requested)
        val tap = tapIntent()
        assertEquals(CollectionDetailsActivity::class.java.name, tap.component?.className)
        assertEquals(id, tap.getStringExtra("collection"))
        assertEquals(bip84Zpub, storedKey(id))
    }

    @Test
    fun `a BIP84 self-transfer with negative net value still refreshes the zpub collection`() {
        val id = collectionHolding(bip84Zpub)
        show(
            frame(
                inputs = listOf(input(addr = "bc1qselffrom", value = 50_300, xpub = bip84Xpub)),
                outputs = listOf(
                    output(addr = "bc1qselfback", value = 25_000, xpub = bip84Xpub),
                    output(addr = "bc1qselfchange", value = 25_000, xpub = bip84Xpub),
                ),
            ),
        )
        assertEquals(listOf(id), requested)
    }

    @Test
    fun `a BIP49 ypub collection refreshes on a plain xpub push`() {
        val ypubXpub = reserialize(bip49Ypub, XPUB.MAGIC_XPUB)
        assertNotEquals(bip49Ypub, ypubXpub)
        assertEquals(ypubXpub, canonicalDojoPushKey(bip49Ypub))
        val id = collectionHolding(bip49Ypub)
        show(
            frame(
                outputs = listOf(output(addr = "3Qnotours", value = 50_000, xpub = ypubXpub)),
            ),
        )
        assertEquals(listOf(id), requested)
        assertEquals(bip49Ypub, storedKey(id))
    }

    @Test
    fun `testnet vpub and upub match the plain tpub`() {
        val vpub = reserialize(bip84Zpub, XPUB.MAGIC_VPUB)
        val upub = reserialize(bip49Ypub, XPUB.MAGIC_UPUB)
        val tpubFromV = reserialize(bip84Zpub, XPUB.MAGIC_TPUB)
        val tpubFromU = reserialize(bip49Ypub, XPUB.MAGIC_TPUB)
        assertTrue(vpub.startsWith("vpub"))
        assertTrue(upub.startsWith("upub"))
        assertTrue(tpubFromV.startsWith("tpub"))
        assertEquals(tpubFromV, canonicalDojoPushKey(vpub))
        assertEquals(tpubFromU, canonicalDojoPushKey(upub))
        assertEquals(tpubFromV, canonicalDojoPushKey(tpubFromV))

        val vId = collectionHolding(vpub)
        show(
            frame(
                outputs = listOf(output(addr = "tb1qnotours", value = 50_000, xpub = tpubFromV)),
            ),
        )
        assertEquals(listOf(vId), requested)

        requested.clear()
        val uId = collectionHolding(upub)
        show(
            frame(
                outputs = listOf(output(addr = "2Nnotours", value = 50_000, xpub = tpubFromU)),
            ),
        )
        assertEquals(listOf(uId), requested)
    }

    @Test
    fun `a bech32 standalone address matches case-insensitively`() {
        val stored = "bc1qstandaloneupper"
        val id = collectionHolding(stored)
        show(
            frame(
                outputs = listOf(output(addr = stored.uppercase(), value = 50_000, xpub = null)),
            ),
        )
        assertEquals(listOf(id), requested)
        assertEquals("tb1qabc", canonicalDojoPushKey("TB1QABC"))
        assertEquals("bcrt1qabc", canonicalDojoPushKey("BCRT1QABC"))
    }

    @Test
    fun `a base58 address stays case-sensitive`() {
        val stored = "1BoatSLRHtKNngkdXEeobR76b53LETtpyT"
        collectionHolding(stored)
        show(
            frame(
                outputs = listOf(output(addr = stored.lowercase(), value = 50_000, xpub = null)),
            ),
        )
        assertTrue(requested.isEmpty())
        assertEquals(stored, canonicalDojoPushKey(stored))
    }

    @Test
    fun `an unrelated or malformed key does not match and does not throw`() {
        collectionHolding(bip84Zpub)
        val malformed = listOf(
            "zpub-not-a-real-key",
            "xpub!!!",
            "not-a-key",
            "",
            "ypub6Ww3ibxVfGzLrAH1PNcjyAWenMTbbAosGNB6VvmSEgytSER9azLDWCxoJwW7Ke7icmizBMXrzBx9979FfaHxHcrArf3zbeJJJUZPf663zsQ",
        )
        for (value in malformed) {
            assertEquals(value, canonicalDojoPushKey(value))
        }
        val otherXpub = reserialize(bip49Ypub, XPUB.MAGIC_XPUB)
        assertNotEquals(canonicalDojoPushKey(bip84Zpub), canonicalDojoPushKey(otherXpub))
        show(
            frame(
                inputs = listOf(input(addr = "bc1qunrelatedin", value = 1_000, xpub = "zpub-not-a-real-key")),
                outputs = listOf(output(addr = "bc1qunrelatedout", value = 50_000, xpub = otherXpub)),
            ),
        )
        assertTrue(requested.isEmpty())
    }

    @Test
    fun `an oversized base58 push field returns quickly without matching`() {
        collectionHolding(bip84Zpub)
        val oversizedZpub = "zpub" + "1".repeat(100_000)
        val oversizedOnes = "1".repeat(100_000)
        val started = System.nanoTime()
        assertEquals(oversizedZpub, canonicalDojoPushKey(oversizedZpub))
        assertEquals(oversizedOnes, canonicalDojoPushKey(oversizedOnes))
        show(
            frame(
                inputs = listOf(input(addr = oversizedOnes, value = 1_000, xpub = oversizedZpub)),
                outputs = listOf(output(addr = oversizedOnes, value = 50_000, xpub = oversizedZpub)),
            ),
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        println("oversized push canonicalization took ${elapsedMs}ms")
        assertTrue("oversized push took ${elapsedMs}ms", elapsedMs < 500)
        assertTrue(requested.isEmpty())
    }

    private fun reserialize(key: String, version: Int): String {
        val decoded = XPUB(key)
        decoded.decode()
        return XPUB.makeXPUB(
            version,
            decoded.depth,
            decoded.fingerprint,
            decoded.child,
            decoded.chain,
            decoded.pubkey,
        )
    }

    private fun collectionHolding(pubKey: String): String {
        val repo = org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)
        val collection = PubKeyCollection(
            collectionLabel = "Inbound",
            pubs = arrayListOf(
                PubKeyModel(pubKey = pubKey, label = "Deposit", type = null),
            ),
        )
        repo.addNew(collection)
        return collection.id
    }

    private fun storedKey(id: String): String {
        val repo = org.koin.java.KoinJavaComponent.get(CollectionRepository::class.java)
        return repo.collectionsSnapshot().first { it.id == id }.pubs.first().pubKey
    }

    private fun show(payload: JSONObject) {
        handler = WebSocketHandler()
        shadowOf(Looper.getMainLooper()).idle()
        val method = WebSocketHandler::class.java.getDeclaredMethod(
            "showTxNotification",
            JSONObject::class.java,
        )
        method.isAccessible = true
        method.invoke(handler, payload)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun tapIntent(): Intent {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val active = app.getSystemService(NotificationManager::class.java).activeNotifications
        assertEquals(1, active.size)
        return shadowOf(active[0].notification.contentIntent).savedIntent
    }

    private fun frame(
        outputs: List<JSONObject>,
        inputs: List<JSONObject> = emptyList(),
    ): JSONObject {
        val tx = JSONObject()
            .put("hash", "11".repeat(32))
            .put("time", 1_700_000_000L)
            .put("version", 2)
            .put("locktime", locktime++)
            .put("result", 40_000L)
            .put("block_height", 800_000L)
            .put("confirmations", 0)
            .put("inputs", JSONArray(inputs))
            .put("out", JSONArray(outputs))
        return JSONObject().put("x", tx.toString())
    }

    private fun output(addr: String, value: Long, xpub: String?): JSONObject {
        val json = JSONObject()
            .put("n", 0)
            .put("value", value)
            .put("addr", addr)
        if (xpub != null) {
            json.put("xpub", JSONObject().put("m", xpub).put("path", "M/84h/0h/0h"))
        }
        return json
    }

    private fun input(addr: String, value: Long, xpub: String? = null): JSONObject =
        JSONObject()
            .put("vin", 0)
            .put("sequence", 0xFFFFFFFFL)
            .put(
                "prev_out",
                JSONObject()
                    .put("addr", addr)
                    .put("txid", "22".repeat(32))
                    .put("value", value)
                    .put("vout", 0)
                    .also { prev ->
                        if (xpub != null) {
                            prev.put(
                                "xpub",
                                JSONObject().put("m", xpub).put("path", "M/49h/0h/0h"),
                            )
                        }
                    },
            )
}
