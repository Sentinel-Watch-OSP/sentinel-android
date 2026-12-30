package com.samourai.sentinel.tor

import android.app.Application
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoRecoveryGate
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import io.matthewnelson.kmp.file.resolve
import io.matthewnelson.kmp.tor.resource.noexec.tor.ResourceLoaderTorNoExec
import io.matthewnelson.kmp.tor.runtime.RuntimeEvent
import io.matthewnelson.kmp.tor.runtime.Action.Companion.startDaemonAsync
import io.matthewnelson.kmp.tor.runtime.Action.Companion.stopDaemonAsync
import io.matthewnelson.kmp.tor.runtime.TorRuntime
import io.matthewnelson.kmp.tor.runtime.core.OnEvent
import io.matthewnelson.kmp.tor.runtime.core.TorEvent
import io.matthewnelson.kmp.tor.runtime.core.config.IntervalUnit
import io.matthewnelson.kmp.tor.runtime.core.config.TorOption
import io.matthewnelson.kmp.tor.runtime.core.ctrl.TorCmd
import io.matthewnelson.kmp.tor.runtime.core.util.executeAsync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import timber.log.Timber

/**
 * kmp-tor 2.x wrapper. Frozen public surface (all call sites unchanged):
 * setUp / start / stop / newIdentity / getTorState / getTorStateLiveData / getProxy.
 * #135 adds isTorReady()/awaitTorReady() - additive only, no existing call
 * site changes shape.
 * #161 adds getNewNymNoticeLiveData()/ackNewNymNotice() - additive only,
 * NEWNYM feedback routing; no existing call site changes shape.
 * #648 adds isTorLive()/awaitTorLive()/getLivenessPhaseLiveData() and the
 * foreground verification; newIdentity() now runs through the ROTATING
 * phase. Additive for callers: isTorReady() keeps its meaning.
 *
 * What kmp-tor 2.6.0 exposes for the check (verified against the bundled
 * runtime-core jar): TorCmd.Signal.Active (SIGNAL ACTIVE, which wakes a
 * dormant client and cancels the DormantClientTimeout clock),
 * TorCmd.Signal.NewNym, and TorCmd.Info.Get(vararg keywords) returning
 * Map<String, String> (GETINFO). The liveness check asks
 * "status/circuit-established" ("1" or "0"). There is no typed circuit
 * list API in the wrapper, so per-circuit "circuit-status" is not read.
 * When the GETINFO reply is missing or throws, the check falls back to
 * SOCKS accept plus SIGNAL ACTIVE and ends as "circuit unknown".
 */
object SentinelTorManager {

    private const val TAG = "SentinelTorManager"
    private const val CIRCUIT_ESTABLISHED_KEY = "status/circuit-established"

    /** Debug builds only: logcat tag for Tor's own notice and warning lines. */
    internal const val TOR_LOG_TAG = "TorDaemon"

    // ---- #11/#172 watchdog: tiered zero-progress stall recovery ----
    private const val CHEAP_RESTART_MS = 15_000L    // tier 1: restart, data dirs KEPT
    private const val WIPE_STALL_MS = 35_000L       // tier 2: TOTAL stall budget, then wipe
    private const val MAX_RECOVERIES = 2            // counts wipes only - cheap restarts are free
    private const val STOP_DEADLINE_MS = 15_000L    // wedged daemon must die within this
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var lastBootstrapProgressAt = 0L
    @Volatile private var recoveries = 0
    @Volatile private var cheapRestartUsed = false  // #172: once per stall episode
    @Volatile private var stopInFlight = false      // #164: one owning stop launch at a time
    @Volatile private var watchdogJob: Job? = null

