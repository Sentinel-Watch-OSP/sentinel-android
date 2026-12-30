package com.samourai.sentinel.service

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/**
 * Dojo push socket URL for the configured API endpoint.
 *
 * OkHttp's [HttpUrl] accepts only http and https, and it writes a port
 * only when that port is not the default for the scheme. We append
 * `inv` on that builder, then swap the scheme prefix to `ws` or `wss`.
 * [okhttp3.Request.Builder.url] swaps those prefixes back to http and
 * https before it connects, and it keeps the port, so a non-default
 * Dojo port is the port the socket uses. A missing port, or the scheme
 * default, stays omitted, which is how the socket URL looked before.
 *
 * User info, query, and fragment are dropped so a credential cannot
 * ride along on the URL. There is no fallback that fills in port 80
 * or 443 when the API URL named a different port.
 */
internal fun dojoPushSocketUrl(api: HttpUrl): String {
    val withInv = api.newBuilder()
        .username("")
        .password("")
        .query(null)
        .fragment(null)
        .addPathSegment("inv")
        .build()
    val asHttp = withInv.toString()
    return when (withInv.scheme) {
        "https" -> "wss:" + asHttp.removePrefix("https:")
        "http" -> "ws:" + asHttp.removePrefix("http:")
        else -> asHttp
    }
}

internal fun dojoPushSocketUrl(apiUrl: String): String? {
    val parsed = apiUrl.toHttpUrlOrNull() ?: return null
    return dojoPushSocketUrl(parsed)
}

/**
 * [socketUrl] as an http(s) URL. OkHttp performs the same ws/wss to
 * http/https rewrite before connecting, so origin checks use this form.
 * Null when the string is not a ws, wss, http, or https URL.
 */
internal fun dojoPushComparableUrl(socketUrl: String): HttpUrl? {
    val httpForm = when {
        socketUrl.startsWith("wss:", ignoreCase = true) -> "https:" + socketUrl.substring(4)
        socketUrl.startsWith("ws:", ignoreCase = true) -> "http:" + socketUrl.substring(3)
        socketUrl.startsWith("https:", ignoreCase = true) -> socketUrl
        socketUrl.startsWith("http:", ignoreCase = true) -> socketUrl
        else -> return null
    }
    return httpForm.toHttpUrlOrNull()
}

/**
 * True when [target] is the same scheme, host, and effective port as
 * [configured]. Default ports compare equal to an omitted port.
 * `ws` is compared as `http` and `wss` as `https`, because that is the
 * rewrite the client applies before the connection is opened.
 */
internal fun dojoPushOriginMatches(configured: HttpUrl, target: HttpUrl): Boolean =
    configured.scheme.equals(target.scheme, ignoreCase = true) &&
        configured.host.equals(target.host, ignoreCase = true) &&
        configured.port == target.port

internal fun dojoPushOriginMatches(configured: HttpUrl, socketUrl: String): Boolean {
    val target = dojoPushComparableUrl(socketUrl) ?: return false
    return dojoPushOriginMatches(configured, target)
}

internal fun dojoPushOriginMatches(configuredUrl: String?, socketUrl: String): Boolean {
    val configured = configuredUrl?.toHttpUrlOrNull() ?: return false
    return dojoPushOriginMatches(configured, socketUrl)
}

internal fun dojoPushOriginMatches(configuredUrl: String?, target: HttpUrl): Boolean {
    val configured = configuredUrl?.toHttpUrlOrNull() ?: return false
    return dojoPushOriginMatches(configured, target)
}

/**
 * One Dojo push subscribe frame. The `at` field is the Dojo token, and
 * it is written only when Dojo is enabled, [originMatches] is true, and
 * [token] is non-blank. A mismatch yields a frame with no token.
 */
internal fun dojoPushFrame(
    op: String,
    address: String?,
    token: String?,
    dojoEnabled: Boolean,
    originMatches: Boolean,
): JSONObject {
    val body = JSONObject()
    body.put("op", op)
    if (!address.isNullOrEmpty()) {
        body.put("addr", address)
    }
    if (dojoEnabled && originMatches && !token.isNullOrBlank()) {
        body.put("at", token)
    }
    return body
}
