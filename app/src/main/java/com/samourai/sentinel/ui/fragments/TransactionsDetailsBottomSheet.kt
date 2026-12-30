package com.samourai.sentinel.ui.fragments

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.Gson
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.api.ApiService.ApiNotConfigured
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.db.dao.TxEntropyDao
import com.samourai.sentinel.data.db.entity.LabelEntry
import com.samourai.sentinel.data.entropy.ENTROPY_FEATURE_ENABLED
import com.samourai.sentinel.data.entropy.EntropyBand
import com.samourai.sentinel.data.entropy.EntropyBands
import com.samourai.sentinel.databinding.ContentTransactionsDetailsBinding
import com.samourai.sentinel.ui.collectionDetails.transactions.LabelEdit
import com.samourai.sentinel.ui.collectionDetails.transactions.TxPerspectiveLabel
import com.samourai.sentinel.ui.collectionDetails.transactions.TxUtxoLabels
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.GenericBottomSheet
import com.samourai.sentinel.ui.views.InputBottomSheet
import com.samourai.sentinel.ui.webview.ExplorerBinding
import com.samourai.sentinel.ui.webview.ExplorerOpener
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.apiScope
import kotlinx.coroutines.*
import com.samourai.sentinel.helpers.SafeJson
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.*


/**
 * sentinel-android
 *
 * @author Sarath
 *
 */


/**
 * #210: recreation-safe shape. Tx is not Parcelable, so it travels in
 * `arguments` as its Gson JSON form (the same serialization the Room
 * converters already use for its input/output lists) and is parsed once,
 * lazily, then cached for the sheet's lifetime. The `secure` flag
 * rides the base-class argument. Callers pass Disable Screenshots,
 * not Street Mode.
 */
class TransactionsDetailsBottomSheet() : GenericBottomSheet() {

    data class TxFeeData(val fee: Long?, val feeRate: Long?, val size: Long?)

    private var txCache: Tx? = null
    private val tx: Tx
        get() {
            txCache?.let { return it }
            val parsed = Gson().fromJson(
                requireArguments().getString(ARG_TX_JSON),
                Tx::class.java
            )
            txCache = parsed
            return parsed
        }

    /** #210: Disable Screenshots flag, read from arguments so it survives recreation. */
    private val secure: Boolean
        get() = arguments?.getBoolean(GenericBottomSheet.ARG_SECURE, false) == true

