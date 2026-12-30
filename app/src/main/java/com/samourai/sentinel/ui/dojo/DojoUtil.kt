package com.samourai.sentinel.ui.dojo

import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.TlsPolicy
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.sentinel.data.db.PayloadRecord
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.helpers.toJSON
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.koin.java.KoinJavaComponent.inject
import java.math.BigDecimal

/**
 * sentinel-android
 *
 **/

class DojoUtility {

    private var dojoPayload: DojoPairing? = null
    private var apiKey: String? = null
    private var isAuthenticated = false;
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val dbHandler: SentinelCollectionStore by inject(SentinelCollectionStore::class.java)
    private val apiService: ApiService by inject(ApiService::class.java)

    private var dojoStore: PayloadRecord

    init {
        dojoStore = dbHandler.getDojoStore()
        read()
    }

    suspend fun setDojo(pairing: String): Response {
        if (!validate(pairing)) throw Exception("Invalid payload")
        val payload = fromJSON<DojoPairing>(pairing)
                ?: throw  Exception("Invalid payload")
        this.dojoPayload = payload
        // See setDojoPayload: apiKey must track dojoPayload.
        this.apiKey = payload.pairing?.apikey
        rememberUnlockedDojo(apiKey, payload.pairing?.url)
        // The previous pairing's tokens go before the endpoint moves, as in
        // commitPairedDojo. Otherwise a request in the gap before the new
        // login answer lands carries the old Dojo's token to the imported
        // one, and a refresh there would post the old refresh token.
        prefsUtil.authorization = ""
        prefsUtil.refreshToken = ""
        prefsUtil.apiEndPoint = this.dojoPayload!!.pairing?.url
        prefsUtil.apiEndPointTor = this.dojoPayload!!.pairing?.url
        // #119 Route A: capture the declared sibling explorer (optional).
        prefsUtil.dojoExplorerUrl = payload.explorer?.url
        prefsUtil.dojoExplorerType = payload.explorer?.type
        writePayload(dojoPayload!!);
        notePairingChanged()
        return apiService.authenticateDojo(dojoPayload!!.pairing!!.apikey!!);
    }


    fun validate(payloadString: String): Boolean = validateDojoPairingPayload(payloadString)

    fun isAuthenticated(): Boolean {
        return isAuthenticated;
    }

    fun isDojoEnabled(): Boolean {
        return dojoPayload != null
    }

    suspend fun writePayload(dojoPairing: DojoPairing) = withContext(Dispatchers.IO) {
        dbHandler.getDojoStore().write(dojoPairing, true)
    }

    private fun readPayload(): DojoPairing? {
        // A lock that already dropped the key must not return the old pairing.
        // The store read throws when the session is paused, including a lock
        // that lands while this read is inside decrypt. [read] catches that
        // and drops the in-memory copy instead of crashing the coroutine.
        val paused = com.samourai.sentinel.core.access.AccessFactory.getInstance(null)
            .payloadSession.isPaused
        if (!dojoStore.file.exists()) {
            if (paused) throw com.samourai.sentinel.core.access.PayloadLockedException()
            return null
        }
        // #258: no log here. Debug builds printed the whole pairing
        // (apikey + onion URL) on every read; the data classes also
        // redact their toString() now (see DojoPairing.kt), so no
        // future log line can leak them by accident. One store read,
        // one return - the old line parsed the payload twice.
        return dbHandler.getDojoStore().read<DojoPairing>()
    }

    fun clearDojo() {
        notePairingChanged()
        // #208: deleteAll covers the primary payload AND its rotated .bak
        // (which still contains the node API key) under the writers' lock.
        CoroutineScope(Dispatchers.IO).launch {
            dojoStore.deleteAll()
        }
        dojoPayload = null
        DojoUnlockedSecrets.conceal()
        // Clear the credentials too, so a later re-pair cannot accidentally
        // authenticate against the new Dojo with the old key.
        apiKey = null
        isAuthenticated = false
        prefsUtil.authorization = ""
        prefsUtil.refreshToken = ""
        prefsUtil.apiEndPointTor = null
        prefsUtil.apiEndPoint = null
        // notePairingChanged() cleared the reported version first, but until
        // the URLs above were nulled a Dojo call sent after that clear still
        // looked current, and its answer could write a version back. With no
        // URL set no call counts as a Dojo call, so clear once more here.
        DojoReportedVersion.clear(prefsUtil)
        prefsUtil.dojoDisplayName = null
        prefsUtil.dojoDisplayFlag = null
        prefsUtil.dojoDisplayUrl = null
        // #256: jurisdiction is directory display metadata like the
        // trio above - it dies with the pairing, never rides a re-pair.
        prefsUtil.dojoDisplayJurisdiction = null
        // #250: the directory network label dies with the pairing,
        // with its snapshot siblings.
        prefsUtil.dojoDisplayNetwork = null
        // The paired Dojo's trusted signer dies with the pairing too.
        DojoBaySignerPin.clear(prefsUtil)
        prefsUtil.dojoExplorerUrl = null
        prefsUtil.dojoExplorerType = null
    }

