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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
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

/**
 * Inbound frames drive the refresh coordinator and the notification tap
 * from the same collection match. An xpub frame and a standalone-address
 * frame (prev_out.addr or out.addr, no xpub) both name their collection.
 * An unrelated frame requests nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebSocketInboundRefreshWiringTest {

    private val requested = mutableListOf<String>()
    private var handler: WebSocketHandler? = null
    private var locktime = 10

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
    fun `an xpub frame refreshes and opens the matching collection`() {
        val xpub = "xpub-inbound-test"
        val id = collectionHolding(xpub)
        show(
            frame(
                outputs = listOf(output(addr = "bc1qnotours", value = 50_000, xpub = xpub)),
            ),
        )
        assertEquals(listOf(id), requested)
        val tap = tapIntent()
        assertEquals(CollectionDetailsActivity::class.java.name, tap.component?.className)
        assertEquals(id, tap.getStringExtra("collection"))
    }

    @Test
    fun `an address-only output frame refreshes and opens the standalone collection`() {
        val address = "bc1qstandaloneoutput"
        val id = collectionHolding(address)
        show(
            frame(
                outputs = listOf(output(addr = address, value = 50_000, xpub = null)),
            ),
        )
        assertEquals(listOf(id), requested)
        val tap = tapIntent()
        assertEquals(CollectionDetailsActivity::class.java.name, tap.component?.className)
        assertEquals(id, tap.getStringExtra("collection"))
    }

    @Test
    fun `an address-only input frame refreshes and opens the standalone collection`() {
        val address = "bc1qstandaloneinput"
        val id = collectionHolding(address)
        show(
            frame(
                inputs = listOf(input(addr = address, value = 1_000)),
                outputs = listOf(output(addr = "bc1qsomeoneelse", value = 50_000, xpub = null)),
            ),
        )
        assertEquals(listOf(id), requested)
        val tap = tapIntent()
        assertEquals(CollectionDetailsActivity::class.java.name, tap.component?.className)
        assertEquals(id, tap.getStringExtra("collection"))
    }

    @Test
    fun `a paused session defers the refresh until unlock`() {
        val xpub = "xpub-paused-session"
        collectionHolding(xpub)
        val session = AccessFactory.getInstance(null).payloadSession
        assertTrue(session.lockBlocking(200) { })
        show(
            frame(
                outputs = listOf(output(addr = "bc1qnotours", value = 50_000, xpub = xpub)),
            ),
        )
        assertTrue(requested.isEmpty())
        assertTrue(session.consumeRefreshPending())
        session.resume()
    }

    @Test
    fun `an unrelated frame requests no refresh`() {
        collectionHolding("xpub-not-in-this-frame")
        show(
            frame(
                inputs = listOf(input(addr = "bc1qunrelatedin", value = 1_000)),
                outputs = listOf(output(addr = "bc1qunrelatedout", value = 50_000, xpub = "xpub-other")),
            ),
        )
        assertTrue(requested.isEmpty())
        val tap = tapIntent()
        assertEquals(HomeActivity::class.java.name, tap.component?.className)
        assertFalse(tap.hasExtra("collection"))
    }

    @Test
    fun `a self spend refreshes the receiving collection and posts no notification`() {
        val xpub = "xpub-self-spend"
        val id = collectionHolding(xpub)
        show(
            frame(
                inputs = listOf(input(addr = "bc1qselfspentfrom", value = 50_300, xpub = xpub)),
                outputs = listOf(
                    output(addr = "bc1qselfback1", value = 25_000, xpub = xpub),
                    output(addr = "bc1qselfback2", value = 25_000, xpub = xpub),
                ),
            ),
        )
        assertEquals(listOf(id), requested)
        assertNoPaymentNotification()
    }

    @Test
    fun `an outgoing payment refreshes the spending collection and posts no notification`() {
        val xpub = "xpub-outgoing"
        val id = collectionHolding(xpub)
        show(
            frame(
                inputs = listOf(input(addr = "bc1qspentfrom", value = 100_000, xpub = xpub)),
                outputs = listOf(output(addr = "bc1qmerchant", value = 99_700, xpub = null)),
            ),
        )
        assertEquals(listOf(id), requested)
        assertNoPaymentNotification()
    }

    private fun assertNoPaymentNotification() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val active = app.getSystemService(NotificationManager::class.java).activeNotifications
        assertTrue(active.isEmpty())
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
            json.put("xpub", JSONObject().put("m", xpub).put("path", "m/84h/0h/0h"))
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
                                JSONObject().put("m", xpub).put("path", "m/84h/0h/0h"),
                            )
                        }
                    },
            )
}
