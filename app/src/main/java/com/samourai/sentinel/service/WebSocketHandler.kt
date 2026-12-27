package com.samourai.sentinel.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.endpointHostIsOnion
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PayloadIoDecision
import com.samourai.sentinel.core.access.payloadIoDecision
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.helpers.fromUntrustedJson
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.collectionDetails.CollectionDetailsActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.wallet.util.XPUB
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import com.samourai.sentinel.util.PaymentNotifications
import com.samourai.sentinel.util.paymentNotificationTarget
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okio.ByteString
import org.json.JSONException
import org.json.JSONObject
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

class WebSocketHandler : WebSocketListener() {

    enum class Status {
        CONNECTED,
        DISCONNECTED,
    }

    private enum class SocketState { IDLE, CONNECTING, CONNECTED }

    private val context: Context by inject(Context::class.java)
    private val apiService: ApiService by inject(ApiService::class.java)
    private val monetaryUtil: MonetaryUtil by inject(MonetaryUtil::class.java)
    private val inboundRefreshes: InboundCollectionRefreshCoordinator
            by inject(InboundCollectionRefreshCoordinator::class.java)
    private val collectionRepo: CollectionRepository
            by inject(CollectionRepository::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val reconnectPolicy = ReconnectPolicy()
    private val torResetFloorMs = 5_000L
    private var lastTorState: EnumTorState? = null
    private var lastTorOnResetMs = 0L
    private val jwtReauthPending = AtomicBoolean(false)

    /**
     * Serializes every socket lifecycle transition: connect attempts, terminal
     * callbacks, teardown. OkHttp delivers callbacks on its own threads, so all
     * reads/writes of [socket], [socketState] and [reconnectJob] hold this mutex.
     */
    private val socketMutex = Any()
    private var socket: WebSocket? = null
    private var socketState = SocketState.IDLE

    /**
     * Final handshake URL, after OkHttp has rewritten ws/wss to http/https.
     * Subscribe frames are sent only when this still matches the paired Dojo.
     */
    @Volatile private var acceptedOrigin: okhttp3.HttpUrl? = null
    private var reconnectJob: Job? = null

    @Volatile private var mainJob = SupervisorJob()
    @Volatile private var webSocketScope = CoroutineScope(Dispatchers.IO) + mainJob
    @Volatile private var socketStatus = Status.DISCONNECTED

    init {
        webSocketScope.launch(Dispatchers.Main) {
            SentinelTorManager.getTorStateLiveData().observeForever {
                // QA round 1 (PR #45): the LiveData emits bursts of state
                // objects during bootstrap; acting on every ON emission
                // produced 19 connect attempts in 20s. Only act on real
                // transitions, and rate-limit teardowns of healthy sockets.
                val prev = lastTorState
                lastTorState = it.state
                if (prev == it.state) return@observeForever
                when (it.state) {
                    EnumTorState.ON -> {
                        // #135: ON is published at boot=5; acting here fired
                        // the socket at boot=14 through a proxy-less client
                        // (38 UHE, capture 1010-133246, all pre-T100). Wait
                        // for full bootstrap + SOCKS listener, then connect
                        // once under the same 5 s floor as before.
                        ensureScope().launch {
                            // #135 instrumentation: the fresh-launch capture
                            // showed this await returning ~58 s after readiness
                            // (expected <=250 ms). Log both ends so the next
                            // capture names the delay mechanism with data.
                            val ready = SentinelTorManager.awaitTorReady()
                            Timber.i("tor-on await completed: ready=$ready")
                            if (ready) {
                                val now = System.currentTimeMillis()
                                if (now - lastTorOnResetMs >= torResetFloorMs) {
                                    lastTorOnResetMs = now
                                    resetAndReconnect(reason = "tor-ready")
                                } else if (synchronized(socketMutex) { socketState }
                                        == SocketState.IDLE) {
                                    scheduleReconnect()
                                }
                            }
                        }
                    }
                    EnumTorState.OFF -> closeAndStop()
                    else -> Unit
                }
            }
        }
        registerNetworkGate()
    }

    /**
     * One immediate attempt when the network comes back, no retry churn while
     * it's gone. The backoff timer alone would otherwise take up to its full
     * delay to notice a restored connection.
     */
    private fun registerNetworkGate() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    reconnectPolicy.reset()
                    // If Tor died while offline (long airplane), nothing in
                    // the background restarts it - HomeActivity only starts
                    // Tor in the foreground. Without this, every reconnect
                    // attempt hits the tor gate forever (#41: recovery must
                    // work without app restart / foregrounding).
                    val apiEndPoint = try {
                        apiService.getAPIUrl()?.toHttpUrl()
                    } catch (er: ApiService.ApiNotConfigured) {
                        null
                    } catch (er: IllegalArgumentException) {
                        null
                    }
                    val torGateRequired = SentinelState.isTorRequired() ||
                            endpointHostIsOnion(apiEndPoint?.host)
                    if (torGateRequired &&
                        SentinelTorManager.getTorState().state == EnumTorState.OFF
                    ) {
                        Timber.i("Network restored but Tor is OFF; starting Tor")
                        SentinelTorManager.start()
                    }
                    connect(reason = "net-available")
                }