    // ---- #648: liveness verification (foreground resume) and Renew ----
    private const val RESUME_VERIFY_MIN_BACKGROUND_MS = 20_000L
    private const val VERIFY_MAX_MS = 60_000L           // hard bound: the gate never sticks
    private const val SIGNAL_TIMEOUT_MS = 8_000L
    private const val QUERY_TIMEOUT_MS = 3_000L
    /** Replaces the daemon-backed check in tests. Null in production. */
    @Volatile
    internal var verifierOverride: (suspend () -> TorLivenessVerifier.Report)? = null
    @Volatile private var verifyJob: Job? = null
    @Volatile private var rotationJob: Job? = null
    @Volatile private var internalRestart = false       // restart in progress: no OFF flicker
    private val liveness: TorLivenessGate get() = TorLiveness.gate
    private val renewEscalation = TorRenewEscalation(clock = { SystemClock.elapsedRealtime() })
    private val rotation = TorRotation(
        gate = TorLiveness.gate,
        escalation = renewEscalation,
        sendNewNym = { sendNewNymBounded() },
        circuitEstablished = { queryCircuitEstablished() },
        onPhaseChanged = { publishLivenessPhase() },
    )
    private val livenessPhaseLive = MutableLiveData(TorLivenessPhase.LIVE)
    @Volatile private var lastPublishedPhase = TorLivenessPhase.LIVE

    init {
        // A transport failure after Renew's settle asks for one cheap restart.
        // The dispatched snapshot can lag behind current when notifySeq is
        // not atomic with the callback (#779). Always read current, so a
        // stale Unreachable cannot start a cheap restart after a newer
        // Reachable has already landed.
        DojoReachability.subscribe(::onDojoReachability)
    }

    /**
     * [snapshot] is ignored: [DojoReachability.current] is authoritative.
     * Tests hand a stale snapshot to pin that this path still reads current.
     */
    internal fun onDojoReachability(@Suppress("UNUSED_PARAMETER") snapshot: DojoContact) {
        if (renewEscalation.onContact(DojoReachability.current)) {
            debugLiveness("renew escalation: transport failure after settle, cheap restart")
            restartForRecovery("renew-stale-onion")
        }
    }

    /** Tests arm the post-Renew watch without a real NEWNYM. */
    @VisibleForTesting
    internal fun armRenewEscalation() {
        renewEscalation.arm()
    }

