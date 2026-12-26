package com.samourai.sentinel.ui.settings

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoRecovery
import com.samourai.sentinel.core.DojoRecoveryGate
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.TorLivenessPhase
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorRouting
import com.samourai.sentinel.tor.TorState
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.dojo.DojoBayAddressDialog
import com.samourai.sentinel.ui.dojo.DojoBaySource
import com.samourai.sentinel.ui.dojo.DojoConfigureBottomSheet
import com.samourai.sentinel.ui.dojo.DojoCredentialsBottomSheet
import com.samourai.sentinel.ui.dojo.DojoDisplaySnapshot
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.dojo.pairedExplorerOperator
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.Preferences
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.views.confirm
import com.samourai.sentinel.ui.webview.ExplorerBinding
import com.samourai.sentinel.ui.webview.ExplorerHealth
import com.samourai.sentinel.ui.webview.ExplorerHealthProbe
import com.samourai.sentinel.ui.webview.ExplorerProbeCoordinator
import com.samourai.sentinel.ui.webview.ExplorerProbeRequest
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.sentinel.ui.webview.explorerOperatorVisible
import com.samourai.sentinel.ui.webview.explorerRowRetryable
import com.samourai.sentinel.util.apiScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.lifecycle.lifecycleScope
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import kotlin.reflect.KProperty

private const val TAG_DOJO_SETUP = "network_dojo_setup_sheet"
private const val REQUEST_KEY_DOJO_SETUP = "network_dojo_setup_result"
private val EXPLORER_PREF_NAMES = setOf(
    "selectedExplorer",
    "customExplorerUrl",
    "dojoExplorerUrl",
    "dojoDisplayName",
    "dojoDisplayFlag",
    "dojoDisplayUrl",
    "dojoDisplayNetwork",
    "apiEndPoint",
    "testnet",
)

class NetworkActivity : SentinelActivity() {

