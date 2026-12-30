package com.samourai.sentinel.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

/**
 * Pairing accepts one trailing dot on an onion host. The Tor gate has
 * to see that same host.
 */
class EndpointHostTest {

    @Test
    fun `one trailing dot is stripped and the host is lowercased`() {
        assertEquals("synthetic.onion", normalizedEndpointHost("synthetic.onion."))
        assertEquals("synthetic.onion", normalizedEndpointHost("SYNTHETIC.ONION."))
        assertEquals("synthetic.onion", normalizedEndpointHost("synthetic.onion"))
        assertEquals("dojo.example", normalizedEndpointHost("Dojo.Example."))
        // A second trailing dot stays, so this is not treated as the bare name.
        assertEquals("synthetic.onion.", normalizedEndpointHost("synthetic.onion.."))
        assertEquals(null, normalizedEndpointHost(null))
        assertEquals(null, normalizedEndpointHost(""))
        assertEquals(null, normalizedEndpointHost("   "))
    }

    @Test
    fun `a trailing dot onion is an onion and a clearnet host is not`() {
        assertTrue(endpointHostIsOnion("synthetic.onion."))
        assertTrue(endpointHostIsOnion("SYNTHETIC.ONION."))
        assertTrue(endpointHostIsOnion("synthetic.onion"))
        assertFalse(endpointHostIsOnion("synthetic.onion.."))
        assertFalse(endpointHostIsOnion("dojo.example."))
        assertFalse(endpointHostIsOnion("onion.example"))
        assertFalse(endpointHostIsOnion("notonion"))
        assertFalse(endpointHostIsOnion(null))
        assertFalse(endpointHostIsOnion(""))

        val uriHost = URI("http://synthetic.onion./v2").host
        assertEquals("synthetic.onion.", uriHost)
        assertTrue(endpointHostIsOnion(uriHost))
        assertFalse(endpointHostIsOnion(URI("http://dojo.example./v2").host))
    }
}
