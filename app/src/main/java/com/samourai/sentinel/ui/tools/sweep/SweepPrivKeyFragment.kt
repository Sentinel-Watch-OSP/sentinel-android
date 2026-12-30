package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.ui.isHostSessionLocked
import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.math.MathUtils
import com.google.android.material.textfield.TextInputLayout
import com.invertedx.hummingbird.QRScanner
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.DojoChain
import com.samourai.sentinel.core.DojoChainWhisper
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeFreshness
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.collapsedNormalPerVb
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.databinding.ContentCollectionSelectBinding
import com.samourai.sentinel.databinding.ContentPubkeySelectBinding
import com.samourai.sentinel.databinding.ContentSweepPreviewBinding
import com.samourai.sentinel.ui.collectionDetails.send.CustomFeeControl
import com.samourai.sentinel.databinding.FragmentBottomsheetViewPagerBinding
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.adapters.CollectionsAdapter
import com.samourai.sentinel.ui.adapters.PubkeysAdapter
import com.samourai.sentinel.ui.utils.AndroidUtil
import com.samourai.sentinel.ui.utils.PermissionResult
import com.samourai.sentinel.ui.utils.permissionResultOf
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.RecyclerViewItemDividerDecorator
import com.samourai.sentinel.ui.utils.shouldAdmitScan
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.ui.views.GenericBottomSheet
import com.samourai.sentinel.ui.views.refuseObscuredTouches
import com.samourai.sentinel.ui.views.SuccessfulBottomSheet
import com.samourai.sentinel.util.ImportLimits
import com.samourai.sentinel.util.apiScope
import com.samourai.wallet.SamouraiWalletConst
import com.samourai.wallet.api.backend.beans.UnspentOutput
import com.samourai.wallet.bipFormat.BIP_FORMAT
import com.samourai.wallet.bipFormat.BipFormat
import com.samourai.wallet.bipFormat.BipFormatSupplier
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.send.MyTransactionOutPoint
import com.samourai.wallet.send.SendFactoryGeneric
import com.samourai.wallet.send.beans.SweepPreview
import com.samourai.wallet.util.PrivKeyReader
import com.samourai.wallet.util.TxUtil
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Transaction
import org.koin.java.KoinJavaComponent
import timber.log.Timber
import java.math.BigInteger
import java.text.DecimalFormat
import java.util.UUID
import kotlin.math.ceil


private const val REQUEST_SCAN_PRIVKEY = "sweep_scan_privkey"

/**
 * #810: the sweep private key (and its WIF form for the preview) stays in
 * process memory only, keyed by a non-secret session id that rides in the
 * fragments' arguments. Fragment arguments land in the activity's saved
 * instance state, which the system can hold across backgrounding and
 * process death; the key itself must never be part of that Bundle.
 * Entries are cleared when the sweep completes, is cancelled, or its
 * sheet is dismissed. Process death drops the holder naturally.
 */
internal object SweepKeyHolder {
    private val keys = HashMap<String, String>()

    @Synchronized
    fun put(sessionId: String, key: String) {
        if (sessionId.isNotEmpty() && key.isNotEmpty()) keys[sessionId] = key
    }

    @Synchronized
    fun get(sessionId: String?): String? =
        sessionId?.takeIf { it.isNotEmpty() }?.let { keys[it] }

    @Synchronized
    fun clear(sessionId: String?) {
        sessionId?.takeIf { it.isNotEmpty() }?.let { keys.remove(it) }
    }

    @Synchronized
    internal fun size(): Int = keys.size

    @Synchronized
    internal fun clearAll() = keys.clear()
}

/**
 * #353: the key-validation wait. Same card as backup import
 * (layout_loading_bottom): a 100dp circle with a 30dp indicator, shown
 * above Next rather than drawn over its label.
 */
private fun setSweepValidationLoading(root: View?, loading: Boolean) {
    val visibility = if (loading) View.VISIBLE else View.GONE
    root?.findViewById<View>(R.id.sweepLoadingCard)?.visibility = visibility
    root?.findViewById<View>(R.id.sweepProgress)?.visibility = visibility
}

class SweepPrivKeyFragment : GenericBottomSheet {

    private val keyEntryFragment: SweepKeyEntryFragment
    private val chooseCollectionFragment = ChooseCollectionFragment()
    private val choosePubkeyFragment = ChoosePubkeyFragment()
    private val previewBottomSheet = PreviewBottomSheet()
    private var pubKeyString = ""
    var privKeyReader: PrivKeyReader? = null
    private var utxoLookup: Job? = null
    private var _binding: FragmentBottomsheetViewPagerBinding? = null
    private val binding get() = _binding!!
    /** Set when the sheet dismisses itself to hand the flow over to the preview. */
    private var handedOffToPreview = false

    /** #216: restore uses the no-arg constructor. The session id rides in arguments. */
    constructor() : super() {
        keyEntryFragment = SweepKeyEntryFragment()
    }

    constructor(privKey: String, secure: Boolean = false) : super(secure) {
        val session = UUID.randomUUID().toString()
        arguments = (arguments ?: Bundle()).apply { putString(ARG_SESSION, session) }
        SweepKeyHolder.put(session, privKey)
        keyEntryFragment = SweepKeyEntryFragment()
    }

    private val sessionId: String
        get() = arguments?.getString(ARG_SESSION).orEmpty()

    private val privKey: String
        get() = SweepKeyHolder.get(sessionId).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (sessionId.isEmpty()) {
            val session = UUID.randomUUID().toString()
            arguments = (arguments ?: Bundle()).apply { putString(ARG_SESSION, session) }
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        // Handing over to the preview keeps the session; config changes
        // keep it too. Anything else is a cancel/finish of the flow.
        if (handedOffToPreview) return
        if (activity?.isChangingConfigurations == true) return
        SweepKeyHolder.clear(sessionId)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBottomsheetViewPagerBinding.inflate(inflater, container, false)
        val view = binding.root
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        setUpViewPager()

        liveKeyEntry().setOnPreviewButtonCall {
            validate(it)
            pubKeyString = it
        }

        previewBottomSheet.setOnChangePubkeyButton {
            previewBottomSheet.handBackToSweep()
            previewBottomSheet.dismiss()
            binding.pager.setCurrentItem(2, true)
        }

        liveCollection().setOnSelectListener {
            livePubkey().setSelectedCollection(it!!)
            previewBottomSheet.setSelectedCollection(it)
            if (!it.isImportFromWallet)
                binding.pager.setCurrentItem(2, true)
            else {
                handedOffToPreview = true
                this.dismiss()
                previewBottomSheet.setSelectedPubkey(it.pubs.get(0))
                previewBottomSheet.show(requireActivity().supportFragmentManager, previewBottomSheet.tag)
            }
        }

        livePubkey().setOnSelectListener {
            handedOffToPreview = true
            this.dismiss()
            previewBottomSheet.setSelectedPubkey(it!!)
            previewBottomSheet.show(requireActivity().supportFragmentManager, previewBottomSheet.tag)
        }

        if (privKey.isNotEmpty()) {
            pubKeyString = privKey
        }
    }


