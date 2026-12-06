package com.samourai.sentinel.electrum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElectrumEndpointTest {

    private val onion = "abcdefghijklmnopqrstuvwxyz234567abcdefghijklmnopqrstuvwx.onion"

    @Test
    fun `scheme forms`() {
        assertEquals(ElectrumEndpoint(onion, 50001, false), ElectrumEndpoint.parse("tcp://$onion:50001"))
        assertEquals(ElectrumEndpoint(onion, 50002, true), ElectrumEndpoint.parse("ssl://$onion:50002"))
        assertEquals(ElectrumEndpoint(onion, 443, true), ElectrumEndpoint.parse("tls://$onion:443"))
    }

    @Test
    fun `electrum server strings`() {
        assertEquals(ElectrumEndpoint("example.com", 50001, false), ElectrumEndpoint.parse("example.com:50001:t"))
        assertEquals(ElectrumEndpoint("example.com", 50002, true), ElectrumEndpoint.parse("example.com:50002:s"))
        assertNull(ElectrumEndpoint.parse("example.com:50002:x"))
        assertNull(ElectrumEndpoint.parse("ssl://example.com:50002:s"))
    }

    @Test
    fun `missing scheme is tcp and missing port is the protocol default`() {
        assertEquals(ElectrumEndpoint("example.com", 50001, false), ElectrumEndpoint.parse("example.com"))
        assertEquals(ElectrumEndpoint("example.com", 1234, false), ElectrumEndpoint.parse("example.com:1234"))
        assertEquals(ElectrumEndpoint("example.com", 50002, true), ElectrumEndpoint.parse("ssl://example.com"))
        assertEquals(ElectrumEndpoint("example.com", 50001, false), ElectrumEndpoint.parse("tcp://example.com"))
    }

    @Test
    fun `case and surrounding space and a trailing slash are tolerated`() {
        assertEquals(ElectrumEndpoint("example.com", 50002, true), ElectrumEndpoint.parse("  SSL://Example.COM:50002/ "))
    }

    @Test
    fun `rejects what is not a server`() {
        listOf(
            null, "", "   ", "http://example.com:50001", "tcp://example.com:0", "tcp://example.com:65536",
            "tcp://example.com:port", "tcp://example.com:50001/path", "tcp://user@example.com:50001",
            "tcp://[::1]:50001", "exa mple.com", "-example.com", "example-.com", "a:b:c:d", "tcp://",
            "example..com",
        ).forEach { assertNull("$it", ElectrumEndpoint.parse(it)) }
    }

    @Test
    fun `canonical text parses back to the same endpoint`() {
        val endpoint = ElectrumEndpoint(onion, 50002, true)
        assertEquals("ssl://$onion:50002", endpoint.toString())
        assertEquals(endpoint, ElectrumEndpoint.parse(endpoint.toString()))
        assertEquals("tcp://example.com:50001", ElectrumEndpoint("example.com", 50001, false).toString())
    }

    @Test
    fun `onion detection`() {
        assertTrue(ElectrumEndpoint(onion, 50001, false).isOnion)
        assertFalse(ElectrumEndpoint("example.com", 50001, false).isOnion)
    }
}
