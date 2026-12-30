package com.samourai.sentinel.service

import com.samourai.sentinel.api.TokenAuthenticator
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.isAcceptableDojoPairingUrl
import com.samourai.sentinel.ui.dojo.validateDojoPairingPayload
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #809. The push socket must use the same host and port as the
 * configured Dojo, and the Dojo token stays off a socket whose origin
 * does not match. Hosts here are synthetic.
 */
class DojoPushUrlTest {

    @After
    fun clearNotice() {
        DojoPushNotices.clear()
    }

    @Test
    fun `custom port is kept for onion http and clearnet https`() {
        assertSocket(
            "http://synthetic.onion:8080/v2",
            "ws://synthetic.onion:8080/v2/inv",
        )
        assertSocket(
            "https://dojo.example:8443/v2",
            "wss://dojo.example:8443/v2/inv",
        )
        assertSocket(
            "https://synthetic.onion:8443/test/v2",
            "wss://synthetic.onion:8443/test/v2/inv",
        )
        assertSocket(
            "http://dojo.example:8080/v2",
            "ws://dojo.example:8080/v2/inv",
        )
    }

    @Test
    fun `absent or default port is omitted`() {
        assertSocket("http://synthetic.onion/v2", "ws://synthetic.onion/v2/inv")
        assertSocket("http://synthetic.onion:80/v2", "ws://synthetic.onion/v2/inv")
        assertSocket("https://dojo.example/v2", "wss://dojo.example/v2/inv")
        assertSocket("https://dojo.example:443/v2", "wss://dojo.example/v2/inv")
        assertSocket("https://synthetic.onion", "wss://synthetic.onion/inv")
        assertSocket("http://dojo.example", "ws://dojo.example/inv")
        for (socket in listOf(
            dojoPushSocketUrl("https://dojo.example/v2")!!,
            dojoPushSocketUrl("https://dojo.example:443/v2")!!,
            dojoPushSocketUrl("http://synthetic.onion/v2")!!,
            dojoPushSocketUrl("http://synthetic.onion:80/v2")!!,
        )) {
            assertFalse(socket, socket.contains(":443"))
            assertFalse(socket, socket.contains(":80"))
        }
    }

    @Test
    fun `path prefix gets inv once without a doubled slash`() {
        assertSocket(
            "https://dojo.example/node/v2",
            "wss://dojo.example/node/v2/inv",
        )
        assertSocket(
            "http://synthetic.onion:8080/test/v2/",
            "ws://synthetic.onion:8080/test/v2/inv",
        )
        assertSocket(
            "https://dojo.example/v2/",
            "wss://dojo.example/v2/inv",
        )
        assertSocket("http://synthetic.onion:8080/", "ws://synthetic.onion:8080/inv")
        val socket = dojoPushSocketUrl("http://synthetic.onion:8080/test/v2/")!!
        assertFalse(socket.contains("//inv"))
        assertFalse(socket.contains("/inv/inv"))
        assertEquals("/test/v2/inv", dojoPushComparableUrl(socket)!!.encodedPath)
    }

    @Test
    fun `user info and query are not copied onto the socket`() {
        val socket = dojoPushSocketUrl(
            "https://user:synthetic-secret@dojo.example/v2?at=synthetic-query",
        )!!
        assertEquals("wss://dojo.example/v2/inv", socket)
        val comparable = dojoPushComparableUrl(socket)!!
        assertEquals("", comparable.username)
        assertEquals("", comparable.password)
        assertNull(comparable.query)
        assertTrue(dojoPushOriginMatches("https://dojo.example/v2", socket))
    }

    @Test
    fun `ipv6 keeps a custom port and brackets`() {
        assertSocket(
            "https://[2001:db8::1]:8443/v2",
            "wss://[2001:db8::1]:8443/v2/inv",
        )
        assertSocket(
            "http://[2001:db8::1]/v2",
            "ws://[2001:db8::1]/v2/inv",
        )
    }

    @Test
    fun `pairing payload with a custom port agrees on host and port`() {
        val onion = "http://synthetic.onion:8080/test/v2"
        val clearnet = "https://dojo.example:8443/node/v2"
        for (url in listOf(onion, clearnet)) {
            val raw = """{"pairing":{"type":"dojo.api","apikey":"synthetic-apikey","url":"$url"}}"""
            assertTrue(validateDojoPairingPayload(raw))
            val rest = fromJSON<DojoPairing>(raw)!!.pairing!!.url!!
            assertEquals(url, rest)
            val socket = dojoPushSocketUrl(rest)!!
            val restUrl = rest.toHttpUrl()
            val socketUrl = dojoPushComparableUrl(socket)!!
            assertEquals(restUrl.host, socketUrl.host)
            assertEquals(restUrl.port, socketUrl.port)
            assertEquals(restUrl.scheme, socketUrl.scheme)
        }
        assertTrue(isAcceptableDojoPairingUrl(onion))
        assertTrue(isAcceptableDojoPairingUrl(clearnet))
        assertTrue(isAcceptableDojoPairingUrl("https://dojo.example:443/v2"))
        assertFalse(isAcceptableDojoPairingUrl("http://dojo.example:8080/v2"))
    }

