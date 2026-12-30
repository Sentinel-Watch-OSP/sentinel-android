package com.samourai.sentinel.api

/**
 * Host form shared by pairing and the Tor gate.
 *
 * Pairing accepts an onion with one trailing dot (`synthetic.onion.`).
 * Strip that one dot, then lowercase, so a later `.onion` check sees
 * the same host. A second trailing dot is left in place.
 */
internal fun normalizedEndpointHost(host: String?): String? {
    if (host.isNullOrBlank()) return null
    val stripped = if (host.endsWith('.')) host.dropLast(1) else host
    return stripped.lowercase()
}

/** True when [host] is an onion name after [normalizedEndpointHost]. */
internal fun endpointHostIsOnion(host: String?): Boolean {
    val name = normalizedEndpointHost(host) ?: return false
    return name.endsWith(".onion")
}