    var torRenewBtn: TextView? = null
    var torConnectionStatus: TextView? = null
    var dojoConnectionStatus: TextView? = null
    var torButton: Button? = null
    var dojoButton: Button? = null
    var dojoDetailsButton: Button? = null
    private var dojoRetryPathsButton: Button? = null
    var torConnectionIcon: ImageView? = null
    var dojoConnectionIcon: ImageView? = null
    var networkStatusIcon: ImageView? = null
    var networkStatus: TextView? = null
    var networkSwitchBtn: Button? = null
    var explorerStatusIcon: ImageView? = null
    var explorerStatus: TextView? = null
    var explorerStatusDetail: TextView? = null
    private var torStatusDetail: TextView? = null
    private var torTitleBlock: View? = null
    private var dojoStatusDetail: TextView? = null
    private var dojoTitleBlock: View? = null
    private var seenSocksGeneration: Int? = null
    private var seenTestnet: Boolean? = null
    private var dojoProbedThisVisit = false
    private var dojoCheckingSince: Long? = null
    private var dojoRetrying = false
    private var dojoRecoveryJob: Job? = null
    var activeColor = 0
    var disabledColor = 0
    var waiting = 0
    var thirdPartyColor = 0
    var quietColor = 0
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java);
    private val explorerRepository: ExplorerRepository by inject(ExplorerRepository::class.java)
    private var explorerRow: View? = null
    private val explorerProbes: ExplorerProbeCoordinator by lazy {
        ExplorerProbeCoordinator(
            scope = lifecycleScope,
            repository = explorerRepository,
            probe = { base, endpoint -> ExplorerHealthProbe.probe(base, endpoint) },
            onChanged = {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) refreshExplorerRow()
                }
            },
        )
    }
    private val explorerPrefListener = object : Preferences.SharedPrefsListener {
        override fun onSharedPrefChanged(property: KProperty<*>) {
            if (property.name !in EXPLORER_PREF_NAMES) return
            // The pref delegate notifies before the write. Post so the
            // read below sees the new value.
            window?.decorView?.post { refreshExplorerRow() }
        }
    }
    private val dojoUtility: DojoUtility by inject(DojoUtility::class.java);
    private val repository: CollectionRepository by inject(CollectionRepository::class.java)
    private val apiService: ApiService by inject(ApiService::class.java)
    private val feeRepository: FeeRepository by inject(FeeRepository::class.java)

    // #85: erase-all-data unsets the Dojo pairing while this activity's
    // IO launches can still be mid-flight; a failure there must reach
    // logging, not the process (#81's handler pattern).
    private val networkExceptionHandler = CoroutineExceptionHandler { _, t ->
        Timber.e(t, "network import failed")
    }

    // #409: the burst subscription handle - assigned ONCE so subscribe and
    // unsubscribe always carry the same reference. The holder publishes
    // ticks to the CURRENT screen; this instance renders them in
    // onBurstEvent below.
    private val burstListener: (BurstEvent) -> Unit = { event ->
        onBurstEvent(event)
    }


    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_network)
        setSupportActionBar(findViewById(R.id.toolbarCollectionDetails))
        if (supportActionBar != null) {
            supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        }
        activeColor = ContextCompat.getColor(this, R.color.green_ui_2)
        disabledColor = ContextCompat.getColor(this, R.color.disabledRed)
        waiting = ContextCompat.getColor(this, R.color.warning_yellow)
        thirdPartyColor = ContextCompat.getColor(this, R.color.v3_accent)
        quietColor = ContextCompat.getColor(this, R.color.grey_accent)
        torButton = findViewById(R.id.networking_tor_btn)
        torRenewBtn = findViewById(R.id.networking_tor_renew)
        dojoButton = findViewById(R.id.networking_dojo_btn)
        dojoDetailsButton = findViewById(R.id.networking_dojo_details_btn)
        dojoRetryPathsButton = findViewById(R.id.networking_dojo_retry_paths_btn)
        dojoRetryPathsButton?.setOnClickListener { retryFailedPaths() }
        torConnectionIcon = findViewById(R.id.network_tor_status_icon)
        torConnectionStatus = findViewById(R.id.network_tor_status)
        dojoConnectionIcon = findViewById(R.id.network_dojo_status_icon)
        dojoConnectionStatus = findViewById(R.id.network_dojo_status)
        networkStatusIcon = findViewById(R.id.network_bitcoin_status_icon)
        networkStatus = findViewById(R.id.network_bitcoin_status)
        networkSwitchBtn = findViewById(R.id.networking_network_switch_btn)
        explorerStatusIcon = findViewById(R.id.network_explorer_status_icon)
        explorerStatus = findViewById(R.id.network_explorer_status)
        explorerStatusDetail = findViewById(R.id.network_explorer_detail)
        torStatusDetail = findViewById(R.id.network_tor_detail)
        torTitleBlock = findViewById(R.id.network_tor_title_block)
        dojoStatusDetail = findViewById(R.id.network_dojo_detail)
        dojoTitleBlock = findViewById(R.id.network_dojo_title_block)
        // The row has no other tap action. "Tap to retry" is bound when shown.
        explorerRow = findViewById(R.id.network_explorer_layout)
        explorerRow?.setOnClickListener { onExplorerRowTapped() }
        findViewById<View>(R.id.network_directory_layout)?.setOnClickListener {
            DojoBayAddressDialog.show(this, prefsUtil, noBackupFilesDir, lifecycleScope) { refreshDirectoryRow() }
        }
        refreshDirectoryRow()
        prefsUtil.addListener(explorerPrefListener)
        // #220: re-registered every create. The sheet posts on pairing
        // success; this does not depend on the sheet instance.
        supportFragmentManager.setFragmentResultListener(
            REQUEST_KEY_DOJO_SETUP,
            this
        ) { _, _ ->
            supportFragmentManager.clearFragmentResult(REQUEST_KEY_DOJO_SETUP)
            onDojoSetupFinished()
        }
        torRenewBtn?.setOnClickListener {
            // #161: no optimistic feedback here - tor's verbatim reply
            // (success or rate-limit notice) is the single source of
            // truth and arrives on the notice stream observed below.
            SentinelTorManager.newIdentity()
        }
        setTorConnectionState(SentinelTorManager.getTorState())
        SentinelTorManager.getTorStateLiveData().observe(this, {
            // A climb or a stop is not a session the in-flight check
            // can finish against. Drop it so it cannot paint a failure
            // once Tor is back.
            if (!SentinelTorManager.isTorReady() ||
                SentinelTorManager.getLivenessPhase() != TorLivenessPhase.LIVE
            ) {
                cancelDojoProbe()
            }
            setTorConnectionState(it)
            // Tor becoming ready is when an unknown Dojo row may probe.
            setDojoStatus()
            maybeProbeDojo()
        })
        // #648: a resume check or a Renew is a phase of its own. The Tor
        // row, the Dojo row and the explorer row all follow it, and the
        // probes only start again once liveness is verified.
        SentinelTorManager.getLivenessPhaseLiveData().observe(this, { phase ->
            if (phase != TorLivenessPhase.LIVE) {
                // Anything in flight started before the check. Drop it.
                cancelDojoProbe()
            } else {
                // One fresh check per verified session.
                dojoProbedThisVisit = false
            }
            setTorConnectionState(SentinelTorManager.getTorState())
            setDojoStatus()
            refreshExplorerRow()
            maybeProbeDojo()
        })
        // boot=100 can be published before the SOCKS port exists, and
        // that STATE stream does not fire again when the port appears
        // or moves (#135). This epoch does.
        SentinelTorManager.getSocksEpochLiveData().observe(this, { gen ->
            val previous = seenSocksGeneration
            seenSocksGeneration = gen
            if (previous != null && previous != gen) {
                // A real SOCKS generation change: drop cached green.
                // #819: boot=100 can land before this port exists, and
                // the state stream does not fire again when it appears.
                // The explorer already re-checks here. The Dojo row must
                // too, or a failure from the restart stays on "Tap to retry".
                cancelDojoProbe()
                dojoProbedThisVisit = false
                explorerRepository.forgetProbe()
                DojoReachability.reset()
                TorStatusMemory.clear()
            }
            refreshExplorerRow()
            setDojoStatus()
            maybeProbeDojo()
        })
        // #161: tor's verbatim NEWNYM reply - success or rate-limit
        // notice - on the themed snackbar. Null is the ack no-op: the
        // notice is acked on delivery so a config-change re-subscribe
        // replays nothing.
        SentinelTorManager.getNewNymNoticeLiveData().observe(this, { notice ->
            if (notice == null) return@observe
            this.showFloatingSnackBar(
                findViewById(R.id.toolbarCollectionDetails),
                text = notice
            )
            SentinelTorManager.ackNewNymNotice()
        })
        dojoDetailsButton?.setOnClickListener {
            showDojoCredentialsBottomSheet()
        }
        dojoButton?.setOnClickListener {
            if (dojoUtility.isDojoEnabled()) {
                confirm(label = "Remove Dojo?", positiveText = "Remove", negativeText = "Cancel") {
                    if (it)
                        removeDojo()
                }
            } else {
                // #432: no camera ask at the door. The sheet opens directly;
                // its scan page asks for itself when the user actually opens
                // the camera, and the community-list / Paste paths never need one.
                showDojoSetUpBottomSheet()
            }
        }
        torButton!!.setOnClickListener {
            if (SentinelTorManager.getTorState().state == EnumTorState.ON) {
                if (!dojoUtility.isDojoEnabled()) {
                    SentinelTorManager.stop()
                    prefsUtil.enableTor = false
                }
                else
                    this.showFloatingSnackBar(torButton!!.rootView, text = getString(R.string.tor_disable_dojo_blocked))
            } else {
                TorRouting.enable(prefsUtil)
            }

        }
        networkSwitchBtn?.setOnClickListener { onNetworkSwitchTapped() }
        setNetworkStatus()
        setDojoStatus()
        refreshExplorerRow()
    }

    /** Default or Custom, with the short directory address. Never the full onion. */
    private fun refreshDirectoryRow() {
        val base = DojoBaySource.effectiveBaseUrl(prefsUtil.dojoBayUrl)
        findViewById<TextView>(R.id.network_directory_status)?.text = getString(
            if (DojoBaySource.isDefault(base)) R.string.network_directory_default else R.string.network_directory_custom,
            DojoBaySource.label(base),
        )
    }

    private fun removeDojo() {
        dojoUtility.clearDojo()
        setDojoStatus()
        refreshExplorerRow()
        if (prefsUtil.apiEndPoint.isNullOrEmpty()) {
            // #432: same as the dojo door - straight to the sheet.
            showDojoSetUpBottomSheet()
        }
    }

    private fun importAllXpubs() {
        // #85: guard the invariant here, not just at the caller - the
        // erase-all-data flow can clear the endpoints after the caller's
        // check has passed and while this loop is still mid-flight.
        if (!prefsUtil.isAPIEndpointEnabled()) {
            return
        }
        // #158/#159: single-flight - one live burst at a time. The pairing
        // sheet can fire its listener more than once per pairing (#159);
        // a second launch while one is live is skipped, never interleaved
        // onto the same row. A retry uses the same gate.
        if (!KeyRegistrationBurst.markStarted()) {
            return
        }
        apiScope.launch(networkExceptionHandler) {
            var roundRan = false
            try {
                // Generation first, then the snapshot. A discard or a
                // re-pair in this window leaves invalidated set; begin()
                // will not clear it, and we do not send the snapshot.
                val readGeneration = { DojoReportedVersion.pairingGeneration() }
                val pairingGeneration = readGeneration()
                val toImport = mutableListOf<DerivationPathRef>()

                repository.collectionsSnapshot().forEach { collection ->
                    collection.pubs.forEach { pub ->
                        // #843: only paths that can register on this
                        // network's Dojo enter the burst - loose addresses
                        // are not derivation paths, and a cross-network
                        // xpub cannot register here. They stay out of the
                        // count instead of failing every round.
                        registrationPathFor(pub, SentinelState.isTestNet())
                            ?.let { toImport.add(it) }
                    }
                }

                // #98: an empty wallet has nothing to register - skip the
                // burst UI with no noise; the pairing sheet already showed
                // its own progress. The finally below resets the holder
                // silently - no residue, no report (the silence leg).
                if (toImport.isEmpty()) {
                    return@launch
                }
                if (KeyRegistrationBurst.isInvalidated() || readGeneration() != pairingGeneration) {
                    return@launch
                }

                // #98: per-item progress on the Dojo row, completion tally
                // at the end. #158: the holder mirrors the round so a
                // re-entered screen renders from state. #780: a non-ok
                // HTTP answer is a failed path, not a registration.
                roundRan = true
                registerListedPaths(
                    paths = toImport,
                    retry = false,
                    endpointEnabled = { prefsUtil.isAPIEndpointEnabled() },
                    send = { registerOne(it.pubKey, it.purpose) },
                    pairingGeneration = pairingGeneration,
                    readGeneration = readGeneration,
                )
            } catch (e: CancellationException) {
                // #129 discipline: cancellation is rethrown, never laundered.
                // apiScope is app-lifetime and never cancels today; the arm
                // order is the contract anyway.
                throw e
            } catch (e: Exception) {
                // Class name only. The throwable message can carry the
                // onion or a path, and neither belongs in the log.
                Timber.e(
                    "derivation path registration burst escaped mid-flight (%s)",
                    e.javaClass.simpleName,
                )
            } finally {
                if (!roundRan) {
                    KeyRegistrationBurst.markFinished()
                }
            }
        }
    }

    /**
     * #780: send registration again for paths that failed, and only
     * those. Same POST /xpub on the existing Tor client, same
     * single-flight burst. Leaves the pairing and its tokens in place.
     */
    private fun retryFailedPaths() {
        if (!prefsUtil.isAPIEndpointEnabled()) {
            this.showFloatingSnackBar(
                findViewById(R.id.network_dojo_layout),
                text = KeyRegistrationBurst.retryUnavailableText(),
            )
            return
        }
        val generation = { DojoReportedVersion.pairingGeneration() }
        val present = currentRegistrationPaths()
        val paths = KeyRegistrationBurst.claimRetry(generation(), present::contains) ?: run {
            setDojoStatus()
            return
        }
        apiScope.launch(networkExceptionHandler) {
            try {
                registerListedPaths(
                    paths = paths,
                    retry = true,
                    endpointEnabled = { prefsUtil.isAPIEndpointEnabled() },
                    send = { registerOne(it.pubKey, it.purpose) },
                    pairingGeneration = generation(),
                    readGeneration = generation,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(
                    "derivation path retry escaped mid-flight (%s)",
                    e.javaClass.simpleName,
                )
            }
        }
    }

    /** xpubs still stored on the device, in the same purpose form the burst uses. */
    private fun currentRegistrationPaths(): Set<DerivationPathRef> {
        val present = HashSet<DerivationPathRef>()
        repository.collectionsSnapshot().forEach { collection ->
            collection.pubs.forEach { pub ->
                // #843: same eligibility rule as the initial burst.
                registrationPathFor(pub, SentinelState.isTestNet())
                    ?.let { present.add(it) }
            }
        }
        return present
    }

    /**
     * One POST /xpub. HTTP status is the result. A 400 is a Dojo
     * rejection, not a success. Throws are classified by type. The
     * exception message is not logged: OkHttp puts the request URL,
     * which can be an onion, on IOException.
     */
    private suspend fun registerOne(pubKey: String, purpose: String): RegistrationOutcome {
        return try {
            apiService.importXpub(pubKey, purpose).use { response ->
                classifyXpubRegistration(response.code, response.body?.string())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: ApiService.ApiNotConfigured) {
            RegistrationOutcome(accepted = false, layer = RegistrationLayer.NOT_SENT)
        } catch (e: Exception) {
            classifyXpubFailure(e)
        }
    }

    // #409: burst events render here. KeyRegistrationBurst publishes
    // ticks and completions to whoever is subscribed, so the row advances
    // on the CURRENT screen - not only on the instance that launched the
    // burst, whose destroy-guarded writes no-op'd after a recreate behind
    // the pairing sheet. Main-confined and destroy-guarded like every view
    // write on this screen (#85 containment semantics untouched); the
    // registration work itself is unchanged.
    private fun onBurstEvent(event: BurstEvent) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (event) {
                is BurstEvent.Progress -> {
                    // #719: a tick (and the burst-start Progress from
                    // begin()) must repaint the dot through present(),
                    // so the amber hold applies at once, not on the
                    // next reachability event. #720: progress stays in
                    // the title column. When Dojo is off, setDojoStatus
                    // would paint "disabled", so the progress line is
                    // written directly in that case.
                    if (dojoUtility.isDojoEnabled()) {
                        setDojoStatus()
                    } else {
                        placeDojoStatus(wide = false)
                        dojoConnectionStatus?.text = KeyRegistrationBurst.statusText("")
                        bindRetryFailedPaths()
                    }
                }
                is BurstEvent.Cleared -> {
                    // The round was dropped. Repaint from the cleared
                    // holder so the in-flight line does not stay up.
                    setDojoStatus()
                }
                is BurstEvent.Finished -> {
                    // #98/#158: restore the row from holder state, then the
                    // tally - partial rounds keep the retry note.
                    // #779: a successful round already confirmed
                    // reachability in complete(). Cancel the probe and
                    // any recovery wait so an in-flight fees call cannot
                    // sit in Checking, a hanging probe cannot later trip
                    // Could not confirm, and the wait cannot open
                    // another fees read. Only this round's confirmation
                    // counts, not an earlier registered count.
                    if (event.confirmedReachable) {
                        cancelDojoProbe()
                    }
                    setDojoStatus()
                    this@NetworkActivity.showFloatingSnackBar(
                        findViewById(R.id.network_dojo_layout),
                        text = KeyRegistrationBurst.resultText(
                            event.registered,
                            event.failed,
                            event.total,
                            event.retryFailureNote,
                        )
                    )
                }
            }
        }
    }

    private var dojoProbe: Job? = null

    /** Drop the check and any wait before the next one. Does not clear a recovery budget. */
    private fun cancelDojoProbe() {
        dojoRecoveryJob?.cancel()
        dojoRecoveryJob = null
        val probe = dojoProbe
        dojoProbe = null
        probe?.cancel()
        dojoRetrying = false
        dojoCheckingSince = null
    }

    private fun scheduleDojoRecovery(delayMs: Long) {
        dojoRecoveryJob?.cancel()
        dojoRecoveryJob = lifecycleScope.launch {
            delay(delayMs)
            val mine = coroutineContext[Job]
            if (dojoRecoveryJob === mine) dojoRecoveryJob = null
            if (!isActive || isFinishing || isDestroyed) return@launch
            maybeProbeDojo()
        }
    }

    private val dojoReachabilityListener: (DojoContact) -> Unit = {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            setDojoStatus()
        }
    }

    private fun placeDojoStatus(wide: Boolean) {
        findViewById<View>(R.id.network_dojo_layout)?.let { DojoRowLayout.placeStatus(it, wide) }
    }

    fun setDojoStatus() {
        if (dojoUtility.isDojoEnabled()) {
            // #158: a burst in flight or a partial registration still
            // owns the text. #719: while the burst runs, the dot is
            // held amber too - a transient reachability flip must not
            // repaint it mid-round. The color and the rest label come
            // from the last real Dojo contact once the burst ends,
            // not from the pairing existing.
            val tor = SentinelTorManager.getTorState()
            val torDown = tor.state == EnumTorState.OFF || tor.state == EnumTorState.STOPPING
            val torBootstrapping = tor.state == EnumTorState.STARTING ||
                (tor.state == EnumTorState.ON && tor.progressIndicator in 1..99)
            val torVerifying = !torDown &&
                SentinelTorManager.getLivenessPhase() != TorLivenessPhase.LIVE
            val torReady = !SentinelState.isTorRequired() ||
                (SentinelTorManager.isTorReady() && !torVerifying)
            val checking = dojoProbe?.isActive == true
            val now = System.currentTimeMillis()
            dojoCheckingSince = DojoStatusRow.nextCheckingSince(
                current = dojoCheckingSince,
                now = now,
                checking = checking,
                retrying = dojoRetrying,
                torReady = torReady,
                torDown = torDown,
                torBootstrapping = torBootstrapping || torVerifying,
            )
            val row = DojoStatusRow.present(
                contact = DojoReachability.current,
                now = now,
                torReady = torReady,
                checking = checking,
                torDown = torDown,
                checkingSinceMillis = dojoCheckingSince,
                retrying = dojoRetrying,
                torBootstrapping = torBootstrapping,
                torVerifying = torVerifying,
                registrationInFlight = KeyRegistrationBurst.inFlight,
            )
            // #719: Tor down owns the quiet not-checked row while a
            // burst is still in flight. Do not overlay "Registering
            // paths..." on that fail-closed state. Residue after a
            // finished round still comes from statusText.
            val text = if (torDown && KeyRegistrationBurst.inFlight) {
                row.text
            } else {
                KeyRegistrationBurst.statusText(row.text)
            }
            // #720: progress and residue stay in the title column, like
            // the rest label, so there is no gap under the title.
            placeDojoStatus(wide = false)
            dojoConnectionStatus?.text = text
            dojoButton?.text = getString(R.string.disable_dojo)
            val color = when (row.tone) {
                DojoRowTone.GREEN -> activeColor
                DojoRowTone.QUIET -> quietColor
                DojoRowTone.AMBER -> waiting
                DojoRowTone.RED -> disabledColor
            }
            dojoConnectionIcon!!.setColorFilter(color)
            // Only offer pairing details when a payload actually exists.
            dojoDetailsButton?.visibility = View.VISIBLE
            bindDojoRetry(row.showRetry && text == row.text, text)
            bindRetryFailedPaths()
        } else {
            placeDojoStatus(wide = false)
            dojoConnectionStatus?.text = getString(R.string.disabled)
            dojoButton?.text = getString(R.string.enable)
            dojoConnectionIcon!!.setColorFilter(disabledColor)
            dojoDetailsButton?.visibility = View.GONE
            bindDojoRetry(showRetry = false, statusText = "")
            bindRetryFailedPaths()
        }
    }

    /** #780: offer the retry only after a partial burst, never mid-round. */
    private fun bindRetryFailedPaths() {
        val show = dojoUtility.isDojoEnabled() &&
            !KeyRegistrationBurst.inFlight &&
            KeyRegistrationBurst.hasFailedPaths()
        dojoRetryPathsButton?.visibility = if (show) View.VISIBLE else View.GONE
        dojoRetryPathsButton?.isEnabled = show
    }

    private fun bindDojoRetry(showRetry: Boolean, statusText: String) {
        val detail = dojoStatusDetail
        if (!showRetry) {
            detail?.text = ""
            detail?.visibility = View.GONE
        }
        val description = if (showRetry) {
            getString(R.string.network_row_retry_description, "Dojo Full Node", statusText)
        } else {
            null
        }
        NetworkRowRetry.bind(
            targets = listOf(dojoTitleBlock, dojoConnectionStatus, detail),
            detail = detail,
            showRetry = showRetry,
            contentDescription = description,
            onRetry = { onDojoRowTapped() },
        )
    }

    private fun onDojoRowTapped() {
        // A hung check used to ignore the tap: maybeProbeDojo returned
        // while that probe was still active, so the row stayed on
        // "Tap to retry". Cancel first, then start a new one.
        cancelDojoProbe()
        dojoRetrying = true
        dojoProbedThisVisit = false
        maybeProbeDojo(force = true)
        if (dojoProbe?.isActive != true) dojoRetrying = false
        setDojoStatus()
    }

    /**
     * One fees read while this screen is open and the row has no fresh
     * contact. Cancelled when the screen leaves. Tor-only: [ApiService]
     * refuses a client until Tor is ready, and this does not start when
     * it is not.
     *
     * #819: after Tor leaves a trusted session, [DojoRecoveryGate] allows
     * the check even when the last contact is a hard failure, then waits
     * and tries again. Each attempt is bounded by [DojoRecovery.PROBE_TIMEOUT_MS]
     * so a stalled circuit cannot hold "Tap to retry" for the Tor read timeout.
     */
    private fun maybeProbeDojo(force: Boolean = false) {
        if (isFinishing || isDestroyed) return
        if (!dojoUtility.isDojoEnabled()) return
        if (dojoProbe?.isActive == true) return
        if (!force && dojoRecoveryJob?.isActive == true) return
        // #648: verified liveness, not the cached ready snapshot.
        val torRequired = SentinelState.isTorRequired()
        val torReady = !torRequired || SentinelTorManager.isTorReady()
        val torLive = !torRequired || SentinelTorManager.isTorLive()
        val contact = DojoReachability.current
        val recovering = DojoRecoveryGate.allowsProbe()
        if (!DojoStatusRow.shouldProbe(
                contact, System.currentTimeMillis(), torReady, force, torLive, recovering,
            )
        ) {
            return
        }
        // One automatic re-check per visit. Last-known-good stays
        // green for the grace window while this runs. A Tor recovery
        // may run again after that one check has already failed.
        if (!force && !recovering && dojoProbedThisVisit) {
            return
        }
        dojoProbedThisVisit = true
        // A recovery or a tap paints "Checking…", not the failure it is replacing.
        dojoRetrying = force || recovering
        dojoCheckingSince = System.currentTimeMillis()
        val startedGeneration = DojoReachability.generation
        // The instance, not "any green". A stall must replace a green
        // that was already on the row, and must keep one recorded later.
        // A Dojo error or a Tor/SOCKS failure recorded during this probe
        // is kept the same way.
        val contactAtStart = DojoReachability.current
        val reachableAtStart = contactAtStart as? DojoContact.Reachable
        val job = lifecycleScope.launch {
            val mine = coroutineContext[Job]
            dojoProbe = mine
            var timedOut = false
            try {
                // #784: the probe is a fees read; a green row must not
                // sit next to an hours-old cache. Let the repository take
                // the answer instead of dropping the body.
                val finished = withTimeoutOrNull(DojoRecovery.PROBE_TIMEOUT_MS) {
                    feeRepository.getDynamicFees()
                    true
                }
                timedOut = finished == null
                if (timedOut) {
                    DojoReachability.recordAppTimeoutIfUnconfirmed(
                        startedGeneration,
                        reachableAtStart,
                        contactAtStart = contactAtStart,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // callOn already recorded Unreachable or DojoError; the
                // fee cache keeps its own last-good tiers. Errors are
                // not swallowed.
            } finally {
                if (dojoProbe === mine) {
                    dojoProbe = null
                    val cancelled = !isActive
                    if (cancelled || isFinishing || isDestroyed) {
                        dojoCheckingSince = null
                        dojoRetrying = false
                    } else {
                        val delayMs = DojoRecoveryGate.onAttemptFinished(DojoReachability.current)
                        if (delayMs != null) {
                            dojoRetrying = true
                            dojoCheckingSince = System.currentTimeMillis()
                            scheduleDojoRecovery(delayMs)
                        } else {
                            dojoRetrying = false
                            dojoCheckingSince = null
                        }
                        setDojoStatus()
                    }
                }
            }
        }
        if (dojoProbe == null && job.isActive) dojoProbe = job
        // Paint now: the fees call may take a while, and until it
        // returns the row must show "Checking…", not a quiet
        // "Not checked yet" or the failure this attempt is replacing.
        setDojoStatus()
    }

    /**
     * #208: renders the Bitcoin Network row from state. Mainnet reads
     * green, Testnet reads warning-yellow - the same visual grammar as
     * the Tor and Dojo rows. An established keychain pins the network:
     * #42's derivation would revert a manual flag flip on the next
     * launch, so the row states that instead of offering a switch that
     * cannot stick.
     */
    private fun setNetworkStatus() {
        val currentIsTestnet = prefsUtil.testnet == true
        val previousNetwork = seenTestnet
        seenTestnet = currentIsTestnet
        if (previousNetwork != null && previousNetwork != currentIsTestnet) {
            explorerRepository.forgetProbe()
            DojoReachability.reset()
        }
        val name = getString(
            if (currentIsTestnet) R.string.network_testnet else R.string.network_mainnet
        )
        networkStatusIcon?.setColorFilter(if (currentIsTestnet) waiting else activeColor)
        when (val row = NetworkSwitch.rowState(
            currentIsTestnet,
            SentinelState.isNetworkEstablished()
        )) {
            is NetworkSwitch.Row.Switchable -> {
                networkStatus?.text = name
                networkSwitchBtn?.visibility = View.VISIBLE
                networkSwitchBtn?.text = getString(
                    if (row.targetIsTestnet) R.string.network_switch_to_testnet
                    else R.string.network_switch_to_mainnet
                )
            }
            is NetworkSwitch.Row.KeyPinned -> {
                networkStatus?.text = name + " \u2014 " + getString(R.string.network_set_by_keys)
                networkSwitchBtn?.visibility = View.GONE
            }
        }
    }

    /**
     * #208: re-derives the row state at tap time - the keychain can have
     * changed since render - and asks for confirmation with the full
     * consequences spelled out: Dojo removal and a restart, watch-only
     * keys/labels/settings kept. A key-pinned wallet never gets here
     * with a visible button; the guard keeps a mid-flight state change
     * from switching anyway.
     */
    private fun onNetworkSwitchTapped() {
        val row = NetworkSwitch.rowState(
            prefsUtil.testnet == true,
            SentinelState.isNetworkEstablished()
        )
        if (row !is NetworkSwitch.Row.Switchable) {
            setNetworkStatus()
            return
        }
        val targetName = getString(
            if (row.targetIsTestnet) R.string.network_testnet else R.string.network_mainnet
        )
        confirm(
            label = getString(R.string.network_switch_confirm_title, targetName),
            message = getString(R.string.network_switch_confirm_message, targetName),
            positiveText = getString(R.string.network_switch_confirm_positive),
            negativeText = "Cancel",
            onConfirm = { confirmed ->
                if (confirmed) performNetworkSwitch(row.targetIsTestnet)
            }
        )
    }

    /**
     * #208: the confirmed switch. Order matters: flag first, then Dojo
     * removal, then Tor stop, then the task relaunch - erase-all's recipe
     * (MainSettingsFragment.clearWallet) minus the nuke. The process
     * survives the relaunch, so the async pref write and the async
     * payload delete both land - no sync-commit dance needed. enableTor
     * is deliberately untouched: SentinelApplication.setUpTor re-starts
     * Tor on the next launch whenever the user's own toggle is on.
     */
    private fun performNetworkSwitch(targetIsTestnet: Boolean) {
        // The process survives the relaunch; drop in-memory skips so
        // the other network (and a later switch back) starts clean.
        RecentlyPaidOwnAddresses.reset()
        prefsUtil.testnet = targetIsTestnet
        dojoUtility.clearDojo()
        SentinelTorManager.stop()
        startActivity(Intent(applicationContext, HomeActivity::class.java).apply {
            // #528: CLEAR_TASK is ignored unless NEW_TASK is set too.
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
        finish()
    }

    /**
     * Shows the pairing credentials for the connected Dojo.
     *
     * #511: the payload, the pairing QR, and the node API key stay
     * secure on this sheet's own window whatever Disable Screenshots
     * says. The host window is left on the setting.
     */
    private fun showDojoCredentialsBottomSheet() {
        if (!dojoUtility.isDojoEnabled()) {
            this.showFloatingSnackBar(
                findViewById(R.id.toolbarCollectionDetails),
                text = getString(R.string.no_dojo_connected)
            )
            return
        }
        val sheet = DojoCredentialsBottomSheet()
        sheet.show(supportFragmentManager, sheet.tag)
    }

    private var explorerRefreshDepth = 0
    private var screenStarted = false

    /**
     * Block Explorer row. A recent check for this explorer is shown
     * as-is. A timeout stays fresh only briefly, so a cold Tor circuit
     * does not stick. An older result stays on screen while a new check
     * runs. Checking and "Could not confirm" are amber. A definitive
     * failure is red. The probe runs only while this screen is started,
     * and stopping the screen cancels the attempt in flight.
     */
    private fun refreshExplorerRow() {
        val status = explorerStatus ?: return
        if (isFinishing || isDestroyed) return
        // A probe that finishes before it suspends re-enters through
        // onChanged. Cap the nest so a Tor change mid-read cannot recurse.
        if (explorerRefreshDepth >= 3) return
        explorerRefreshDepth++
        try {
            explorerProbes.refresh(currentExplorerRequest())
            status.let { renderExplorerRow() }
        } finally {
            explorerRefreshDepth--
        }
    }

    private fun currentExplorerRequest(): ExplorerProbeRequest {
        val tor = SentinelTorManager.getTorState()
        return ExplorerProbeRequest(
            resolution = explorerRepository.resolution(),
            torState = tor.state,
            torProgress = tor.progressIndicator,
            socksEndpoint = SentinelTorManager.socksEndpoint(),
            socksGeneration = SentinelTorManager.socksGeneration(),
            torLive = SentinelTorManager.getLivenessPhase() == TorLivenessPhase.LIVE,
            livenessEpoch = SentinelTorManager.livenessEpoch(),
        )
    }

    /**
     * The row has no other tap action. Checking, Could not confirm,
     * and Unreachable start one new probe. Any other state ignores the tap.
     */
    private fun onExplorerRowTapped() {
        val request = currentExplorerRequest()
        if (!explorerProbes.showRetry(request)) return
        explorerProbes.retry(request)
        renderExplorerRow()
    }

    private fun renderExplorerRow() {
        val status = explorerStatus ?: return
        val icon = explorerStatusIcon ?: return
        if (isFinishing || isDestroyed) return
        val request = currentExplorerRequest()
        val state = explorerProbes.health(request)
        val resolution = request.resolution
        val operator = (resolution as? ExplorerBinding.ExplorerResolution.Bound)
            ?.takeIf { it.kind == ExplorerBinding.ExplorerKind.PAIRED }
            ?.let {
                pairedExplorerOperator(
                    prefsUtil.apiEndPoint,
                    DojoDisplaySnapshot(
                        prefsUtil.dojoDisplayUrl,
                        prefsUtil.dojoDisplayName,
                        prefsUtil.dojoDisplayFlag,
                        prefsUtil.dojoDisplayJurisdiction,
                        prefsUtil.dojoDisplayNetwork,
                    ),
                    getString(R.string.dojo_unnamed),
                )
            }
        val decision = explorerProbes.liveliness(request)
        val row = ExplorerStatusRow.present(state.health, decision.phase)
        val text = when (row.text) {
            ExplorerRowText.NONE ->
                getString(R.string.explorer_status_none)
            ExplorerRowText.TOR_REQUIRED ->
                getString(R.string.explorer_status_tor_required)
            ExplorerRowText.TOR_STARTING ->
                getString(R.string.explorer_status_tor_starting)
            ExplorerRowText.BOUND ->
                getString(R.string.explorer_status_bound, state.hostLabel.orEmpty())
            ExplorerRowText.THIRD_PARTY ->
                getString(R.string.explorer_status_third_party, state.hostLabel.orEmpty())
            ExplorerRowText.CHECKING ->
                NetworkRowLiveliness.CHECKING
            ExplorerRowText.NOT_CHECKED ->
                NetworkRowLiveliness.NOT_CHECKED
            ExplorerRowText.COULD_NOT_CONFIRM ->
                NetworkRowLiveliness.COULD_NOT_CONFIRM
            ExplorerRowText.UNREACHABLE ->
                getString(R.string.explorer_status_unreachable)
        }
        val color = when (row.tone) {
            ExplorerRowTone.GREEN -> activeColor
            ExplorerRowTone.THIRD_PARTY -> thirdPartyColor
            ExplorerRowTone.QUIET -> quietColor
            ExplorerRowTone.AMBER -> waiting
            ExplorerRowTone.RED -> disabledColor
        }
        status.text = text
        icon.setColorFilter(color)
        val showRetry = explorerProbes.showRetry(request)
        val retryable = explorerRowRetryable(state.health, showRetry)
        val detail = explorerStatusDetail
        if (explorerOperatorVisible(state.health, operator) && detail != null && !showRetry) {
            detail.text = operator
            detail.visibility = View.VISIBLE
        } else if (!showRetry) {
            detail?.text = ""
            detail?.visibility = View.GONE
        }
        val description = if (retryable) {
            getString(R.string.explorer_row_retry_description, text)
        } else {
            null
        }
        NetworkRowRetry.bind(
            targets = listOf(explorerRow, explorerStatus, detail),
            detail = detail,
            showRetry = retryable,
            contentDescription = description,
            onRetry = { onExplorerRowTapped() },
        )
        if (explorerOperatorVisible(state.health, operator) && detail != null && !showRetry) {
            detail.text = operator
            detail.visibility = View.VISIBLE
        }
    }

    private fun setTorConnectionState(torState: TorState) {
        runOnUiThread {
            val now = System.currentTimeMillis()
            val ready = SentinelTorManager.isTorReady()
            TorStatusMemory.seedFromReady(ready, now)
            if (!ready &&
                torState.state == EnumTorState.ON &&
                torState.progressIndicator !in 1..99
            ) {
                TorStatusMemory.noteGap(now)
            }
            val row = TorStatusRow.present(
                state = torState.state,
                progress = torState.progressIndicator,
                torReady = ready,
                lastConfirmedAt = TorStatusMemory.lastConfirmedAt,
                now = now,
                gapStartedAt = TorStatusMemory.gapStartedAt,
                phase = SentinelTorManager.getLivenessPhase(),
            )
            if (row.clearConfirmed) TorStatusMemory.clear()
            if (row.recordConfirmed) TorStatusMemory.recordConfirmed(now)

            when (torState.state) {
                EnumTorState.ON -> {
                    torButton!!.text = getString(R.string.disable)
                    torButton!!.isEnabled = true
                    torRenewBtn!!.visibility = View.VISIBLE
                    // #648: one rotation at a time.
                    torRenewBtn!!.isEnabled =
                        SentinelTorManager.getLivenessPhase() == TorLivenessPhase.LIVE
                    // #99: ON lands at boot=5; the 5->100 climb is real work
                    // (relay handshake, consensus, descriptors, circuits).
                    // Render it with a stage summary in the Tor Browser's
                    // voice; plain "Enabled" only at boot=100, which is when
                    // the home light goes GREEN. A grace-held last green
                    // also uses "Enabled", never a stale bootstrap line.
                    when {
                        row.phaseLabel != null -> {
                            torConnectionStatus!!.text = row.phaseLabel
                        }
                        row.showEnabledText -> {
                            torConnectionStatus!!.text = getString(R.string.Enabled)
                        }
                        torState.progressIndicator in 1..99 -> {
                            torConnectionStatus!!.text =
                                torBootstrapStage(torState.progressIndicator)
                        }
                        else -> {
                            torConnectionStatus!!.text = getString(R.string.tor_initializing)
                        }
                    }
                }
                EnumTorState.STARTING -> {
                    torRenewBtn!!.visibility = View.INVISIBLE
                    torButton!!.text = getString(R.string.loading)
                    torButton!!.isEnabled = false
                    // #94: surface the bootstrap % so "Tor slow today" is
                    // distinguishable from "wallet struggling" at a glance.
                    torConnectionStatus!!.text =
                        if (torState.progressIndicator in 1..99) {
                            "${getString(R.string.tor_initializing)}\u2026 ${torState.progressIndicator}%"
                        } else {
                            getString(R.string.tor_initializing)
                        }
                }
                else -> {
                    torRenewBtn!!.visibility = View.INVISIBLE
                    torButton!!.text = getString(R.string.enable)
                    torButton!!.isEnabled = true
                    torConnectionStatus!!.text = getString(R.string.disabled)
                }
            }
            val color = when (row.tone) {
                TorRowTone.GREEN -> activeColor
                TorRowTone.QUIET -> quietColor
                TorRowTone.AMBER -> waiting
                TorRowTone.RED -> disabledColor
            }
            torConnectionIcon!!.setColorFilter(color)
            bindTorRetry(row.showRetry, torConnectionStatus?.text?.toString().orEmpty())
            refreshExplorerRow()
        }
    }

    private fun bindTorRetry(showRetry: Boolean, statusText: String) {
        val detail = torStatusDetail
        if (!showRetry) {
            detail?.text = ""
            detail?.visibility = View.GONE
        }
        val description = if (showRetry) {
            getString(R.string.network_row_retry_description, "Tor Routing", statusText)
        } else {
            null
        }
        NetworkRowRetry.bind(
            targets = listOf(torTitleBlock, torConnectionStatus, detail),
            detail = detail,
            showRetry = showRetry,
            contentDescription = description,
            onRetry = { onTorRowTapped() },
        )
    }

    /**
     * Re-read the current Tor snapshot. If the daemon is already [EnumTorState.OFF],
     * start it the same way the Enable button does. Never rotates the
     * identity and never stops a running or starting daemon.
     */
    private fun onTorRowTapped() {
        val state = SentinelTorManager.getTorState().state
        if (state == EnumTorState.OFF) {
            SentinelTorManager.start()
            prefsUtil.enableTor = true
            return
        }
        setTorConnectionState(SentinelTorManager.getTorState())
        setDojoStatus()
        maybeProbeDojo()
        refreshExplorerRow()
    }

    /**
     * #99: Tor-Browser-voice stage for the post-ON climb. Derived client-side
     * from progressIndicator only - the control-spec bootstrap phases are
     * monotonic and ordered (Tor spec 5.5), so the % is enough to locate the
     * stage. TorState stays untouched (declared non-change); code-set text
     * matches this file's #94 interpolation precedent.
     */
    private fun torBootstrapStage(progress: Int): String {
        val summary = when {
            progress in 1..19 -> "Reaching the first Tor relay\u2026"
            progress in 20..44 -> "Loading network consensus\u2026"
            progress in 45..74 -> "Loading relay directory info\u2026"
            progress in 75..89 -> "Building Tor circuits\u2026"
            else -> "Almost ready\u2026"
        }
        return "Tor $progress% - $summary"
    }

    private fun showDojoSetUpBottomSheet() {
        if (supportFragmentManager.findFragmentByTag(TAG_DOJO_SETUP) != null) return
        DojoConfigureBottomSheet.newInstance(
            requestKey = REQUEST_KEY_DOJO_SETUP,
            pairingScan = true,
        ).show(supportFragmentManager, TAG_DOJO_SETUP)
    }

    /** #220: re-reads Dojo and network prefs. Same work the old listener did. */
    private fun onDojoSetupFinished() {
        setDojoStatus()
        refreshExplorerRow()
        // #274: #273's pairing guard can flip the network flag
        // at Pair time while this activity sits behind the sheet -
        // re-render the Bitcoin Network row too, or it keeps the
        // pre-pairing network (and the wrong switch direction)
        // until the activity is recreated.
        setNetworkStatus()
        if (!prefsUtil.isAPIEndpointEnabled()) {
            Toast.makeText(applicationContext, getString(R.string.no_dojo_connected), Toast.LENGTH_SHORT).show()
        } else
            importAllXpubs()
    }

    /** The explorer probe runs only while this screen is visible. */
    override fun onStart() {
        super.onStart()
        screenStarted = true
        explorerProbes.onScreenStart()
        dojoProbedThisVisit = false
        refreshExplorerRow()
    }

    /**
     * #274 general case: any writer that flips the network flag or the
     * Dojo pairing while this activity sits stopped on the back stack
     * is reflected on return - not just the pairing sheet's dismiss.
     * Pure re-render: setNetworkStatus() re-derives from prefs, and
     * onNetworkSwitchTapped() re-derives again at tap time, so a stale
     * row can never act wrong.
     */
    override fun onAdmittedResume() {
        super.onAdmittedResume()
        // #409: attach BEFORE the first render so no tick can land between
        // the subscribe and the snapshot below; a mid-burst arrival gets
        // the current count immediately from subscribe's snapshot event.
        KeyRegistrationBurst.subscribe(burstListener)
        DojoReachability.subscribe(dojoReachabilityListener)
        setNetworkStatus()
        maybeProbeDojo()
        setDojoStatus()
        refreshExplorerRow()
    }

    override fun onStop() {
        screenStarted = false
        cancelDojoProbe()
        dojoProbedThisVisit = false
        explorerProbes.onScreenStop()
        super.onStop()
    }

    override fun onDestroy() {
        // #409: detach - a destroyed instance must not receive view
        // writes (the guard inside onBurstEvent is the backstop; this is
        // the clean exit). The burst itself keeps running on apiScope by
        // design (#85).
        KeyRegistrationBurst.unsubscribe(burstListener)
        DojoReachability.unsubscribe(dojoReachabilityListener)
        cancelDojoProbe()
        prefsUtil.removeListener(explorerPrefListener)
        explorerProbes.onScreenStop()
        super.onDestroy()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
