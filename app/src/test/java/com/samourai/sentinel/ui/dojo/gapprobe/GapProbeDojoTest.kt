package com.samourai.sentinel.ui.dojo.gapprobe

import com.samourai.sentinel.api.dojoSeenQuery
import com.samourai.sentinel.data.AddressTypes
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.bitcoinj.params.TestNet3Params
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gap probe against a stub Dojo: the request shape (GET /seen,
 * `addresses` only, never `pubkey`, `active` or `new`), reply parsing,
 * and how Dojo errors map to results.
 *
 * The call is stubbed so this does not go through [com.samourai.sentinel.api.ApiService].
 * That client is gated on [com.samourai.sentinel.core.SentinelState], which
 * caches the first PrefsUtil and DojoUtility it sees, so a leftover
 * "Tor is required" from an earlier test in the suite would fail the
 * real client with ApiNotConfigured.
 */
class GapProbeDojoTest {

    private val vpub = "vpub5Y6cjg78GGuNLsaPhmYsiw4gYX3HoQiRBiSwDaBXKUafCt9bNwWQiitDk5VZ5BVxYnQdwoTyXSs2JHRPAgjAvtbBrf8ZhDYe2jWAqvZVnsc"
    private val usedAddress = "tb1qd7spv5q28348xl4myc8zmh983w5jx32cjhkn97" // 0/1

    private val recorded = mutableListOf<HttpUrl>()
    private val queued = ArrayDeque<Response>()

    private fun http(code: Int, body: String): Response = Response.Builder()
        .request(Request.Builder().url("http://127.0.0.1/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("x")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private val source = DojoSeenSource { addresses ->
        val url = "http://127.0.0.1${dojoSeenQuery(addresses)}".toHttpUrl()
        recorded += url
        if (queued.isNotEmpty()) queued.removeFirst() else seenReply(addresses, setOf(usedAddress))
    }

    private fun seenReply(asked: List<String>, used: Set<String>): Response {
        val body = asked.joinToString(",", "{", "}") { "\"$it\":${it in used}" }
        return http(200, body)
    }

    private fun probe(lookahead: Int, chunk: Int) = GapProbeRun(
        listOf(probeWindow(CHAIN_RECEIVE, 0, lookahead), probeWindow(CHAIN_CHANGE, 0, lookahead)),
        HdAddressDeriver(TestNet3Params.get(), vpub, AddressTypes.BIP84),
        source,
        chunk,
    )

    @Test
    fun `probe sends only GET seen with addresses and never pubkey`() = runBlocking {
        val result = probe(lookahead = 20, chunk = 7).run()

        assertEquals(GapProbeStatus.COMPLETE, result.status)
        assertEquals(1, result.receive.highestUsedIndex)
        assertEquals(listOf(usedAddress), result.used.map { it.address })

        // 20 per chain in chunks of 7 -> 3 + 3 requests.
        assertEquals(6, recorded.size)
        for (url in recorded) {
            assertEquals("/seen", url.encodedPath)
            assertEquals(setOf("addresses"), url.queryParameterNames)
            val line = url.toString().lowercase()
            assertFalse(line, line.contains("pubkey"))
            assertFalse(line, line.contains("active="))
            assertFalse(line, line.contains("new="))
        }
    }

    @Test
    fun `a full chunk of bech32 addresses stays under the default request line limit`() {
        val d = HdAddressDeriver(TestNet3Params.get(), vpub, AddressTypes.BIP84)
        val chunk = (1000 until 1000 + GapProbeConfig.CHUNK_SIZE).map { d.address(0, it) }
        val url = "http://h${dojoSeenQuery(chunk)}".toHttpUrl()
        val target = url.encodedPath + "?" + url.encodedQuery
        // nginx default: 8 KB request line. Leave over 1 KB for the
        // method, the access token and the protocol.
        assertTrue("request target is ${target.length} bytes", target.length < 7 * 1024)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `seen query refuses anything that is not a plain address`() {
        dojoSeenQuery(listOf("tb1qabc&pubkey=02ab"))
    }

    @Test
    fun `seen reply parsing`() {
        val parsed = parseSeenReply("""{"tb1qa":true,"2Mb":false}""")
        assertEquals(mapOf("tb1qa" to AddressActivity(true), "2Mb" to AddressActivity(false)), parsed)
        assertTrue(parseSeenReply("{}").isEmpty())
    }

    @Test(expected = GapProbeBadReply::class)
    fun `seen reply with a non-boolean is refused`() {
        parseSeenReply("""{"tb1qa":"yes"}""")
    }

    @Test(expected = GapProbeBadReply::class)
    fun `seen reply that is not an object is refused`() {
        parseSeenReply("""["tb1qa"]""")
    }

    @Test
    fun `Dojo without seen endpoint is unsupported`() = runBlocking {
        queued += http(404, "Not found")
        val result = probe(lookahead = 5, chunk = 5).run()
        assertEquals(GapProbeStatus.UNSUPPORTED, result.status)
        assertEquals(GapProbeUnsupported.Reason.NO_SEEN_ENDPOINT, (result.error as GapProbeUnsupported).reason)
        assertEquals(1, recorded.size)
    }

    @Test
    fun `bitcoind-only Dojo is unsupported`() = runBlocking {
        queued += http(400, """{"status":"error","error":"Cannot use bitcoind as an importer"}""")
        val result = probe(lookahead = 5, chunk = 5).run()
        assertEquals(GapProbeStatus.UNSUPPORTED, result.status)
        assertEquals(GapProbeUnsupported.Reason.NO_INDEXER, (result.error as GapProbeUnsupported).reason)
    }

    @Test
    fun `server error mid-way gives a partial result`() = runBlocking {
        queued += http(200, """{"$usedAddress":true}""")
        queued += http(500, """{"status":"error","error":"x"}""")
        val result = probe(lookahead = 5, chunk = 5).run()
        assertEquals(GapProbeStatus.FAILED, result.status)
        assertEquals(500, (result.error as GapProbeHttpError).code)
        assertEquals(5, result.asked)
        assertEquals(4, result.receive.unknown)
        assertEquals(1, result.receive.highestUsedIndex)
        assertTrue(result.isPartial)
    }
}
