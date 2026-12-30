package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.dojoErrorEnvelope
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * One derivation path the registration burst can send.
 *
 * [pubKey] is an xpub. [toString] leaves it out so a log of this value
 * cannot print it. Nothing here is written to disk.
 */
internal data class DerivationPathRef(val pubKey: String, val purpose: String) {
    override fun toString(): String = "DerivationPathRef(purpose=$purpose)"
}

/**
 * Where a failed registration stopped.
 *
 * [DOJO] means the node answered and did not accept the path.
 * [TRANSPORT] means the call threw before any HTTP answer (the request
 * never reached Dojo, or the answer never came back).
 * [NOT_SENT] means we did not put the request on the wire (pairing or
 * Tor was not ready, or the path could not be built).
 */
internal enum class RegistrationLayer {
    DOJO,
    TRANSPORT,
    NOT_SENT,
}

internal data class PathFailure(
    val layer: RegistrationLayer,
    val httpCode: Int?,
)

/**
 * Outcome of one POST /xpub. [httpCode] is set only when Dojo answered.
 * The body is not kept.
 */
internal data class RegistrationOutcome(
    val accepted: Boolean,
    val layer: RegistrationLayer? = null,
    val httpCode: Int? = null,
)

/**
 * Dojo's POST /xpub accepts a path with HTTP 2xx and `{"status":"ok"}`
 * ([HttpServer.sendOk]). Anything else that came back as HTTP is a Dojo
 * rejection. sendError defaults to 400. This route has no 429 of its
 * own. A 429, if a proxy in front of Dojo ever sent one, is still just
 * a rejection we can name. We do not pause: the partial pairings we
 * looked at were 400 rejections and calls that never arrived, and a
 * pause would not have changed either.
 */
internal fun classifyXpubRegistration(code: Int, body: String?): RegistrationOutcome {
    if (code in 200..299 && xpubStatusOk(body)) {
        return RegistrationOutcome(accepted = true)
    }
    return RegistrationOutcome(
        accepted = false,
        layer = RegistrationLayer.DOJO,
        httpCode = code,
    )
}

internal fun xpubStatusOk(body: String?): Boolean {
    if (body.isNullOrBlank()) return false
    val head = body.trimStart().take(80)
    if (dojoErrorEnvelope(head)) return false
    return head.contains("\"status\":\"ok\"") || head.contains("\"status\": \"ok\"")
}

/**
 * A throw from the call itself. Cancellation still propagates.
 * JVM [Error]s are not accepted here, so they are not swallowed.
 */
internal fun classifyXpubFailure(error: Exception): RegistrationOutcome {
    if (error is CancellationException) throw error
    val layer = if (error is IOException) RegistrationLayer.TRANSPORT else RegistrationLayer.NOT_SENT
    return RegistrationOutcome(accepted = false, layer = layer)
}

/**
 * Short layer line for a retry that failed again. Counts and an HTTP
 * status only. No response body, path, token, or address.
 */
internal fun retryFailureNote(failures: Collection<PathFailure>): String {
    if (failures.isEmpty()) return ""
    val parts = mutableListOf<String>()
    val dojo = failures.filter { it.layer == RegistrationLayer.DOJO }
    val transport = failures.count { it.layer == RegistrationLayer.TRANSPORT }
    val notSent = failures.count { it.layer == RegistrationLayer.NOT_SENT }
    if (dojo.isNotEmpty()) {
        val codes = dojo.mapNotNull { it.httpCode }.distinct()
        val rejected = "Dojo rejected ${dojo.size}"
        parts += if (codes.size == 1) "$rejected (HTTP ${codes.first()})" else rejected
    }
    if (transport > 0) {
        parts += "$transport did not reach Dojo"
    }
    if (notSent > 0) {
        parts += if (notSent == 1) "1 was not sent" else "$notSent were not sent"
    }
    return parts.joinToString(", ")
}

/**
 * #843: the registration-eligibility rule, shared by the Network
 * screen's burst, its retry's still-present set, and the backup
 * import's registration loop.
 *
 * A loose address ([AddressTypes.ADDRESS]) is not a derivation path and
 * can never register through POST /xpub - it is left out instead of
 * being sent and reported as a permanent failure. An xpub that decodes
 * to a different network than [appIsTestnet] cannot register on this
 * network's Dojo, so it is left out the same way - out of the count
 * rather than counted as a rejected path. A key that fails to decode
 * stays in: it is sent and can surface as a real failure rather than
 * disappearing silently.
 */
internal fun registrationPathFor(pub: PubKeyModel, appIsTestnet: Boolean): DerivationPathRef? {
    if (pub.type == AddressTypes.ADDRESS) return null
    val purpose = "bip${pub.getPurpose()}"
    return try {
        val decoded = XPUB(pub.pubKey)
        decoded.decode()
        if (decoded.isTestnet() == appIsTestnet) {
            DerivationPathRef(pub.pubKey, purpose)
        } else {
            null
        }
    } catch (_: Exception) {
        DerivationPathRef(pub.pubKey, purpose)
    }
}