    /**
     * Account of the row that opened this sheet. The Label row uses it
     * to show an auto Tx0 from that account's perspective. Missing or
     * unknown falls back to the stored label.
     */
    private val perspectiveRole: TxPerspectiveLabel.Role
        get() {
            val name = arguments?.getString(ARG_PERSPECTIVE_ROLE) ?: return TxPerspectiveLabel.Role.OTHER
            return runCatching { TxPerspectiveLabel.Role.valueOf(name) }
                .getOrDefault(TxPerspectiveLabel.Role.OTHER)
        }

    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val exchangeRateRepository: ExchangeRateRepository by inject(ExchangeRateRepository::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    private val transactionsRepository: com.samourai.sentinel.data.repository.TransactionsRepository
        by inject(com.samourai.sentinel.data.repository.TransactionsRepository::class.java)
    private val txEntropyDao: TxEntropyDao by inject(TxEntropyDao::class.java)
    var job: Job? = null

    private var currentLabel: String? = null
    private var currentOrigin: String? = null
    private var currentShown: String? = null
    private var lastLabelEntry: LabelEntry? = null
    private var hasLabelSnapshot = false

    private var _binding: ContentTransactionsDetailsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
    ): View? {
        _binding = ContentTransactionsDetailsBinding.inflate(inflater, container, false)
        val view = binding.root
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.txDetailsOpenInExplorerBtn.setOnClickListener {
            openTransactionExplorer()
        }
        binding.txDetailsOpenInExplorerBtn2.setOnClickListener {
            openTransactionExplorer()
        }
        setTx(tx)
        fetchFee()

        // Boltzmann entropy row (issue #7): reads the ingest-time cache
        // by bare txid (same expression as the label row — the two can
        // never disagree about which tx this is). States are engine
        // truth only: honest numbers, "too complex to analyze" (engine
        // declined), zero entropy (nbCmbn = 1). Secure mode (street
        // mode) hides the entropy row too.
        // #105: kill switch. While ENTROPY_FEATURE_ENABLED is false the
        // row is GONE unconditionally- no DAO read on sheet open.
        // #425: no cached row is no longer a silent GONE - that hid
        // three producer holes (toggle-off ingest, failed fetches, the
        // paging-stranded tail; pre-April txs on the census device).
        // The row renders a dimmed "not analyzed · tap to analyze"
        // pending state and computes ON DEMAND - the exact fetch the
        // fee row above already pays on every open (fetchFee), run
        // through the ingest itself so the cache guard, per-tx
        // containment, and row shapes stay one code path. Result cached
        // (deterministic, compute-once contract intact). A compute that
        // yields no row (fetch failed / InsufficientData) stays honestly
        // pending - re-attempted on next open or sync. GREY stays
        // engine-declined only; pending is alpha + no-bar, never a
        // reused verdict.
        if (secure || !ENTROPY_FEATURE_ENABLED) {
            binding.txDetailsEntropyRow.visibility = View.GONE
        } else {
            // The result line is the local entropy only. A pending
            // row computes on tap and does not open anything.
            binding.txDetailsEntropyInfo.setOnClickListener {
                if (entropyState == EntropyRowState.PENDING) {
                    computeEntropyOnDemand()
                }
            }
            // The visible action is external analysis. It always asks
            // first, including when a paired explorer is bound. The
            // compass and the Open in explorer button stay the lookup.
            binding.txDetailsAnalyzeExternally.setOnClickListener {
                SentinelState.selectedTx = tx
                ExplorerOpener(requireContext()).openExternalAnalysis(tx.hash.split("-")[0])
            }
            apiScope.launch {
                val entry = txEntropyDao.findByTxid(tx.hash.split("-")[0])
                withContext(Dispatchers.Main) {
                    renderEntropyRow(entry)
                }
            }
        }

        // Label row: the text on screen, or a dimmed "Add label".
        // An auto Tx0 is shown from the opening row's account (the same
        // perspective as the list). Whirlpool auto-labels off hides
        // every auto: transaction label. The stored row is not touched,
        // and onResume re-reads the setting so coming back from
        // Settings updates this row without a resync.
        // The editor opens on the text on screen. Saving that text, or
        // the stored text of a visible auto row, writes nothing, so a
        // tap on Save does not turn the row manual. A blank save over
        // a hidden auto row is the same no-op. A real edit, including
        // clearing a visible label, stores a manual label: a blank
        // manual row is a hand clear and the next sync does not write
        // an auto label back. Long-press copies the text on screen.
        labelRepository.observeTxLabel(tx.hash.split("-")[0]).observe(viewLifecycleOwner) { entry ->
            renderTxLabel(entry)
        }
        // #210: durable result listener for the label editor - registered
        // on every onViewCreated, so a label sheet that survives a
        // recreation still saves. An unchanged save does not write.
        childFragmentManager.setFragmentResultListener(REQUEST_KEY_TX_LABEL, viewLifecycleOwner) { _, bundle ->
            val text = bundle.getString(InputBottomSheet.RESULT_INPUT).orEmpty()
            if (LabelEdit.isNoOp(text, currentLabel, currentOrigin, currentShown)) return@setFragmentResultListener
            apiScope.launch { labelRepository.setTxLabel(tx.hash.split("-")[0], text) }
        }
        binding.txDetailsLabel.setOnClickListener { showLabelEditor() }
        binding.txDetailsLabel.setOnLongClickListener {
            copyToClipBoard(binding.txDetailsLabel)
            true
        }

        // #55: per-output label chips (e.g. "Bad Bank"), resolved from
        // utxo_labels by the same pure resolver the tx rows use. The
        // observer registers in onViewCreated, so it re-registers on
        // every recreation (the #210 shape) and Room re-delivers the
        // map. Disable Screenshots hides the row. Street Mode does not.
        // Empty resolution keeps it GONE (its layout default).
        if (secure) {
            binding.txDetailsUtxoLabelsRow.visibility = View.GONE
        } else {
            labelRepository.observeUtxoLabels().observe(viewLifecycleOwner) { rows ->
                val labels = rows.mapValues { it.value.label }
                val badbank = rows.filterValues { it.badbank == 1 }.keys
                val chips = TxUtxoLabels.chipsFor(tx, labels, badbank)
                if (chips.isEmpty()) {
                    binding.txDetailsUtxoLabelsRow.visibility = View.GONE
                } else {
                    binding.txDetailsUtxoLabelsChips.removeAllViews()
                    chips.forEach { text ->
                        val chip = Chip(binding.txDetailsUtxoLabelsChips.context)
                        chip.text = text
                        chip.isClickable = false
                        chip.isCheckable = false
                        binding.txDetailsUtxoLabelsChips.addView(chip)
                    }
                    binding.txDetailsUtxoLabelsRow.visibility = View.VISIBLE
                }
            }
        }

        binding.txDetailsBlockId.setOnClickListener { copyToClipBoard(binding.txDetailsBlockId) }
        binding.txDetailsConfirmation.setOnClickListener { copyToClipBoard(binding.txDetailsConfirmation) }
        binding.txDetailsFees.setOnClickListener { copyToClipBoard(binding.txDetailsFees) }
        binding.txDetailsHash.setOnClickListener { copyToClipBoard(binding.txDetailsHash) }
        binding.txDetailsFeeRate.setOnClickListener { copyToClipBoard(binding.txDetailsFeeRate) }
        binding.txDetailsAmount.setOnClickListener { copyToClipBoard(binding.txDetailsAmount) }
    }

