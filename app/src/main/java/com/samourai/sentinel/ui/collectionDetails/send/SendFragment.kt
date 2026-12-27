package com.samourai.sentinel.ui.collectionDetails.send

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Choreographer
import android.view.LayoutInflater
import android.view.View
import android.view.View.GONE
import android.view.View.VISIBLE
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.viewModelScope
import androidx.transition.TransitionManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.transition.MaterialContainerTransform
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncRoundSignal
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeFreshness
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.collapsedNormalPerVb
import com.samourai.sentinel.databinding.FragmentBroadcastTxBinding
import com.samourai.sentinel.databinding.FragmentSpendBinding
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.broadcast.BroadcastTx
import com.samourai.sentinel.ui.utils.AndroidUtil
import com.samourai.sentinel.ui.utils.PermissionResult
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.permissionResultOf
import com.samourai.sentinel.ui.utils.hideKeyboard
import com.samourai.sentinel.ui.views.codeScanner.CameraFragmentBottomSheet
import android.os.SystemClock
import com.samourai.sentinel.ui.utils.shouldAdmitScan
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.utils.startDocumentPickerForResult
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import com.samourai.sentinel.ui.views.acquireHideUntrustedOverlays
import com.samourai.sentinel.ui.views.refuseObscuredTouches
import com.samourai.sentinel.ui.views.releaseHideUntrustedOverlays
import com.samourai.sentinel.util.figuresFor
import com.samourai.wallet.util.FormatsUtilGeneric
import com.samourai.wallet.util.XPUB
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.registry.RegistryType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bouncycastle.util.encoders.Hex
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.NumberFormat
import java.util.*

class SendFragment : Fragment() {

    private var isBTCEditing = false
    private var isFiatEditing = false
    private var amountSats: Long = 0L
    private var rate: ExchangeRateRepository.Rate = ExchangeRateRepository.Rate("", 0)
    private val exchangeRateRepository: ExchangeRateRepository by inject(ExchangeRateRepository::class.java)
    private var address: String = ""
    private val feeRepository: FeeRepository by inject(FeeRepository::class.java)
    // #666: the wallet's display selection (BTC / sats / masked) and
    // street mode - the same singleton the home balance reads; the
    // diagram rows follow it at render time.
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private var feeLow: Long = 0L
    private var feeMed: Long = 0L
    private var feeHigh: Long = 0L
    // #784: the user moved the slider or turned Custom on; a refreshed
    // estimate then leaves their rate alone.
    private var userChoseFeeRate = false
    // #784: the freshness of the tiers this screen's slider is built on.
    private var appliedTiersFreshness: FeeFreshness = FeeFreshness.Defaults
    // #784: the repository tiers (per-kB, before normalisation) the slider was built on.
    private var appliedRepositoryTiers: Triple<Long, Long, Long>? = null
    var mCollection: PubKeyCollection? = null
    private val decimalFormat = DecimalFormat("##.00")
    // #77: the typed fee rate (and freshness note) on the fee selector.
    private var customFeeControl: CustomFeeControl? = null
    private var qrCodeString: String? = null
    private val decimalFormatBTC = DecimalFormat("#")
    private var _fragmentSpendBinding: FragmentSpendBinding? = null
    private val fragmentSpendBinding get() = _fragmentSpendBinding!!
    private var indexPubSelector = -1
    val viewModel: SendViewModel by viewModels()
    private var availableBalance: Long = 0L
    // #190: the account's spendable figure; availableBalance is this, or the
    // pinned coins' total while a manual selection is in force.
    // #612: only shown until the account's coins load; after that the
    // figure is the ViewModel's selectableSpendable, summed from the coins.
    private var accountSpendable: Long = 0L

    // #385: one open per destination. A second tap while the first
    // screen is still opening used to start another transform (or
    // another activity) on top of the first.
    private val unsignedScreen = ScreenLatch()
    private val broadcastScreen = ScreenLatch()

    // #706: the Compose tap has started a review that is not open yet.
    // It opens when the diagram has painted and the QR outcome is ready:
    // animated frames, or (#785) the oversized-QR file-export fallback.
    private var reviewPending = false
    private var diagramLanded = false
    private var qrLanded = false
    private val exportMenu = ScreenLatch()

    // #350: the shared scan-gate state, the #247/#248 shape - payload and
    // clock stamp of the last admitted decode (valid or not). The sheet's
    // decode callback re-fires while the same QR sits in frame; the gate
    // keeps a repeat inside the window out of the listeners below.
    private var lastDecodePayload: String? = null
    private var lastDecodeAtMs: Long = 0L

    // #635: while true, the To field's text watcher is replaying the
    // picker's fresh address and must not re-file it as a typed
    // (external) destination.
    private var applyingOwnDestination = false

    // #713 leg-7: while true, the zebra re-stripe is replaying the To
    // field's own text - neither text watcher may react to it.
    private var stripingToField = false

