package com.samourai.sentinel.electrum

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class ElectrumClientTest {

    private val sent = ByteArrayOutputStream()

    private fun client(vararg lines: String, maxLineBytes: Int = 1_000_000) =
        ElectrumClient(
            ByteArrayInputStream(lines.joinToString("") { it + "\n" }.toByteArray()),
            sent,
            maxLineBytes,
        )

    private fun sentLines() = sent.toString("UTF-8").split("\n").filter { it.isNotEmpty() }

    private fun txid(n: Int) = "%064x".format(n)

    @Test
    fun `call sends one JSON-RPC line and returns the result`() {
        val c = client("""{"jsonrpc":"2.0","id":0,"result":["Fulcrum 1.11","1.4"]}""")
        assertEquals(listOf("Fulcrum 1.11", "1.4"), c.serverVersion("Sentinel", "1.4"))
        val request = JSONObject(sentLines().single())
        assertEquals("2.0", request.getString("jsonrpc"))
        assertEquals(0, request.getInt("id"))
        assertEquals("server.version", request.getString("method"))
        assertEquals("""["Sentinel","1.4"]""", request.getJSONArray("params").toString())
        assertTrue(sent.toString("UTF-8").endsWith("\n"))
    }

    @Test
    fun `batch answered as one array in any order keeps request order`() {
        val c = client(
            """[{"jsonrpc":"2.0","id":2,"result":"c"},{"jsonrpc":"2.0","id":0,"result":"a"},""" +
                """{"jsonrpc":"2.0","id":1,"result":"b"}]"""
        )
        assertEquals(listOf("a", "b", "c"), c.batch("m", listOf(JSONArray(), JSONArray(), JSONArray())))
        assertEquals(3, JSONArray(sentLines().single()).length())
    }

    @Test
    fun `batch answered one object per line skips notifications and other ids`() {
        val c = client(
            """{"jsonrpc":"2.0","method":"blockchain.headers.subscribe","params":[{"height":1}]}""",
            "",
            """{"jsonrpc":"2.0","id":1,"result":"b"}""",
            """{"jsonrpc":"2.0","id":99,"result":"stray"}""",
            """{"jsonrpc":"2.0","id":null,"result":"null id"}""",
            """{"jsonrpc":"2.0","id":0,"result":"a"}""",
        )
        assertEquals(listOf("a", "b"), c.batch("m", listOf(JSONArray(), JSONArray())))
    }

    @Test
    fun `ids keep counting across requests`() {
        val c = client(
            """{"jsonrpc":"2.0","id":0,"result":1}""",
            """{"jsonrpc":"2.0","id":1,"result":2}""",
        )
        assertEquals(1, c.call("a"))
        assertEquals(2, c.call("b"))
    }

    @Test
    fun `null result is null`() {
        assertNull(client("""{"jsonrpc":"2.0","id":0,"result":null}""").call("m"))
    }

    @Test
    fun `empty batch sends nothing`() {
        assertEquals(emptyList<Any?>(), client().batch("m", emptyList()))
        assertEquals(0, sent.size())
    }

    @Test
    fun `rpc error carries the server message`() {
        val c = client("""{"jsonrpc":"2.0","id":0,"error":{"code":1,"message":"history too large"}}""")
        val e = assertThrows(ElectrumRpcException::class.java) { c.call("m") }
        assertEquals("history too large", e.message)
    }

    @Test
    fun `a line past the cap is too large`() {
        val c = client("""{"jsonrpc":"2.0","id":0,"result":"${"x".repeat(200)}"}""", maxLineBytes = 100)
        assertThrows(ElectrumReplyTooLarge::class.java) { c.call("m") }
    }

    @Test
    fun `closed connection is EOF`() {
        assertThrows(EOFException::class.java) { client().call("m") }
    }

    @Test
    fun `garbage is a protocol error`() {
        assertThrows(ElectrumProtocolException::class.java) { client("not json").call("m") }
        assertThrows(ElectrumProtocolException::class.java) { client("[1,2]").batch("m", listOf(JSONArray())) }
    }

    @Test
    fun `histories are parsed and txids lowercased`() {
        val upper = txid(0xAB).uppercase()
        val c = client(
            """[{"jsonrpc":"2.0","id":0,"result":[{"tx_hash":"$upper","height":800000},""" +
                """{"tx_hash":"${txid(2)}","height":0,"fee":100}]},{"jsonrpc":"2.0","id":1,"result":[]}]"""
        )
        val histories = c.scriptHashHistories(listOf("h0", "h1"))
        assertEquals(
            listOf(
                listOf(ElectrumHistoryItem(txid(0xAB), 800000), ElectrumHistoryItem(txid(2), 0)),
                emptyList(),
            ),
            histories
        )
        val params = JSONArray(sentLines().single()).getJSONObject(1).getJSONArray("params")
        assertEquals("h1", params.getString(0))
    }

    @Test
    fun `history without a txid is a protocol error`() {
        val c = client("""[{"jsonrpc":"2.0","id":0,"result":[{"tx_hash":"abc","height":1}]}]""")
        assertThrows(ElectrumProtocolException::class.java) { c.scriptHashHistories(listOf("h")) }
        val d = client("""[{"jsonrpc":"2.0","id":0,"result":{"not":"a list"}}]""")
        assertThrows(ElectrumProtocolException::class.java) { d.scriptHashHistories(listOf("h")) }
    }
}