    /**
     * Stores the tokens from an /auth/login or /auth/refresh response.
     *
     * Only access_token is guaranteed to be present: /auth/login returns both
     * tokens, but /auth/refresh returns just a new access_token and does not
     * rotate the refresh token. getString() throws on a missing key, so reading
     * refresh_token unconditionally made every /auth/refresh response fail.
     * The existing refresh token is preserved when the response omits it.
     */
    fun setAuthToken(body: String) {
        applyAuthTokens(readDojoAuthTokens(body))
    }

    /**
     * #709: [setAuthToken] for an answer that came back over the
     * network: writes only while the pairing is still the one the
     * request left under ([sentGeneration], captured before the call).
     * An unpair ([clearDojo]) or a re-pair in between bumps the
     * generation inside the same lock, and the late answer is dropped
     * instead of persisting the previous Dojo's credentials. The
     * pairing commit's own [applyAuthTokens] call stays
     * unconditional: it is the new Dojo's login, written after the
     * commit redefined the pairing.
     */
    fun setAuthTokenIfCurrent(body: String, sentGeneration: Long): Boolean =
        DojoReportedVersion.withPairingCurrent(sentGeneration) {
            applyAuthTokens(readDojoAuthTokens(body))
            true
        } ?: false


    /** Writes tokens that [readDojoAuthTokens] already extracted. */
    internal fun applyAuthTokens(tokens: DojoAuthTokens) {
        prefsUtil.authorization = tokens.accessToken
        val refreshToken = tokens.refreshToken
        if (!refreshToken.isNullOrEmpty()) {
            prefsUtil.refreshToken = refreshToken
        }
        isAuthenticated = true
    }

    fun getApiKey(): String? {
        return apiKey;
    }

    /**
     * The pairing details for the currently connected Dojo, or null if none.
     *
     * Read-only accessor for display purposes.
     *
     * NOTE: [Pairing.apikey] grants access to the node. Any UI that shows
     * it, the pairing payload, or the pairing QR sets FLAG_SECURE on its
     * own window whatever Disable Screenshots says (see
     * DojoCredentialsBottomSheet). The camera that scans a pairing QR
     * does the same for as long as that scan is on screen.
     */
    fun getPairing(): Pairing? {
        return dojoPayload?.pairing
    }

    fun read() {
        // Tests set the companion flag so this does not race a payload
        // they store on the calling thread. Production leaves it false.
        if (skipAsyncPayloadRead) return
        dojoReadScope.launch {
            when (val outcome = readDojoPayloadSafely { readPayload() }) {
                is DojoPayloadRead.Loaded -> {
                    dojoPayload = outcome.payload
                    if (dojoPayload != null) {
                        prefsUtil.apiEndPointTor = dojoPayload?.pairing?.url
                        prefsUtil.apiEndPoint = dojoPayload?.pairing?.url
                        prefsUtil.dojoExplorerUrl = dojoPayload?.explorer?.url
                        prefsUtil.dojoExplorerType = dojoPayload?.explorer?.type
                        apiKey = dojoPayload?.pairing?.apikey
                        rememberUnlockedDojo(apiKey, dojoPayload?.pairing?.url)
                        apiService.setAccessToken(prefsUtil.refreshToken)
                    }
                }
                DojoPayloadRead.Locked -> concealForIdleLock()
            }
        }
    }

    /** Drop the in-memory API key and onion. Stored prefs are read again after unlock. */
    fun concealForIdleLock() {
        dojoPayload = null
        apiKey = null
        DojoUnlockedSecrets.conceal()
    }