    private val HARDENED = 2147483648
    private val PREMIX_ACC = 2147483645L

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
    ): View? {
        _fragmentSpendBinding = FragmentSpendBinding.inflate(inflater, container, false)
        val view = fragmentSpendBinding.root
        return view
    }

    override fun onDestroyView() {
        cancelQr()
        reviewPending = false
        activity?.window?.releaseHideUntrustedOverlays(this)
        super.onDestroyView()
    }

    override fun onResume() {
        // #385: Broadcast is its own activity. The latch stays held from
        // the tap until this fragment is on screen again, so a second
        // tap before the activity covers us is ignored, and a tap after
        // Back is a new broadcast.
        broadcastScreen.tryClose()
        if (indexPubSelector != -1 && indexPubSelector != 0)
            setBalance(mCollection!!.pubs[indexPubSelector-1])
        else
            setBalance(mCollection!!.pubs[findFirstNonAddressPubkey()-1])
        viewModel.refreshUnsyncedPubs()
        super.onResume()
    }

    fun setIndexPubSelector(index: Int) {
        indexPubSelector = index
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // #565: compose and the in-sheet broadcast confirm refuse
        // obscured taps; the host Activity window hides overlays on
        // API 31+. Released in onDestroyView so Collection Details
        // does not keep the hide after Send leaves.
        activity?.window?.acquireHideUntrustedOverlays(this)
        fragmentSpendBinding.composeBtn.refuseObscuredTouches()
        fragmentSpendBinding.fragmentBroadcastTx.broadCastTransactionBtn.refuseObscuredTouches()
        context?.cacheDir?.let { viewModel.bindShareCache(it) }

        parentFragmentManager.setFragmentResultListener(REQUEST_SCAN_PAYMENT, viewLifecycleOwner) { _, bundle ->
            val decoded = bundle.getString(CameraFragmentBottomSheet.RESULT_TEXT) ?: return@setFragmentResultListener

            // #350: the #247/#248 scan gate at the consumer. The sheet's
            // decode callback re-fires while the same QR sits in frame, and the
            // scan-time advisory below would toast on every frame without it.
            val now = SystemClock.elapsedRealtime()
            if (!shouldAdmitScan(lastDecodePayload, lastDecodeAtMs, decoded, now)) {
                return@setFragmentResultListener
            }
            lastDecodePayload = decoded
            lastDecodeAtMs = now
            if (FormatsUtilGeneric.getInstance().isBitcoinUri(decoded)) {
                // #350: the amount can be absent (bech32 fallback, no ?amount=) -
                // null-safe above. The verdict is on the extracted address.
                val scannedAddress = FormatsUtilGeneric.getInstance().getBitcoinAddress(decoded)
                fragmentSpendBinding.btcAddress.setText(scannedAddress)
                adviseScannedPayment(scannedAddress)
                val satsAmount = FormatsUtilGeneric.getInstance().getBitcoinAmount(decoded)?.toDoubleOrNull() ?: 0.0
                fragmentSpendBinding.btcEditText.setText(MonetaryUtil.getInstance().getBTCDecimalFormat(satsAmount.toLong()))
            } else if (decoded.length < 100) {
                fragmentSpendBinding.btcAddress.setText(decoded)
                adviseScannedPayment(decoded)
            }
            (parentFragmentManager.findFragmentByTag(TAG_SCAN) as? CameraFragmentBottomSheet)?.dismiss()
        }
        parentFragmentManager.setFragmentResultListener(REQUEST_SCAN_ADDRESS, viewLifecycleOwner) { _, bundle ->
            val decoded = bundle.getString(CameraFragmentBottomSheet.RESULT_TEXT) ?: return@setFragmentResultListener

            // #350: the #247/#248 scan gate at the consumer. The sheet's
            // decode callback re-fires while the same QR sits in frame, and the
            // scan-time advisory below would toast on every frame without it.
            val now = SystemClock.elapsedRealtime()
            if (!shouldAdmitScan(lastDecodePayload, lastDecodeAtMs, decoded, now)) {
                return@setFragmentResultListener
            }
            lastDecodePayload = decoded
            lastDecodeAtMs = now
            if (decoded.length < 100) {
                fragmentSpendBinding.btcAddress.setText(decoded)
                adviseScannedPayment(decoded)
            }
            (parentFragmentManager.findFragmentByTag(TAG_SCAN) as? CameraFragmentBottomSheet)?.dismiss()
        }

        decimalFormatBTC.minimumIntegerDigits = 1
        decimalFormatBTC.minimumFractionDigits = 8
        decimalFormatBTC.maximumFractionDigits = 8

        exchangeRateRepository.getRateLive().observe(this.viewLifecycleOwner) {
            rate = it
            DecimalFormat.getNumberInstance().currency = Currency.getInstance(rate.currency)
        }

        fragmentSpendBinding.fragmentComposeTx.totalBTC.setOnClickListener { spendAvailable() }
        fragmentSpendBinding.fragmentComposeTx.textView12.setOnClickListener { spendAvailable() }

        watchAddressAndAmount()

        fragmentSpendBinding.toEditText.setEndIconOnClickListener {
            val string = AndroidUtil.getClipBoardString(requireContext())
            fragmentSpendBinding.btcAddress.setText(string)
        }

        setBalance(mCollection!!.pubs[findFirstNonAddressPubkey()-1])

        if (isAdded) {
            setPubKeySelector()
            if (indexPubSelector != -1) {
                setDropDownPub(indexPubSelector)
            }
        }


        setUpFee()

        fragmentSpendBinding.fragmentBroadcastTx.broadCastTransactionBtn.setOnClickListener {
            // #385: same latch as COMPOSE. startActivity does not cover
            // the button until the new window is up, so a second tap
            // stacked a second Broadcast screen.
            if (!broadcastScreen.tryOpen()) return@setOnClickListener
            // #635: proceed re-verifies the reviewed wallet. A reviewed
            // input spent or frozen since the review closes it (the
            // freshReview observer toasts) and the broadcast never starts.
            if (!viewModel.recheckReviewedInputs()) {
                broadcastScreen.tryClose()
                return@setOnClickListener
            }
            val host = context
            if (host == null) {
                broadcastScreen.tryClose()
                return@setOnClickListener
            }
            startActivity(Intent(host, BroadcastTx::class.java))
        }

        viewModel.psbtLive.observe(viewLifecycleOwner) {
            // #671: the PSBT hex card is gone from the review sheet -
            // Copy/Export read this same reviewed snapshot.
            generateQRCode(it)
            qrCodeString = it
        }

        // #635: paint the pre-QR diagram for the snapshot the screen
        // just opened - and clear the card when the review closes.
        // #706: its landing is one half of what opens the review.
        viewModel.txDiagram.observe(viewLifecycleOwner) {
            renderTxDiagram(it)
            if (reviewPending) {
                diagramLanded = true
                openReviewWhenReady()
            }
        }

        // #566: a reviewed input was spent or frozen. Close the review
        // and say so. An unrelated coin change does not post this.
        viewModel.freshReview.observe(viewLifecycleOwner) { resId ->
            if (resId == null || _fragmentSpendBinding == null) return@observe
            viewModel.consumeFreshReview()
            toast(resId)
            closeUnsignedScreen()
        }
        // #635: the fresh-destination verdict - confirmed or refused -
        // is said out loud, once.
        viewModel.destinationNotice.observe(viewLifecycleOwner) { resId ->
            if (resId == null) return@observe
            viewModel.consumeDestinationNotice()
            // #635: a confirmed own destination lands its fresh
            // address in the To field; the watcher guard keeps the
            // replay from filing it as a typed external destination.
            // #873: an automatic swap before compose lands its fresh
            // address in To the same way, and keeps the label beside it.
            if (resId == R.string.send_destination_fresh_confirmed ||
                resId == R.string.send_freshness_autoswapped
            ) {
                // #729 item 3: a swap is the one To change the label
                // the user typed survives - read it now (the latest
                // text, not a copy from the tap) and put it back below.
                val keptLabel = fragmentSpendBinding.destinationLabelEditText.text?.toString()
                    .takeIf { viewModel.lastConfirmedWasSwap() }
                applyingOwnDestination = true
                fragmentSpendBinding.btcAddress.setText(
                    viewModel.destinationAddress()
                )
                applyingOwnDestination = false
                // The To change above cleared the label; any other To
                // change still does.
                if (keptLabel != null) {
                    fragmentSpendBinding.destinationLabelEditText.setText(keptLabel)
                }
            }
            // #646 leg 4: a confirmed verdict names the index the walk
            // landed on, so a counter/walk divergence can never hide
            // behind a bare "confirmed" again.
            val walked = viewModel.destinationWalkIndex()
            if (resId == R.string.send_freshness_autoswapped) {
                // The advisory under To says what happened; no toast.
            } else if (resId == R.string.send_destination_fresh_confirmed && walked != null) {
                val host = context
                if (host != null) {
                    Toast.makeText(
                        host,
                        host.getString(
                            // #729: never say "confirmed, unused" while the
                            // freshness note says it could not be confirmed.
                            if (viewModel.destinationFreshness.value == null) {
                                R.string.send_destination_fresh_confirmed_index
                            } else {
                                R.string.send_destination_fresh_unconfirmed_index
                            },
                            walked
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                toast(resId)
            }
        }
        // A do-not-spend mark does not rewrite the UTXO rows, so the
        // table observer never sees a freeze on its own. #612: the figure
        // and the pool compose spends are re-derived with it.
        UtxoMetaUtil.blockedChanges.observe(viewLifecycleOwner) {
            viewModel.onDoNotSpendChanged()
        }

        // #730: the reviewed offer's re-check state - warning
        // only, never a block. Null hides the card: no reviewed
        // automatic offer, or no opinion about it.
        viewModel.offerReview.observe(viewLifecycleOwner) { renderOfferReview() }
        // #730: the explicit recompose tap - ViewModel-owned and
        // fail-safe; the button only ever enables on a STALE
        // verdict, and Broadcast stays reachable throughout.
        fragmentSpendBinding.fragmentBroadcastTx.staleOfferRecomposeButton.setOnClickListener {
            viewModel.recomposeStaleOffer()
        }

        viewModel.validSpend.observe(viewLifecycleOwner) {
            fragmentSpendBinding.composeBtn.isEnabled = it
            fragmentSpendBinding.composeBtn.alpha = if (it) 1f else 0.6f
        }

        // #669/#685: the compose progress pair - the bar and its line
        // live in the bottom strip now, above the Compose button, and
        // show while selection validation runs OR the Compose-tap work
        // does, so the button's wait reads as work in progress, not as
        // a dead button.
        viewModel.composing.observe(viewLifecycleOwner) { renderComposeStatus() }

        // #294: say why the button is disabled, on the field responsible.
        viewModel.spendBlocker.observe(viewLifecycleOwner) { showSpendBlocker(it) }
        fragmentSpendBinding.composeRetryBtn.setOnClickListener { viewModel.retryCompose() }
        viewModel.unsyncedXpubNote.observe(viewLifecycleOwner) { note ->
            val label = fragmentSpendBinding.unsyncedXpubNote
            label.text = note.orEmpty()
            label.visibility = if (note.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        // #702: the neutral round note - up while a sync round has the
        // verdict quieted, gone the moment an honest verdict lands.
        viewModel.roundNotice.observe(viewLifecycleOwner) { resId ->
            val note = fragmentSpendBinding.roundNote
            note.text = resId?.let { getString(it) }.orEmpty()
            note.visibility = if (resId == null) View.GONE else View.VISIBLE
        }
        viewModel.selectableSpendable.observe(viewLifecycleOwner) { showAvailable() }

        setUpCoinControl()
        setUpDestinationPicker()

        fragmentSpendBinding.fragmentBroadcastTx.psbtCopyBtn.setOnClickListener {
            val psbt = viewModel.psbtLive.value
            if (psbt?.length == 0) {
                return@setOnClickListener
            }
            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
            val clipData = ClipData
                    .newPlainText("PSBT", psbt)
            if (cm != null) {
                cm.setPrimaryClip(clipData)
                Toast.makeText(context, getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT)
                        .show()
            }
        }

        // #612: a spend-all sends the coins' total minus the miner fee.
        // setBtcEdit does not count as an edit, so spend-all stays on.
        viewModel.spendAllSentSats.observe(viewLifecycleOwner) { sent ->
            if (sent == null || _fragmentSpendBinding == null || !viewModel.isSpendAll()) {
                return@observe
            }
            amountSats = sent
            setBtcEdit(SatsAmount.formatBtc(sent))
            setFiatFor(sent)
        }

        viewModel.minerFee.observe(viewLifecycleOwner) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.totalMinerFee.text = it
        }

        fragmentSpendBinding.fragmentBroadcastTx.psbtShareBtn.setOnClickListener { view1 ->
            // #385: a second tap before the menu window is up showed
            // another menu on top of the first. Dismiss (item chosen
            // or cancelled) releases it, so Export works again.
            if (!exportMenu.tryOpen()) return@setOnClickListener
            val popup = PopupMenu(requireContext(), view1)
            popup.setOnDismissListener { _ -> exportMenu.tryClose() }
            popup.menuInflater.inflate(R.menu.send_share_menu, popup.menu)
            popup.setOnMenuItemClickListener {
                when (it.itemId) {
                    R.id.menu_share_as_text -> sharePsbtAsText()
                    R.id.menu_save_as_psbt -> {
                        sharePSBTFile()
                    }
                    R.id.menu_share_psbt -> {
                        shareReviewedPsbt()
                    }
                    R.id.menu_save_as_text_file -> {
                        saveTxtFile()
                    }
                }
                true
            }
            popup.show()
        }

        fragmentSpendBinding.composeBtn.setOnClickListener {
            it.hideKeyboard()
            // #385: one Unsigned Transaction screen. The second tap of a
            // double tap used to call makeTx() and containerTransform
            // again while the first transform was still running; Back
            // then left that second screen up. A compose that produces
            // no PSBT releases the latch so the form can be retried.
            if (!unsignedScreen.tryOpen()) return@setOnClickListener
            // #685/#706: the bar goes up at the tap and a frame draws
            // with it BEFORE the compose work starts - the work used to
            // run inside this handler, so the frame never drew and only
            // the status bar colour (a window attribute, applied apart
            // from the view tree) showed. The review opens once the
            // diagram and the QR frames have both landed.
            reviewPending = true
            diagramLanded = false
            qrLanded = false
            viewModel.beginComposeTap()
            afterBarFrame { composeTap() }
        }

        setUpToolbar()
    }

    /**
     * #350: the scan-time verdict - the moment of scan says something.
     * The #334 inline field errors still land afterwards off the
     * watcher, and manual typing keeps its own toast; what was missing
     * is the advisory AT scan: invalid payloads named at the moment of
     * scan, and a well-formed address for the OTHER network named too -
     * FormatsUtil.isValidBitcoinAddress decodes bech32 without comparing
     * the HRP to the active network, so a mainnet bc1 scans as valid on
     * a testnet rig and the watcher stays silent (#294 classifier here).
     */
    private fun adviseScannedPayment(scanned: String?) {
        if (scanned == null || scanned.isBlank() ||
            !FormatsUtil.isValidBitcoinAddress(scanned)
        ) {
            Toast.makeText(requireContext(), getString(R.string.send_error_invalid_address), Toast.LENGTH_LONG).show()
            return
        }
        if (viewModel.isWrongNetworkAddress(scanned)) {
            Toast.makeText(requireContext(), getString(R.string.send_error_wrong_network), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * #706: run [work] once a frame carrying the compose bar has been
     * drawn. The first frame callback runs at the start of the frame
     * that lays out and draws the bar; the second at the start of the
     * next, after that frame was handed to the renderer.
     */
    private fun afterBarFrame(work: () -> Unit) {
        val choreographer = Choreographer.getInstance()
        choreographer.postFrameCallback {
            choreographer.postFrameCallback {
                if (_fragmentSpendBinding != null && reviewPending) work()
            }
        }
    }

    /** #706: the Compose-tap work - makeTx, then the diagram build. */
    private fun composeTap() {
        // #644: the label typed beside To is noted at compose, for a
        // typed external destination and (#729) for a verified
        // own-collection pick alike, but only held for the review: it
        // is written when a transaction paying that address is
        // broadcast, so backing out of the review stores nothing. An
        // own pick's label is stored so the fresh-address walk does
        // not count it, so it never marks the receive address as
        // handed out. A blank label notes nothing.
        viewModel.setDestinationLabel(
            fragmentSpendBinding.destinationLabelEditText.text?.toString().orEmpty()
        )
        if (!viewModel.makeTx()) {
            unsignedScreen.tryClose()
            when (viewModel.takeSnapshotError()) {
                SendViewModel.PsbtSnapshotError.REBUILD_IN_FLIGHT ->
                    // #702: a round in flight is the likelier reason
                    // a rebuild is owed - say that, not "rebuilding".
                    if (SyncRoundSignal.isRoundInFlight) {
                        toast(R.string.send_syncing_input_note)
                    } else {
                        toast(R.string.send_psbt_rebuilding)
                    }
                SendViewModel.PsbtSnapshotError.UNUSABLE ->
                    toast(R.string.send_psbt_unusable)
                null -> Unit
            }
            // #685: no review opens - the bar comes down here.
            reviewPending = false
            viewModel.endComposeTap()
            return
        }
        viewModel.buildTxDiagram()
    }

    /**
     * #706: open the review once the diagram has painted and the QR
     * outcome is ready, so the bar is up from the tap until the screen
     * is there. #785: exceeding the QR frame cap is also a completed QR
     * outcome; the review opens with file export instead of animation.
     */
    private fun openReviewWhenReady() {
        if (!reviewPending || !diagramLanded || !qrLanded) return
        reviewPending = false
        viewModel.endComposeTap()
        requireActivity().window.statusBarColor = ContextCompat.getColor(requireContext(), R.color.v3_accent)
        containerTransform(fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView, fragmentSpendBinding.composeBtn)
    }

    private fun setUpToolbar() {
        fragmentSpendBinding.fragmentBroadcastTx.unsignedTxToolbar.setNavigationOnClickListener {
            closeUnsignedScreen()
        }
        fragmentSpendBinding.sendAppBar.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.mpm_black))
        (activity as SentinelActivity).window.navigationBarColor = ContextCompat.getColor(requireContext(), R.color.grey_homeActivity)
        fragmentSpendBinding.sendAppBar.setNavigationOnClickListener {
            requireActivity().onBackPressed()
        }

        fragmentSpendBinding.sendAppBar.setOnMenuItemClickListener { menu ->
            if (menu.itemId == R.id.action_scan_qr) {
                if (!AndroidUtil.isPermissionGranted(
                        Manifest.permission.CAMERA,
                        requireContext()
                    )
                ) {
                    this.askCameraPermission()
                } else {
                    showScanner(REQUEST_SCAN_PAYMENT)
                }
            }
            true
        }
    }

    fun askCameraPermission() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(resources.getString(R.string.permission_alert_dialog_title_camera))
            .setMessage(resources.getString(R.string.permission_dialog_message_camera))
            .setNegativeButton(resources.getString(R.string.no)) { _, _ ->
                Toast.makeText(context, getString(R.string.camera_permission_denied), Toast.LENGTH_LONG).show()
            }
            .setPositiveButton(resources.getString(R.string.yes)) { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA),
                        SentinelActivity.CAMERA_PERMISSION
                    )
                }
            }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // NOTE: grantResults can be EMPTY when the dialog is cancelled - never index it directly.
        if (requestCode != SentinelActivity.CAMERA_PERMISSION) return
        when (permissionResultOf(grantResults)) {
            // #446: the toolbar scan is a payment scan (URI amount plus
            // address). The grant arm used to open the address-only
            // scanner, and a denial still opened that sheet. Open the
            // same payment scanner the already-granted toolbar path uses,
            // and leave the send screen alone when the camera is refused.
            PermissionResult.GRANTED -> showScanner(REQUEST_SCAN_PAYMENT)
            PermissionResult.DENIED ->
                Toast.makeText(context, getString(R.string.camera_permission_denied), Toast.LENGTH_LONG).show()
            PermissionResult.CANCELLED -> Unit
        }
    }

    /**
     * #385: the scan icon is showAsAction=always, so a double tap can
     * arrive before the sheet's window takes the gesture. One sheet
     * per tag, the same guard the coin picker already uses. isAdded
     * covers the permission dialog outliving the fragment.
     */
    private fun showScanner(requestKey: String) {
        if (!isAdded) return
        if (parentFragmentManager.findFragmentByTag(TAG_SCAN) != null) return
        CameraFragmentBottomSheet.newInstance(requestKey)
            .show(parentFragmentManager, TAG_SCAN)
    }


    private fun sharePsbtAsText() {
        val psbtString = viewModel.psbtLive.value
        val sendIntent: Intent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, psbtString)
            type = "text/plain"
        }
        val shareIntent = Intent.createChooser(sendIntent, null)
        try {
            startActivity(shareIntent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "PSBT text share failed")
            toast(R.string.send_share_failed)
        }
    }

    /**
     * Removes a share cache file that was not handed off.
     * A false return is logged without the path or the PSBT payload.
     */
    private fun deleteShareCache(psbtFile: File) {
        if (psbtFile.delete()) return
        Timber.w("PSBT share cache file was not deleted")
    }

    /**
     * #566: share the reviewed bytes. The cache file is that snapshot,
     * not whatever the composer holds after a resume. A failure here
     * (missing snapshot, FileProvider, no share target) is a message.
     */
    private fun shareReviewedPsbt() {
        val host = context ?: return
        val psbtFile = PsbtShareFiles.create(host.cacheDir)
        val outcome = PsbtFileExport.write(
            bytes = viewModel.getPsbtBytes(),
            params = SentinelState.getNetworkParam(),
            documentAlreadyExists = false,
            open = { psbtFile.outputStream() },
            delete = { if (psbtFile.exists()) psbtFile.delete() else true },
        )
        if (outcome !is PsbtFileExport.Outcome.Saved) {
            toast(PsbtFileExport.messageRes(outcome, sharing = true))
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                host,
                "${host.packageName}.provider",
                psbtFile
            )
            startActivity(PsbtShareFiles.chooser(uri))
        } catch (e: CancellationException) {
            // Cancellation is not a share failure. We still remove the cache
            // file, then let the cancellation propagate.
            deleteShareCache(psbtFile)
            throw e
        } catch (e: Exception) {
            // A chooser or setup failure removes the cache file we just wrote.
            // When deletion returns false, we log a warning with no path and
            // no payload.
            deleteShareCache(psbtFile)
            Timber.w(e, "PSBT share failed")
            toast(R.string.send_share_failed)
        }
    }

    private fun sharePSBTFile() {
        val refusal = PsbtFileExport.refusal(
            viewModel.getPsbtBytes(),
            SentinelState.getNetworkParam(),
        )
        if (refusal != null) {
            toast(
                if (refusal == PsbtFileExport.Refusal.MISSING) {
                    R.string.send_export_again
                } else {
                    R.string.send_psbt_unusable
                }
            )
            return
        }
        val fileUUID = UUID.randomUUID()
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_TITLE, "${fileUUID}.psbt")
        }
        startDocumentPickerForResult(intent, REQ_CODE_SAVE_PSBT)
    }

    private fun saveTxtFile() {
        val refusal = PsbtFileExport.textRefusal(
            viewModel.psbtLive.value,
            SentinelState.getNetworkParam(),
        )
        if (refusal != null) {
            toast(
                if (refusal == PsbtFileExport.Refusal.MISSING) {
                    R.string.send_export_again
                } else {
                    R.string.send_psbt_unusable
                }
            )
            return
        }
        val fileUUID = UUID.randomUUID()
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain" // Set the MIME type for text files
            putExtra(Intent.EXTRA_TITLE, "${fileUUID}.txt")
        }
        startDocumentPickerForResult(intent, REQ_CODE_SAVE_TXT)
    }

    /**
     * #361: the two save doors' results, consumed by the fragment that
     * launched them - the #362 fragment-side shape. The text door still
     * reads the reviewed snapshot at result time.
     *
     * #566: the PSBT door writes that same snapshot and nothing else.
     * If the process died while the picker was open, the snapshot is
     * gone: delete the empty document and ask for another export. Do
     * not compose a new PSBT to fill it.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CODE_SAVE_PSBT && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            val outcome = PsbtFileExport.write(
                bytes = viewModel.getPsbtBytes(),
                params = SentinelState.getNetworkParam(),
                documentAlreadyExists = true,
                open = { context?.contentResolver?.openOutputStream(uri, "rwt") },
                delete = { context?.let { PsbtFileExport.deleteExportedDocument(it, uri) } ?: false },
            )
            if (outcome is PsbtFileExport.Outcome.Saved) {
                view?.let { parent ->
                    requireActivity().showFloatingSnackBar(parent, text = "File saved to ${uri.path}")
                }
            } else {
                toast(PsbtFileExport.messageRes(outcome, sharing = false))
            }
        }
        else if (requestCode == REQ_CODE_SAVE_TXT && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            val host = context ?: return
            val outcome = PsbtFileExport.writeText(
                text = viewModel.psbtLive.value,
                params = SentinelState.getNetworkParam(),
                documentAlreadyExists = true,
                open = { host.contentResolver.openOutputStream(uri, "rwt") },
                delete = { PsbtFileExport.deleteExportedDocument(host, uri) },
            )
            if (outcome is PsbtFileExport.Outcome.Saved) {
                view?.let { parent ->
                    requireActivity().showFloatingSnackBar(parent, text = "Txt file saved to ${uri.path}")
                }
            } else {
                toast(PsbtFileExport.messageRes(outcome, sharing = false))
            }
        }
    }

    /**
     * #294: puts the reason composing is blocked on the field that caused it.
     *
     * An empty address or amount carries no message - the user has not
     * finished typing and does not need telling. Everything else names the
     * problem: a malformed address, an address for the other network, an
     * amount beyond the spendable balance, or no Dojo paired.
     */
    private fun showSpendBlocker(blocker: SendViewModel.SpendBlocker) {
        val addressError = when (blocker) {
            SendViewModel.SpendBlocker.INVALID_ADDRESS ->
                getString(R.string.send_error_invalid_address)
            SendViewModel.SpendBlocker.WRONG_NETWORK ->
                getString(R.string.send_error_wrong_network)
            SendViewModel.SpendBlocker.DESTINATION_UNVERIFIED ->
                getString(R.string.send_destination_unverified)
            SendViewModel.SpendBlocker.CHANGE_IS_DESTINATION ->
                getString(R.string.send_error_change_is_destination)
            else -> null
        }
        val amountError = when (blocker) {
            SendViewModel.SpendBlocker.NO_FUNDS ->
                getString(R.string.send_error_no_funds)
            SendViewModel.SpendBlocker.INSUFFICIENT_FUNDS ->
                getString(R.string.send_error_insufficient_funds)
            SendViewModel.SpendBlocker.CANNOT_COMPOSE ->
                getString(R.string.send_error_cannot_compose)
            SendViewModel.SpendBlocker.SELECTION_INSUFFICIENT ->
                getString(R.string.send_error_selection_insufficient)
            SendViewModel.SpendBlocker.SELECTION_BLOCKED ->
                getString(R.string.send_error_selection_blocked)
            SendViewModel.SpendBlocker.SELECTION_MISSING ->
                getString(R.string.send_error_selection_missing)
            else -> null
        }
        // #706/#673: both lines go to the advisory container under the
        // amount rows, never into a field's own error slot - that grew
        // the BTC box and pushed the amount rows out of line.
        setAdvisory(fragmentSpendBinding.addressAdvisory, addressError)
        setAdvisory(fragmentSpendBinding.amountAdvisory, amountError)
        renderComposeStatus()
    }

    private fun setAdvisory(line: TextView, text: String?) {
        line.text = text.orEmpty()
        line.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * #612/#685/#706: the one status row above COMPOSE - the bar and its
     * line while inputs and fee calculate ("Calculating...") and from the
     * Compose tap until the review opens ("Composing..."), or the reason
     * a Dojo or prev-tx failure stopped the compose, with Retry. A Dojo
     * failure is not the amount's fault, so it is shown here instead of
     * under BTC.
     */
    private fun renderComposeStatus() {
        showComposeStatus(viewModel.spendBlocker.value ?: SendViewModel.SpendBlocker.NONE)
    }

    private fun showComposeStatus(blocker: SendViewModel.SpendBlocker) {
        val binding = _fragmentSpendBinding ?: return
        val failure = when (blocker) {
            // #612: no Dojo paired speaks here, once - with the #702
            // refusal it replaces under BTC (same state, named once).
            SendViewModel.SpendBlocker.NO_DOJO ->
                getString(R.string.send_error_no_dojo)
            SendViewModel.SpendBlocker.DOJO_UNREACHABLE ->
                getString(R.string.send_error_dojo_unreachable)
            SendViewModel.SpendBlocker.PREV_TX_UNVERIFIED ->
                getString(R.string.send_error_prev_tx_unverified)
            else -> null
        }
        // A pending review keeps the bar up even if a validation verdict
        // posted just before the tap lands after it and clears the flag.
        val working = (viewModel.composing.value == true || reviewPending) && failure == null
        binding.computingBar.visibility = if (working) View.VISIBLE else View.GONE
        val line = when {
            failure != null -> failure
            working -> getString(
                if (reviewPending) R.string.send_composing_tap else R.string.send_computing
            )
            else -> ""
        }
        binding.composeStatusText.text = line
        binding.composeStatusText.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
        binding.composeStatusRow.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
        binding.composeRetryBtn.visibility =
            if (failure != null && blocker.canRetry) View.VISIBLE else View.GONE
    }

    /**
     * #190: the coin control affordance. "Automatic" stays the default; the
     * picker pins an exact input set into the ViewModel, and this row shows
     * which mode the next compose will use. While coins are pinned, the
     * available figure (and the tap-to-spend-all on it) is their total, so
     * "spend all" spends exactly the pinned coins.
     */
    private fun setUpCoinControl() {
        val compose = fragmentSpendBinding.fragmentComposeTx
        val openPicker = View.OnClickListener {
            if (childFragmentManager.findFragmentByTag(CoinPickerBottomSheet.TAG) == null) {
                CoinPickerBottomSheet().show(childFragmentManager, CoinPickerBottomSheet.TAG)
            }
        }
        compose.coinControlBtn.setOnClickListener(openPicker)
        compose.coinControlRow.setOnClickListener(openPicker)

        viewModel.pinnedTotal.observe(viewLifecycleOwner) { renderCoinControl() }
        viewModel.pinnedOutpoints.observe(viewLifecycleOwner) { renderCoinControl() }
    }

    /**
     * #635: the destination affordance - open the own-collection
     * picker. One sheet per tag, the coin picker's guard.
     */
    private fun setUpDestinationPicker() {
        // #729 item 3: the used own address card - keep, or swap to the
        // fresh Deposit address it already shows. Advisory only.
        viewModel.reusedAddress.observe(viewLifecycleOwner) { card ->
            if (_fragmentSpendBinding == null) return@observe
            renderReuseCard(fragmentSpendBinding, card)
        }
        // #729: one freshness message for a picked or swapped address;
        // it refreshes while a sync runs and clears once the walk is
        // confirmed against a finished sync.
        viewModel.destinationFreshness.observe(viewLifecycleOwner) { note ->
            if (_fragmentSpendBinding == null) return@observe
            renderDestinationFreshnessNote()
        }
        // #873: the advisory after an automatic swap before compose.
        viewModel.autoSwapAdvisory.observe(viewLifecycleOwner) {
            if (_fragmentSpendBinding == null) return@observe
            renderDestinationFreshnessNote()
        }

        fragmentSpendBinding.reusedAddressKeepBtn.setOnClickListener {
            viewModel.keepUsedAddress()
        }
        fragmentSpendBinding.reusedAddressSwapBtn.setOnClickListener {
            // the address on the card is the address the tap commits
            val shown = viewModel.reusedAddress.value
            val fresh = shown?.freshAddress
            val freshIndex = shown?.freshIndex
            if (fresh != null && freshIndex != null) {
                viewModel.swapToFreshOwnAddress(fresh, freshIndex)
            }
        }
        fragmentSpendBinding.destinationPickerBtn.setOnClickListener {
            if (childFragmentManager.findFragmentByTag(DestinationPickerBottomSheet.TAG) == null) {
                DestinationPickerBottomSheet()
                    .show(childFragmentManager, DestinationPickerBottomSheet.TAG)
            }
        }
    }

    /**
     * #729/#873: the note under To. A freshness note wins while it
     * stands; otherwise the advisory of an automatic swap before
     * compose, if there is one.
     */
    private fun renderDestinationFreshnessNote() {
        val binding = _fragmentSpendBinding ?: return
        val view = binding.destinationFreshnessNote
        val note = viewModel.destinationFreshness.value
        val swapped = viewModel.autoSwapAdvisory.value
        val text = when {
            note != null -> freshnessNoteText(view.context, note)
            swapped != null -> view.context.getString(
                R.string.send_freshness_autoswapped,
                freshnessCollectionName(view.context, swapped),
            )
            else -> ""
        }
        view.text = text
        view.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderCoinControl() {
        if (_fragmentSpendBinding == null) return
        val pinned = viewModel.pinnedOutpoints.value ?: emptySet()
        val pinnedTotal = viewModel.pinnedTotal.value
        fragmentSpendBinding.fragmentComposeTx.coinControlMode.text =
            if (pinned.isEmpty()) {
                getString(R.string.coin_picker_mode_auto)
            } else {
                getString(
                    R.string.coin_picker_mode_pinned,
                    pinned.size,
                    // #643: the pinned total rides the same display door.
                    StreetModeDisplay.formatBalance(
                        pinnedTotal ?: 0L, prefsUtil.balanceDisplayMode, prefsUtil.streetMode == true
                    )
                )
            }
        showAvailable()
    }

    private fun showAvailable() {
        if (_fragmentSpendBinding == null) return
        val pinnedTotal = viewModel.pinnedTotal.value
        val pinned = !viewModel.pinnedOutpoints.value.isNullOrEmpty()
        // #612: the sum of the coins compose spends (#612 fix 1).
        val pool = viewModel.selectableSpendable.value
        availableBalance = if (pinned && pinnedTotal != null) {
            pinnedTotal
        } else {
            pool ?: accountSpendable
        }
        // #643: the available figure follows the wallet's display selection
        // through the one formatter door - street mode masks it with the rest.
        fragmentSpendBinding.fragmentComposeTx.totalBTC.text =
            StreetModeDisplay.formatBalance(
                availableBalance, prefsUtil.balanceDisplayMode, prefsUtil.streetMode == true
            )
    }

    /**
     * #385: leave the Unsigned Transaction screen once. The toolbar
     * close and system Back both come through here, so a double tap
     * on close does not start a second return transform. Visibility
     * is checked as well as the latch: a screen that is showing must
     * still close if the two ever diverge.
     */
    /**
     * #730: paint the reviewed offer's re-check state on the
     * review sheet, straight from the pure decision: the warning
     * line and the recompose affordance while the state says
     * either is owed, hidden while it does not. Warning only -
     * the broadcast button, the QR, the exports and the reviewed
     * bytes are never touched by this render.
     */
    private fun renderOfferReview() {
        if (_fragmentSpendBinding == null) return
        val sheet = fragmentSpendBinding.fragmentBroadcastTx
        val state = viewModel.offerReview.value ?: run {
            sheet.staleOfferCard.visibility = View.GONE
            return
        }
        val decision = offerReviewDecision(state)
        // #730: a state that owes nothing (CURRENT) hides the card
        // entirely - an empty card with margins is not silence,
        // it is clutter.
        if (decision.warning == null && decision.recomposeLabel == null) {
            sheet.staleOfferCard.visibility = View.GONE
            return
        }
        sheet.staleOfferCard.visibility = View.VISIBLE
        sheet.staleOfferWarning.text = decision.warning.orEmpty()
        sheet.staleOfferWarning.visibility =
            if (decision.warning == null) View.GONE else View.VISIBLE
        sheet.staleOfferRecomposeButton.text = decision.recomposeLabel.orEmpty()
        sheet.staleOfferRecomposeButton.visibility =
            if (decision.recomposeLabel == null) View.GONE else View.VISIBLE
        sheet.staleOfferRecomposeButton.isEnabled = decision.recomposeEnabled
    }

    private fun closeUnsignedScreen() {
        // #706: Back while the review is still being built cancels the
        // compose - nothing is on screen to transform away from.
        if (reviewPending) {
            reviewPending = false
            cancelQr()
            viewModel.endComposeTap()
            viewModel.clearReviewedPsbt()
            unsignedScreen.tryClose()
            return
        }
        // #566: the reviewed PSBT does not outlive the screen.
        // clearReviewedPsbt deletes the share cache file.
        cancelQr()
        viewModel.clearReviewedPsbt()
        val unsigned = fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView
        val wasOpen = unsignedScreen.tryClose()
        if (!wasOpen && unsigned.visibility != VISIBLE) return
        containerTransform(fragmentSpendBinding.composeBtn, unsigned)
    }

    private fun containerTransform(enter: View, leaving: View) {
        val sceneRoot = view as ViewGroup
        // #385: an in-flight MaterialContainerTransform adds a
        // full-screen overlay and, on end, reveals its end view. Back
        // during the 400ms compose animation has to finish that
        // transform first, or its end puts the Unsigned Transaction
        // screen back up after the user has left it.
        TransitionManager.endTransitions(sceneRoot)

        val transform = MaterialContainerTransform()
        transform.scrimColor = Color.TRANSPARENT
        transform.drawingViewId = R.id.sendRootLayout

        val transition: MaterialContainerTransform = transform
        transition.startView = leaving
        transition.duration = 400
        transition.endView = enter

        transition.addTarget(enter)
        TransitionManager.beginDelayedTransition(sceneRoot, transition)
        enter.visibility = VISIBLE
        leaving.visibility = GONE
        if (leaving.id == fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView.id) {
            requireActivity().window.statusBarColor =
                    ContextCompat.getColor(requireContext(), android.R.color.transparent)
        } else {
            requireActivity().window.statusBarColor = ContextCompat.getColor(requireContext(), R.color.v3_accent)
        }
    }

    private fun watchAddressAndAmount() {
        fragmentSpendBinding.fiatEditTextLayout.hint = exchangeRateRepository.getRateLive().value?.currency
        fragmentSpendBinding.fiatEditText.addTextChangedListener {
            val text = cappedEditableText(it)
            onFiatValueChange(text)
        }
        fragmentSpendBinding.btcEditText.addTextChangedListener {
            val text = cappedEditableText(it)
            onBtcValueChanged(text)
        }
        fragmentSpendBinding.btcAddress.addTextChangedListener {
            // #713 leg-7: the zebra re-stripe replays the field's own
            // text as a second change - neither watcher may react to
            // it: no label drop, no re-filing, no toast.
            if (stripingToField) return@addTextChangedListener
            // #644: any change to the To field drops the label with
            // it - a label never survives onto a different address.
            // Runs before the replay guard so a programmatic
            // own-destination apply clears it too.
            fragmentSpendBinding.destinationLabelEditText.setText("")
            if (applyingOwnDestination) return@addTextChangedListener
            if (it.toString().isNotEmpty()) {
                address = it.toString().trim()
                if (FormatsUtil.isValidBitcoinAddress(address)) {
                    viewModel.setDestinationAddress(address)
                } else {
                    Toast.makeText(requireContext(), "Invalid address", Toast.LENGTH_SHORT).show()
                    fragmentSpendBinding.composeBtn.alpha = 0.6f
                    fragmentSpendBinding.composeBtn.isEnabled = false
                    // #873: a manual edit left To as a partial or invalid
                    // address, so the picked own destination is no longer
                    // what To shows. Disarm it, so a sync or push that
                    // finishes mid-edit never swaps To or re-enables
                    // Compose. Programmatic own-destination writes and
                    // re-stripes returned above and never get here.
                    viewModel.disarmOwnFreshnessForPartialEdit()
                }
            } else {
                viewModel.setDestinationAddress("")
            }
        }

        // #713 leg-7: the To field itself stripes - the address about
        // to be paid is the one string in the wallet worth reading
        // chunk by chunk. This second watcher re-stripes after the
        // filing watcher above; both share the stripingToField guard,
        // so the re-stripe's own change replays through both as a
        // no-op. The filing watcher keeps running first: an invalid
        // or partial address never stripes, and its error handling
        // still speaks. The cursor keeps its offset across the
        // re-stripe, so mid-edit keystrokes never jump. The spans only
        // recolor - validation, compose and share all keep reading
        // the plain string.
        fragmentSpendBinding.btcAddress.addTextChangedListener {
            if (stripingToField) return@addTextChangedListener
            val current = it?.toString().orEmpty()
            val valid = current.isNotEmpty() &&
                FormatsUtil.isValidBitcoinAddress(current)
            if (!ZebraStripedAddress.needsRepaint(it, valid)) {
                return@addTextChangedListener
            }
            // A valid address needs the theme to stripe; clearing
            // leftover spans on a now-invalid field does not.
            val painted = if (valid) {
                val host = context ?: return@addTextChangedListener
                ZebraStripedAddress.paintField(
                    host, current, true,
                    fragmentSpendBinding.btcAddress.selectionStart,
                )
            } else {
                ZebraStripedAddress.paintField(
                    current, false,
                    fragmentSpendBinding.btcAddress.selectionStart,
                )
            }
            stripingToField = true
            try {
                fragmentSpendBinding.btcAddress.setText(painted.text)
                if (painted.cursor >= 0) {
                    fragmentSpendBinding.btcAddress.setSelection(painted.cursor)
                }
            } finally {
                stripingToField = false
            }
        }
    }

    private fun cappedEditableText(editable: CharSequence?): String {
        if (editable == null) return ""
        return if (editable.length > SatsAmount.MAX_INPUT_LENGTH) {
            editable.subSequence(0, SatsAmount.MAX_INPUT_LENGTH + 1).toString()
        } else {
            editable.toString()
        }
    }

    private fun clearEnteredAmount(clearBtcField: Boolean, clearFiatField: Boolean = true) {
        if (clearBtcField) setBtcEdit("")
        if (clearFiatField) setFiatEdit("")
        amountSats = 0L
        viewModel.setAmountSats(0L)
    }

    private fun onBtcValueChanged(btcString: String) {
        if (isBTCEditing) {
            return
        }
        try {
            if (btcString.length > SatsAmount.MAX_INPUT_LENGTH) {
                clearEnteredAmount(clearBtcField = true)
                return
            }
            if (btcString.isEmpty()) {
                setBtcEdit("")
                // #612: an emptied field is no amount, not the last one typed.
                clearEnteredAmount(clearBtcField = false)
                return
            }
            val parts = btcString.split(".")
            val effectiveBtc = if (parts.size == 2 && parts[1].length > 8) {
                (parts[0] + "." + parts[1].take(8)).also { setBtcEdit(it) }
            } else {
                btcString
            }
            // #612: exact decimal to sats. toDouble() then * 1e8 built
            // 28,999,999 sats for 0.29.
            val sats = SatsAmount.parseBtc(effectiveBtc)
            if (sats == null) {
                val overMax = effectiveBtc.trim().toBigDecimalOrNull()
                    ?.let { it > BigDecimal.valueOf(21_000_000L) } == true
                clearEnteredAmount(clearBtcField = overMax)
                return
            }
            if (sats <= 0L) {
                clearEnteredAmount(clearBtcField = false)
                return
            }
            amountSats = sats
            setFiatFor(amountSats)
            viewModel.setAmountSats(amountSats)
        } catch (Ex: Exception) {
            clearEnteredAmount(clearBtcField = false)
        }
    }

    /** The fiat field for [sats]. Display only; the amount stays in sats. */
    private fun setFiatFor(sats: Long) {
        val fiatRate = SatsAmount.satsToFiat(sats, rate.rate)
        setFiatEdit(DecimalFormat.getNumberInstance().format(fiatRate))
    }

    /**
     * #612: tapping the available total is "spend all", not "type this
     * figure". Compose spends every spendable coin to one output, so a
     * figure that lags the coins cannot break it. The field shows the
     * figure until compose reports what is actually sent.
     */
    private fun spendAvailable() {
        // #643: use-max reads the figure out loud and fills the amount
        // field - both leak under street mode, so the tap is a silent
        // no-op; the masked row self-explains.
        if (StreetModeDisplay.masks(prefsUtil.streetMode == true, StreetModeDisplay.Surface.BALANCE)) return
        amountSats = availableBalance
        viewModel.setSpendAll(availableBalance)
        setBtcEdit(SatsAmount.formatBtc(availableBalance))
        setFiatFor(availableBalance)
    }

    private fun onFiatValueChange(fiatString: String) {
        if (isFiatEditing) {
            return
        }
        if (fiatString.length > SatsAmount.MAX_INPUT_LENGTH) {
            clearEnteredAmount(clearBtcField = true, clearFiatField = true)
            return
        }
        // The field is shown in the user's locale (1.234,56 in de-DE), so
        // read it with that locale's separators. #622 review
        val fiatFormat = NumberFormat.getNumberInstance()
        val symbols = (fiatFormat as DecimalFormat).decimalFormatSymbols
        try {
            val plainFiat = SatsAmount.normalizeFiat(fiatString, symbols)
            if (plainFiat == null) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = false)
                return
            }
            if (plainFiat.isEmpty()) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = true)
                return
            }
            val parts = plainFiat.split(".")
            val effectiveFiat = if (parts.size == 2 && parts[1].length > 2) {
                parts[0] + "." + parts[1].take(2)
            } else {
                plainFiat
            }
            val fiat = SatsAmount.parseFiat(effectiveFiat)
            if (fiat == null) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = false)
                return
            }
            val sats = SatsAmount.fiatToSats(effectiveFiat, rate.rate)
            if (sats == null) {
                clearEnteredAmount(clearBtcField = true, clearFiatField = true)
                return
            }

            setFiatEdit(SatsAmount.formatFiatInput(effectiveFiat, fiatFormat))

            // #612: the sats this fiat figure converts to are the amount,
            // computed via BigDecimal without Float rounding loss.
            setBtcEdit(MonetaryUtil.getInstance().formatToBtc(sats))
            amountSats = sats
            viewModel.setAmountSats(amountSats)
        } catch (Ex: Exception) {
            clearEnteredAmount(clearBtcField = true, clearFiatField = false)
        }
    }

    private fun setBtcEdit(value: String) {
        isBTCEditing = true
        fragmentSpendBinding.btcEditText.setText(value)
        fragmentSpendBinding.btcEditText.text?.length?.let { fragmentSpendBinding.btcEditText.setSelection(it) }
        isBTCEditing = false
    }

    private fun setFiatEdit(value: String) {
        isFiatEditing = true
        fragmentSpendBinding.fiatEditText.setText(value)
        fragmentSpendBinding.fiatEditText.text?.length?.let { fragmentSpendBinding.fiatEditText.setSelection(it) }
        isFiatEditing = false
    }


    fun onBackPressed(): Boolean {
        val unsigned = fragmentSpendBinding.fragmentBroadcastTx.unsignedTxView
        // isOpen covers the open animation, where the end view is not
        // a reliable VISIBLE the whole way through. #385
        if (unsignedScreen.isOpen || unsigned.visibility == VISIBLE) {
            closeUnsignedScreen()
            return false
        }
        Timber.i("onBackPressed: ")
        return true
    }

    fun setCollection(mCollection: PubKeyCollection) {
        this.mCollection = mCollection
        // #612: a sync pushes the collection once per key. The figure was
        // only redrawn on resume, a From change or a coin-control change.
        if (_fragmentSpendBinding != null && isAdded) {
            viewModel.onCollectionUpdated()
            showAvailable()
        }
    }

    fun setDropDownPub(index: Int) {
        decimalFormatBTC.minimumIntegerDigits = 1
        decimalFormatBTC.minimumFractionDigits = 8
        decimalFormatBTC.maximumFractionDigits = 8

        if (mCollection == null || index <= 0 || !isAdded) {
            indexPubSelector = index
            return
        }

        val newIndex = if (mCollection!!.pubs[index-1].type != AddressTypes.ADDRESS) index else findFirstNonAddressPubkey()

        mCollection?.let { pubKeySelector ->
            val items = pubKeySelector.pubs.filter {
                isPubkeyAddressOrPremix(it)
            }.map { it.label }.toMutableList()

            val adapter: ArrayAdapter<String> = ArrayAdapter(
                requireContext(),
                R.layout.dropdown_menu_popup_item, items
            )
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.inputType = InputType.TYPE_NULL
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.threshold = items.size
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setAdapter(adapter)
            val selectPubKeyModel = pubKeySelector.pubs[newIndex-1]
            viewModel.setPublicKey(selectPubKeyModel, viewLifecycleOwner, mCollection!!)
            setBalance(mCollection!!.pubs[newIndex-1])
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setText(mCollection!!.pubs.get(newIndex-1).label, false)

            view?.isEnabled = true
            view?.alpha = 1f
            // #612: COMPOSE follows validSpend. Enabling it here undid the
            // disabled state of the compose this account change started.
            }
    }

    private fun isPubkeyAddressOrPremix(it: PubKeyModel): Boolean {
        //Also has to filter if collection is imported via Samourai Wallet pairing menu

        if (mCollection!!.isImportFromWallet) {
            if (it.label.equals("Deposit BIP49") || it.label.equals("Deposit BIP44"))
                return false
            if (it.label.equals("Deposit BIP84"))
                it.label = "Deposit"
        }

        if (it.type == AddressTypes.ADDRESS)
            return false

        val xpub = XPUB(it.pubKey)
        xpub.decode()
        val account = xpub.child + HARDENED
        if (account == PREMIX_ACC)
            return false

        return true
    }

    private fun findFirstNonAddressPubkey(): Int {
        //Pubkey must also NOT be Premix
        mCollection!!.pubs.forEach {
            if (it.type != AddressTypes.ADDRESS) {
                val xpub = XPUB(it.pubKey)
                xpub.decode()
                val account = xpub.child + HARDENED
                if (account != PREMIX_ACC)
                    return mCollection!!.pubs.indexOf(it)+1
            }
        }
        return 1
    }

    private fun setPubKeySelector() {
        decimalFormatBTC.minimumIntegerDigits = 1
        decimalFormatBTC.minimumFractionDigits = 8
        decimalFormatBTC.maximumFractionDigits = 8

        if (mCollection == null) {
            return
        }
        mCollection?.let { pubKeySelector ->
            val items = pubKeySelector.pubs.filter { isPubkeyAddressOrPremix(it) }.map { it.label }.toMutableList()
            val adapter: ArrayAdapter<String> = ArrayAdapter(
                    requireContext(),
                    R.layout.dropdown_menu_popup_item, items
            )
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.inputType = InputType.TYPE_NULL
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.threshold = items.size
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setAdapter(adapter)
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.onItemClickListener = AdapterView.OnItemClickListener { _, _, index, _ ->
                val selectPubKeyModel = getPubKeyModelByLabel(items[index])
                viewModel.setPublicKey(selectPubKeyModel, viewLifecycleOwner, mCollection!!)

                setBalance(getPubKeyModelByLabel(items[index]))

                view?.isEnabled = true
                view?.alpha = 1f
                // #612: COMPOSE follows validSpend (see setDropDownPub).
            }
            if (items.size == 0) {
                return
            }
            fragmentSpendBinding.fragmentComposeTx.pubKeySelector.setText(items.first(), false)
            viewModel.setPublicKey(getPubKeyModelByLabel(items[0]), viewLifecycleOwner,
                mCollection!!
            )
        }
    }

    private fun getPubKeyModelByLabel(label: String): PubKeyModel {
        mCollection?.pubs?.forEach {
            if (it.label == label)
                return it
        }
        return mCollection!!.pubs[0]
    }

    /**
     * #301: the compose screen's available figure from the one
     * derivation (SpendableBalance.kt) - previously two more inline
     * subtractions. The spend LOGIC side (SendViewModel.spendableSats
     * and the compose input filter) already excluded blocked coins and
     * is untouched; this is the displayed figure only.
     *
     * #612: shown only until the account's coins load. The synced
     * balances can run ahead of the coins during a sync.
     */
    private fun setBalance(pub: PubKeyModel) {

        if (mCollection!!.isImportFromWallet && pub.label == "Deposit") {
            // #301: order-independent sum - base's two lists used two
            // different keychain orders (84/44/49 vs 84/49/44).
            val depositPubs = listOf(
                getPubKeyModelByLabel("Deposit BIP84"),
                getPubKeyModelByLabel("Deposit BIP49"),
                getPubKeyModelByLabel("Deposit BIP44")
            )
            val figures = figuresFor(depositPubs)
            accountSpendable = figures.spendable
        } else {
            val figures = figuresFor(pub)
            accountSpendable = figures.spendable
        }
        showAvailable()
    }

    private fun setUpFee() {
        val multiplier = FEE_SLIDER_MULTIPLIER
//        FEE_TYPE = PrefsUtil.getInstance(this).getValue(PrefsUtil.CURRENT_FEE_TYPE, SendActivity.FEE_NORMAL)
        feeLow = feeRepository.getLowFee().defaultPerKB.toLong() / 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong() / 1000L

        val high = feeHigh / 2 + feeHigh
        val feeHighSliderValue = (high * multiplier)
        val feeMedSliderValue = (feeMed * multiplier)
        val valueTo = (feeHighSliderValue - multiplier).toFloat()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.stepSize = 1F
        // #348: a high tier at or near 0 collapses the fallback ceiling
        // to 0 or below, which the slider rejects outright (valueFrom 1
        // must stay below valueTo). Floor the ceiling so every payload
        // yields a usable range; the duplicate valueTo write is folded
        // into this one.
        val sliderCeiling =
            (if (valueTo <= 0) feeHighSliderValue.toFloat() else valueTo).coerceAtLeast(2F)
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueTo = sliderCeiling
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueFrom = 1F
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.setLabelFormatter { i: Float ->
            val value = (i + multiplier) / multiplier
            val formatted = "${decimalFormat.format(value)} sat/vB"
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text = formatted
            formatted
        }
        normalizeFeeTiers()
        appliedRepositoryTiers = repositoryTiersPerKb()
        appliedTiersFreshness = feeRepository.freshness()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.text = getString(R.string.normal)
        feeRepository.sanitizeFee()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text = ("$feeMed sat/vB")
        // #348: ingestion rejects non-monotonic tiers, and this clamp is
        // the backstop: the payload {2:1,6:21,24:588077} produced a value
        // of 200001 above valueTo 10000 and killed the process at first
        // layout. No payload shape may crash the fee selector.
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value =
            (feeMedSliderValue - multiplier + 1).toFloat().coerceIn(1F, sliderCeiling)
        setFeeLabels()
        viewModel.setFee(((fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value + multiplier) / multiplier)*1000)
        val nbBlocks = 6
        fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.addOnChangeListener { slider, sliderVal, fromUser ->
            // #784: a slider the user moved is their own rate.
            if (fromUser) {
                userChoseFeeRate = true
                // The rate is the user's now: the "updated" cue no longer applies.
                customFeeControl?.showUpdatedCue(false)
            }
            // #77: a typed rate owns the fee while Custom is on.
            if (customFeeControl?.active == true) return@addOnChangeListener
            val value = (sliderVal + multiplier) / multiplier
            showEstimatedBlocks(CustomFee.estimatedBlocks(value, feeLow, feeMed, feeHigh))
            setFeeLabels()
            viewModel.setFee(value * 1000)
        }
        fragmentSpendBinding.fragmentComposeTx.feeSelector.estBlockTime.text = "$nbBlocks blocks"
        setUpCustomFee()
    }

    private fun showEstimatedBlocks(blocks: Int) {
        fragmentSpendBinding.fragmentComposeTx.feeSelector.estBlockTime.text =
            CustomFeeControl.blocksText(blocks)
    }

    /**
     * #77: a typed fee rate and the estimate-freshness note (CustomFeeControl,
     * shared with Sweep). The slider stops at 1.5 x the High estimate, which
     * can be far below what a congested mempool needs - above all when the
     * estimates are stale or defaults (no Dojo, #76). While the field holds
     * no usable rate, composing is blocked rather than left on the previous
     * rate.
     */
    private fun setUpCustomFee() {
        val feeSelector = fragmentSpendBinding.fragmentComposeTx.feeSelector
        customFeeControl = CustomFeeControl(
            feeSelector = feeSelector,
            wholeOnly = false,
            tiers = { Triple(feeLow, feeMed, feeHigh) },
            sliderRate = { sliderRate() },
            onRate = { perKb -> viewModel.setFee(perKb) },
            onUnusable = { viewModel.setFeeInvalid() },
            onBackToSlider = {
                val value = sliderRate()
                feeSelector.selectedFeeRate.text = "${decimalFormat.format(value)} sat/vB"
                setFeeLabels()
                showEstimatedBlocks(CustomFee.estimatedBlocks(value, feeLow, feeMed, feeHigh))
                viewModel.setFee(value * 1000)
            },
            onActiveChanged = { active ->
                if (active) {
                    userChoseFeeRate = true
                    customFeeControl?.showUpdatedCue(false)
                }
            },
        ).also {
            it.attach()
            it.showFreshness(appliedTiersFreshness)
        }
        // #784: not fresh (stale, unknown age, or the defaults) with a
        // Dojo configured: fetch again now instead of showing a possibly
        // hours-old rate. Non-blocking; the observer below applies the
        // answer when it lands.
        feeRepository.refreshIfStale()
        feeRepository.getFees().observe(viewLifecycleOwner) {
            onFeeEstimatesChanged()
        }
    }

    /**
     * #784: the repository accepted new tiers (the refresh on open, a sync
     * round). Unless the user moved the slider or picked Custom, rebuild
     * the slider on the new tiers and put it back on Normal, so the rate,
     * the range, the labels and the block estimate agree with the note.
     * If the user chose a rate, keep it and keep the note on the tiers
     * this screen is actually using.
     */
    private fun onFeeEstimatesChanged() {
        if (_fragmentSpendBinding == null) return
        if (repositoryTiersPerKb() == appliedRepositoryTiers) {
            // Same tiers, possibly a newer stamp: the tiers in use are
            // as fresh as the repository says.
            appliedTiersFreshness = feeRepository.freshness()
        } else if (!userChoseFeeRate) {
            applyRefreshedTiers()
        }
        customFeeControl?.showFreshness(appliedTiersFreshness)
    }

    private fun repositoryTiersPerKb(): Triple<Long, Long, Long> = Triple(
        feeRepository.getLowFee().defaultPerKB.toLong(),
        feeRepository.getNormalFee().defaultPerKB.toLong(),
        feeRepository.getHighFee().defaultPerKB.toLong(),
    )

    /** Re-reads the repository tiers and re-applies the Normal tier. */
    private fun applyRefreshedTiers() {
        val multiplier = FEE_SLIDER_MULTIPLIER
        val slider = fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider
        feeLow = feeRepository.getLowFee().defaultPerKB.toLong() / 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong() / 1000L
        val sliderCeiling = sliderCeiling(feeHigh, multiplier)
        normalizeFeeTiers()
        appliedRepositoryTiers = repositoryTiersPerKb()
        appliedTiersFreshness = feeRepository.freshness()
        setSliderCeiling(slider, sliderCeiling)
        val feeMedSliderValue = (feeMed * multiplier)
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.text = getString(R.string.normal)
        feeRepository.sanitizeFee()
        fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRate.text = ("$feeMed sat/vB")
        slider.value = (feeMedSliderValue - multiplier + 1).toFloat().coerceIn(1F, sliderCeiling)
        setFeeLabels()
        val rate = sliderRate()
        showEstimatedBlocks(CustomFee.estimatedBlocks(rate, feeLow, feeMed, feeHigh))
        viewModel.setFee(rate * 1000)
        // #784 L2: once the screen has been laid out, the user may have seen
        // (and be about to review) the old rate. Say that it moved. Before
        // the first layout nothing was shown yet, so no cue.
        customFeeControl?.showUpdatedCue(slider.isLaidOut)
    }

    /** The slider's top, 1.5 x High, floored so every payload is usable (#348). */
    private fun sliderCeiling(feeHigh: Long, multiplier: Int): Float {
        val feeHighSliderValue = ((feeHigh / 2 + feeHigh) * multiplier)
        val valueTo = (feeHighSliderValue - multiplier).toFloat()
        return (if (valueTo <= 0) feeHighSliderValue.toFloat() else valueTo).coerceAtLeast(2F)
    }

    /**
     * Moves the slider's top without tripping the Slider's value check:
     * a lower top first pulls the value down, a higher top is set first.
     */
    private fun setSliderCeiling(slider: Slider, ceiling: Float) {
        if (slider.value > ceiling) slider.value = ceiling
        if (slider.valueTo != ceiling) slider.valueTo = ceiling
    }

    /**
     * Collapsed-tier spread (#305) and the 1 sat/vB floor, as setUpFee
     * always applied them; the adjusted tiers are written back.
     */
    private fun normalizeFeeTiers() {
        if (feeLow == feeMed && feeMed == feeHigh) {
            feeLow = (feeMed.toDouble() * 0.85).toLong()
            feeHigh = (feeMed.toDouble() * 1.15).toLong()
            val loSf = SuggestedFee()
            loSf.defaultPerKB = BigInteger.valueOf(feeLow * 1000L)
            feeRepository.setLowFee(loSf)
            val hiSf = SuggestedFee()
            hiSf.defaultPerKB = BigInteger.valueOf(feeHigh * 1000L)
            feeRepository.setHighFee(hiSf)
        } else if (feeLow == feeMed || feeMed == feeHigh) {
            // #305: the old check compared a tier to itself, so it always
            // ran, and the stored per-KB value was High. Normal is the average.
            feeMed = collapsedNormalPerVb(feeLow, feeMed, feeHigh)
            val miSf = SuggestedFee()
            miSf.defaultPerKB = BigInteger.valueOf(feeMed * 1000L)
            feeRepository.setNormalFee(miSf)
        }
        if (feeLow < 1L) {
            feeLow = 1L
            val loSf = SuggestedFee()
            loSf.defaultPerKB = BigInteger.valueOf(feeLow * 1000L)
            feeRepository.setLowFee(loSf)
        }
        if (feeMed < 1L) {
            feeMed = 1L
            val miSf = SuggestedFee()
            miSf.defaultPerKB = BigInteger.valueOf(feeMed * 1000L)
            feeRepository.setNormalFee(miSf)
        }
        if (feeHigh < 1L) {
            feeHigh = 1L
            val hiSf = SuggestedFee()
            hiSf.defaultPerKB = BigInteger.valueOf(feeHigh * 1000L)
            feeRepository.setHighFee(hiSf)
        }
    }

    /** The slider's rate in sat/vB, as its change listener computes it. */
    private fun sliderRate(): Float =
        (fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value + FEE_SLIDER_MULTIPLIER) /
            FEE_SLIDER_MULTIPLIER

    private fun setFeeLabels() {
        if (fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueTo <= 0) {
            return
        }
        val sliderValue: Float = fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.value / fragmentSpendBinding.fragmentComposeTx.feeSelector.feeSlider.valueTo
        val sliderInPercentage = sliderValue * 100
        if (sliderInPercentage < 33) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.setText(R.string.low)
        } else if (sliderInPercentage > 33 && sliderInPercentage < 66) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.setText(R.string.normal)
        } else if (sliderInPercentage > 66) {
            fragmentSpendBinding.fragmentComposeTx.feeSelector.selectedFeeRateLayman.setText(R.string.urgent)
        }
    }

    private fun toast(resId: Int) {
        val host = context ?: return
        Toast.makeText(host, host.getString(resId), Toast.LENGTH_LONG).show()
    }

    /**
     * #644 slice 1: paint the diagram as Sparrow's three zones - the
     * inputs column, the links canvas, the outputs column - inside the
     * card above the QR. The pure builder classifies the rows; the
     * pure pagination splits them at Sparrow's caps (8 inputs / 6
     * outputs) with one aggregate per overflowing side. The fee rides
     * the outputs side as its own last branch, Sparrow's shape.
     *
     * #729: every row keeps its natural height (a payment to the
     * user's own collections grows by its chips), the shorter side is
     * centered, and each arm lands on its row's first line. A payment
     * to one of the user's own collections wears the self-transfer
     * glyph and one chip per collection; any other payment keeps the
     * straight arrow. Tapping a row with an address opens it in the
     * one full-width panel under the diagram (TxDiagramAddressPanel).
     *
     * QA #666: row values follow the wallet's display selection
     * (BTC / sats / masked). Street mode masks the payment amounts.
     * The miner fee stays visible, on screen and in the spoken list,
     * so it can be checked before signing. The fee branch's curve
     * paints amber on the canvas while the high-fee warning fires.
     *
     * TalkBack reads the card's contentDescription: the same rows
     * said out loud, in paint order, so what a sighted user reads and
     * what is spoken cannot drift.
     */
    private fun renderTxDiagram(diagram: TxDiagram?) {
        if (_fragmentSpendBinding == null) return
        val ctx = context ?: return
        val sheet = fragmentSpendBinding.fragmentBroadcastTx
        val inputsColumn = sheet.txDiagramInputs
        val outputsColumn = sheet.txDiagramOutputs
        val links = sheet.txDiagramLinks
        val footer = sheet.txDiagramFooter
        val panel = addressPanelFor(sheet)
        panel.reset()
        inputsColumn.removeAllViews()
        outputsColumn.removeAllViews()
        footer.visibility = View.GONE
        footer.text = ""
        links.setSlots(emptyList(), emptyList(), 0L)
        if (diagram == null) {
            TxDiagramColumnLayout.reset(sheet.txDiagramBody)
            sheet.txDiagramCard.visibility = View.GONE
            sheet.txDiagramCard.contentDescription = null
            return
        }
        sheet.txDiagramCard.visibility = View.VISIBLE
        val page = paginateTxDiagram(diagram)
        val zebra = ContextCompat.getColor(ctx, R.color.md_grey_500)
        val amber = ContextCompat.getColor(ctx, R.color.md_amber_500)
        val spoken = mutableListOf<String>()

        page.inputs.rows.forEachIndexed { index, row ->
            val name = rowDisplayName(ctx, row)
            val value = satsText(row.sats)
            spoken += "$name $value"
            inputsColumn.addView(
                diagramRow(
                    inputsColumn,
                    TxDiagramRowSpec(name, value, zebra.takeIf { index % 2 == 1 }, TxDiagramGlyph.NONE),
                )
            )
        }
        if (page.inputs.moreCount > 0) {
            val name = ctx.getString(R.string.send_tx_diagram_more, page.inputs.moreCount)
            val value = satsText(page.inputs.moreSats)
            spoken += "$name $value"
            inputsColumn.addView(
                diagramRow(
                    inputsColumn,
                    TxDiagramRowSpec(
                        name, value, zebra.takeIf { page.inputs.rows.size % 2 == 1 },
                        TxDiagramGlyph.NONE,
                    ),
                )
            )
        }

        page.outputs.rows.forEachIndexed { index, row ->
            val name = rowDisplayName(ctx, row)
            val value = satsText(row.sats)
            // #729: the collection names are said with the row - the
            // chips are hidden from TalkBack, the row names them.
            // #722: a Taproot payment also wears a Taproot chip, said the
            // same way. The address caption keeps naming collections only.
            val chips = rowChips(row, ctx.getString(R.string.send_tx_diagram_taproot))
            val said = rowSpokenName(name, chips)
            spoken += "$said $value"
            val glyph = glyphOf(row)
            val caption = row.address?.let {
                ctx.getString(
                    R.string.send_tx_diagram_address_caption,
                    addressCaptionSubject(name, row.collections),
                )
            }
            val view = diagramRow(
                outputsColumn,
                TxDiagramRowSpec(
                    name = name,
                    value = value,
                    tint = zebra.takeIf { index % 2 == 1 },
                    // #699: every real output row carries its own marker.
                    glyph = glyph,
                    chips = chips,
                    address = row.address,
                    caption = caption,
                    spoken = "$said $value",
                ),
            )
            outputsColumn.addView(view)
            if (row.address != null && caption != null) {
                panel.register(index, view, row.address, caption, glyph)
            }
        }
        if (page.outputs.moreCount > 0) {
            val name = ctx.getString(R.string.send_tx_diagram_more, page.outputs.moreCount)
            val value = satsText(page.outputs.moreSats)
            spoken += "$name $value"
            outputsColumn.addView(
                diagramRow(
                    outputsColumn,
                    TxDiagramRowSpec(
                        name, value, zebra.takeIf { page.outputs.rows.size % 2 == 1 },
                        TxDiagramGlyph.NONE,
                    ),
                )
            )
        }
        val feeName = ctx.getString(R.string.send_tx_diagram_fee)
        val feeValue = feeText(page.feeSats)
        spoken += "$feeName $feeValue"
        outputsColumn.addView(
            // #644 slice 3: the fee row tints amber when the fee is
            // strictly above 10% of the payment - the same tint slot
            // as the zebra stripes, warning color instead.
            diagramRow(
                outputsColumn,
                TxDiagramRowSpec(feeName, feeValue, amber.takeIf { page.feeIsHigh }, TxDiagramGlyph.FEE),
            )
        )

        // #729: each side keeps its real rows at their natural heights;
        // the arms land on the rows' first lines once the columns are
        // measured (layoutDiagramColumns). The fee is the last output
        // slot; highlight it while the high-fee warning fires. The dot
        // radius stays the size encoding either way.
        val slots = linkSlotsFor(page)
        links.setSlots(
            slots.inputs,
            slots.outputs,
            slots.totalSats,
            highlightSlot = slots.highlightSlot,
        )
        layoutDiagramColumns()

        // #644 slice 3: the footer carries the card's closing notes -
        // the high-fee warning, (#729) the Whirlpool advisory, and the
        // no-change line, newline-joined. Amber while a warning fires,
        // zebra grey otherwise; every sentence joins spoken for
        // TalkBack. Non-blocking: the review still opens and exports.
        val footerLines = mutableListOf<String>()
        if (page.feeIsHigh) {
            footerLines += ctx.getString(R.string.send_tx_diagram_fee_high)
        }
        diagram.whirlpoolAdvisories.forEach { footerLines += whirlpoolAdvisoryText(ctx, it) }
        // #729 item 3: the payment still goes to a used own address
        // (the user kept it). Amber, no swap from here: the form is
        // the place to change the destination.
        diagram.reusedAddresses.forEach { footerLines += reuseReviewLineText(ctx, it) }
        // #729: an own address picked or swapped while Sentinel could
        // not confirm it unused. Neutral: it says what is not known,
        // where the amber lines above say what was found, so it never
        // turns the footer amber by itself.
        diagram.unconfirmedFreshness.forEach { footerLines += freshnessNoteText(ctx, it) }
        if (page.spendsEntirely) {
            footerLines += ctx.getString(R.string.send_tx_diagram_no_change)
        }
        footerLines.forEach { spoken += it }
        if (footerLines.isNotEmpty()) {
            footer.text = footerLines.joinToString("\n")
            val warning = page.feeIsHigh || diagram.whirlpoolAdvisories.isNotEmpty() ||
                diagram.reusedAddresses.isNotEmpty()
            footer.setTextColor(if (warning) amber else zebra)
            footer.visibility = View.VISIBLE
        }
        sheet.txDiagramCard.contentDescription = spoken.joinToString(", ")
    }

    /**
     * #729: the address panel bound to the current view's sheet. A new
     * view (after onDestroyView) gets a new panel; the old one held the
     * old views.
     */
    private var txDiagramAddressPanel: TxDiagramAddressPanel? = null
    private var txDiagramAddressPanelHost: View? = null

    private fun addressPanelFor(sheet: FragmentBroadcastTxBinding): TxDiagramAddressPanel {
        val current = txDiagramAddressPanel
        if (current != null && txDiagramAddressPanelHost === sheet.txDiagramAddressPanel) {
            return current
        }
        return TxDiagramAddressPanel(
            panel = sheet.txDiagramAddressPanel,
            icon = sheet.txDiagramAddressPanelIcon,
            caption = sheet.txDiagramAddressPanelCaption,
            addressView = sheet.txDiagramAddressPanelAddress,
            hiddenText = { caption -> getString(R.string.send_tx_diagram_address_hidden, caption) },
        ).also {
            txDiagramAddressPanel = it
            txDiagramAddressPanelHost = sheet.txDiagramAddressPanel
        }
    }

    /** #729: one painted row, bound from [spec]. */
    private fun diagramRow(container: ViewGroup, spec: TxDiagramRowSpec): View {
        val view = layoutInflater.inflate(R.layout.item_tx_diagram_row, container, false)
        bindTxDiagramRow(view, spec)
        return view
    }

    /**
     * #701/#729: share one exact, compact height across the two side
     * columns and the links canvas - the taller side's natural total -
     * with every row at its natural height and the shorter side
     * centered, then hand the rows' first-line centers to the links
     * canvas. The body is never sized to the ScrollView viewport - a
     * minimumHeight plus match_parent columns grew the card until the
     * PSBT QR was pushed off the first screen.
     *
     * Before the first layout (width still 0) both columns wrap their
     * rows and the arms use equal bands, then this runs again on post.
     */
    private var diagramColumnLayoutPosted = false

    private fun layoutDiagramColumns() {
        if (_fragmentSpendBinding == null) return
        val sheet = fragmentSpendBinding.fragmentBroadcastTx
        val body = sheet.txDiagramBody
        if (sheet.txDiagramCard.visibility != View.VISIBLE) {
            TxDiagramColumnLayout.reset(body)
            return
        }
        val inputs = sheet.txDiagramInputs
        val outputs = sheet.txDiagramOutputs
        val links = sheet.txDiagramLinks
        val columnWidth = diagramColumnWidthPx(body, links)
        if (columnWidth <= 0) {
            TxDiagramColumnLayout.reset(body)
            TxDiagramColumnLayout.wrapColumn(inputs)
            TxDiagramColumnLayout.wrapColumn(outputs)
            links.clearAnchors()
            if (!diagramColumnLayoutPosted) {
                diagramColumnLayoutPosted = true
                body.post {
                    diagramColumnLayoutPosted = false
                    if (_fragmentSpendBinding == null) return@post
                    if (diagramColumnWidthPx(
                            fragmentSpendBinding.fragmentBroadcastTx.txDiagramBody,
                            fragmentSpendBinding.fragmentBroadcastTx.txDiagramLinks,
                        ) > 0
                    ) {
                        layoutDiagramColumns()
                    }
                }
            }
            return
        }
        TxDiagramColumnLayout.apply(body, inputs, outputs, links, columnWidth)
    }

    private fun diagramColumnWidthPx(body: LinearLayout, links: View): Int {
        val bodyWidth = body.width - body.paddingStart - body.paddingEnd
        if (bodyWidth <= 0) return 0
        val linksWidth = when {
            links.width > 0 -> links.width
            links.layoutParams.width > 0 -> links.layoutParams.width
            else -> resources.getDimensionPixelSize(R.dimen.tx_diagram_links_width)
        }
        return ((bodyWidth - linksWidth) / 2).coerceAtLeast(0)
    }

    private fun rowDisplayName(ctx: Context, row: TxDiagramRow): String = when (row.kind) {
        TxDiagramRow.Kind.INPUT ->
            row.label ?: ctx.getString(R.string.send_tx_diagram_input, row.ordinal)
        // #729: the manual label, or the generic Payment name. The
        // collections it pays ride the row as chips, never the title.
        TxDiagramRow.Kind.DESTINATION ->
            paymentRowTitle(row.label) ?: ctx.getString(R.string.send_tx_diagram_payment)
        TxDiagramRow.Kind.CHANGE ->
            row.label ?: ctx.getString(R.string.send_tx_diagram_change)
    }

    // QA #666 item 1 / #643: row amounts follow the wallet's display
    // selection (BTC / sats / masked). Street mode masks them. The
    // same strings feed the spoken list, so TalkBack masks with the
    // pixels. The miner fee asks [feeText] instead.
    // #698: the diagram rows' amounts ride the compact door - no unit
    // suffix, no trailing zeros - so all significant digits fit beside
    // the name.
    private fun satsText(sats: Long): String =
        StreetModeDisplay.formatBalance(
            sats,
            prefsUtil.balanceDisplayMode,
            prefsUtil.streetMode == true,
            diagramStyle = true,
        )

    /** #741: the diagram's miner fee stays visible in Street Mode. */
    private fun feeText(sats: Long): String =
        StreetModeDisplay.formatMinerFee(
            sats,
            prefsUtil.balanceDisplayMode,
            prefsUtil.streetMode == true,
            diagramStyle = true,
        )

    /**
     * #706: the one QR build in flight, so a newer review, Back, a cleared
     * review or the view going away cancels it. A stale build must never
     * paint a PSBT other than the one the review holds.
     */
    private var qrJob: Job? = null

    /** #706/#785: cancel the QR build and reset the whole QR card. */
    private fun cancelQr() {
        qrJob?.cancel()
        qrJob = null
        val sheet = _fragmentSpendBinding?.fragmentBroadcastTx ?: return
        sheet.psbtQRCode.apply {
            clear()
            visibility = VISIBLE
        }
        sheet.qrError.apply {
            text = ""
            visibility = GONE
        }
    }

    /**
     * #711: paint the fingerprint line under the review QR - the
     * bytes this QR encodes are the bytes the review exports. Not
     * masked in street mode: a truncated SHA-256 reveals no amount,
     * address or txid and cannot be matched to the chain, so the
     * line stays honest in every mode.
     */
    private fun showPsbtFingerprint(binding: FragmentSpendBinding, bytes: ByteArray?) {
        val line = binding.fragmentBroadcastTx.psbtFingerprintLine
        if (bytes == null) {
            clearPsbtFingerprintLine()
            return
        }
        val text = psbtFingerprint(bytes) ?: ""
        line.text = text
        // TalkBack says what the line is, then the value - the bare
        // text would read as six stray hex characters.
        line.contentDescription = "PSBT fingerprint $text"
        line.visibility = View.VISIBLE
    }

    /** #711: drop the fingerprint line - no review, or none to show. */
    private fun clearPsbtFingerprintLine() {
        _fragmentSpendBinding?.fragmentBroadcastTx?.psbtFingerprintLine?.apply {
            text = ""
            contentDescription = null
            visibility = View.GONE
        }
    }

    /** #706: the bytes the QR encodes are the bytes the review exports. */
    private fun isReviewedPsbt(bytes: ByteArray?): Boolean =
        bytes != null && viewModel.getPsbtBytes()?.contentEquals(bytes) == true

    /**
     * #706/#785: an actual decode/encode failure still fails closed.
     * Unlike the frame-cap fallback, no QR outcome is available to review:
     * the bar comes down, the snapshot is dropped and the form says so.
     */
    private fun failReview() {
        if (!reviewPending) return
        reviewPending = false
        cancelQr()
        viewModel.endComposeTap()
        viewModel.clearReviewedPsbt()
        unsignedScreen.tryClose()
        toast(R.string.send_qr_failed)
    }

    /**
     * #785: route the renderer's two failure kinds differently. Exceeding
     * the frame cap says nothing is wrong with the reviewed PSBT, so keep
     * its exact bytes, diagram and fingerprint and open the same review
     * with file export in place of the animation. An encoding exception
     * retains the existing fail-closed behaviour.
     */
    private fun onQrFrameFailure(
        bytes: ByteArray?,
        failure: com.invertedx.hummingbird.URQRView.FrameFailure,
    ) {
        if (!reviewPending || !isReviewedPsbt(bytes)) return
        when (failure) {
            com.invertedx.hummingbird.URQRView.FrameFailure.FRAME_LIMIT_EXCEEDED -> {
                val sheet = fragmentSpendBinding.fragmentBroadcastTx
                sheet.qrError.setText(R.string.send_qr_too_large_file_export)
                sheet.qrError.visibility = VISIBLE
                sheet.psbtQRCode.visibility = GONE
                qrLanded = true
                openReviewWhenReady()
            }
            com.invertedx.hummingbird.URQRView.FrameFailure.ENCODING_FAILED ->
                failReview()
        }
    }

    private fun generateQRCode(uri: String) {
        // Every emission supersedes the last build. Clearing the review
        // publishes an empty string: nothing to draw, and decoding it is
        // not a PSBT.
        cancelQr()
        // #711: no review, no fingerprint - the empty emission
        // that closes or cancels a review lands here too.
        clearPsbtFingerprintLine()
        if (uri.isEmpty()) return
        qrJob = viewModel.viewModelScope.launch(Dispatchers.Default) {
            // #706: the decode runs here; the frame encode is off the
            // main thread inside URQRView.
            val bytes = try {
                Hex.decode(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val ur = bytes?.let {
                try {
                    UR.fromBytes(RegistryType.CRYPTO_PSBT.type, it)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            withContext(Dispatchers.Main) {
                val binding = _fragmentSpendBinding ?: return@withContext
                // A review that moved on while this build ran is not ours
                // to draw.
                if (!isReviewedPsbt(bytes)) return@withContext
                if (ur == null) {
                    Timber.e("QR: the reviewed PSBT did not decode")
                    failReview()
                    return@withContext
                }
                // #711: the fingerprint of the bytes this QR encodes
                // - the same verified snapshot the review exports.
                // Paint only once the QR itself is going to draw.
                showPsbtFingerprint(binding, bytes)
                val qr = binding.fragmentBroadcastTx.psbtQRCode
                // The review opens once the frames of THIS snapshot land.
                qr.setOnFramesReadyListener {
                    if (reviewPending && isReviewedPsbt(bytes)) {
                        qrLanded = true
                        openReviewWhenReady()
                    }
                }
                qr.setOnFramesFailedListener { failure ->
                    onQrFrameFailure(bytes, failure)
                }
                qr.maxFragmentLength = 40
                qr.fps = 5
                qr.setContent(ur)
            }
        }
    }

    companion object {
        private const val REQUEST_SCAN_PAYMENT = "send_scan_payment"
        private const val REQUEST_SCAN_ADDRESS = "send_scan_address"
        private const val TAG_SCAN = "scan_address"
        private const val REQ_CODE_SAVE_PSBT = 1
        private const val REQ_CODE_SAVE_TXT = 2
        // The fee slider's scale: slider value = (sat/vB - 1) * this.
        private const val FEE_SLIDER_MULTIPLIER = 10000
    }
}

/**
 * #711: the short fingerprint of the reviewed PSBT bytes - SHA-256,
 * first 6 bytes as 12 lowercase hex chars in two space-separated
 * groups (`a3f19c 02b8e1`). It changes whenever the reviewed PSBT
 * changes; null when there is nothing to fingerprint.
 */
internal fun psbtFingerprint(bytes: ByteArray?): String? {
    if (bytes == null || bytes.isEmpty()) return null
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString {
        for (i in 0 until PSBT_FINGERPRINT_BYTES) {
            if (i == PSBT_FINGERPRINT_BYTES / 2) append(' ')
            // and 0xFF: a Byte formats as a signed int otherwise,
            // so a high bit prints eight hex chars, not two.
            append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
        }
    }
}

/** #711: SHA-256 bytes shown - two groups of three. */
private const val PSBT_FINGERPRINT_BYTES = 6