    /**
     * Compass on the details sheet. Sets the selected tx so the
     * WebView can title and copy it, then follows the bound explorer.
     * Unbound stays on this sheet until the user asks for a third party.
     */
    private fun openTransactionExplorer() {
        val txid = tx.hash.split("-")[0]
        SentinelState.selectedTx = tx
        ExplorerOpener(requireContext()).open(ExplorerBinding.ExplorerPage.TX, txid)
    }

    override fun onResume() {
        super.onResume()
        // LiveData does not re-emit when only the setting changes.
        // Returning from Settings re-reads it against the last row.
        if (_binding != null && hasLabelSnapshot) {
            renderTxLabel(lastLabelEntry)
        }
        // Street Mode is read at paint time, including after recreation
        // and after coming back from Settings.
        if (_binding != null) {
            paintAmount()
        }
    }

    /**
     * Applies the account perspective and the auto-labels setting to
     * one stored row. [entry] null is "no label". The editor prefill
     * and the save guard both read the fields this sets.
     */
    private fun renderTxLabel(entry: LabelEntry?) {
        lastLabelEntry = entry
        hasLabelSnapshot = true
        currentLabel = entry?.label
        currentOrigin = entry?.origin
        val shown = TxPerspectiveLabel.display(
            entry?.label,
            entry?.origin,
            perspectiveRole,
            showAuto = prefsUtil.whirlpoolAutoLabels == true,
        )
        currentShown = shown
        if (!shown.isNullOrBlank()) {
            binding.txDetailsLabel.text = shown
            binding.txDetailsLabel.alpha = 1f
        } else {
            binding.txDetailsLabel.text = "Add label"
            binding.txDetailsLabel.alpha = 0.5f
        }
    }

    private fun showLabelEditor() {
        // #210: recreation-safe label editor. The old construction wired a
        // captured lambda through InputBottomSheet's onViewReady; the
        // editor sheet now carries its own presentation state in
        // arguments and posts the typed text to REQUEST_KEY_TX_LABEL,
        // received by the durable listener in onViewCreated. maxLen 64
        // kept - the helper default (34) is address-length; labels need
        // more room. The prefill is the text on screen, so a remapped
        // Tx0 opens as "Bad Bank" or "Whirlpool Premix", and a hidden
        // auto label opens empty.
        val editor = InputBottomSheet.newInstance(
            label = "Transaction label",
            buttonLabel = "Save",
            value = LabelEdit.prefill(currentShown),
            maxLen = 64,
            requestKey = REQUEST_KEY_TX_LABEL
        )
        editor.show(childFragmentManager, editor.tag)
    }