    private fun validate(payload: String) {
        // A second Next while the first lookup is still running replaces
        // it, so a stale key can't land in the preview.
        utxoLookup?.cancel()
        utxoLookup = null
        setSweepValidationLoading(view, true)
        when {
            PrivKeyReader(payload.trim(), SentinelState.getNetworkParam()).format != null -> {
                val reader = PrivKeyReader(payload.trim(), SentinelState.getNetworkParam())
                privKeyReader = reader
                SweepKeyHolder.put(sessionId, payload.trim())
                utxoLookup = apiScope.launch {
                    try {
                        findUTXOs(reader)
                    } catch (e: ApiService.DojoReplyTooLarge) {
                        // #575: an oversize /wallet reply left the spinner
                        // running with no message.
                        Timber.e(e, "Sweep UTXO lookup aborted: reply too large")
                        if (isAdded && activity != null) {
                            requireActivity().runOnUiThread {
                                setSweepValidationLoading(view, false)
                                Toast.makeText(context, "Dojo reply too large", Toast.LENGTH_LONG).show()
                            }
                        }
                    } catch (e: ApiService.ApiNotConfigured) {
                        // #125: fetchAddressForSweep (:175) -> getWallet -> buildClient
                        // -> getAPIUrl (:318/:326) on an unpaired install, with no catch
                        // anywhere on the path and no CEH on apiScope: the privkey paste
                        // killed the process. Mirror the existing failure shape (:159-160,
                        // :184-191): hide the spinner, Toast, stay on screen. Deliberate
                        // non-change: no dismiss() - :193 belongs to the no-UTXO branch.
                        Timber.e(e, "Sweep UTXO lookup aborted: no API endpoint configured")
                        if (isAdded && activity != null) {
                            requireActivity().runOnUiThread {
                                setSweepValidationLoading(view, false)
                                Toast.makeText(context, "No API endpoint configured", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
            else -> {
                setSweepValidationLoading(view, false)
                Toast.makeText(context, "Invalid private key", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Checks every address format before the collection picker is shown.
     * The picker used to appear on the first format with UTXOs while the
     * rest were still being checked over Tor, before the preview had the
     * key, so an early pick of a wallet collection closed the preview
     * without a word. The key-entry page keeps its loading card until the
     * loop is done, and the preview gets its full state on Main before
     * the pager moves.
     */
    private suspend fun findUTXOs(reader: PrivKeyReader, timelockDerivationIndex: Int = -1) {
        val apiService: ApiService by KoinJavaComponent.inject(ApiService::class.java)
        var found: Pair<BipFormat, MutableList<UnspentOutput>>? = null
        withContext(Dispatchers.IO) {
            val bipFormats: Collection<BipFormat> = getBipFormats(timelockDerivationIndex)
            bipFormats.forEach {
                val address = it.getToAddress(reader.key, reader.params)
                // No runBlocking: this is already inside withContext(Dispatchers.IO)
                // within a suspend function, so it can simply await. runBlocking here
                // pinned the thread and could deadlock.
                val items = apiService.fetchAddressForSweep(address)
                if (items.isNotEmpty()) {
                    // Same as before: the last format with UTXOs is the one swept.
                    found = it to items
                }
            }
        }
        withContext(Dispatchers.Main) {
            if (!isAdded || activity == null) return@withContext
            val result = found
            if (result == null) {
                // #351: an empty answer is indistinguishable from a
                // wrong-chain one - testnet generations share the tb
                // address formats, so a testnet4/5-mounted Dojo
                // legitimately answers empty for testnet3 keys (#348:
                // funded testnet4 key, testnet3-indexed Dojo, silent
                // "no UTXOs"). Name that risk when the paired Dojo is
                // mounted on another generation. getAPIUrl() can throw
                // ApiNotConfigured - runCatching keeps this an answer,
                // never a crash.
                val dojoChain = runCatching { apiService.getAPIUrl() }
                    .getOrNull()?.let { DojoChainWhisper.fromUrl(it) }
                val emptyMessage = if (SentinelState.isTestNet() &&
                    dojoChain != null && dojoChain != DojoChain.TESTNET_3
                ) {
                    getString(
                        R.string.sweep_no_utxos_wrong_chain,
                        chainLabel(dojoChain)
                    )
                } else {
                    getString(R.string.sweep_no_utxos)
                }
                // LENGTH_LONG (was SHORT): the chain caveat is long
                // enough that SHORT cut it off mid-read.
                Toast.makeText(context, emptyMessage, Toast.LENGTH_LONG)
                    .show()
                dismiss()
                return@withContext
            }
            previewBottomSheet.setUTXOList(result.second)
            previewBottomSheet.setBipFormat(result.first)
            previewBottomSheet.setPrivKeyReader(reader, sessionId)
            setSweepValidationLoading(view, false)
            binding.pager.setCurrentItem(1, true)
        }
    }

    /**
     * #351: lowercase chain names for the sweep caveat, matching the
     * pre-pair dialog's chainName - "testnet4" reads as the chain
     * everyone knows, not a capitalized enum name.
     */
    private fun chainLabel(chain: DojoChain): String = when (chain) {
        DojoChain.TESTNET_3 -> "testnet3"
        DojoChain.TESTNET_4 -> "testnet4"
        DojoChain.TESTNET_5 -> "testnet5"
    }

    private fun getBipFormats(timelockDerivationIndex: Int = -1) : List<BipFormat> {
        if (timelockDerivationIndex >= 0) {
            return emptyList()
            //return listOf(FidelityBondsTimelockedBipFormat.create(timelockDerivationIndex))
        } else {
            return listOf(
                BIP_FORMAT.LEGACY,
                BIP_FORMAT.SEGWIT_COMPAT,
                BIP_FORMAT.SEGWIT_NATIVE,
                BIP_FORMAT.TAPROOT
            )
        }
    }

    private fun setUpViewPager() {

        val item = arrayListOf<Fragment>()
        item.add(keyEntryFragment)
        item.add(chooseCollectionFragment)
        item.add(choosePubkeyFragment)
        binding.pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int {
                return item.size
            }

            override fun createFragment(position: Int): Fragment {
                return item[position]
            }

        }
        binding.pager.isUserInputEnabled = false
    }


    /** #216: ViewPager2 restores pages under f0/f1/f2. Those are not these fields. */
    private fun liveKeyEntry(): SweepKeyEntryFragment =
        childFragmentManager.findFragmentByTag("f0") as? SweepKeyEntryFragment ?: keyEntryFragment

    private fun liveCollection(): ChooseCollectionFragment =
        childFragmentManager.findFragmentByTag("f1") as? ChooseCollectionFragment ?: chooseCollectionFragment

    private fun livePubkey(): ChoosePubkeyFragment =
        childFragmentManager.findFragmentByTag("f2") as? ChoosePubkeyFragment ?: choosePubkeyFragment

}


/** #280: the sweep private-key page. Not the pubkey scanner, which keeps this name in ui.fragments. */
class SweepKeyEntryFragment : Fragment() {

    private val sessionId: String?
        get() = arguments?.getString(ARG_SESSION)
            ?: parentFragment?.arguments?.getString(ARG_SESSION)

    private val privKey: String
        get() = SweepKeyHolder.get(sessionId).orEmpty()

    private lateinit var pasteBtn: Button
    private lateinit var scanBtn: Button
    private lateinit var startSweepBtn: Button
    private lateinit var textPrivKey: TextInputLayout
    private val appContext: Context by KoinJavaComponent.inject(Context::class.java)
    private var onPreviewButtonCall: (scanData: String) -> Unit = {}

    // #248/#232: the shared scan-gate state, same names as the #245
    // surfaces - payload + clock stamp of the last ADMITTED decode
    // (valid or not): a repeat inside the window never reaches the
    // private-key field.
    private var lastDecodePayload: String? = null
    private var lastDecodeAtMs = 0L

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.scan_private_tool, container, false)
    }

    fun setOnPreviewButtonCall(callback: (scanData: String) -> Unit) {
        this.onPreviewButtonCall = callback
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {

        pasteBtn = view.findViewById(R.id.pastePrivKeyButton)
        scanBtn = view.findViewById(R.id.scanPrivKey)
        startSweepBtn = view.findViewById(R.id.sweepStartBtn)
        textPrivKey = view.findViewById(R.id.textPrivateKey)

        parentFragmentManager.setFragmentResultListener(REQUEST_SCAN_PRIVKEY, viewLifecycleOwner) { _, bundle ->
            val decoded = bundle.getString(ScanPrivKeyFragment.RESULT_TEXT) ?: return@setFragmentResultListener
            // #248: gate at the consumer, same shape as the #245
            // surfaces - a repeat of the last admitted payload
            // inside the window (the same QR still in frame, the
            // library's same-frame double-fire) is dropped before
            // it reaches the field.
            val now = SystemClock.elapsedRealtime()
            if (!shouldAdmitScan(lastDecodePayload, lastDecodeAtMs, decoded, now)) {
                return@setFragmentResultListener
            }
            lastDecodePayload = decoded
            lastDecodeAtMs = now
            if (ImportLimits.exceedsSensitivePaste(decoded)) {
                Toast.makeText(context, "Error parsing private key", Toast.LENGTH_LONG).show()
                return@setFragmentResultListener
            }
            if (isPrivateKey(decoded)) {
                // #248: validate BEFORE the field write - garbage
                // used to land verbatim in the private-key field
                // with only the button alpha as feedback.
                startSweepBtn.alpha = 1f
                textPrivKey.editText!!.setText(decoded)
                (parentFragmentManager.findFragmentByTag(ScanPrivKeyFragment.TAG) as? ScanPrivKeyFragment)?.dismiss()
            } else {
                startSweepBtn.alpha = 0.6f
                Toast.makeText(context, "Invalid private key", Toast.LENGTH_LONG).show()
            }
        }

        val clipboard = context?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        startSweepBtn.alpha = 0.6f

        if (privKey.isNotEmpty() && isPrivateKey(privKey)) {
            startSweepBtn.alpha = 1f
            textPrivKey.editText!!.setText(privKey)
        }

        startSweepBtn.setOnClickListener {
            if (startSweepBtn.alpha == 1f)
                onPreviewButtonCall(textPrivKey.editText!!.text.toString())
        }

        scanBtn.setOnClickListener {
            if (!AndroidUtil.isPermissionGranted(Manifest.permission.CAMERA, appContext))
                askCameraPermission()
            else {
                showPrivKeyScanner()
            }
        }

        pasteBtn.setOnClickListener {
            when {
                !clipboard.hasPrimaryClip() -> {
                    Toast.makeText(context, "Private key not found in clipboard", Toast.LENGTH_SHORT).show()
                }
                else -> {
                    try {
                        val pasted = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                        if (ImportLimits.exceedsSensitivePaste(pasted)) {
                            Toast.makeText(context, "Error parsing private key", Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        textPrivKey.editText!!.setText(pasted)
                        if (isPrivateKey(pasted))
                            startSweepBtn.alpha = 1f
                    } catch (e: Exception) {
                        Toast.makeText(context, "Error parsing private key", Toast.LENGTH_SHORT).show()
                    }

                }
            }
        }

    }

    fun isPrivateKey(payload: String): Boolean {
        return PrivKeyReader(payload.trim(), SentinelState.getNetworkParam()).format != null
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

    /**
     * #446: a grant used to be a dead end, and the rationale's NO
     * opened the add-pubkey sheet in the middle of a sweep. Stay on
     * this screen unless the camera is granted, then open the same
     * scanner the already-granted Scan button uses.
     */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // NOTE: grantResults can be EMPTY when the dialog is cancelled - never index it directly.
        if (requestCode != SentinelActivity.CAMERA_PERMISSION) return
        when (permissionResultOf(grantResults)) {
            PermissionResult.GRANTED -> showPrivKeyScanner()
            PermissionResult.DENIED ->
                Toast.makeText(context, getString(R.string.camera_permission_denied), Toast.LENGTH_LONG).show()
            PermissionResult.CANCELLED -> Unit
        }
    }

    private fun showPrivKeyScanner() {
        if (!isAdded) return
        if (parentFragmentManager.findFragmentByTag(ScanPrivKeyFragment.TAG) != null) return
        ScanPrivKeyFragment.newInstance(REQUEST_SCAN_PRIVKEY)
            .show(parentFragmentManager, ScanPrivKeyFragment.TAG)
    }

}

class ChooseCollectionFragment : Fragment() {

    private val repository: CollectionRepository by KoinJavaComponent.inject(CollectionRepository::class.java)
    private val collectionsAdapter = CollectionsAdapter()
    private var onSelect: (PubKeyCollection?) -> Unit = {}

    private var _binding: ContentCollectionSelectBinding? = null
    private val binding get() = _binding!!
    private val HARDENED = 2147483648
    private val POSTMIX_ACC = 2147483646L
    private val PREMIX_ACC = 2147483645L
    private val BADBANK_ACC = 2147483644L


    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ContentCollectionSelectBinding.inflate(inflater, container, false)
        binding.textView15.text = "Choose which Collection to receive the sweep to"
        val view = binding.root
        binding.view3.visibility = View.INVISIBLE
        return view
    }

    fun setOnSelectListener(callback: (PubKeyCollection?) -> Unit = {}) {
        this.onSelect = callback
    }


    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)
        binding.createNewCollection.visibility = View.INVISIBLE
        setUpCollectionSelectList()
        binding.createNewCollection.setOnClickListener {
            this.onSelect(null)
        }
    }

    private fun containsOtherThanWhirlpoolAccounts(collection: PubKeyCollection): Boolean {
        collection.pubs.forEach {
            if (it.type != AddressTypes.ADDRESS) {
                val xpub = XPUB(it.pubKey)
                xpub.decode()
                val account = xpub.child + HARDENED
                if (account != POSTMIX_ACC && account != PREMIX_ACC && account != BADBANK_ACC)
                    return true
            }
            else
                return true
        }
        return false
    }

    private fun setUpCollectionSelectList() {

        repository.collectionsLiveData.observe(viewLifecycleOwner, Observer {
            val collections = it
            val filteredCollections = ArrayList(collections.filter { containsOtherThanWhirlpoolAccounts(it) }.map { it }.toMutableList())
            collectionsAdapter.update(filteredCollections)
        })
        collectionsAdapter.setLayoutType(CollectionsAdapter.Companion.LayoutType.STACKED)
        val linearLayoutManager = LinearLayoutManager(context)
        linearLayoutManager.orientation = LinearLayoutManager.VERTICAL
        val decorator = RecyclerViewItemDividerDecorator(ContextCompat.getDrawable(requireContext(), R.drawable.divider_grey)!!)
        binding.collectionSelectRecyclerView.apply {
            adapter = collectionsAdapter
            layoutManager = linearLayoutManager
            setHasFixedSize(true)
            addItemDecoration(decorator)
        }

        collectionsAdapter.setOnClickListener {
            this.onSelect(it)
        }
    }


}

class ChoosePubkeyFragment : Fragment() {

    private val repository: CollectionRepository by KoinJavaComponent.inject(CollectionRepository::class.java)
    private val pubkeysAdapter = PubkeysAdapter()
    private var onSelect: (PubKeyModel?) -> Unit = {}

    private var _binding: ContentPubkeySelectBinding? = null
    private val binding get() = _binding!!
    private lateinit var selectedCollection: PubKeyCollection
    private val HARDENED = 2147483648
    private val POSTMIX_ACC = 2147483646L
    private val PREMIX_ACC = 2147483645L
    private val BADBANK_ACC = 2147483644L
    private val SWAPS_REFUND = 2147483642L
    private val SWAPS_ASB = 2147483641L


    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ContentPubkeySelectBinding.inflate(inflater, container, false)
        val view = binding.root
        binding.view3.visibility = View.INVISIBLE
        return view
    }

    fun setOnSelectListener(callback: (PubKeyModel?) -> Unit = {}) {
        this.onSelect = callback
    }


    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)
        binding.createNewCollection.visibility = View.INVISIBLE
        binding.createNewCollection.setOnClickListener {
            this.onSelect(null)
        }
    }

    fun setSelectedCollection(collection: PubKeyCollection) {
        this.selectedCollection = collection
        setUpCollectionSelectList()
    }

    private fun isPubAllowedToReceive(pubkey: PubKeyModel): Boolean {
        return if (pubkey.type != AddressTypes.ADDRESS) {
            val xpub = XPUB(pubkey.pubKey)
            xpub.decode()
            val account = xpub.child + HARDENED
            (account != POSTMIX_ACC && account != PREMIX_ACC && account != BADBANK_ACC &&
                    account != SWAPS_ASB && account != SWAPS_REFUND)
        } else
            true
    }
    private fun setUpCollectionSelectList() {

        repository.collectionsLiveData.observe(viewLifecycleOwner) {
            val collectionPubs = repository.findById(selectedCollection.id)!!.pubs
            val filteredPubs = ArrayList(collectionPubs.filter { isPubAllowedToReceive(it) }.map { it }.toMutableList())
            pubkeysAdapter.update(filteredPubs)
        }

        pubkeysAdapter.setLayoutType(PubkeysAdapter.Companion.LayoutType.STACKED)
        val linearLayoutManager = LinearLayoutManager(context)
        linearLayoutManager.orientation = LinearLayoutManager.VERTICAL
        val decorator = RecyclerViewItemDividerDecorator(ContextCompat.getDrawable(requireContext(), R.drawable.divider_grey)!!)
        binding.collectionSelectRecyclerView.apply {
            adapter = pubkeysAdapter
            layoutManager = linearLayoutManager
            setHasFixedSize(true)
            addItemDecoration(decorator)
        }

        pubkeysAdapter.setOnClickListener {
            this.onSelect(it)
        }
    }


}

class PreviewBottomSheet : GenericBottomSheet() {
    private var _binding: ContentSweepPreviewBinding? = null
    private val binding get() = _binding!!

    /** #215: restore builds this with the no-arg constructor. The preview the user was looking at rides in arguments. */
    private val selectedCollection: PubKeyCollection?
        get() {
            val args = arguments ?: return null
            if (!args.containsKey(ARG_LABEL)) return null
            return PubKeyCollection(
                collectionLabel = args.getString(ARG_LABEL).orEmpty(),
                isImportFromWallet = args.getBoolean(ARG_FROM_WALLET)
            )
        }

    private var selectedPubKey: PubKeyModel?
        get() = arguments?.getParcelable<PubKeyModel>(ARG_PUBKEY)
        set(value) {
            editArgs {
                if (value == null) remove(ARG_PUBKEY) else putParcelable(ARG_PUBKEY, value)
            }
        }

    private val utxoList: MutableList<UnspentOutput>
        get() {
            val json = arguments?.getString(ARG_UTXOS) ?: return mutableListOf()
            return Gson().fromJson(json, object : TypeToken<MutableList<UnspentOutput>>() {}.type)
        }

    private val bipFormat: BipFormat
        get() = bipFormatFromId(arguments?.getString(ARG_BIP))
            ?: throw IllegalStateException("bipFormat")

    /**
     * Resolved from the holder once and kept for this fragment's lifetime,
     * so clearing the holder on dismiss cannot race an in-flight
     * broadcastTx() reading it from a background thread.
     */
    private var cachedPrivKeyReader: PrivKeyReader? = null

    private val privKeyReader: PrivKeyReader
        get() = cachedPrivKeyReader ?: PrivKeyReader(
            SweepKeyHolder.get(arguments?.getString(ARG_SESSION)).orEmpty(),
            SentinelState.getNetworkParam()
        ).also { cachedPrivKeyReader = it }
    private var feeRange: Float? = null

    private var feeLow: Long = 0L
    private var feeMed: Long = 0L
    private var feeHigh: Long = 0L

    private var selectedFee: Long = 1000L

    // #784: the user moved the slider or turned Custom on; a refreshed
    // estimate then leaves their rate alone.
    private var userChoseFeeRate = false
    // #784: the freshness of the tiers this preview's slider is built on.
    private var appliedTiersFreshness: FeeFreshness = FeeFreshness.Defaults
    // #784: the repository tiers (per-kB, before normalisation) the slider was built on.
    private var appliedRepositoryTiers: Triple<Long, Long, Long>? = null

    // #77: the typed fee rate (and freshness note) on the fee selector.
    private var customFeeControl: CustomFeeControl? = null

    private var onChangePubkeyButton: () -> Unit = {}

    private val exchangeRateRepository: ExchangeRateRepository by KoinJavaComponent.inject(
        ExchangeRateRepository::class.java
    )
    private val repository: CollectionRepository by KoinJavaComponent.inject(CollectionRepository::class.java)
    private val transactionsRepository: TransactionsRepository by KoinJavaComponent.inject(
        TransactionsRepository::class.java
    )
    private var netWorkJobs: ArrayList<Job?> = arrayListOf()
    val feeRepository: FeeRepository by KoinJavaComponent.inject(FeeRepository::class.java)
    private val prefsUtil: PrefsUtil by KoinJavaComponent.inject(PrefsUtil::class.java)
    val apiService: ApiService by KoinJavaComponent.inject(ApiService::class.java)


    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ContentSweepPreviewBinding.inflate(inflater, container, false)
        val view = binding.root

        binding.sweepPreviewCircularProgress.visibility = View.GONE
        binding.feeSelector.totalMinerFeeGroup.visibility = View.INVISIBLE

        handedBackToSweep = false
        if (!hasPreviewState()) {
            dismiss()
            return view
        }

        preparePreview()

        setUpFee()

        if (selectedCollection?.isImportFromWallet == true) {
            binding.changePubkey.setOnClickListener {
                onChangePubkeyButton()
            }
        }
        else {
            binding.changePubkey.visibility = View.GONE
        }

        binding.sweepBtn.refuseObscuredTouches()
        binding.sweepBtn.setOnClickListener {
            apiScope.launch {
                // #477 (leg 4): verify every claimed utxo against the chain
                // before any tx is built or signed. broadcastTx() itself is
                // unchanged - its build+sign now waits for this gate on
                // Dispatchers.Default, and a refusal never reaches the
                // broadcast arm.
                try {
                    verifySweepUtxos(utxoList, SentinelState.getNetworkParam()) { txid ->
                        fetchPrevTxHexViaApi(apiService, txid)
                    }
                } catch (e: SweepUtxoVerificationException) {
                    Timber.e(e, "Sweep refused: a UTXO failed chain verification")
                    if (isAdded && activity != null) {
                        requireActivity().runOnUiThread {
                            view?.findViewById<ConstraintLayout>(
                                R.id.sweepPreviewCircularProgress
                            )?.visibility = View.GONE
                            Toast.makeText(
                                context,
                                "Sweep aborted: a coin failed verification",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return@launch
                }
                val hexTx = withContext(Dispatchers.Default) { broadcastTx() }
                var response: String? = null
                try {
                    response = apiService.broadcast(hexTx!!)
                } catch (e: ApiService.ApiNotConfigured) {
                    // #125: getAPIUrl (:318/:326) via broadcast's buildClient, then
                    // InvalidResponse (:359) on a non-OK reply with no status field.
                    // Both extend Throwable, so the Exception wall below is blind and
                    // apiScope has no CEH (Scopes.kt:12): process death. Degrade by
                    // leaving response null, so the existing :571 branch fires.
                    // #777: debug priority so a release build does not
                    // write the throwable to the crash dump.
                    Timber.d(e, "Sweep broadcast aborted: no API endpoint configured")
                } catch (e: ApiService.InvalidResponse) {
                    Timber.d(e, "Sweep broadcast got an invalid response")
                } catch (e: Exception) {
                    Timber.d(e, "Error broadcasting tx")
                }

                requireActivity().runOnUiThread {
                    view.findViewById<ConstraintLayout>(R.id.sweepPreviewTitleLayout).visibility =
                        View.GONE
                    view.findViewById<ConstraintLayout>(R.id.sweepPreviewCircularProgress).visibility =
                        View.VISIBLE
                    view.findViewById<NestedScrollView>(R.id.sweepPreveiewScrollView).visibility =
                        View.GONE
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (response == null) {
                            Toast.makeText(
                                context,
                                "Error broadcasting transaction",
                                Toast.LENGTH_SHORT
                            ).show()
                            dismiss()
                        } else if (response != "TX_ID_NOT_FOUND") {
                            if (isAdded && activity != null) {
                                /*
                                try {
                                    exchangeRateRepository.fetch()
                                    repository.collectionsSnapshot().forEach {

                                        val job = apiScope.launch {
                                            try {
                                                transactionsRepository.fetchFromServer(it)
                                            } catch (e: Exception) {
                                                Timber.e(e)
                                            }
                                        }
                                        netWorkJobs.add(job)
                                    }
                                    val job = apiScope.launch {
                                        try {
                                            feeRepository.getDynamicFees()
                                        } catch (e: Exception) {
                                            Timber.e(e)
                                        }
                                    }
                                    netWorkJobs.add(job)

                                    if (netWorkJobs.isNotEmpty()) {
                                        //Save last sync time to prefs
                                        netWorkJobs[netWorkJobs.lastIndex]?.let {
                                            it.invokeOnCompletion { error ->
                                                if (error != null) {
                                                    Timber.e(error)
                                                    return@invokeOnCompletion
                                                }
                                            }
                                        }
                                    }
                                } catch (ex: Exception) {
                                    Timber.e(ex)
                                }
                                 */
                                dismiss()
                                val bottomSheet = SuccessfulBottomSheet.newInstance(
                                    "Sweep Successful",
                                    response!!,
                                )
                                bottomSheet.show(
                                    requireActivity().supportFragmentManager,
                                    bottomSheet.tag
                                )
                            }
                        } else {
                            Toast.makeText(
                                context,
                                "Error broadcasting transaction",
                                Toast.LENGTH_SHORT
                            ).show()
                            dismiss()
                        }
                    }, 4000)
                }
            }
        }

        return view
    }

    fun setOnChangePubkeyButton(callback: () -> Unit) {
        this.onChangePubkeyButton = callback
    }

    /** Set when the sheet dismisses itself to return to the pubkey picker. */
    private var handedBackToSweep = false

    fun handBackToSweep() {
        handedBackToSweep = true
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (activity?.isChangingConfigurations == true) return
        if (handedBackToSweep &&
            activity?.supportFragmentManager?.fragments?.any { it is SweepPrivKeyFragment } == true
        ) {
            return
        }
        SweepKeyHolder.clear(arguments?.getString(ARG_SESSION))
    }

    fun broadcastTx(): String? {
        val feeRepository: FeeRepository by KoinJavaComponent.inject(FeeRepository::class.java)
        var hexTx: String? = null

        feeLow = 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong()
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong()
        if (feeHigh == 1000L && feeLow == 1000L) {
            feeHigh = 3000L
        }
        var transaction: Transaction? = null
        try {
            val pub = selectedPubKey ?: return null
            val receiveAddress = getAddress(pub)
            val rbfOptin = false //PrefsUtil.getInstance(context).getValue(PrefsUtil.RBF_OPT_IN, false)
            val blockHeight = SentinelState.blockHeight?.height ?: -1L
            val totalValue = UnspentOutput.sumValue(utxoList)
            val address: String? = bipFormat.getToAddress(privKeyReader.key, privKeyReader.params)
            var feePerKb = MathUtils.lerp(feeLow.toFloat(), feeHigh.toFloat(), feeRange ?: 0f).coerceAtLeast(1f)
            var fee: Long = computeFee(bipFormat, utxoList, SweepFee.feePerVb(selectedFee))
            var amount = totalValue - fee
            //Check if the amount too low for a tx or miner fee is high
            // #77: never for a typed rate - the field already refused one
            // that takes the whole amount, and silently sweeping at the
            // lowest rate instead is not what the user set.
            if (customFeeControl?.active != true &&
                (amount == 0L || fee > totalValue || amount <= SamouraiWalletConst.bDust.toLong())) {
                //check if the tx is possible with 1sat/b rate
                feeRange = 0.1f
                feePerKb = MathUtils.lerp(feeLow.toFloat(), feeHigh.toFloat(), 0.0f).coerceAtLeast(1f)
                fee = computeFee(bipFormat, utxoList, SweepFee.feePerVb(feePerKb.toLong()))
                amount = totalValue - fee
            }
            val sweepPreview = SweepPreview(amount, address, bipFormat, fee, utxoList, privKeyReader.key, privKeyReader.params)
            val params = sweepPreview.params
            val receivers: MutableMap<String, Long> = LinkedHashMap()
            receivers[receiveAddress] = sweepPreview.amount
            val outpoints: MutableCollection<MyTransactionOutPoint> = mutableListOf()
            sweepPreview.utxos
                .map { unspentOutput: UnspentOutput -> unspentOutput.computeOutpoint(params) }.toCollection(outpoints)
            val bipFormatSupplier: BipFormatSupplier = getBipFormatSupplier(bipFormat)
            val tr = createTransaction(receivers, outpoints, bipFormatSupplier, rbfOptin, blockHeight)
            transaction = TransactionForSweepHelper.signTransactionForSweep(tr, sweepPreview.privKey, params, bipFormatSupplier)
            if (transaction != null) {
                hexTx = TxUtil.getInstance().getTxHex(transaction)
            }
        } catch (e: Exception) {
            Timber.e("sweep-tx %s", e.javaClass.simpleName)
        }
        return hexTx
    }
    private fun createTransaction(
        receivers: MutableMap<String, Long>,
        outpoints: MutableCollection<MyTransactionOutPoint>,
        bipFormatSupplier: BipFormatSupplier,
        rbfOptin: Boolean,
        blockHeight: Long
    ): Transaction? {
        return SendFactoryGeneric.getInstance()
            .makeTransaction(receivers, outpoints, bipFormatSupplier, rbfOptin, SentinelState.getNetworkParam(), blockHeight)
        /*
        if (FidelityBondsTimelockedBipFormat.ID.equals(bipFormat?.value?.id)) {
            return TransactionForSweepHelper.makeTimelockTransaction(receivers, outpoints,
                bipFormat!!.value as FidelityBondsTimelockedBipFormat?, params)
        } else {
            return SendFactoryGeneric.getInstance()
                .makeTransaction(receivers, outpoints, bipFormatSupplier, rbfOptin, SentinelState.getNetworkParam(), blockHeight)
        }
         */
    }

    fun getAddress(pubKey: PubKeyModel): String {
        val accountIndex = pubKey.account_index

        return when (pubKey.type) {
            AddressTypes.BIP44 -> {
                val account = HD_Account(SentinelState.getNetworkParam(), pubKey.pubKey, "", 0)
                account.getChain(0).addrIdx = accountIndex
                val hdAddress = account.getChain(0).getAddressAt(accountIndex)
                hdAddress.addressString
            }
            AddressTypes.BIP49 -> {
                val account = HD_Account(SentinelState.getNetworkParam(), pubKey.pubKey, "", 0)
                account.getChain(0).addrIdx = accountIndex
                val address = account.getChain(0).getAddressAt(accountIndex)
                val ecKey = address.ecKey
                val p2shP2wpkH = P2SH_P2WPKH(ecKey.pubKey, SentinelState.getNetworkParam())
                p2shP2wpkH.addressAsString
            }
            AddressTypes.BIP84 -> {
                val account = HD_Account(SentinelState.getNetworkParam(), pubKey.pubKey, "", 0)
                account.getChain(0).addrIdx = accountIndex
                val address = account.getChain(0).getAddressAt(accountIndex)
                val ecKey = address.ecKey
                val segwitAddress = SegwitAddress(ecKey.pubKey, SentinelState.getNetworkParam())
                segwitAddress.bech32AsString
            }
            AddressTypes.ADDRESS -> {
                pubKey.pubKey
            }
            else -> ""
        }

    }

    fun setSelectedPubkey(pubkey: PubKeyModel) {
        this.selectedPubKey = pubkey
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null && hasPreviewState()) preparePreview()
    }

    fun setPrivKeyReader(privKeyReader: PrivKeyReader, sessionId: String) {
        val key = privKeyReader.key ?: return
        cachedPrivKeyReader = privKeyReader
        editArgs { putString(ARG_SESSION, sessionId) }
        SweepKeyHolder.put(sessionId, key.getPrivateKeyAsWiF(privKeyReader.params))
        refreshUncompressedKey()
    }

    fun setUTXOList(utxoList: MutableList<UnspentOutput>) {
        editArgs { putString(ARG_UTXOS, Gson().toJson(utxoList)) }
    }

    fun setBipFormat(bipFormat: BipFormat) {
        editArgs { putString(ARG_BIP, bipFormat.id) }
    }

    private fun preparePreview() {
        refreshUncompressedKey()
        val pub = selectedPubKey ?: return
        val collection = selectedCollection ?: return
        val utxos = utxoList
        if (utxos.isEmpty()) return
        // #713 leg-7: both raw addresses on the sweep preview stripe -
        // the swept-from and the swept-to are the two strings a
        // paper-key owner verifies by eye. The key-entry field stays
        // plain: that is transient input validated by PrivKeyReader,
        // never a compare-by-eye rendering. The collection/pubkey line
        // stays plain too (labels, not an address).
        binding.receiveAddress.text = ZebraStripedAddress.stripe(
            requireContext(), getAddress(pub)
        )
        binding.collectionAndPubkey.text = "${collection.collectionLabel}, ${pub.label}"
        binding.fromAddress.text = ZebraStripedAddress.stripe(
            requireContext(), utxos[0].addr
        )
        binding.amount.text = SweepPreviewAmounts.balanceText(UnspentOutput.sumValue(utxos), streetMode())
    }

    private fun setUpFee() {
        val decimalFormat = DecimalFormat("##.00")
        val multiplier = 10000
//        FEE_TYPE = PrefsUtil.getInstance(this).getValue(PrefsUtil.CURRENT_FEE_TYPE, SendActivity.FEE_NORMAL)
        feeLow = feeRepository.getLowFee().defaultPerKB.toLong() / 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong() / 1000L

        val high = feeHigh / 2 + feeHigh
        val feeHighSliderValue = (high * multiplier)
        val feeMedSliderValue = (feeMed * multiplier)
        val valueTo = (feeHighSliderValue - multiplier).toFloat()
        binding.feeSelector.feeSlider.stepSize = 1F
        // #348: a high tier at or near 0 collapses the fallback ceiling
        // to 0 or below, which the slider rejects outright (valueFrom 1
        // must stay below valueTo). Floor the ceiling so every payload
        // yields a usable range; the duplicate valueTo write is folded
        // into this one.
        val sliderCeiling =
            (if (valueTo <= 0) feeHighSliderValue.toFloat() else valueTo).coerceAtLeast(2F)
        binding.feeSelector.feeSlider.valueTo = sliderCeiling
        binding.feeSelector.feeSlider.valueFrom = 1F
        binding.feeSelector.feeSlider.setLabelFormatter { i: Float ->
            val value = (i + multiplier) / multiplier
            val formatted = "${decimalFormat.format(value)} sat/vB"
            binding.feeSelector.selectedFeeRate.text = formatted
            formatted
        }
        normalizeFeeTiers()
        appliedRepositoryTiers = repositoryTiersPerKb()
        appliedTiersFreshness = feeRepository.freshness()
        binding.feeSelector.selectedFeeRateLayman.text = getString(R.string.normal)
        feeRepository.sanitizeFee()
        binding.feeSelector.selectedFeeRate.text = ("$feeMed sat/vB")
        // #348: ingestion rejects non-monotonic tiers, and this clamp is
        // the backstop: the payload {2:1,6:21,24:588077} produced a value
        // of 200001 above valueTo 10000 and killed the process at first
        // layout. No payload shape may crash the fee selector.
        binding.feeSelector.feeSlider.value =
            (feeMedSliderValue - multiplier + 1).toFloat().coerceIn(1F, sliderCeiling)
        setFeeLabels()
        selectedFee =
            (((binding.feeSelector.feeSlider.value + multiplier) / multiplier)*1000).toLong()
        var nbBlocks = 6
        binding.feeSelector.feeSlider.addOnChangeListener { slider, sliderVal, fromUser ->
            // #784: a slider the user moved is their own rate.
            if (fromUser) {
                userChoseFeeRate = true
                // The rate is the user's now: the "updated" cue no longer applies.
                customFeeControl?.showUpdatedCue(false)
            }
            // #77: a typed rate owns the fee while Custom is on.
            if (customFeeControl?.active == true) return@addOnChangeListener
            val value = (sliderVal + multiplier) / multiplier
            var pct = 0F
            if (value <= feeLow) {
                pct = feeLow / value
                nbBlocks = ceil(pct * 24.0).toInt()
            } else if (value >= feeHigh.toFloat()) {
                pct = feeHigh / value
                nbBlocks = ceil(pct * 2.0).toInt()
                if (nbBlocks < 1) {
                    nbBlocks = 1
                }
            } else {
                pct = feeMed / value
                nbBlocks = ceil(pct * 6.0).toInt()
            }

            //binding.feeSelector.estBlockTime.text = "$nbBlocks blocks"
            if (nbBlocks > 50) {
                binding.feeSelector.estBlockTime.text = "50+ blocks"
            }
            setFeeLabels()
            selectedFee = (value * 1000).toLong()
            showCost(computeFee(bipFormat, utxoList, SweepFee.feePerVb(selectedFee)))
            feeRange = sliderVal
            view?.findViewById<ConstraintLayout>(R.id.sweepPreviewCircularProgress)?.visibility = View.GONE
        }
        binding.feeSelector.estBlockTime.text = "$nbBlocks blocks"
        showCost(computeFee(bipFormat, utxoList, SweepFee.feePerVb(selectedFee)))
        setUpCustomFee(multiplier)
    }

    /**
     * #77: the typed fee rate and freshness note, shared with Send
     * (CustomFeeControl). Sweep's fee math takes whole sat/vB, so the field
     * does too. A rate whose fee would leave nothing (or only dust) to
     * sweep is refused on the field rather than swept at another rate.
     */
    private fun setUpCustomFee(multiplier: Int) {
        val sliderRate = { (binding.feeSelector.feeSlider.value + multiplier) / multiplier }
        customFeeControl = CustomFeeControl(
            feeSelector = binding.feeSelector,
            wholeOnly = true,
            tiers = { Triple(feeLow, feeMed, feeHigh) },
            sliderRate = sliderRate,
            onRate = { perKb ->
                selectedFee = perKb.toLong()
                val fee = computeFee(bipFormat, utxoList, SweepFee.feePerVb(selectedFee))
                showCost(fee)
                val left = UnspentOutput.sumValue(utxoList) - fee
                if (left <= SamouraiWalletConst.bDust.toLong()) {
                    binding.feeSelector.customFeeLayout.error =
                        getString(R.string.fee_custom_exceeds_sweep)
                    setSweepEnabled(false)
                } else {
                    setSweepEnabled(true)
                }
            },
            onUnusable = {
                binding.totalMinerFee.text = "-"
                setSweepEnabled(false)
            },
            onBackToSlider = {
                setFeeLabels()
                selectedFee = (sliderRate() * 1000).toLong()
                showCost(computeFee(bipFormat, utxoList, SweepFee.feePerVb(selectedFee)))
                setSweepEnabled(true)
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
        // #784: same as Send: a stale, unknown-age or defaults-only cache
        // is refreshed when a Dojo is configured. Sweep's slider cost
        // readout is not blocked while the fetch runs.
        feeRepository.refreshIfStale()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (_binding == null || !hasPreviewState()) return
        feeRepository.getFees().observe(viewLifecycleOwner) {
            onFeeEstimatesChanged()
        }
    }

    /**
     * #784: same rule as Send. New tiers are applied to the slider and the
     * Normal tier re-applied unless the user moved the slider or picked
     * Custom; then their rate stays and the note keeps describing the
     * tiers this preview is using.
     */
    private fun onFeeEstimatesChanged() {
        if (_binding == null) return
        if (repositoryTiersPerKb() == appliedRepositoryTiers) {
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
        val multiplier = 10000
        val slider = binding.feeSelector.feeSlider
        feeLow = feeRepository.getLowFee().defaultPerKB.toLong() / 1000L
        feeMed = feeRepository.getNormalFee().defaultPerKB.toLong() / 1000L
        feeHigh = feeRepository.getHighFee().defaultPerKB.toLong() / 1000L
        val high = feeHigh / 2 + feeHigh
        val feeHighSliderValue = (high * multiplier)
        val valueTo = (feeHighSliderValue - multiplier).toFloat()
        val sliderCeiling =
            (if (valueTo <= 0) feeHighSliderValue.toFloat() else valueTo).coerceAtLeast(2F)
        normalizeFeeTiers()
        appliedRepositoryTiers = repositoryTiersPerKb()
        appliedTiersFreshness = feeRepository.freshness()
        if (slider.value > sliderCeiling) slider.value = sliderCeiling
        if (slider.valueTo != sliderCeiling) slider.valueTo = sliderCeiling
        val feeMedSliderValue = (feeMed * multiplier)
        binding.feeSelector.selectedFeeRateLayman.text = getString(R.string.normal)
        feeRepository.sanitizeFee()
        binding.feeSelector.selectedFeeRate.text = ("$feeMed sat/vB")
        slider.value = (feeMedSliderValue - multiplier + 1).toFloat().coerceIn(1F, sliderCeiling)
        setFeeLabels()
        val rate = (slider.value + multiplier) / multiplier
        selectedFee = (rate * 1000).toLong()
        showCost(computeFee(bipFormat, utxoList, SweepFee.feePerVb(selectedFee)))
        // #784 L2: this preview is the confirm screen. Once it has been laid
        // out, the user may be about to tap Sweep on the old cost, so say
        // that the estimate moved. Before the first layout nothing was
        // shown yet, so no cue. The cue names no amount (Street Mode).
        customFeeControl?.showUpdatedCue(slider.isLaidOut)
    }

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
            // #306: same always-true check as Send (#305). Stored
            // per-KB value was High. Normal is the average, stored as Normal.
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

    /** #643 / #741: every cost readout goes through here. Street mode leaves the fee visible unless the display preference is masked. */
    private fun showCost(feeSats: Long) {
        binding.totalMinerFee.text = SweepPreviewAmounts.costText(
            feeSats, streetMode(), prefsUtil.balanceDisplayMode
        )
    }

    private fun streetMode(): Boolean = prefsUtil.streetMode == true

    private fun setSweepEnabled(enabled: Boolean) {
        binding.sweepBtn.isEnabled = enabled
        binding.sweepBtn.alpha = if (enabled) 1f else 0.6f
    }

    private fun setFeeLabels() {
        if (binding.feeSelector.feeSlider.valueTo <= 0) {
            return
        }
        val sliderValue: Float = binding.feeSelector.feeSlider.value / binding.feeSelector.feeSlider.valueTo
        val decimalFormat = DecimalFormat("##.00")
        val feeValue = decimalFormat.format(binding.feeSelector.feeSlider.value.plus(10000).div(10000))
        binding.feeSelector.selectedFeeRate.text = "${feeValue} sat/vB"
        val sliderInPercentage = sliderValue * 100
        if (sliderInPercentage < 33) {
            binding.feeSelector.selectedFeeRateLayman.setText(R.string.low)
        } else if (sliderInPercentage > 33 && sliderInPercentage < 66) {
            binding.feeSelector.selectedFeeRateLayman.setText(R.string.normal)
        } else if (sliderInPercentage > 66) {
            binding.feeSelector.selectedFeeRateLayman.setText(R.string.urgent)
        }
    }

    /**
     * #722: whether the swept key is uncompressed, resolved once when the
     * sheet is set up so the slider does not decode the WIF on every tick.
     * An unknown or unreadable key is treated as uncompressed (the larger
     * estimate), never as a crash.
     */
    private var uncompressedKey: Boolean = true

    private fun refreshUncompressedKey() {
        uncompressedKey = privKeyReader.key?.isCompressed != true
    }

    private fun computeFee(bipFormat: BipFormat, unspentOutputs: Collection<UnspentOutput?>, feePerB: Long): Long =
        SweepFee.fee(
            bipFormat, unspentOutputs.size, sweepDestinationScript(), feePerB,
            uncompressedKey = uncompressedKey,
        )

    /**
     * #722: the script the sweep pays, so the fee counts that output by its
     * type. Read once per chosen collection address; null until one is chosen.
     */
    private var destinationScriptCache: Pair<PubKeyModel, ByteArray?>? = null

    private fun sweepDestinationScript(): ByteArray? {
        val pub = selectedPubKey ?: return null
        destinationScriptCache?.let { (cachedFor, script) ->
            if (cachedFor === pub) return script
        }
        val script = SweepFee.destinationScript(getAddress(pub))
        destinationScriptCache = pub to script
        return script
    }

    private fun getBipFormatSupplier(bipFormat: BipFormat?): BipFormatSupplier {
        /*
        if (FidelityBondsTimelockedBipFormat.ID.equals(bipFormat?.id)) {
            return FidelityBondsTimelockedBipFormatSupplier.create(bipFormat as FidelityBondsTimelockedBipFormat?);
        }
         */
        return BIP_FORMAT.PROVIDER
    }

    fun setSelectedCollection(collection: PubKeyCollection) {
        editArgs {
            putString(ARG_LABEL, collection.collectionLabel)
            putBoolean(ARG_FROM_WALLET, collection.isImportFromWallet)
        }
    }

    private fun hasPreviewState(): Boolean {
        val utxos = arguments?.getString(ARG_UTXOS)
        val key = SweepKeyHolder.get(arguments?.getString(ARG_SESSION))
        return selectedPubKey != null && selectedCollection != null
            && !utxos.isNullOrEmpty() && utxos != "[]"
            && bipFormatFromId(arguments?.getString(ARG_BIP)) != null
            && !key.isNullOrEmpty()
    }

    private fun editArgs(block: Bundle.() -> Unit) {
        val bundle = arguments ?: Bundle().also { arguments = it }
        bundle.block()
    }

    private fun bipFormatFromId(id: String?): BipFormat? = when (id) {
        "LEGACY" -> BIP_FORMAT.LEGACY
        "SEGWIT_COMPAT" -> BIP_FORMAT.SEGWIT_COMPAT
        "SEGWIT_NATIVE" -> BIP_FORMAT.SEGWIT_NATIVE
        "TAPROOT" -> BIP_FORMAT.TAPROOT
        else -> null
    }

    companion object {
        private const val ARG_LABEL = "sweep_preview_arg_label"
        private const val ARG_FROM_WALLET = "sweep_preview_arg_from_wallet"
        private const val ARG_PUBKEY = "sweep_preview_arg_pubkey"
        private const val ARG_UTXOS = "sweep_preview_arg_utxos"
        private const val ARG_BIP = "sweep_preview_arg_bip"
    }
}

/** #810: non-secret session id shared by the sweep sheet and its preview. */
internal const val ARG_SESSION = "sweep_session"


class ScanPrivKeyFragment : BottomSheetDialogFragment() {

    private lateinit var  mCodeScanner: QRScanner;
    private val appContext: Context by KoinJavaComponent.inject(Context::class.java)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.content_scan_layout, container, false)
    }

    private fun deliver(scanData: String) {
        val key = arguments?.getString(ARG_REQUEST_KEY) ?: return
        parentFragmentManager.setFragmentResult(
            key,
            Bundle().apply { putString(RESULT_TEXT, scanData) }
        )
    }


    @SuppressLint("RestrictedApi")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<Button>(R.id.pastePubKey).alpha = 0f
        mCodeScanner = view.findViewById(R.id.scannerViewXpub);
        mCodeScanner.setLifeCycleOwner(this)

        mCodeScanner.setQRDecodeListener {
            lifecycleScope.launch {
                deliver(it)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isHostSessionLocked()) return
        if (AndroidUtil.isPermissionGranted(Manifest.permission.CAMERA, appContext)) {
            mCodeScanner.startScanner()
        }
    }

    override fun onPause() {
        mCodeScanner.stopScanner()
        super.onPause()
    }

    companion object {
        const val ARG_REQUEST_KEY = "scan_privkey_request_key"
        const val RESULT_TEXT = "scan_privkey_result_text"
        const val TAG = "scanner_tag"

        fun newInstance(requestKey: String): ScanPrivKeyFragment = ScanPrivKeyFragment().apply {
            arguments = Bundle().apply { putString(ARG_REQUEST_KEY, requestKey) }
        }
    }

}