    fun store() {
        val payload = dojoPayload ?: return
        dojoReadScope.launch {
            try {
                writePayload(payload)
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.samourai.sentinel.core.access.PayloadLockedException) {
                // A lock landed while the pairing was being written.
                // Drop the in-memory copy. Do not retry with no key.
                concealForIdleLock()
            }
        }
    }

    fun exportDojoPayload(): String? {
        return dojoPayload?.toJSON()
    }

    fun setDojoPayload(payloadString: String) {
        if (!validate(payloadString)) throw Exception("Invalid payload")
        val payload = fromJSON<DojoPairing>(payloadString)
            ?: throw  Exception("Invalid payload")
        this.dojoPayload = payload
        rememberUnlockedDojo(payload.pairing?.apikey, payload.pairing?.url)
        // Must be kept in sync with dojoPayload. apiKey is the only credential
        // that can re-authenticate once the refresh token has also expired; if
        // it is left null here, token refresh silently no-ops and balances stop
        // loading 15 minutes after pairing.
        this.apiKey = payload.pairing?.apikey
        notePairingChanged()
    }

    /**
     * The Dojo half of committing a pairing after its /auth/login answered:
     * the payload, the old tokens cleared, the endpoints, then the version
     * that login reported.
     * The version is set last, once the endpoints name the new Dojo, so an
     * answer still in flight from the old one can't take its place.
     */
    fun commitPairedDojo(payloadString: String, url: String?, loginVersionHeader: String?) {
        setDojoPayload(payloadString)
        // The previous pairing's tokens go before the endpoint moves. Until
        // the caller writes the new login's tokens (applyAuthTokens), a
        // refresh would otherwise read the old Dojo's refresh token and
        // post it to the new endpoint.
        prefsUtil.authorization = ""
        prefsUtil.refreshToken = ""
        prefsUtil.apiEndPointTor = url
        prefsUtil.apiEndPoint = url
        DojoReportedVersion.setFromPairingLogin(prefsUtil, loginVersionHeader)
    }

    fun import(dojoPairing: JSONObject) {
        if (!validate(dojoPairing.toString())) throw Exception("Invalid payload")
        dojoPayload = fromJSON(dojoPairing.toString())
        // See setDojoPayload: apiKey must track dojoPayload.
        apiKey = dojoPayload?.pairing?.apikey
        rememberUnlockedDojo(apiKey, dojoPayload?.pairing?.url)
        notePairingChanged()
    }

    /**
     * A new pairing, or none. The last contact belonged to the previous
     * payload, and a failed XPUB's hide-from-send mark did too.
     */
    private fun notePairingChanged() {
        DojoReachability.reset()
        // #782: the last error named the previous node. Reachability
        // reset keeps that error across a Tor recovery; a new pairing
        // must not.
        DojoReachability.forgetLastError()
        PubSyncHealth.clearAll()
        // The reported version belonged to the old pairing.
        DojoReportedVersion.clear(prefsUtil)
        // Failed derivation paths belonged to the old pairing too.
        com.samourai.sentinel.ui.settings.KeyRegistrationBurst.discardFailedPaths()
    }

    companion object {
        /**
         * Tests set this before constructing [DojoUtility] so [read]
         * does not race a payload stored on the calling thread.
         * Production leaves it false, and the disk read stays on
         * [Dispatchers.Default].
         */
        internal var skipAsyncPayloadRead: Boolean = false

        internal var dojoReadScope: CoroutineScope =
            CoroutineScope(Dispatchers.Default + SupervisorJob())
    }
}

internal object DojoUnlockedSecrets {
    @Volatile var apiKey: String? = null
    @Volatile var onion: String? = null

    fun remember(apiKey: String?, onion: String?) {
        this.apiKey = apiKey
        this.onion = onion
    }

    fun conceal() {
        apiKey = null
        onion = null
    }
}

internal fun rememberUnlockedDojo(apiKey: String?, onion: String?) {
    DojoUnlockedSecrets.remember(apiKey, onion)
}

/**
 * A cleared key must not crash the background read, and must not leave
 * the previous pairing in memory.
 */
internal sealed class DojoPayloadRead {
    data class Loaded(val payload: DojoPairing?) : DojoPayloadRead()
    object Locked : DojoPayloadRead()
}