                override fun onLost(network: Network) {
                    // Only stop the retry timer; a live socket dies on its own
                    // if its path is really gone (a wifi->cell switch must not
                    // kill a healthy socket).
                    synchronized(socketMutex) {
                        reconnectJob?.cancel()
                        reconnectJob = null
                    }
                }
            })
        } catch (e: Exception) {
            Timber.w(e, "Network gate unavailable; backoff still applies")
        }
    }

    fun connect(reason: String = "external"): Job? {
        val apiEndPoint = try {
            apiService.getAPIUrl()?.toHttpUrl()
        } catch (er: ApiService.ApiNotConfigured) {
            return null
        } catch (er: IllegalArgumentException) {
            // toHttpUrl() puts the rejected string in the exception message.
            // Log a fixed line only, with no endpoint and no token.
            reportUnusableEndpoint()
            return null
        } ?: return null

        // An .onion endpoint is only reachable through the Tor proxy. Without
        // this gate, attempts made while Tor is OFF resolved the onion host
        // via system DNS (instant UnknownHostException) and fed the retry
        // loop (#41). #135: ON alone is NOT enough - it is published at
        // boot=5, before the SOCKS listener exists, and the proxy-less
        // client resolves .onion via system DNS again. Defer until
        // boot=100 AND proxy != null.
        val torGateRequired = SentinelState.isTorRequired() ||
                endpointHostIsOnion(apiEndPoint.host)
        // #693: snapshot state and proxy once, then let buildClient
        // take its own snapshot when it attaches the SOCKS proxy.
        val torState = SentinelTorManager.getTorState()
        val torReady = torState.state == EnumTorState.ON &&
                torState.progressIndicator == 100 &&
                SentinelTorManager.getProxy() != null
        if (torGateRequired && !torReady) {
            // QA rounds 2-3 (PR #45): this block was silent, which made
            // "Tor never restarted in background" indistinguishable from
            // "nothing attempted". Log every deferral.
            Timber.i("Connect deferred by tor gate (reason=$reason, " +
                    "state=${torState.state}, boot=${torState.progressIndicator})")
            return null
        }

        synchronized(socketMutex) {
            if (socketState != SocketState.IDLE) {
                Timber.d("connect() ignored, socketState=$socketState")
                return null
            }
            // A fresh attempt supersedes any pending timer.
            reconnectJob?.cancel()
            reconnectJob = null
            socketState = SocketState.CONNECTING
            acceptedOrigin = null
        }

        Timber.i("OnConnect(reason=$reason)")

        // The socket URL is built from this endpoint, so comparing the
        // two here cannot fail and cannot see a redirect. The origin
        // check is in onOpen, against the final response URL.
        val webSocketEndPoint = dojoPushSocketUrl(apiEndPoint)

        val client = try {
            ApiService.buildClient(
                apiService = null,
                url = apiService.getAPIUrl(),
                excludeApiKey = true,
                excludeAuthenticator = true,
                authToken = prefsUtil.authorization)
                .newBuilder()
                // A handshake redirect must not be followed. The subscribe
                // frame is sent only after onOpen accepts the final URL.
                .followRedirects(false)
                .followSslRedirects(false)
                // Without pings, an airplane-mode kill leaves a CONNECTED
                // zombie that never fails and never reconnects (QA round 1,
                // legs 2-3). 30s ping bounds detection at ~60-90s.
                .pingInterval(30, TimeUnit.SECONDS)
                .build()
        } catch (e: ApiService.ApiNotConfigured) {
            // #125: this file already arms the class correctly at :126 and :158, but the
            // second getAPIUrl (:198, as buildClient's arg) sat behind an Exception-only
            // wall. Verified callers of connect(): the launch at :286 on webSocketScope
            // (Dispatchers.IO + bare SupervisorJob, :235-245, no CEH) and the direct call
            // at :137 behind the Exception wall at :150. Process death on a reconnect
            // tick. Mirror :158's degrade exactly.
            Timber.e(e, "Websocket connect aborted: no API endpoint configured")
            synchronized(socketMutex) { socketState = SocketState.IDLE }
            return null
        } catch (e: Exception) {
            Timber.e(e)
            synchronized(socketMutex) { socketState = SocketState.IDLE }
            return null
        }

        return ensureScope().launch {
            try {
                val request = Request.Builder()
                    .url(webSocketEndPoint)
                    .build()
                synchronized(socketMutex) {
                    socket = client.newWebSocket(request, this@WebSocketHandler)
                }
            } catch (e: Exception) {
                Timber.e(e)
                synchronized(socketMutex) { socketState = SocketState.IDLE }
                scheduleReconnect()
            }
        }
    }

    /**
     * dispose() cancels the scope, but Koin keeps this singleton alive and
     * JobScheduler (WebSocketService.onStopJob returns true) restarts it later.
     * Revive the scope instead of silently dropping reconnects forever.
     */
    private fun ensureScope(): CoroutineScope {
        if (!mainJob.isActive) {
            synchronized(socketMutex) {
                if (!mainJob.isActive) {
                    mainJob = SupervisorJob()
                    webSocketScope = CoroutineScope(Dispatchers.IO) + mainJob
                }
            }
        }
        return webSocketScope
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        // Dojo sends text frames only. A binary message is dropped unread;
        // one over the cap also closes the socket (see [readDojoWsFrame]).
        if (bytes.size > WS_MAX_FRAME_CHARS) {
            Timber.w("websocket binary message over the cap (%d bytes), closing", bytes.size)
            webSocket.close(WS_CLOSE_MESSAGE_TOO_BIG, null)
        }
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        Timber.i("onClosed")
        onTerminal(webSocket)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        Timber.i("onFailure ${t.message}")
        Timber.e(t)
        onTerminal(webSocket)
    }

    /**
     * Single funnel for both terminal callbacks. A reconnect is scheduled
     * only for the current socket: previously every parallel socket's
     * onClosed called connect() directly, which is how duplicates stacked
     * into the 4-socket subscription pattern (#41).
     */
    private fun onTerminal(webSocket: WebSocket) {
        val isCurrent = synchronized(socketMutex) {
            if (webSocket !== socket) return
            socketState = SocketState.IDLE
            acceptedOrigin = null
            true
        }
        if (!isCurrent) return
        socketStatus = Status.DISCONNECTED
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        val delayMs = reconnectPolicy.nextDelayMs()
        Timber.i("Scheduling websocket reconnect in ${delayMs}ms")
        val scope = ensureScope()
        synchronized(socketMutex) {
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(delayMs)
                connect(reason = "backoff")
            }
        }
    }

    /**
     * Tear down the current socket and reconnect immediately, bypassing
     * backoff. For state transitions that guarantee a fresh attempt is
     * warranted (Tor circuit up, re-auth completed).
     */
    private fun resetAndReconnect(reason: String) {
        synchronized(socketMutex) {
            reconnectJob?.cancel()
            reconnectJob = null
            socket?.cancel()
            socket = null
            socketState = SocketState.IDLE
            acceptedOrigin = null
        }
        socketStatus = Status.DISCONNECTED
        reconnectPolicy.reset()
        connect(reason)
    }

    /**
     * Tear down the current socket and stop retrying entirely until an
     * external trigger (Tor back up, network back, UI connect) re-arms us.
     */
    private fun closeAndStop() {
        synchronized(socketMutex) {
            reconnectJob?.cancel()
            reconnectJob = null
            socket?.cancel()
            socket = null
            socketState = SocketState.IDLE
            acceptedOrigin = null
        }
        socketStatus = Status.DISCONNECTED
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val payload = readDojoWsFrame(webSocket, text) ?: return
        if (text.contains("Invalid JSON Web Token")) {
            // QA round 2 (PR #45): Dojo replies with one error frame PER
            // subscription, and every frame spawned its own auth+reset —
            // 15 reconnects in one second. Coalesce to one re-auth cycle,
            // and only reset if the offending socket is still the live one.
            if (!jwtReauthPending.compareAndSet(false, true)) return
            apiService.authenticateDojo().invokeOnCompletion { throwable ->
                jwtReauthPending.set(false)
                if (throwable != null) {
                    // Auth itself failed (offline / bad key): take the bounded
                    // backoff path instead of a hard-reset loop.
                    scheduleReconnect()
                    return@invokeOnCompletion
                }
                val stillLive = synchronized(socketMutex) { webSocket === socket }
                if (stillLive) {
                    // Stale credentials, not a network problem: reset the
                    // backoff and reconnect once fresh auth lands.
                    resetAndReconnect(reason = "jwt-refresh")
                }
            }
            return
        }
        if (payload.has("op") && payload.getString("op") == "utx") {
            showTxNotification(payload)
        }
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        val isCurrent = synchronized(socketMutex) { webSocket === socket }
        if (!isCurrent) {
            Timber.w("onOpen for superseded socket, cancelling it")
            webSocket.cancel()
            return
        }
        // response.request is the request that produced this response,
        // which is the post-redirect URL when a redirect was followed.
        // webSocket.request() stays the URL we first asked for.
        val finalUrl = response.request.url
        if (!pushOriginMatches(finalUrl)) {
            reportPushMismatch()
            socketStatus = Status.DISCONNECTED
            webSocket.cancel()
            return
        }
        val stillCurrent = synchronized(socketMutex) {
            if (webSocket !== socket) {
                false
            } else {
                acceptedOrigin = finalUrl
                socketState = SocketState.CONNECTED
                true
            }
        }
        if (!stillCurrent) {
            webSocket.cancel()
            return
        }
        reconnectPolicy.reset()
        socketStatus = Status.CONNECTED
        val blocks = subscribeBlocks(webSocket)
        if (blocks == SubscribeResult.MISMATCH) return
        if (subscribeNewTx(webSocket) == SubscribeResult.SENT) {
            DojoPushNotices.clear()
        }
    }

    private enum class SubscribeResult { SENT, MISMATCH, FAILED }

    /**
     * Read the token before the origin check. A re-pair clears the token
     * before it moves the endpoint, so a frame that passes the check was
     * not given a newer pairing's token. A miss does not send the frame:
     * the body would still carry watched addresses to the wrong origin.
     */
    private fun sendDojoPush(
        webSocket: WebSocket,
        op: String,
        address: String?,
        logName: String,
    ): SubscribeResult {
        val token = prefsUtil.authorization
        val origin = acceptedOrigin
        val matches = origin != null && pushOriginMatches(origin)
        if (!matches) {
            reportPushMismatch()
            webSocket.cancel()
            return SubscribeResult.MISMATCH
        }
        val payload = dojoPushFrame(
            op = op,
            address = address,
            token = token,
            dojoEnabled = SentinelState.isDojoEnabled(),
            originMatches = true,
        )
        return try {
            val item = webSocket.send(payload.toString())
            Timber.d("$logName status:$item op:$op")
            SubscribeResult.SENT
        } catch (er: Exception) {
            Timber.e(er)
            SubscribeResult.FAILED
        }
    }

    private fun subscribeNewTx(webSocket: WebSocket): SubscribeResult {
        for (pubKeyCollection in collectionRepo.collectionsSnapshot()) {
            for (pub in pubKeyCollection.pubs) {
                val result = sendDojoPush(webSocket, "addr_sub", pub.pubKey, "SubscribeTx")
                if (result != SubscribeResult.SENT) return result
            }
        }
        return SubscribeResult.SENT
    }

    private fun subscribeBlocks(webSocket: WebSocket): SubscribeResult {
        return sendDojoPush(webSocket, "blocks_sub", null, "SubscribeBlocks")
    }

    /**
     * [finalUrl] is the handshake's final request URL (http or https),
     * against the endpoint configured now. Unparseable or missing
     * configuration fails closed.
     */
    private fun pushOriginMatches(finalUrl: okhttp3.HttpUrl): Boolean {
        val configured = try {
            apiService.getAPIUrl()?.toHttpUrl()
        } catch (e: ApiService.ApiNotConfigured) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: return false
        return dojoPushOriginMatches(configured, finalUrl)
    }

    private fun reportPushMismatch() {
        if (DojoPushNotices.reportMismatch()) {
            Timber.w(DojoPushNotices.LOG)
        }
    }

    private fun reportUnusableEndpoint() {
        synchronized(socketMutex) {
            if (socketState == SocketState.IDLE) {
                socketStatus = Status.DISCONNECTED
            }
        }
        if (DojoPushNotices.reportMismatch()) {
            Timber.w("Dojo push connection: stored endpoint is not usable")
        }
    }

    fun refreshSubscription() {
        val currentSocket = synchronized(socketMutex) { socket }
        if (currentSocket != null) {
            subscribeNewTx(currentSocket)
        } else {
            if (socketState == SocketState.IDLE) {
                connect()
            }
        }
    }

    private fun showTxNotification(payload: JSONObject) {
        try {
            val tx = fromUntrustedJson<Tx>(payload.getString("x"), maxChars = WS_MAX_FRAME_CHARS) ?: return

            var amount = 0L

            tx.inputs.forEach {
                if (it.prev_out != null)
                    it.prev_out.value.let { value ->
                        amount -= value
                    }
            }
            tx.out.forEach {
                amount += it.value
            }

            // #730: the collections this payment touches, named before
            // the notification is posted, so the tap target below and
            // the refresh request read one and the same snapshot.
            // xpub.m is the wallet key. Dojo also routes a
            // standalone-address payment by prev_out.addr and out.addr
            // when no xpub is present, and those collections are stored
            // under that address. Dropping the address left them with
            // no refresh and a Home tap.
            // #870: Dojo sends plain xpub/tpub in xpub.m, while we store
            // BIP84/BIP49 accounts as zpub/vpub/ypub/upub. Both sides are
            // compared in their canonical plain form; the stored pubKey
            // itself is left untouched.
            val keys = mutableSetOf<String>()
            fun addKey(value: String?) {
                if (!value.isNullOrBlank()) keys.add(canonicalDojoPushKey(value))
            }
            tx.inputs.forEach { input ->
                addKey(input.prev_out?.xpub?.m)
                addKey(input.prev_out?.addr)
            }
            tx.out.forEach { output ->
                addKey(output.xpub?.m)
                addKey(output.addr)
            }
            val matchingCollectionIds = collectionRepo.collectionsSnapshot()
                .mapNotNull { collection ->
                    collection.id.takeIf {
                        collection.pubs.any { pub -> canonicalDojoPushKey(pub.pubKey) in keys }
                    }
                }
            // #844: the refresh is not conditional on the received-payment
            // notification. It runs for every collection the transaction
            // touches, input or output side: a self spend or an internal
            // transfer nets negative on the fee, and the old early return
            // left their used receive addresses offered until a manual
            // refresh. The amount gate below now gates only the notification.
            // One request per affected collection, even when several of its
            // pubs appear in the transaction. The application-lived
            // coordinator performs the authoritative fetch and coalesces any
            // further hints that arrive while that fetch is running.
            // #787: do not read or write payloads after the idle lock has
            // cleared the key. Unlock runs the refresh that was waiting.
            val session = AccessFactory.getInstance(null).payloadSession
            if (payloadIoDecision(session.isPaused) == PayloadIoDecision.WAIT_FOR_UNLOCK) {
                session.noteRefreshPending()
            } else {
                inboundRefreshes.request(matchingCollectionIds)
            }

            //Don't send notification when it's an outgoing tx
            if (amount <= 0)
                return

            // #730: the tap opens the affected collection when the
            // payment is received into exactly one; Home when it is
            // received into several or none could be named - never a
            // guess between collections. Only the collection id rides
            // the intent; no address, transaction or key ever does.
            val tapTarget = paymentNotificationTarget(matchingCollectionIds)

            // Not posted while Hide as Tasks is on: the system prints the
            // app name above every notification. The refresh above has already run.
            PaymentNotifications.post(
                context = context,
                id = tx.locktime,
                formattedAmount = "${monetaryUtil.formatToBtc(amount)} BTC",
                streetMode = prefsUtil.streetMode == true,
                hideAsTasks = prefsUtil.hideAsTasks == true,
                contentIntent = {
                    // The request code varies with the target:
                    // PendingIntent matching reads the intent's
                    // component, not its extras, so a shared code would
                    // rewrite the tap of every still-showing payment
                    // notification.
                    val open = if (tapTarget != null) {
                        Intent(context, CollectionDetailsActivity::class.java)
                            .putExtra("collection", tapTarget)
                    } else {
                        Intent(context, HomeActivity::class.java)
                    }
                    PendingIntent.getActivity(
                        context, tapTarget?.hashCode() ?: 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                },
            )
        } catch (e: Exception) {
            Timber.e(e)
        }
    }

    fun dispose() {
        synchronized(socketMutex) {
            reconnectJob?.cancel()
            reconnectJob = null
            socket?.cancel()
            socket = null
            socketState = SocketState.IDLE
            acceptedOrigin = null
        }
        socketStatus = Status.DISCONNECTED
        if (mainJob.isActive) {
            mainJob.cancel("Dispose")
        }
    }
}

