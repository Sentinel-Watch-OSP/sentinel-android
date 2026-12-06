package com.samourai.sentinel.electrum

import com.samourai.sentinel.api.TlsPolicy
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.dojo.TorIsolatedSocks
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager

/** Electrum connections go through Tor only, and Tor is not ready. */
class ElectrumTorNotReady : IOException("Tor is not connected")

/**
 * Opens Electrum connections. Through Tor only, whatever the server: an
 * Electrum server sees every address it is asked about, so it must never see
 * the phone's own IP address alongside them. Each connection gets its own Tor
 * circuit ([TorIsolatedSocks]), so a scan is not linked to the app's other
 * traffic by circuit.
 *
 * TLS follows [TlsPolicy]: an onion server's certificate is not checked (the
 * onion address already authenticates the server); any other server gets full
 * certificate and host name verification.
 */
object ElectrumConnector {

    /** Building a circuit to an onion service can be slow; a dead one fails here. */
    private const val CONNECT_TIMEOUT_MILLIS = 45_000

    /** A large batch can take a while to come back over Tor. */
    private const val READ_TIMEOUT_MILLIS = 120_000

    fun open(endpoint: ElectrumEndpoint): ElectrumClient {
        if (!SentinelTorManager.isTorReady()) throw ElectrumTorNotReady()
        val proxy = SentinelTorManager.getProxy() ?: throw ElectrumTorNotReady()
        val raw = TorIsolatedSocks.fromProxy(proxy).socketFactory.createSocket()
        try {
            // Set before connect so a SOCKS handshake that stalls also times out.
            raw.soTimeout = READ_TIMEOUT_MILLIS
            raw.connect(
                InetSocketAddress.createUnresolved(endpoint.host, endpoint.port),
                CONNECT_TIMEOUT_MILLIS
            )
            val socket = if (endpoint.tls) startTls(raw, endpoint) else raw
            return ElectrumClient(socket.getInputStream(), socket.getOutputStream())
        } catch (e: Exception) {
            try {
                raw.close()
            } catch (_: IOException) {
            }
            throw e
        }
    }

    private fun startTls(raw: Socket, endpoint: ElectrumEndpoint): Socket {
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(TlsPolicy.OnionScopedTrustManager()), null)
        val ssl = context.socketFactory.createSocket(raw, endpoint.host, endpoint.port, true) as SSLSocket
        ssl.soTimeout = READ_TIMEOUT_MILLIS
        ssl.startHandshake()
        if (!TlsPolicy.hostnameVerifier.verify(endpoint.host, ssl.session)) {
            ssl.close()
            throw SSLPeerUnverifiedException("Electrum server certificate does not match ${endpoint.host}")
        }
        return ssl
    }
}
