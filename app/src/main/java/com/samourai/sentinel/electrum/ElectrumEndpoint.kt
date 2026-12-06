package com.samourai.sentinel.electrum

/**
 * An Electrum server: host, port, and whether the connection is TLS.
 *
 * [parse] accepts the forms operators publish and wallets show:
 * `tcp://host:port`, `ssl://host:port` (or `tls://`), Electrum's own
 * `host:port:t` / `host:port:s`, and a bare `host:port` or `host`, which mean
 * plain TCP. A missing port is the protocol's default, 50001 for TCP and 50002
 * for TLS.
 */
data class ElectrumEndpoint(val host: String, val port: Int, val tls: Boolean) {

    val isOnion: Boolean
        get() = host.endsWith(".onion")

    /** The canonical text, as stored and shown: `tcp://host:port` or `ssl://host:port`. */
    override fun toString(): String = "${if (tls) "ssl" else "tcp"}://$host:$port"

    companion object {
        const val DEFAULT_TCP_PORT = 50001
        const val DEFAULT_TLS_PORT = 50002

        private val HOST = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")

        /** Null for anything that is not one of the forms above. */
        fun parse(text: String?): ElectrumEndpoint? {
            var rest = text?.trim()?.lowercase() ?: return null
            if (rest.isEmpty() || rest.any { it.isWhitespace() }) return null

            var tls: Boolean? = null
            val scheme = rest.substringBefore("://", missingDelimiterValue = "")
            if (rest.contains("://")) {
                tls = when (scheme) {
                    "tcp" -> false
                    "ssl", "tls" -> true
                    else -> return null
                }
                rest = rest.substringAfter("://")
            }
            rest = rest.removeSuffix("/")
            if (rest.contains('/') || rest.contains('@') || rest.contains('[')) return null

            val parts = rest.split(':')
            if (parts.size > 3) return null
            if (parts.size == 3) {
                // Electrum's server string: host:port:t or host:port:s.
                if (tls != null) return null
                tls = when (parts[2]) {
                    "t" -> false
                    "s" -> true
                    else -> return null
                }
            }
            val useTls = tls ?: false
            val host = parts[0]
            if (!HOST.matches(host) || host.length > 255) return null
            val port = if (parts.size >= 2) {
                parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else {
                if (useTls) DEFAULT_TLS_PORT else DEFAULT_TCP_PORT
            }
            return ElectrumEndpoint(host, port, useTls)
        }
    }
}
