package com.samourai.sentinel.core

import com.samourai.sentinel.util.ImportTooLargeException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Calendar
import java.util.TimeZone
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * #782. The last error names Tor, the Dojo, or the app, and the line
 * that is shown is the line that is copied. Secrets and balances stay
 * out of both.
 */
class DojoLastErrorTest {

    private val zone = TimeZone.getTimeZone("UTC")
    private val atMillis = utc(2026, Calendar.DECEMBER, 6, 13, 25, 2)
    private val onion = "c".repeat(56) + ".onion"
    private val xpub = "xpub" + "6".repeat(100)
    private val address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val txid = "ab".repeat(32)
    private val token = "access-token-value-should-not-appear"
    private val refresh = "refresh-token-value-should-not-appear"

    @Before
    fun reset() {
        DojoReachability.reset()
        DojoReachability.forgetLastError()
    }

    @After
    fun clear() {
        DojoReachability.reset()
        DojoReachability.forgetLastError()
    }

    @Test
    fun httpStatusIsTheDojoLayerAndAKnownReasonStaysShort() {
        assertEquals(
            ClassifiedDojoFailure(DojoFailureLayer.DOJO, false, "401 (token expired)"),
            classifyDojoHttp(401, errorEnvelope = true, tokenExpired = true),
        )
        assertEquals("401 (access denied)", classifyDojoHttp(401, false, false).result)
        assertEquals("403 (access denied)", classifyDojoHttp(403, true, false).result)
        assertEquals("404 (not found)", classifyDojoHttp(404, false, false).result)
        assertEquals("429 (rate limited)", classifyDojoHttp(429, false, false).result)
        assertEquals("500 (server error)", classifyDojoHttp(500, true, false).result)
        assertEquals("200 (error response)", classifyDojoHttp(200, true, false).result)
        assertEquals("418", classifyDojoHttp(418, false, false).result)

        DojoReachability.recordHttp(
            401,
            errorEnvelope = true,
            now = atMillis,
            path = hostileFeesUrl(),
            tokenExpired = true,
        )
        val error = DojoReachability.lastError!!
        assertEquals(DojoFailureLayer.DOJO, error.layer)
        assertEquals("/v2/fees", error.path)
        val line = line(error)
        assertTrue(line, line.startsWith("Dojo: the Dojo answered and refused"))
        assertTrue(line, line.contains(" /v2/fees "))
        assertTrue(line, line.contains("401 (token expired)"))
        assertTrue(line, line.endsWith("13:25:02"))
        assertSecretsAbsent(line)
    }