internal fun readDojoPayloadSafely(read: () -> DojoPairing?): DojoPayloadRead {
    return try {
        DojoPayloadRead.Loaded(read())
    } catch (e: CancellationException) {
        throw e
    } catch (e: com.samourai.sentinel.core.access.PayloadLockedException) {
        DojoPayloadRead.Locked
    } catch (e: Exception) {
        DojoPayloadRead.Locked
    }
}

internal fun concealDojoMemory() {
    DojoUnlockedSecrets.conceal()
    try {
        val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return
        koin.get<DojoUtility>().concealForIdleLock()
    } catch (e: Exception) {
        // No graph yet, or this process has no Dojo utility.
    }
}

/**
 * Access token and, when the body includes one, the refresh token.
 * Pulled out before any pairing setting is written.
 */
internal data class DojoAuthTokens(
    val accessToken: String,
    val refreshToken: String?,
)

/**
 * Tokens from an /auth/login or /auth/refresh body.
 *
 * Runs before settings are saved. [JSONObject.getJSONObject] throws when
 * `authorizations` is missing or not an object, and [JSONObject.getString]
 * throws when `access_token` is missing. AOSP [JSONObject.toString] returns
 * null when a value is not finite (`1e400` becomes Infinity); that null used
 * to be passed into [DojoUtility.setAuthToken] on the main thread and NPE.
 * The null check and the non-finite walk both happen here.
 */
internal fun readDojoAuthTokens(body: String): DojoAuthTokens {
    val parsed = SafeJson.parseObject(body)
    if (parsed.toString() == null) {
        throw JSONException("non-finite number")
    }
    rejectNonFinite(parsed)
    val payload = parsed.getJSONObject("authorizations")
    val access = requireTokenString(payload, "access_token")
    // refresh_token is optional (/auth/refresh omits it). A present but
    // null, empty, or non-string value is treated as absent, never "null".
    val refresh = if (payload.has("refresh_token")) {
        (payload.opt("refresh_token") as? String)?.takeIf { it.isNotBlank() }
    } else null
    return DojoAuthTokens(access, refresh)
}

private fun requireTokenString(payload: JSONObject, key: String): String {
    val value = payload.opt(key)
    if (value !is String || value.isBlank()) {
        throw JSONException("$key is not a non-empty string")
    }
    return value
}

private fun rejectNonFinite(value: Any?) {
    when (value) {
        is Double -> if (!value.isFinite()) throw JSONException("non-finite number")
        is Float -> if (!value.isFinite()) throw JSONException("non-finite number")
        is BigDecimal -> {
            if (value.abs() > BigDecimal.valueOf(Double.MAX_VALUE)) {
                throw JSONException("non-finite number")
            }
        }
        is JSONObject -> {
            val keys = value.keys()
            while (keys.hasNext()) {
                rejectNonFinite(value.get(keys.next()))
            }
        }
        is JSONArray -> {
            for (index in 0 until value.length()) {
                rejectNonFinite(value.opt(index))
            }
        }
    }
}

/**
 * #302: Gson materializes omitted [Pairing] strings as "", so a null
 * check accepts a payload that has no url or apikey. Both must be
 * non-blank, type must be dojo.api, and the URL must parse as https
 * or as an onion host (plain http to any other host is refused).
 *
 * [DojoUtility.validate] delegates here so the UI, backup import, and
 * unit tests share one implementation.
 */
internal fun validateDojoPairingPayload(payloadString: String): Boolean {
    return try {
        val payload = fromJSON<DojoPairing>(payloadString) ?: return false
        val pairing = payload.pairing ?: return false
        if (pairing.type != "dojo.api") return false
        if (pairing.apikey.isNullOrBlank()) return false
        isAcceptableDojoPairingUrl(pairing.url)
    } catch (ex: Exception) {
        false
    }
}

/**
 * True when [raw] is an absolute http(s) URL whose host is an onion
 * service, or any https URL. Plain http to a clearnet host, IP, or
 * unparseable string is false. The host check is the parsed host
 * ([TlsPolicy.shouldRelax]), never a substring search.
 */
internal fun isAcceptableDojoPairingUrl(raw: String?): Boolean {
    if (raw.isNullOrBlank()) return false
    val parsed = raw.toHttpUrlOrNull() ?: return false
    if (TlsPolicy.shouldRelax(parsed.host.trimEnd('.'))) return true
    return parsed.scheme == "https"
}