/**
 * #575: largest websocket message read. A Dojo `utx` frame carries one
 * transaction, so this is the `/tx` body cap ([SafeJson.TX_MAX_BYTES]).
 */
internal const val WS_MAX_FRAME_CHARS = SafeJson.TX_MAX_BYTES

/** RFC 6455 close code 1009: message too big to process. */
internal const val WS_CLOSE_MESSAGE_TOO_BIG = 1009

/**
 * #575: one Dojo frame, or null. OkHttp assembles a whole message
 * before either onMessage runs and has no setting to cap it, so this
 * is the first point app code can refuse one. A message over
 * [WS_MAX_FRAME_CHARS] is dropped before it is scanned or parsed, and the
 * socket is closed with 1009 (message too big) so a server cannot keep
 * sending them; the reconnect policy then applies. A frame within the
 * cap goes through [SafeJson] (iterative pre-scan, depth and value
 * caps). Only [JSONException] is caught: no runCatching, which would
 * also swallow an [Error].
 */
internal fun readDojoWsFrame(webSocket: WebSocket, text: String): JSONObject? {
    if (text.length > WS_MAX_FRAME_CHARS) {
        Timber.w("websocket message over the cap (%d chars), closing", text.length)
        webSocket.close(WS_CLOSE_MESSAGE_TOO_BIG, null)
        return null
    }
    return try {
        SafeJson.parseObject(text, maxChars = WS_MAX_FRAME_CHARS)
    } catch (e: JSONException) {
        Timber.e("Non-JSON websocket message, dropping (%s)", e.javaClass.simpleName)
        null
    }
}