    @Test
    fun transportFailuresSplitIntoTorOrTheApp() {
        val cases = listOf(
            SocketException("SOCKS: TTL expired") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketException (onion unreachable)"),
            SocketException("Malformed reply from SOCKS server") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketException (onion unreachable)"),
            SocketTimeoutException("connect timed out") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketTimeoutException (connect timeout)"),
            SocketTimeoutException("failed to connect to $onion/10.1.1.1:80") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketTimeoutException (connect timeout)"),
            SocketTimeoutException("Read timed out") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketTimeoutException (timeout)"),
            InterruptedIOException("timeout") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "InterruptedIOException (timeout)"),
            UnknownHostException("Unable to resolve host \"$onion\": No address associated with hostname") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "UnknownHostException (could not resolve the host)"),
            ConnectException("Failed to connect to $onion") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "ConnectException (connect failed)"),
            NoRouteToHostException("no route to $onion") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "NoRouteToHostException (no route)"),
            SSLHandshakeException("handshake with $onion") to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SSLHandshakeException (handshake failed)"),
            IOException("connection reset by $onion", SocketException("Connection reset")) to
                ClassifiedDojoFailure(DojoFailureLayer.TOR, false, "SocketException (connection reset)"),
            ProtocolException("Unexpected status line: $address $onion") to
                ClassifiedDojoFailure(DojoFailureLayer.APP, true, "ProtocolException (could not read the reply)"),
            EOFException("\\n not found: limit=0 content=$onion") to
                ClassifiedDojoFailure(DojoFailureLayer.APP, true, "EOFException (could not read the reply)"),
            ImportTooLargeException(1, "bytes") to
                ClassifiedDojoFailure(DojoFailureLayer.APP, true, "ImportTooLargeException (could not read the reply)"),
            SSLPeerUnverifiedException(onion) to
                ClassifiedDojoFailure(DojoFailureLayer.APP, false, "SSLPeerUnverifiedException (failed before sending)"),
            IllegalArgumentException("bad url http://$onion/fees?at=$token balance 1.5 BTC") to
                ClassifiedDojoFailure(DojoFailureLayer.APP, false, "IllegalArgumentException (failed before sending)"),
        )
        cases.forEach { (error, expected) ->
            val classified = classifyDojoThrowable(error)
            assertEquals(error.javaClass.simpleName, expected, classified)
            val shown = DojoLastErrorFormat.line(
                DojoLastError(classified.layer, classified.unreadable, hostilePath(), classified.result, atMillis),
                zone,
            )!!
            assertSecretsAbsent(shown)
            if (classified.layer == DojoFailureLayer.TOR) {
                assertTrue(shown, shown.startsWith("Tor: request never reached the Dojo"))
            } else if (classified.unreadable) {
                assertTrue(shown, shown.startsWith("App: could not read the reply"))
            } else {
                assertTrue(shown, shown.startsWith("App: failed on this device before sending"))
            }
        }
    }

    @Test
    fun aWrappedConnectFailureIsTorAndDropsTheHost() {
        val onionInCause = ConnectException("Failed to connect to /$onion:80")
        val wrapped = IOException("unexpected end of stream on $onion", onionInCause)
        val classified = classifyDojoThrowable(wrapped)
        assertEquals(DojoFailureLayer.TOR, classified.layer)
        assertEquals("ConnectException (connect failed)", classified.result)
        assertSecretsAbsent(line(DojoLastError(classified.layer, false, "/fees", classified.result, atMillis)))
    }

    @Test
    fun pathsKeepTheEndpointAndDropSecretsBalancesAndQueries() {
        assertEquals("/fees", redactDojoPath("/fees"))
        assertEquals("/v2/fees", redactDojoPath("/v2/fees"))
        assertEquals("/test/v2/wallet", redactDojoPath("/test/v2/wallet"))
        assertEquals("/xpub", redactDojoPath("/xpub"))
        assertEquals("/auth/login", redactDojoPath("/auth/login"))
        assertEquals("/auth/refresh", redactDojoPath("/auth/refresh"))
        assertEquals("/pushtx/", redactDojoPath("/pushtx/"))
        assertEquals("/xpub/\u2026/import/status", redactDojoPath("/xpub/$xpub/import/status"))
        assertEquals("/tx/\u2026/HEX", redactDojoPath("/tx/$txid/HEX"))
        assertEquals("/wallet", redactDojoPath("/wallet?active=$xpub&at=$token"))
        assertEquals("/seen", redactDojoPath("/seen?addresses=$address|$address"))
        assertEquals("/txs", redactDojoPath("/txs?active=$xpub&page=0&count=50"))
        assertEquals("/v2/fees", redactDojoPath(hostileFeesUrl()))
        assertEquals("/wallet/\u2026", redactDojoPath("/wallet/150000000"))
        assertEquals("/wallet/\u2026/\u2026", redactDojoPath("/wallet/1.25/btc"))
        assertEquals("/wallet/\u2026", redactDojoPath("/wallet/$address"))
        assertEquals("/", redactDojoPath("http://$onion"))
        assertEquals("/", redactDojoPath(null))

        val hostile = redactDojoPath(hostilePath())
        assertEquals("/v2/xpub/\u2026/import/status", hostile)
        assertSecretsAbsent(hostile)
    }

    @Test
    fun theCopyLineIsTheRedactedLine() {
        val error = DojoLastError(
            DojoFailureLayer.DOJO,
            unreadable = false,
            path = hostileFeesUrl(),
            result = "401 (token expired) $onion at=$token",
            atMillis = atMillis,
        )
        val shown = line(error)
        assertEquals(shown, DojoLastErrorFormat.line(error, zone))
        assertTrue(shown.contains("401") || shown == "Last error withheld" || shown.contains("error"))
        assertSecretsAbsent(shown)
        assertFalse(shown.contains("Exception"))
    }

    @Test
    fun aPoisonedResultCannotCarryASecret() {
        val poisoned = DojoLastError(
            DojoFailureLayer.TOR,
            false,
            "/fees",
            "SocketTimeoutException ($onion at=$token)",
            atMillis,
        )
        val shown = line(poisoned)
        assertSecretsAbsent(shown)
        assertTrue(shown.contains(" \u00b7 error \u00b7 ") || shown == "Last error withheld")
    }

    @Test
    fun streetModeStillHasNoBalanceOrAddress() {
        // The line is the same with street mode on or off. It is built
        // without balances, so the mode has nothing to hide.
        val classified = classifyDojoThrowable(
            EOFException("balance 1.253 BTC $address $xpub $onion"),
        )
        val shown = line(
            DojoLastError(
                classified.layer,
                classified.unreadable,
                "/wallet/$address/150000000/sats",
                classified.result,
                atMillis,
            ),
        )
        assertTrue(shown.startsWith("App: could not read the reply"))
        assertTrue(shown.contains("/wallet/"))
        assertSecretsAbsent(shown)
        assertFalse(shown.contains("1.253"))
        assertFalse(shown.contains("150000000"))
    }

    @Test
    fun successClearsTheErrorAndAStaleFailureDoesNotBringItBack() {
        DojoReachability.recordHttp(
            401, errorEnvelope = true, now = atMillis, path = "/fees", tokenExpired = true,
        )
        assertEquals("/fees", DojoReachability.lastError!!.path)

        DojoReachability.recordHttp(200, errorEnvelope = false, now = atMillis + 1_000, path = hostileFeesUrl())
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        assertNull(DojoReachability.lastError)

        DojoReachability.recordTransport(
            SocketException("SOCKS: TTL expired"),
            now = atMillis,
            path = "/xpub/$xpub",
        )
        assertTrue(DojoReachability.current is DojoContact.Unreachable)
        assertEquals(DojoFailureLayer.TOR, DojoReachability.lastError!!.layer)
        assertEquals("/xpub/\u2026", DojoReachability.lastError!!.path)
        val started = DojoReachability.generation
        DojoReachability.confirmReachable(now = atMillis + 2_000)
        assertNull(DojoReachability.lastError)
        DojoReachability.recordHttp(
            400, errorEnvelope = true, now = atMillis + 3_000,
            startedGeneration = started, path = "/wallet?active=$xpub",
        )
        DojoReachability.recordTransport(
            IOException("timeout $onion"),
            now = atMillis + 4_000,
            startedGeneration = started,
            path = hostilePath(),
        )
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        assertNull(DojoReachability.lastError)
    }

    @Test
    fun resetKeepsTheErrorAndANewPairingForgetsIt() {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = atMillis, path = "/fees")
        DojoReachability.reset()
        assertEquals(DojoContact.Unknown, DojoReachability.current)
        assertEquals(DojoFailureLayer.DOJO, DojoReachability.lastError!!.layer)
        assertTrue(line(DojoReachability.lastError!!).contains("500 (server error)"))

        DojoReachability.forgetLastError()
        assertNull(DojoReachability.lastError)
        assertEquals(DojoContact.Unknown, DojoReachability.current)
    }

    @Test
    fun aCanceledCallDoesNotReplaceTheLastError() {
        DojoReachability.recordHttp(500, errorEnvelope = false, now = atMillis, path = "/fees")
        DojoReachability.recordTransport(IOException("Canceled"), now = atMillis + 5, path = hostilePath())
        assertEquals("500 (server error)", DojoReachability.lastError!!.result)
        assertEquals("/fees", DojoReachability.lastError!!.path)
    }

    @Test
    fun anUnreadableBodyDoesNotRepaintReachability() {
        DojoReachability.recordHttp(200, errorEnvelope = false, now = atMillis, path = "/fees")
        DojoReachability.recordLocalFailure(
            ImportTooLargeException(8_000_000, "bytes"),
            now = atMillis + 10,
            path = "/wallet?active=$xpub",
            unreadableReply = true,
        )
        assertTrue(DojoReachability.current is DojoContact.Reachable)
        val error = DojoReachability.lastError!!
        assertEquals(DojoFailureLayer.APP, error.layer)
        assertTrue(error.unreadable)
        assertEquals("/wallet", error.path)
        val shown = line(error)
        assertTrue(shown.startsWith("App: could not read the reply"))
        assertSecretsAbsent(shown)
        assertFalse(shown.contains("8000000"))
        assertFalse(shown.contains("bytes"))
    }

    @Test
    fun anEofFailureStaysUnreachableOnTheRowAndSaysAppOnTheLine() {
        DojoReachability.recordTransport(
            EOFException("not found: $onion"),
            now = atMillis,
            path = "/fees",
        )
        val contact = DojoReachability.current as DojoContact.Unreachable
        assertEquals("io", contact.transport)
        assertEquals(DojoFailureLayer.APP, DojoReachability.lastError!!.layer)
        assertTrue(DojoReachability.lastError!!.unreadable)
    }

    @Test
    fun aVeryLongPathIsCappedWhenStored() {
        val huge = "/" + List(50_000) { "x" }.joinToString("/")
        val redacted = redactDojoPath(huge)
        assertTrue(redacted.length <= REDACTED_PATH_MAX_CHARS)
        assertTrue(redacted.endsWith("\u2026"))
        assertTrue(redacted.length < huge.length)
        assertEquals("/fees", redactDojoPath("/fees"))

        DojoReachability.recordHttp(500, errorEnvelope = false, now = atMillis, path = huge)
        val stored = DojoReachability.lastError!!.path
        assertEquals(redacted, stored)
        assertTrue(stored.length <= REDACTED_PATH_MAX_CHARS)
        assertSecretsAbsent(stored)
    }

    @Test
    fun aMalformedUrlFailsClosedToSlash() {
        assertEquals("/", redactDojoPath("http://["))
        assertEquals("/", redactDojoPath("http://[::1"))
    }

    private fun line(error: DojoLastError): String = DojoLastErrorFormat.line(error, zone)!!

    private fun hostileFeesUrl(): String =
        "http://$onion/v2/fees?at=$token&refresh_token=$refresh&active=$xpub"

    private fun hostilePath(): String =
        "http://$onion/v2/xpub/$xpub/import/status?at=$token&txid=$txid&address=$address"

    private fun assertSecretsAbsent(text: String) {
        assertFalse(text, text.contains(onion))
        assertFalse(text, text.contains(".onion"))
        assertFalse(text, text.contains(xpub))
        assertFalse(text, text.contains("xpub6"))
        assertFalse(text, text.contains(address))
        assertFalse(text, text.contains(txid))
        assertFalse(text, text.contains(token))
        assertFalse(text, text.contains(refresh))
        assertFalse(text, text.contains("at="))
        assertFalse(text, text.contains("access_token"))
        assertFalse(text, text.contains("refresh_token"))
        assertFalse(text, text.contains("?"))
        assertFalse(text, text.contains("BTC"))
        assertFalse(text, text.contains("sats"))
        assertFalse(text, text.contains("1.5"))
        assertTrue(text, lineIsSafe(text) || text == "Last error withheld")
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long {
        val cal = Calendar.getInstance(zone)
        cal.set(year, month, day, hour, minute, second)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

}
