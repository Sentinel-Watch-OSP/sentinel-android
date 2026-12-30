package com.samourai.sentinel.helpers

import android.app.Application
import com.google.gson.JsonElement
import com.samourai.sentinel.data.TxResponse
import com.samourai.sentinel.data.WalletResponse
import com.samourai.sentinel.service.WS_CLOSE_MESSAGE_TOO_BIG
import com.samourai.sentinel.service.WS_MAX_FRAME_CHARS
import com.samourai.sentinel.service.readDojoWsFrame
import com.samourai.sentinel.ui.dojo.DojoBayJson
import com.samourai.wallet.cahoots.Cahoots
import com.samourai.wallet.crypto.BackupCodec
import com.samourai.wallet.crypto.BackupCorruptException
import com.samourai.wallet.payload.PayloadUtilGeneric
import com.samourai.wallet.util.JSONUtils
import com.samourai.wallet.util.StrictJsonScreen
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #575 part 2. Robolectric loads org.json from the android-all jar (the
 * AOSP parser a device runs, which recurses on brackets with no depth
 * limit); [orgJsonIsTheDeviceParser] checks that, so these tests do not
 * pass on the unit-test jar's parser by accident. Every hostile input is
 * also shown to be refused by the iterative screen, with no cause, before
 * org.json or Gson sees it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemainingJsonHardeningTest {

    private val deepArray = "[".repeat(100_000) + "]".repeat(100_000)
    private val deepObject = "{\"a\":".repeat(100_000) + "1" + "}".repeat(100_000)
    private val hiddenDeep = "/*\"*/" + "[".repeat(100_000)

    @Test
    fun orgJsonIsTheDeviceParser() {
        assertAospOrgJson()
    }

    // ---- extlibj: the shared screen ----

    @Test
    fun theLibraryScreenRefusesDeepAndLenientInputBeforeOrgJson() {
        for (doc in listOf(deepArray, deepObject)) {
            val refused = refusedByScreen { StrictJsonScreen.parseObject(doc) }
            assertEquals(StrictJsonScreen.Reason.DEPTH, refused.reason)
        }
        assertEquals(StrictJsonScreen.Reason.SYNTAX, refusedByScreen { StrictJsonScreen.parseObject(hiddenDeep) }.reason)
        assertEquals(
            StrictJsonScreen.Reason.VALUES,
            refusedByScreen { StrictJsonScreen.parseArray("[" + "{},".repeat(StrictJsonScreen.DEFAULT_MAX_VALUES) + "{}]", 2_000_000) }.reason,
        )
        assertEquals(
            StrictJsonScreen.Reason.SIZE,
            refusedByScreen { StrictJsonScreen.parseObject("{\"a\":\"" + "x".repeat(StrictJsonScreen.DEFAULT_MAX_CHARS) + "\"}") }.reason,
        )
        assertEquals("v", StrictJsonScreen.parseObject("""{"k":"v"}""").getString("k"))
    }

    @Test
    fun safeJsonStillMapsEveryRefusalToItsOwnMessages() {
        assertEquals(SafeJson.DEPTH_MESSAGE, unsafe { SafeJson.parseArray(deepArray) }.message)
        assertEquals(SafeJson.SYNTAX_MESSAGE, unsafe { SafeJson.parseArray(hiddenDeep) }.message)
        assertEquals(
            SafeJson.VALUES_MESSAGE,
            unsafe { SafeJson.parseArray("[" + "0,".repeat(SafeJson.MAX_JSON_VALUES) + "0]") }.message,
        )
        assertEquals(
            "JSON has more than ${SafeJson.WALLET_MAX_VALUES} values",
            unsafe {
                SafeJson.parseArray(
                    "[" + "0,".repeat(SafeJson.WALLET_MAX_VALUES) + "0]",
                    maxChars = SafeJson.WALLET_MAX_BYTES,
                    maxValues = SafeJson.WALLET_MAX_VALUES,
                )
            }.message,
        )
    }

    // ---- extlibj parse sites ----

    @Test
    fun aDeepBackupEnvelopeIsCorruptNotACrash() {
        for (doc in listOf(deepArray, deepObject, hiddenDeep)) {
            try {
                BackupCodec.decryptEnvelopeDetailed(doc, "password")
                fail("expected BackupCorruptException")
            } catch (e: BackupCorruptException) {
                assertNull("refused by the screen, not by org.json", e.cause)
            }
        }
    }

    @Test
    fun payloadUtilAndCahootsRefuseDeepInput() {
        for (doc in listOf(deepObject, hiddenDeep)) {
            assertFalse(PayloadUtilGeneric.getInstance().isBackupFile(doc))
            assertFalse(Cahoots.isCahoots(doc))
            try {
                Cahoots.parse(doc)
                fail("expected a refusal")
            } catch (e: Exception) {
                assertEquals("Unrecognized #Cahoots", e.message)
            }
        }
        assertTrue(PayloadUtilGeneric.getInstance().isBackupFile("""{"payload":"x"}"""))
    }

    @Test
    fun jacksonHasANestingCap() {
        val mapper = JSONUtils.getInstance().objectMapper
        try {
            mapper.readTree("[".repeat(100_000) + "]".repeat(100_000))
            fail("expected a nesting refusal")
        } catch (e: JsonProcessingException) {
            assertTrue(e.message.orEmpty().contains("nesting", ignoreCase = true))
        }
        val shallow: JsonNode = mapper.readTree("[".repeat(60) + "]".repeat(60))
        assertTrue(shallow.isArray)
    }

    // ---- strict Gson for Dojo replies ----

    @Test
    fun strictGsonRefusesLenientDeepAndOverCountReplies() {
        assertNull(fromUntrustedJson<TxResponse>("""{'n_tx':1}"""))
        assertNull(fromUntrustedJson<TxResponse>("""{"n_tx":1} trailing"""))
        assertNull(fromUntrustedJson<TxResponse>("""{"n_tx":NaN}"""))
        assertNull(fromUntrustedJson<TxResponse>("\uFEFF{\"n_tx\":1}"))
        assertNull(fromUntrustedJson<TxResponse>(deepObject))
        assertNull(fromUntrustedJson<TxResponse>("""{"txs":[1"""))
        assertNull(fromUntrustedJson<TxResponse>("""{"n_tx":"not a number"}"""))
        val flood = "{\"txs\":[" + "{},".repeat(SafeJson.WALLET_MAX_VALUES) + "{}]}"
        assertNull(
            fromUntrustedJson<TxResponse>(flood, SafeJson.WALLET_MAX_BYTES, SafeJson.WALLET_MAX_VALUES),
        )
        val page = fromUntrustedJson<TxResponse>("""{"n_tx":3,"page":0,"n_tx_page":1,"txs":[]}""")
        assertEquals(3, page?.n_tx)
    }

    /**
     * #575: 1,000,000 bytes refused a wallet with about 2,400 unspent
     * outputs. 3,500 now parse through the /wallet caps.
     */
    @Test
    fun aWalletWithThousandsOfUnspentOutputsParsesWithinTheWalletCaps() {
        val body = walletBody(3_500)
        assertTrue("fixture must exceed the old cap: ${body.length}", body.length > 1_000_000)
        assertTrue(body.length <= SafeJson.WALLET_MAX_BYTES)
        val tree = SafeJson.parseObject(body, maxChars = SafeJson.WALLET_MAX_BYTES, maxValues = SafeJson.WALLET_MAX_VALUES)
        assertEquals(3_500, tree.getJSONArray("unspent_outputs").length())
        val wallet = fromUntrustedJson<WalletResponse>(body, SafeJson.WALLET_MAX_BYTES, SafeJson.WALLET_MAX_VALUES)
        assertNotNull(wallet)
        assertEquals(3_500, wallet!!.unspent_outputs!!.size)
        assertEquals(840_000L, wallet.info.latest_block.height)
        // The default caps still refuse it.
        assertNull(fromUntrustedJson<WalletResponse>(body))
    }

    // ---- websocket frames ----

    @Test
    fun anOversizeWebsocketMessageIsDroppedAndTheSocketClosed() {
        val socket = RecordingSocket()
        val big = "{\"op\":\"utx\",\"x\":\"" + "a".repeat(WS_MAX_FRAME_CHARS) + "\"}"
        assertNull(readDojoWsFrame(socket, big))
        assertEquals(listOf(WS_CLOSE_MESSAGE_TOO_BIG), socket.closes)
    }

    @Test
    fun aDeepOrLenientWebsocketMessageIsDroppedWithoutClosing() {
        val socket = RecordingSocket()
        val deepFrame = "[".repeat(20_000) + "]".repeat(20_000)
        assertTrue(deepFrame.length < WS_MAX_FRAME_CHARS)
        for (doc in listOf(deepFrame, hiddenDeep, "{'op':'utx'}")) {
            assertNull(readDojoWsFrame(socket, doc))
        }
        assertTrue(socket.closes.isEmpty())
        val ok = readDojoWsFrame(socket, """{"op":"utx","x":{"hash":"h"}}""")
        assertEquals("utx", ok?.getString("op"))
    }

    // ---- #578: Dojo Bay directory value count ----

    @Test
    fun aDirectoryOfTinyValuesIsRefusedBeforeATreeIsBuilt() {
        val zeros = "[" + "0,".repeat(1_000_000) + "0]"
        assertTrue(zeros.length <= 2 * 1024 * 1024)
        assertNull(DojoBayJson.parseTree(zeros))
        val objects = "[" + "{},".repeat(SafeJson.MAX_JSON_VALUES) + "{}]"
        assertNull(DojoBayJson.parseTree(objects))
        val ok: JsonElement? = DojoBayJson.parseTree("""{"nodes":[{"name":"a"},{"name":"b"}]}""")
        assertEquals(2, ok?.asJsonObject?.getAsJsonArray("nodes")?.size())
    }

    private fun walletBody(utxos: Int): String {
        val sb = StringBuilder()
        sb.append("""{"wallet":{"final_balance":1},"info":{"fees":{"2":5},"latest_block":{"height":840000,"hash":"00","time":1}},""")
        sb.append(""""addresses":[{"address":"xpub","final_balance":1,"account_index":0,"change_index":0,"n_tx":1}],"txs":[],""")
        sb.append("\"unspent_outputs\":[")
        for (i in 0 until utxos) {
            if (i > 0) sb.append(',')
            val hash = i.toString(16).padStart(64, '0')
            sb.append("""{"tx_hash":"$hash","tx_output_n":$i,"tx_version":2,"tx_locktime":0,"value":${1000 + i},""")
            sb.append(""""script":"0014${"ab".repeat(20)}","addr":"bc1q${"x".repeat(38)}","confirmations":12,""")
            sb.append(""""xpub":{"m":"zpub${"y".repeat(107)}","path":"M/0/$i"}}""")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun refusedByScreen(block: () -> Unit): StrictJsonScreen.Rejected {
        try {
            block()
        } catch (e: StrictJsonScreen.Rejected) {
            assertNull(e.cause)
            return e
        }
        fail("expected the screen to refuse")
        throw AssertionError()
    }

    private fun unsafe(block: () -> Unit): UnsafeJsonException {
        try {
            block()
        } catch (e: UnsafeJsonException) {
            assertNull(e.cause)
            return e
        }
        fail("expected UnsafeJsonException")
        throw AssertionError()
    }

    private class RecordingSocket : WebSocket {
        val closes = ArrayList<Int>()
        override fun request(): Request = Request.Builder().url("http://127.0.0.1/inv").build()
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?): Boolean {
            closes.add(code)
            return true
        }
        override fun cancel() = Unit
    }
}

/**
 * The AOSP org.json (android-all, what a device runs) keeps its members in
 * `nameValuePairs` and has the package-private helper `org.json.JSON`; the
 * unit-test jar's parser has neither. Robolectric gives classes no code
 * source, so the check is by shape.
 */
internal fun assertAospOrgJson() {
    val fields = JSONObject::class.java.declaredFields.map { it.name }
    assertTrue("org.json is not the AOSP parser: $fields", "nameValuePairs" in fields)
    Class.forName("org.json.JSON")
}