    private fun setTx(tx: Tx) {
        val fmt = SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH)
        fmt.timeZone = TimeZone.getDefault()
        paintAmount(tx)
        binding.txDetailsBlockId.text = "${tx.block_height ?: "__"}"
        var latestBlockHeight = 1L
        if (SentinelState.blockHeight != null)
            latestBlockHeight = SentinelState.blockHeight?.height!!
        val txBlockHeight = tx.block_height ?: 0
        binding.txDetailsConfirmation.text = tx.confirmations.toString() ?: "0"
        if (tx.result != null)
            binding.txDetailsTime.text = "${fmt.format(Date(tx.time * 1000))} "
        binding.txDetailsHash.text = tx.hash.split("-")[0]

    }

    /**
     * #741: the amount line follows Street Mode. The historical miner
     * fee, the fee rate, and the size stay as fetched. Labels stay
     * visible. Explorer buttons are not touched.
     */
    private fun paintAmount(tx: Tx = this.tx) {
        if (_binding == null) return
        val clear = "${MonetaryUtil.getInstance().formatToBtc(tx.result)} BTC | ${getFiatBalance(tx.result, exchangeRateRepository.getRateLive().value)} "
        binding.txDetailsAmount.text = StreetModeDisplay.amountText(clear, prefsUtil.streetMode == true)
    }

    /** #425: the entropy row's lifecycle. PENDING = no cached row. */
    private enum class EntropyRowState { PENDING, ROWED }

    private var entropyState = EntropyRowState.PENDING
    private var entropyJob: Job? = null
    private var entropyAttemptFailed = false

    /**
     * #425: every entropy row render funnels here. A null entry is
     * the PENDING state - visible, dimmed, empty bar - never a
     * silent GONE. Rowed arms are the pre-#425 arms, verbatim.
     */
    private fun renderEntropyRow(entry: com.samourai.sentinel.data.db.entity.TxEntropy?) {
        if (_binding == null) return
        // Explicit VISIBLE: the layout's default is visible, but the
        // render contract owns visibility - GONE exists only under
        // the hide gates (secure / kill switch) in onViewCreated.
        binding.txDetailsEntropyRow.visibility = View.VISIBLE
        if (entry == null) {
            if (entropyJob?.isActive == true) return // compute in flight: its render lands
            entropyState = EntropyRowState.PENDING
            binding.txDetailsEntropy.text = if (entropyAttemptFailed)
                "not analyzed · unavailable"
            else
                "not analyzed · tap to analyze"
            binding.txDetailsEntropy.alpha = 0.5f
            binding.txDetailsEntropyBar.setDeclined()
            return
        }
        entropyState = EntropyRowState.ROWED
        binding.txDetailsEntropy.alpha = 1f
        when {
            entry.tooComplex -> {
                // #115 grey band: no verdict - track only,
                // nothing filled. Red no longer means
                // "declined"; refusal plus a pointer.
                binding.txDetailsEntropy.text = "too complex · analyze externally"
                binding.txDetailsEntropy.alpha = 0.5f
                binding.txDetailsEntropyBar.setDeclined()
            }
            entry.nbCmbn == 1 -> {
                // Zero entropy: red band, 1 rung (nbCmbn=1
                // <= 2 per the ladder).
                binding.txDetailsEntropy.text = "0 bits · 1 interpretation"
                binding.txDetailsEntropyBar.setState(EntropyBand.RED, 1)
            }
            else -> {
                // #115 ladder: color = tier (red <=2,
                // amber 3-4, green >=5 = the Stonewall
                // pin), fill = min(nbCmbn, 5) rungs.
                binding.txDetailsEntropy.text =
                    "%.2f bits · %d interpretations"
                        .format(entry.entropyBits, entry.nbCmbn)
                binding.txDetailsEntropyBar.setState(
                    EntropyBands.band(entry.nbCmbn),
                    EntropyBands.filled(entry.nbCmbn),
                )
            }
        }
    }

    /**
     * #425: on-demand compute for a PENDING row - the stranded-tail
     * and toggle-off healing. Same containment class as fetchFee
     * (#112): runs on apiScope/IO, entropyJob cancelled in
     * onDestroy - job cancellation IS the post-dismiss guard
     * (_binding stays live in this fragment class; writes to
     * detached views are inert, the fetchFee class). Runs the
     * ingest itself - cache guard, per-tx containment, row shapes
     * stay ONE code path with the sync-side producer. A no-row outcome
     * (fetch failed / InsufficientData) renders the honest "unavailable"
     * variant - never a hidden row; the next open re-attempts.
     * requireContext() is proven attached: the only call site is
     * the result line's click listener, wired in onViewCreated.
     */
    private fun computeEntropyOnDemand() {
        if (entropyState != EntropyRowState.PENDING) return
        entropyJob?.let { if (it.isActive) return } // one compute per open
        entropyState = EntropyRowState.ROWED // re-entry guard until re-render
        binding.txDetailsEntropy.text = "analyzing…"
        entropyJob = apiScope.launch(Dispatchers.IO) {
            try {
                transactionsRepository.ingestEntropyFor(listOf(tx.hash.split("-")[0]))
                val entry = txEntropyDao.findByTxid(tx.hash.split("-")[0])
                withContext(Dispatchers.Main) {
                    entropyAttemptFailed = (entry == null)
                    renderEntropyRow(entry)
                }
            } catch (e: CancellationException) {
                // Dismiss mid-compute: cancellation is not failure.
                throw e
            } catch (e: Exception) {
                Timber.e(e, "on-demand entropy failed txid=REDACTED")
                withContext(Dispatchers.Main) {
                    entropyAttemptFailed = true
                    renderEntropyRow(null)
                }
            }
        }
    }


    private fun setFeeDetails(txFeeData: TxFeeData) {
        binding.txDetailsFeesProgress.visibility = View.GONE
        binding.txDetailsFeesRateProgress.visibility = View.GONE
        binding.txDetailsFees.text = txFeeData.fee.toString()
        binding.txDetailsFeeRate.text = txFeeData.feeRate.toString()
        binding.txDetailsSize.text = txFeeData.size.toString()
    }

    private fun fetchFee() {
        // #112: the completion lambda below can fire after the sheet is
        // dismissed; requireContext() there would throw on the detached
        // fragment (same class as the #111 advisory crash). Capture the
        // app context at call time - fetchFee runs from onViewCreated,
        // attachment proven - and the async path never touches the
        // fragment lifecycle again.
        val appContext = requireContext().applicationContext
        job = apiScope.launch(Dispatchers.IO) {
            try {
                val response = apiService.getTx(tx.hash.split("-")[0])
                if (response.isSuccessful) {
                    val body = response.body?.string()
                    if (body != null) {
                        val jsonObject = SafeJson.parseObject(body)
                        var fee = 0L
                        var feeRate = 0L
                        var size = 0L
                        if (jsonObject.has("fees")) {
                            fee = jsonObject.getLong("fees")
                        }
                        if (jsonObject.has("vfeerate")) {
                            feeRate = jsonObject.getLong("vfeerate")
                        }
                        if (jsonObject.has("size")) {
                            size = jsonObject.getLong("size")
                        }
                        val txFeeData = TxFeeData(fee, feeRate, size)
                        withContext(Dispatchers.Main) {
                            setFeeDetails(txFeeData)
                        }
                    }
                }
            } catch (_: Exception) {
            } catch (e: ApiNotConfigured) {
                Timber.e(e)
            }
        }
        job?.invokeOnCompletion {
            if (it != null)
                CoroutineScope(Dispatchers.Main).launch {
                    if (!(it is CancellationException))
                        Toast.makeText(appContext, "Error: ${it.message}", Toast.LENGTH_SHORT).show()
                }
        }
    }

    private fun getFiatBalance(balance: Long?, rate: ExchangeRateRepository.Rate?): String {
        if (rate != null) {
            balance?.let {
                return try {
                    val fiatRate = MonetaryUtil.getInstance().getFiatFormat(prefsUtil.selectedCurrency)
                            .format((balance / 1e8) * rate.rate)
                    "$fiatRate ${rate.currency}"
                } catch (e: Exception) {
                    "00.00 ${rate.currency}"
                }
            }
            return "00.00"
        } else {
            return "00.00"
        }
    }


    private fun copyToClipBoard(txtView: TextView) {
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
        val clipData = ClipData
                .newPlainText("", (txtView).text)
        if (cm != null) {
            cm.setPrimaryClip(clipData)
            Toast.makeText(context, getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        job?.let {
            if (it.isActive) it.cancel()
        }
        entropyJob?.let {
            if (it.isActive) it.cancel()
        }
        super.onDestroy()
    }

    companion object {
        const val ARG_TX_JSON = "tx_details_bottom_sheet_arg_tx_json"
        const val ARG_PERSPECTIVE_ROLE = "tx_details_bottom_sheet_arg_perspective_role"
        const val REQUEST_KEY_TX_LABEL = "tx_details_bottom_sheet_request_key_label"

        fun newInstance(tx: Tx, secure: Boolean = false): TransactionsDetailsBottomSheet =
            newInstance(tx, secure, TxPerspectiveLabel.Role.OTHER)

        fun newInstance(
            tx: Tx,
            secure: Boolean,
            perspectiveRole: TxPerspectiveLabel.Role,
        ): TransactionsDetailsBottomSheet =
            TransactionsDetailsBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_TX_JSON, Gson().toJson(tx))
                    putBoolean(GenericBottomSheet.ARG_SECURE, secure)
                    putString(ARG_PERSPECTIVE_ROLE, perspectiveRole.name)
                }
            }
    }
}