    @VisibleForTesting
    internal fun disarmRenewEscalation() {
        renewEscalation.disarm()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var appContext: Application? = null
    @Volatile private var runtime: TorRuntime? = null
    @Volatile private var proxy: Proxy? = null

    /**
     * Bumps whenever the SOCKS endpoint changes, including a clear at
     * the start of a new session. The port string can come back the
     * same after a restart; the epoch is what tells a probe that the
     * Proxy it captured is from the previous daemon. LiveData only
     * wakes observers — they re-read [socksGeneration] so a coalesced
     * post still sees the latest epoch.
     */
    @Volatile private var socksEpoch: Int = 0
    private val socksEpochLive = MutableLiveData(0)

    private val torStateLiveDataPrivate = MutableLiveData(makeState(EnumTorState.OFF, 0))

    // #161: NEWNYM outcome stream - tor's verbatim notice (success or
    // rate-limit advisory) or the local failure literal. A listening
    // screen renders it on the themed snackbar; with no active listener
    // the emitter falls back to the framework toast. Null is the ack.
    private val newNymNoticePrivate = MutableLiveData<String?>(null)

    fun getTorStateLiveData(): LiveData<TorState> = torStateLiveDataPrivate

    /** #161: consuming screen acks so a config-change re-subscribe replays nothing. */
    fun getNewNymNoticeLiveData(): LiveData<String?> = newNymNoticePrivate

    fun ackNewNymNotice() {
        newNymNoticePrivate.value = null
    }

    @Synchronized
    fun setUp(app: Application) {
        if (runtime != null) return // idempotent: bottom sheets re-call setUp
        Timber.i("setUp() building runtime")
        appContext = app

        val env = TorRuntime.Environment.Builder(
            app.getDir("tor", Application.MODE_PRIVATE),
            app.getDir("tor_cache", Application.MODE_PRIVATE),
            ResourceLoaderTorNoExec::getOrCreate,
        )

        runtime = TorRuntime.Builder(env) {

            // kmp-tor contract: register an ERROR observer or it rethrows
            observerStatic(RuntimeEvent.ERROR) { t ->
                Timber.e(t, "kmp-tor error")
            }

            observerStatic(RuntimeEvent.STATE, OnEvent.Executor.Immediate) { s ->
                val st = when {
                    s.daemon.isOn -> EnumTorState.ON
                    s.daemon.isStarting -> EnumTorState.STARTING
                    s.daemon.isStopping -> EnumTorState.STOPPING
                    else -> EnumTorState.OFF
                }
                Timber.i("state -> $st boot=${s.daemon.bootstrap.toInt()}")
                // #648: our own restart already published STARTING; the
                // stop half must not flash OFF (red) in between.
                if (internalRestart &&
                    (st == EnumTorState.OFF || st == EnumTorState.STOPPING)
                ) return@observerStatic
                publish(st, s.daemon.bootstrap.toInt())
            }

            // Debug builds only: Tor's own log at notice level and above
            // (NOTICE, WARN) goes to logcat under TOR_LOG_TAG, so a slow
            // bootstrap or onion connection can be read from a capture
            // (#581). Each line goes through TorLogMasking, which masks
            // relay fingerprints, IP addresses, listener ports and file
            // paths, then applies the app-wide LogRedaction rules (onion
            // hosts, xpubs, txids), on top of Tor's own SafeLogging
            // scrubbing. Release builds register nothing here: no extra
            // Tor event subscription, no new log lines.
            if (BuildConfig.DEBUG) {
                required(TorEvent.WARN)
                observerStatic(TorEvent.NOTICE, OnEvent.Executor.Immediate) { line ->
                    Timber.tag(TOR_LOG_TAG).i(TorLogMasking.mask(line))
                }
                observerStatic(TorEvent.WARN, OnEvent.Executor.Immediate) { line ->
                    Timber.tag(TOR_LOG_TAG).w(TorLogMasking.mask(line))
                }
            }

            observerStatic(RuntimeEvent.LISTENERS, OnEvent.Executor.Immediate) { l ->
                val next = l.socks.firstOrNull()?.let { s ->
                    // #135: timestamp t(socks-ready) so captures can prove
                    // readiness instead of inferring it.
                    Timber.i("socks ready ${s.address.value}:${s.port.value}")
                    Proxy(
                        Proxy.Type.SOCKS,
                        InetSocketAddress(s.address.value, s.port.value),
                    )
                }
                setProxy(next)
            }

            config { environment ->
                TorOption.__SocksPort.configure { auto() }
                TorOption.ConnectionPadding.configure { disable() }
                TorOption.ReducedConnectionPadding.configure(true)
                TorOption.DormantClientTimeout.configure(10, IntervalUnit.MINUTES)
                TorOption.DormantCanceledByStartup.configure(true)
                TorOption.ClientOnionAuthDir.configure(
                    directory = environment.workDirectory
                        .resolve("auth_private_files"),
                )
            }
        }

        // Route tor's NEWNYM reply to the #161 single feedback surface.
        // Rate-limit notices arrive verbatim (tor's own text); the 1.x
        // library's kmp_tor_newnym_* res strings no longer exist, so
        // success uses a local literal. emitNewNymNotice renders it on
        // the themed snackbar when a screen is listening, else the
        // framework toast - the notice is never lost.
        with(RuntimeEvent.EXECUTE.CMD) {
            runtime?.observeSignalNewNym(TAG, OnEvent.Executor.Main) { notice ->
                emitNewNymNotice(notice ?: "New Tor identity")
            }
        }
    }

    /**
     * Observes each user-directed [start]. The Community Dojos tests
     * use this to count Turn on Tor starts. Null in production.
     */
    @Volatile
    internal var onManualStart: (() -> Unit)? = null

    /**
     * Observes an actual [restartForRecovery]. Tests use this to prove
     * a cancelled resume check never restarts Tor. Null in production.
     */
    @Volatile
    internal var onRecoveryRestart: (() -> Unit)? = null

    /** Public entry: user-directed start. Resets the retry budget + episode state. */
    fun start() {
        onManualStart?.invoke()
        Timber.i("start() (manual)")
        recoveries = 0
        cheapRestartUsed = false
        startInternal()
    }

    /**
     * Recovery-safe start: never touches the retry budget.
     * [resetStallClock]=false is the #172 cheap-restart path: the episode
     * clock keeps running so WIPE_STALL_MS stays a TOTAL budget (15s tier 1
     * -> 35s tier 2 = 20s between), not 15s + 35s.
     */
    private fun startInternal(resetStallClock: Boolean = true) {
        val r = runtime
        if (r == null) {
            Timber.w("start() called but runtime is null (setUp never ran)")
            return
        }
        Timber.i("start() called")
        // Drop the previous daemon's SOCKS port before this one binds.
        // boot=100 can be published before LISTENERS, and isTorReady()
        // would otherwise still be true on the dead port (#135).
        setProxy(null)
        if (resetStallClock) {
            lastBootstrapProgressAt = SystemClock.elapsedRealtime()
        }
        publish(EnumTorState.STARTING, 0)
        armWatchdog()
        scope.launch {
            try {
                r.startDaemonAsync()
                Timber.i("startDaemonAsync returned")
            } catch (t: Throwable) {
                Timber.e(t, "startDaemonAsync threw")
                publish(EnumTorState.OFF, 0)
            }
        }
    }

    /**
     * #164: a stop() that lands posthumously (daemon already dead - the
     * erase flow's double stop) or on a hung shutdown used to wedge the
     * LiveData at STOPPING for process lifetime: STOPPING was published
     * unconditionally and nothing guaranteed a correcting OFF (the STATE
     * observer emits nothing once the daemon is dead; repro 3 hung 258s).
     * Now a posthumous/duplicate call no-ops, and the owning launch
     * publishes OFF once stopDaemonAsync resolves or the deadline passes.
     */
    @Synchronized
    fun stop() {
        Timber.i("stop() called")
        // Cancel before any early return so a check in flight cannot
        // later treat a cleared proxy as a dead SOCKS port.
        verifyJob?.cancel()
        verifyJob = null
        val r = runtime
        val st = getTorState().state
        if (r == null || st == EnumTorState.OFF || st == EnumTorState.STOPPING || stopInFlight) {
            if (r != null) {
                Timber.i("stop() no-op: state=$st inFlight=$stopInFlight (#164 guard)")
            }
            abandonInFlightVerify()
            return
        }
        stopInFlight = true
        setProxy(null)
        publish(EnumTorState.STOPPING, 0)
        watchdogJob?.cancel()
        scope.launch {
            try {
                try {
                    withTimeoutOrNull(STOP_DEADLINE_MS) { r.stopDaemonAsync() }
                } catch (t: Throwable) {
                    Timber.w(t, "stopDaemonAsync threw (tolerated)")
                }
                if (getTorState().state == EnumTorState.STOPPING) {
                    Timber.w("stop(): no OFF emission landed - correcting to OFF (#164)")
                    publish(EnumTorState.OFF, 0)
                }
            } finally {
                stopInFlight = false
            }
        }
    }

    /**
     * Renew. With a ready daemon this goes through the ROTATING phase
     * (#648): NEWNYM, a bounded settle with probes gated and the Dojo row
     * reset to unknown, then a watch that turns one post-settle transport
     * failure into one cheap restart ([TorRotation], [TorRenewEscalation]).
     * Without a ready daemon (or mid-verification) it is the plain signal,
     * with tor's own reply on the same notice stream.
     */
    fun newIdentity() {
        val r = runtime
        if (r == null) {
            // #161: silence was the last dishonesty on this surface -
            // the failure reports through the same single channel.
            Timber.w("newIdentity() called but runtime is null (setUp never ran)")
            emitNewNymNotice("Tor identity change failed")
            return
        }
        val gated = isTorReady() && liveness.phase == TorLivenessPhase.LIVE
        rotationJob = scope.launch {
            if (gated) {
                val sent = rotation.rotate()
                if (!sent) emitNewNymNotice("Tor identity change failed")
            } else {
                try {
                    r.executeAsync(TorCmd.Signal.NewNym)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Timber.e(t, "newIdentity failed")
                    emitNewNymNotice("Tor identity change failed")
                }
            }
        }
    }

    private suspend fun sendNewNymBounded() {
        val r = runtime ?: throw IOException("no runtime")
        try {
            withTimeout(SIGNAL_TIMEOUT_MS) { r.executeAsync(TorCmd.Signal.NewNym) }
        } catch (e: TimeoutCancellationException) {
            throw IOException("NEWNYM timed out")
        }
    }

    fun getTorState(): TorState =
        torStateLiveDataPrivate.value ?: makeState(EnumTorState.OFF, 0)

    fun getProxy(): Proxy? = proxy

    /** `host:port` of the current SOCKS proxy, or null when there isn't one. */
    fun socksEndpoint(): String? = socksEndpointOf(proxy)

    /**
     * Increases when [socksEndpoint] changes. Equal port text after a
     * restart is still a new generation, because stop/start clears the
     * proxy first.
     */
    fun socksGeneration(): Int = socksEpoch

    /** Wakes screens that sampled Tor state before the SOCKS port existed. */
    fun getSocksEpochLiveData(): LiveData<Int> = socksEpochLive

    internal fun socksEndpointOf(value: Proxy?): String? {
        val address = value?.address() as? InetSocketAddress ?: return null
        val host = address.hostString?.takeIf { it.isNotBlank() } ?: return null
        if (address.port <= 0) return null
        return "$host:${address.port}"
    }

    private fun setProxy(next: Proxy?) {
        val published: Int?
        val label: String?
        synchronized(this) {
            val before = socksEndpointOf(proxy)
            val after = socksEndpointOf(next)
            proxy = next
            if (before == after) {
                published = null
                label = after
            } else {
                socksEpoch++
                published = socksEpoch
                label = after
            }
        }
        if (published == null) return
        // #819: a new SOCKS session. The Dojo row re-checks when it
        // appears, including a failure recorded on the previous port.
        DojoRecoveryGate.onTorInterrupted()
        Timber.i("socks endpoint ${label ?: "cleared"}")
        socksEpochLive.postValue(published)
    }

    /**
     * #135: full readiness for reaching the dojo's onion service through
     * SOCKS. boot=100 alone certifies only the 3-hop public circuit; the
     * SOCKS listener must also be published so buildClient() attaches a
     * live proxy instead of leaving OkHttp to resolve .onion via system
     * DNS (38 UHE in capture 1010-133246, all before T100 at line 659).
     */
    fun isTorReady(): Boolean {
        val st = getTorState()
        return st.state == EnumTorState.ON &&
            st.progressIndicator == 100 &&
            proxy != null
    }

    /**
     * #648: [isTorReady] AND not inside a verify or rotate phase. This is
     * the gate for probes (Dojo, Block Explorer, Home sync): the cached
     * snapshot alone can be hours old after a long background.
     */
    fun isTorLive(): Boolean = liveness.isLive(isTorReady())

    fun getLivenessPhase(): TorLivenessPhase = liveness.phase

    /** Wakes screens when the phase changes. Re-read [getLivenessPhase]. */
    fun getLivenessPhaseLiveData(): LiveData<TorLivenessPhase> = livenessPhaseLive

    /** Monotonic: changes whenever the phase or the daemon session changes. */
    internal fun livenessEpoch(): Int = liveness.epoch

    /**
     * Like [awaitTorReady], and the phase must also be [TorLivenessPhase.LIVE].
     * A verify or rotate phase is waited out (both are bounded).
     */
    suspend fun awaitTorLive(timeoutMs: Long? = null): Boolean {
        val deadline = timeoutMs?.let { SystemClock.elapsedRealtime() + it }
            ?: Long.MAX_VALUE
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isTorLive()) return true
            val st = getTorState()
            if (st.state == EnumTorState.OFF || st.state == EnumTorState.STOPPING) {
                return false
            }
            delay(250L)
        }
        return isTorLive()
    }

    /**
     * #648: the one foreground hook ([TorForegroundObserver]). Keeps the
     * 10 minute dormancy policy: nothing runs in the background, the check
     * happens when the user comes back.
     *
     * - OFF while Tor is required: the existing [start].
     * - Ready snapshot after a real background trip: do not trust it. Close
     *   the probe gate, then verify off the main thread.
     * - Starting or climbing: the bootstrap rows are already honest.
     */
    internal fun onAppForegrounded(torRequired: Boolean, backgroundedMs: Long) {
        val st = getTorState()
        if (st.state == EnumTorState.OFF) {
            if (torRequired && backgroundedMs > 0L && !stopInFlight && runtime != null) {
                debugLiveness("resume: daemon OFF while Tor is required, start()")
                start()
            }
            return
        }
        if (!torRequired || backgroundedMs < RESUME_VERIFY_MIN_BACKGROUND_MS) return
        if (!isTorReady()) return
        verifyAfterResume(backgroundedMs)
    }

    private fun verifyAfterResume(backgroundedMs: Long) {
        val token = synchronized(this) {
            if (liveness.phase != TorLivenessPhase.LIVE) return
            liveness.begin(TorLivenessPhase.VERIFYING)
        }
        publishLivenessPhase()
        val startedAt = SystemClock.elapsedRealtime()
        val bootBefore = getTorState().progressIndicator
        verifyJob?.cancel()
        verifyJob = scope.launch {
            val override = verifierOverride
            val verifier = TorLivenessVerifier(
                runtimePresent = { runtime != null },
                socksAccepts = {
                    val addr = proxy?.address() as? InetSocketAddress
                    addr != null && withContext(Dispatchers.IO) { TorSocksCheck.accepts(addr) }
                },
                signalActive = { signalActiveBounded() },
                circuitEstablished = { queryCircuitEstablished() },
            )
            val report = try {
                withTimeoutOrNull(VERIFY_MAX_MS) {
                    if (override != null) override() else verifier.verify()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "liveness verify threw")
                null
            }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            debugLiveness(
                "resume verify: backgroundedMs=$backgroundedMs boot=$bootBefore " +
                    "outcome=${report?.outcome ?: "TIMED_OUT"} socks=${report?.socksOk} " +
                    "signal=${report?.signalOk} circuit=${report?.circuit} elapsedMs=$elapsed",
            )
            // #648 L1: stop() won. Do not restart, and do not mark the
            // check complete: stop already reset the gate.
            val st = getTorState().state
            if (stopInFlight || st == EnumTorState.OFF || st == EnumTorState.STOPPING) {
                return@launch
            }
            if (report != null && report.outcome.restart) {
                restartForRecovery("resume-${report.outcome.name.lowercase()}")
                return@launch
            }
            // A verify that ran out of time still ends the phase: Tor
            // itself is awake and the next probe reports the truth.
            if (liveness.complete(token)) publishLivenessPhase()
        }
    }

    private suspend fun signalActiveBounded(): Boolean {
        val r = runtime ?: return false
        return withTimeoutOrFalse(SIGNAL_TIMEOUT_MS) { r.executeAsync(TorCmd.Signal.Active) }
    }

    /**
     * GETINFO status/circuit-established. True for "1", false for "0",
     * null when the reply has no usable answer (the caller treats null as
     * "unknown", never as dead).
     */
    private suspend fun queryCircuitEstablished(): Boolean? {
        val r = runtime ?: return null
        val reply = withTimeoutOrNull(QUERY_TIMEOUT_MS) {
            r.executeAsync(TorCmd.Info.Get(CIRCUIT_ESTABLISHED_KEY))
        } ?: return null
        return when (reply[CIRCUIT_ESTABLISHED_KEY]?.trim()) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }

    /**
     * Cheap restart for a daemon that failed the liveness check, or for a
     * stale onion after Renew. Same shape as watchdog tier 1: stop, then
     * [startInternal], data dirs KEPT. STARTING is published first so the
     * rows show a real bootstrap straight away, and the stop half's OFF is
     * swallowed by [internalRestart].
     */
    private fun restartForRecovery(reason: String) {
        synchronized(this) {
            if (internalRestart) return
            // #648 L1: a user stop in flight, or a daemon already down,
            // must not be turned back on by a stale resume check.
            val st = getTorState().state
            if (stopInFlight || st == EnumTorState.OFF || st == EnumTorState.STOPPING) return
            internalRestart = true
        }
        onRecoveryRestart?.invoke()
        Timber.w("tor restart for recovery ($reason), data dirs kept")
        DojoReachability.reset()
        val r = runtime
        if (r == null) {
            internalRestart = false
            appContext?.let { setUp(it) }
            startInternal()
            if (runtime == null) {
                // Nothing to restart: do not leave the gate closed.
                liveness.reset()
                publishLivenessPhase()
            }
            return
        }
        cheapRestartUsed = false
        watchdogJob?.cancel()
        setProxy(null)
        publish(EnumTorState.STARTING, 0)
        scope.launch {
            try {
                withTimeoutOrNull(STOP_DEADLINE_MS) { r.stopDaemonAsync() }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "stopDaemonAsync during recovery restart threw (tolerated)")
            } finally {
                internalRestart = false
            }
            startInternal() // re-arms the watchdog, fresh episode
        }
    }

    /** Drop a VERIFYING or ROTATING phase left by a cancelled resume check. */
    private fun abandonInFlightVerify() {
        if (liveness.phase == TorLivenessPhase.LIVE) return
        liveness.reset()
        publishLivenessPhase()
    }

    private fun publishLivenessPhase() {
        val now = liveness.phase
        if (now != TorLivenessPhase.LIVE) {
            // A verify or a rotation drops the last Dojo contact: it is
            // from before the check and must read as unknown, not red.
            // #819: the Network row re-checks once this phase ends.
            DojoReachability.reset()
            DojoRecoveryGate.onTorInterrupted()
        }
        if (now == lastPublishedPhase) return
        lastPublishedPhase = now
        livenessPhaseLive.postValue(now)
    }

    /** Debug builds only. Never carries an onion host or a port. */
    private fun debugLiveness(msg: String) {
        if (BuildConfig.DEBUG) Timber.tag(TAG).i("liveness: $msg")
    }

    /**
     * Suspends until [isTorReady], the daemon leaves the STARTING/ON
     * lifecycle (OFF/STOPPING), or [timeoutMs] elapses. [timeoutMs] null
     * waits unboundedly (still bounded by OFF/STOPPING and caller-scope
     * cancellation); callers with a wall-clock budget pass a finite value.
     * Returns true only when all three readiness conditions hold.
     */
    suspend fun awaitTorReady(timeoutMs: Long? = null): Boolean {
        val deadline = timeoutMs?.let { SystemClock.elapsedRealtime() + it }
            ?: Long.MAX_VALUE
        while (SystemClock.elapsedRealtime() < deadline) {
            val st = getTorState()
            if (st.state == EnumTorState.ON &&
                st.progressIndicator == 100 &&
                proxy != null
            ) return true
            if (st.state == EnumTorState.OFF || st.state == EnumTorState.STOPPING) {
                return false
            }
            delay(250L)
        }
        return isTorReady()
    }

    private fun makeState(state: EnumTorState, progress: Int): TorState =
        TorState().apply {
            this.state = state
            this.progressIndicator = progress
        }

    internal fun publish(state: EnumTorState, progress: Int) {
        if (progress > 0 || state == EnumTorState.ON) {
            lastBootstrapProgressAt = SystemClock.elapsedRealtime()
        }
        // Tor stop drops the last Dojo contact. The next climb has not
        // reached the onion, so a green row from the previous circuit
        // would be a lie.
        if (state == EnumTorState.OFF) {
            DojoReachability.reset()
        }
        // #648: a new daemon session starts from a clean gate. Stale
        // in-flight results from the previous session are dropped by epoch.
        // #819: STARTING and OFF are not a trusted session. publishLivenessPhase
        // only arms recovery while the phase is not LIVE, and a restart
        // resets that phase to LIVE, so the arm has to happen here too.
        if (state != EnumTorState.ON) {
            liveness.reset()
            publishLivenessPhase()
            DojoRecoveryGate.onTorInterrupted()
        }
        torStateLiveDataPrivate.postValue(makeState(state, progress))
    }

    private fun armWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (true) {
                // #172: 5s tick so the 15s tier lands at 15-20s, not ~20-25s
                delay(5_000L)
                val st = getTorState()
                if (st.state == EnumTorState.ON || st.state == EnumTorState.OFF) return@launch
                val stalledMs = SystemClock.elapsedRealtime() - lastBootstrapProgressAt
                if (st.state == EnumTorState.STARTING && st.progressIndicator == 0) {
                    if (stalledMs > WIPE_STALL_MS) {
                        attemptRecovery() // tier 2: total budget spent - wipe + rebuild
                        return@launch
                    }
                    if (stalledMs > CHEAP_RESTART_MS && !cheapRestartUsed) {
                        cheapRestart() // tier 1: at most once per stall episode
                        return@launch
                    }
                }
            }
        }
    }

    /**
     * #172 tier 1: stop + start on the SAME runtime, both data dirs KEPT
     * (consensus/descriptors/guard state survive - a false positive costs
     * ~nothing). Stop-first so startDaemonAsync's dedupe cannot no-op it
     * (same pattern as attemptRecovery). Episode clock keeps running:
     * WIPE_STALL_MS is a total budget, not 15s + 35s.
     */
    private fun cheapRestart() {
        cheapRestartUsed = true
        Timber.w(
            "watchdog: boot=0 stall > ${CHEAP_RESTART_MS / 1000}s — " +
                "cheap restart (data dirs kept)",
        )
        toast("Tor bootstrap stalled — restarting (data kept)")
        scope.launch {
            val wedged = runtime ?: return@launch
            try {
                withTimeoutOrNull(STOP_DEADLINE_MS) { wedged.stopDaemonAsync() }
            } catch (t: Throwable) {
                Timber.w(t, "stopDaemonAsync during cheap restart threw (tolerated)")
            }
            startInternal(resetStallClock = false) // re-arms the watchdog
        }
    }

    private fun attemptRecovery() {
        val app = appContext
        if (app == null || recoveries >= MAX_RECOVERIES) {
            Timber.e(
                "watchdog: still wedged after $recoveries recovery attempt(s) — publishing OFF",
            )
            toast("Tor failed to bootstrap — retry Tor from settings")
            publish(EnumTorState.OFF, 0) // UI offers retryable error, not eternal "initializing"
            return
        }
        recoveries++
        Timber.w(
            "watchdog: boot=0 stall > ${WIPE_STALL_MS / 1000}s — " +
                "wiping tor data, recovery $recoveries/$MAX_RECOVERIES",
        )
        toast("Tor bootstrap stalled — auto-recovering ($recoveries/$MAX_RECOVERIES)")
        scope.launch {
            val wedged = runtime
            try {
                // stop FIRST: startDaemonAsync is deduped while the wedged daemon
                // is still "starting" — observed as a no-op in the #11 captures
                withTimeoutOrNull(STOP_DEADLINE_MS) { wedged?.stopDaemonAsync() }
            } catch (t: Throwable) {
                Timber.w(t, "stopDaemonAsync during recovery threw (tolerated)")
            }
            runtime = null // release the wedged runtime
            app.getDir("tor", Application.MODE_PRIVATE).deleteRecursively()
            app.getDir("tor_cache", Application.MODE_PRIVATE).deleteRecursively()
            setUp(app)      // rebuild against fresh dirs (idempotent guard passes on null)
            cheapRestartUsed = false // fresh episode: tier 1 available again
            startInternal() // re-arms the watchdog; budget preserved
        }
    }

    /**
     * #161: the single NEWNYM feedback surface. A listening screen gets
     * the notice on the stream (NetworkActivity renders the themed
     * snackbar with the verbatim text); with no active listener the
     * framework toast carries it - failure and null-runtime arms
     * included, which used to be silent.
     */
    private fun emitNewNymNotice(msg: String) {
        if (newNymNoticePrivate.hasActiveObservers()) {
            newNymNoticePrivate.postValue(msg)
        } else {
            toast(msg)
        }
    }

    private fun toast(msg: String) {
        mainHandler.post {
            appContext?.let { Toast.makeText(it, msg, Toast.LENGTH_LONG).show() }
        }
    }
}