    @Test
    fun `origin match follows scheme host and effective port`() {
        assertTrue(
            dojoPushOriginMatches(
                "http://synthetic.onion:8080/v2",
                "ws://synthetic.onion:8080/test/v2/inv",
            ),
        )
        assertTrue(
            dojoPushOriginMatches(
                "https://dojo.example/v2",
                "wss://dojo.example/v2/inv",
            ),
        )
        assertTrue(
            dojoPushOriginMatches(
                "https://Dojo.Example:443/v2",
                "wss://dojo.example/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "http://synthetic.onion:8080/v2",
                "ws://synthetic.onion/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "https://dojo.example:8443/v2",
                "wss://dojo.example/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "https://dojo.example/v2",
                "ws://dojo.example/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "http://synthetic.onion:8080/v2",
                "ws://other.example:8080/v2/inv",
            ),
        )
        assertFalse(dojoPushOriginMatches(null as String?, "wss://dojo.example/v2/inv"))
        assertFalse(dojoPushOriginMatches("https://dojo.example/v2", "not a url"))
        assertFalse(dojoPushOriginMatches("", "wss://dojo.example/inv"))
    }

    @Test
    fun `origin match agrees with the Dojo credential gate`() {
        val samples = listOf(
            "http://dojo.example:8080/v2" to "http://dojo.example:8080/tx",
            "https://dojo.example/v2" to "https://dojo.example:443/wallet",
            "http://synthetic.onion:8080/v2" to "http://synthetic.onion:9090/",
            "https://dojo.example/v2" to "http://dojo.example/v2",
            "https://Dojo.Example/v2" to "https://dojo.example/x",
        )
        for ((configured, target) in samples) {
            val left = configured.toHttpUrl()
            val right = target.toHttpUrl()
            assertEquals(
                TokenAuthenticator.isDojoTarget(configured, right),
                dojoPushOriginMatches(left, right),
            )
        }
    }

    @Test
    fun `token is omitted when the socket origin does not match`() {
        val token = "synthetic-push-token"
        val api = "http://synthetic.onion:8080/v2".toHttpUrl()
        val droppedPort = "ws://synthetic.onion/v2/inv"
        assertFalse(dojoPushOriginMatches(api, droppedPort))
        val withheld = dojoPushFrame(
            op = "addr_sub",
            address = "addr-synthetic",
            token = token,
            dojoEnabled = true,
            originMatches = false,
        )
        assertFalse(withheld.has("at"))
        assertFalse(withheld.toString().contains(token))
        assertEquals("addr-synthetic", withheld.getString("addr"))

        val matched = dojoPushFrame(
            op = "addr_sub",
            address = "addr-synthetic",
            token = token,
            dojoEnabled = true,
            originMatches = true,
        )
        assertEquals(token, matched.getString("at"))

        val disabled = dojoPushFrame(
            op = "blocks_sub",
            address = null,
            token = token,
            dojoEnabled = false,
            originMatches = true,
        )
        assertFalse(disabled.has("at"))

        val blank = dojoPushFrame(
            op = "blocks_sub",
            address = null,
            token = "  ",
            dojoEnabled = true,
            originMatches = true,
        )
        assertFalse(blank.has("at"))
    }

    @Test
    fun `mismatch notice is one fixed lead and does not repeat`() {
        assertTrue(DojoPushNotices.LEAD.contains("Dojo push connection"))
        assertTrue(DojoPushNotices.LOG.contains("Dojo push connection"))
        for (text in listOf(DojoPushNotices.LEAD, DojoPushNotices.LOG)) {
            assertFalse(text.contains("http"))
            assertFalse(text.contains("://"))
            assertFalse(text.contains(".onion"))
            assertFalse(text.contains("xpub"))
            assertFalse(text.contains("synthetic"))
        }
        val seen = mutableListOf<String?>()
        val listener: (String?) -> Unit = { seen.add(it) }
        DojoPushNotices.addListener(listener)
        try {
            assertTrue(DojoPushNotices.reportMismatch())
            assertFalse(DojoPushNotices.reportMismatch())
            assertEquals(listOf(null, DojoPushNotices.LEAD), seen)
            DojoPushNotices.clear()
            assertNull(seen.last())
            assertNull(DojoPushNotices.current)
            assertTrue(DojoPushNotices.reportMismatch())
            assertEquals(DojoPushNotices.LEAD, seen.last())
        } finally {
            DojoPushNotices.removeListener(listener)
            DojoPushNotices.clear()
        }
    }

    private fun assertSocket(api: String, expected: String) {
        val socket = dojoPushSocketUrl(api)
        assertEquals(expected, socket)
        val apiUrl = api.toHttpUrl()
        val comparable = dojoPushComparableUrl(socket!!)!!
        assertEquals(apiUrl.host, comparable.host)
        assertEquals(apiUrl.port, comparable.port)
        assertEquals(apiUrl.scheme, comparable.scheme)
        assertTrue(dojoPushOriginMatches(apiUrl, socket))
        assertTrue(comparable.encodedPath.endsWith("/inv"))
        assertFalse(comparable.encodedPath.contains("//"))
        assertFalse(socket.contains("//inv"))
    }

}