/**
 * #870: canonical form of a key or address named by a Dojo `utx` push,
 * used only to match the push against our collections.
 *
 * A SLIP-132 extended public key (ypub/zpub, or testnet upub/vpub) is
 * re-serialized with the plain version bytes of its network (xpub on
 * mainnet, tpub on testnet). Dojo converts zpub/ypub/vpub/upub to plain
 * xpub/tpub and pushes that form in `xpub.m`. Plain xpub/tpub are already
 * that form and are left unchanged. Only a value of 111 or 112 characters
 * that starts with zpub, ypub, vpub or upub is decoded, so an oversized
 * push field never reaches the quadratic Base58 decoder. A bech32 address
 * (bc1, tb1, bcrt1) is lowercased, since bech32 is case-insensitive.
 * Anything else, including base58 addresses and values that do not decode
 * as an extended key, is returned unchanged, so base58 stays
 * case-sensitive and a malformed value never throws.
 */
internal fun canonicalDojoPushKey(value: String): String {
    val lower = value.lowercase(Locale.ROOT)
    if (BECH32_PREFIXES.any { lower.startsWith(it) }) return lower
    // A serialized extended key is 78 bytes plus a 4-byte checksum, which
    // is 111 or 112 Base58 characters. bitcoinj decodes Base58 in quadratic
    // time, so an oversized push field must not reach XPUB.decode().
    // Plain xpub/tpub are already the form Dojo pushes, so only the
    // SLIP-132 serializations zpub/ypub/vpub/upub are re-serialized.
    if (value.length !in EXTENDED_KEY_LENGTHS) return value
    if (SLIP132_PREFIXES.none { value.startsWith(it) }) return value
    return try {
        val key = XPUB(value)
        key.decode()
        val plainVersion = if (key.isTestnet) XPUB.MAGIC_TPUB else XPUB.MAGIC_XPUB
        XPUB.makeXPUB(
            plainVersion,
            key.depth,
            key.fingerprint,
            key.child,
            key.chain,
            key.pubkey,
        ) ?: value
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        value
    }
}

private val BECH32_PREFIXES = listOf("bc1", "tb1", "bcrt1")
private val SLIP132_PREFIXES = listOf("zpub", "ypub", "vpub", "upub")
private val EXTENDED_KEY_LENGTHS = 111..112
