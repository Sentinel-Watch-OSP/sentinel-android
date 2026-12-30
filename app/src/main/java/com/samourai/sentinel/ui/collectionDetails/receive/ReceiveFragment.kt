package com.samourai.sentinel.ui.collectionDetails.receive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import com.google.android.material.textfield.TextInputLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.client.android.Contents
import com.google.zxing.client.android.encode.QRCodeEncoder
import com.samourai.sentinel.R
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.databinding.AdvancedReceiveFragmentBinding
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.collectionDetails.send.FreshnessNote
import com.samourai.sentinel.ui.collectionDetails.send.freshnessNoteText
import com.samourai.sentinel.ui.collectionDetails.send.pubIsCrossNetwork
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.ZebraStripedAddress
import com.samourai.sentinel.ui.views.confirm
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.sentinel.util.StreetModeDisplay
import com.samourai.sentinel.util.receivePathFor
import org.koin.java.KoinJavaComponent.inject
import com.samourai.wallet.util.XPUB
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.uri.BitcoinURI
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.text.DecimalFormat
import java.text.NumberFormat
import java.text.ParseException
import java.util.Locale

class ReceiveFragment : Fragment() {
    private lateinit var binding: AdvancedReceiveFragmentBinding
    private lateinit var collection: PubKeyCollection
    private lateinit var toolbar: Toolbar
    private lateinit var receiveQR: ImageView
    private lateinit var receiveAddressText: TextView
    private lateinit var receiveFreshnessNote: TextView
    private lateinit var btcEditText: EditText
    private lateinit var satEditText: EditText
    private lateinit var advancedButton: LinearLayout
    private lateinit var tvPath: TextView
    private var pubKeyIndex = 0
    private var selectedPubKey: String? = null
    private var pendingDropDownIndex = -1
    private var pubsShownInDropdown: List<PubKeyModel> = emptyList()
    private lateinit var pubKeyDropDown: AutoCompleteTextView
    private lateinit var generalDropdown: TextInputLayout
    private lateinit var addressTypesSpinner: Spinner
    private val receiveViewModel: ReceiveViewModel by viewModels()
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private lateinit var advancedContainer: ConstraintLayout
    private val HARDENED = 2147483648
    private var crossNetworkEmptySaid = false
    private val POSTMIX_ACC = 2147483646L
    private val PREMIX_ACC = 2147483645L
    private val BADBANK_ACC = 2147483644L
    private val SWAPS_REFUND = 2147483642L
    private val SWAPS_ASB = 2147483641L

    private data class DisplayedOffer(
        val display: ReceiveOfferDisplay.Ready,
        val bitmap: Bitmap?,
        val generation: Int,
    )

    private var displayedOffer: DisplayedOffer? = null
    private var renderedGeneration = 0

    // #868: the address on screen, kept across re-checks.
    private var paintedState: ReceiveScreenState? = null
    private var paintedSelection: ReceiveOfferSelection? = null
    private var paintedAddress: String? = null
    private var paintedBitmap: Bitmap? = null
    private var pendingNoteText: String? = null
    private var noteRevealPosted = false
    private val noteReveal = Runnable {
        noteRevealPosted = false
        val text = pendingNoteText ?: return@Runnable
        if (view == null) return@Runnable
        receiveFreshnessNote.text = text
        receiveFreshnessNote.visibility = View.VISIBLE
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        binding = AdvancedReceiveFragmentBinding.inflate(inflater, container, false)
        val root = inflater.inflate(R.layout.fragment_receive, container, false)
        toolbar = root.findViewById(R.id.toolbarReceive)
        receiveQR = root.findViewById(R.id.receiveQR)
        receiveAddressText = root.findViewById(R.id.receiveAddressText)
        receiveFreshnessNote = root.findViewById(R.id.receiveFreshnessNote)
        pubKeyDropDown = root.findViewById(R.id.pubKeySelector)
        generalDropdown = root.findViewById(R.id.dropdown_menu)
        addressTypesSpinner = root.findViewById(R.id.address_type_spinner)
        advancedButton = root.findViewById(R.id.advance_button)
        advancedContainer = root.findViewById(R.id.container_advance_options)
        btcEditText = root.findViewById(R.id.amountBTC)
        satEditText = root.findViewById(R.id.amountSAT)
        tvPath = root.findViewById(R.id.path)

        setUpSpinner()
        if (collection.isImportFromWallet) {
            generalDropdown.visibility = View.GONE
            addressTypesSpinner.visibility = View.VISIBLE
            populateSpinner()
        }
        tvPath.text = getPath()
        // #868: no advisory text on the first frame; the address paints
        // as soon as the selection is requested.
        clearAddressArea()
        setUpToolBar()

        addressTypesSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long,
            ) {
                val type = when (position) {
                    1 -> AddressTypes.BIP49
                    2 -> AddressTypes.BIP44
                    else -> AddressTypes.BIP84
                }
                pubsShownInDropdown.firstOrNull { it.type == type }?.let {
                    pubKeyIndex = pubsShownInDropdown.indexOf(it)
                    selectPub(it)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        receiveAddressText.setOnClickListener {
            if (!copyDisplayedAddress()) {
                Toast.makeText(context, nonActionableToast(), Toast.LENGTH_SHORT).show()
            }
        }
        advancedButton.setOnClickListener {
            TransitionManager.beginDelayedTransition(advancedContainer, AutoTransition())
            advancedContainer.visibility =
                if (advancedContainer.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
        }
        btcEditText.addTextChangedListener(BTCWatcher)
        satEditText.addTextChangedListener(satWatcher)

        if (pendingDropDownIndex != -1) {
            val pending = pendingDropDownIndex
            pendingDropDownIndex = -1
            setDropDownPub(pending)
        }
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        receiveViewModel.offer.observe(viewLifecycleOwner) { update ->
            applyScreenState(update)
        }
        // #730: the collection arrives before attach (checkIntent),
        // so the ViewModel learns it with the first live view.
        receiveViewModel.setCollection(collection)
        requestSelectedOffer()
    }

    override fun onStart() {
        super.onStart()
        // #868: returning to the screen keeps the address on show while
        // it is checked again.
        receiveViewModel.setVisible(true)
    }

    override fun onStop() {
        receiveViewModel.setVisible(false)
        cancelNoteReveal()
        super.onStop()
    }

    override fun onDestroyView() {
        cancelNoteReveal()
        displayedOffer = null
        paintedState = null
        paintedSelection = null
        paintedAddress = null
        paintedBitmap = null
        super.onDestroyView()
    }

    override fun onResume() {
        super.onResume()
        if (collection.isImportFromWallet)
            populateSpinner()
        // #741: re-read Street Mode after recreation and after Settings.
        applyStreetModeToRequestAmounts()
        // #875: selecting the Receive tab resumes this page without
        // starting it again, so the resume checks staleness itself.
        receiveViewModel.onReceiveResumed()
        // #879: selecting the Receive tab resumes this page, so this is
        // where its toolbar becomes the support action bar again.
        if (::toolbar.isInitialized) {
            setUpToolBar()
            activity?.invalidateOptionsMenu()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setHasOptionsMenu(true)
    }

    private fun selectedPub(): PubKeyModel? {
        val pubs = collection.pubs.filter { isPubAllowedToReceive(it) }
        if (pubs.isEmpty()) return null
        return pubs.firstOrNull { it.pubKey == selectedPubKey }
            ?: pubs[pubKeyIndex.coerceIn(pubs.indices)]
    }

    private fun selectPub(pub: PubKeyModel) {
        selectedPubKey = pub.pubKey
        pubKeyDropDown.setText(pub.label, false)
        tvPath.text = getPath()
        requestSelectedOffer()
    }

    private fun requestSelectedOffer() {
        if (view == null) return
        val pub = selectedPub()
        val next = pub?.let { ReceiveOfferSelection(collection.id, it.pubKey) }
        if (next != paintedSelection) {
            // #868: a different selection never inherits the previous
            // one's address; the new one paints from its first emission.
            displayedOffer = null
            paintedState = null
            paintedSelection = next
            paintedAddress = null
            cancelNoteReveal()
            clearAddressArea()
        }
        if (pub == null) {
            applyScreenState(null)
        } else {
            receiveViewModel.requestOffer(collection, pub)
        }
    }

    private fun expectedSelection(): ReceiveOfferSelection? =
        selectedPubKey?.let { ReceiveOfferSelection(collection.id, it) }
            ?: selectedPub()?.let { ReceiveOfferSelection(collection.id, it.pubKey) }

    /** #868: paints the always-visible address and the quiet note. */
    private fun applyScreenState(update: ReceiveOfferUpdate?) {
        val expected = expectedSelection()
        val state = receiveScreenState(update, expected, paintedState, paintedSelection)
        paintedState = state
        paintedSelection = expected
        val offer = state.offer
        if (offer == null) {
            // No address only when none is fresh (NoneFresh) or no key
            // is selected. Copy and share are off only in that case.
            // A shown address stays visible, copyable and shareable.
            displayedOffer = null
            clearAddressArea()
            // The unavailable message is said once, in the note below.
            activity?.invalidateOptionsMenu()
        } else {
            if (paintedAddress != offer.address || receiveQR.drawable == null) {
                paintAddress(offer.address)
            }
            if (state.actionable) {
                val ready = ReceiveOfferDisplay.Ready(state.generation, offer)
                val current = displayedOffer
                if (current == null || current.display.offer.address != offer.address) {
                    renderedGeneration++
                    displayedOffer = DisplayedOffer(ready, paintedBitmap, renderedGeneration)
                } else {
                    displayedOffer = current.copy(display = ready)
                }
                receiveAddressText.isEnabled = true
            } else {
                displayedOffer = null
                receiveAddressText.isEnabled = true
            }
            activity?.invalidateOptionsMenu()
        }
        applyNote(state.note)
    }

    private fun clearAddressArea() {
        receiveQR.setImageDrawable(null)
        receiveAddressText.text = ""
        receiveAddressText.isEnabled = false
        receiveFreshnessNote.visibility = View.GONE
        paintedAddress = null
        paintedBitmap = null
        activity?.invalidateOptionsMenu()
    }

    private fun paintAddress(address: String) {
        val width = Point().also {
            activity?.windowManager?.defaultDisplay?.getSize(it)
        }.x - 200
        val bitmap = generateQRCode(receiveUri(address), width)
        val previous = paintedAddress
        paintedAddress = address
        paintedBitmap = bitmap
        receiveAddressText.text = ZebraStripedAddress.stripe(requireContext(), address)
        receiveAddressText.isEnabled = true
        // A QR that fails to encode keeps the previous image only if it
        // was this same address; otherwise the address text still shows.
        if (bitmap != null) {
            receiveQR.setImageBitmap(bitmap)
        } else if (previous != address) {
            // Never leave another address's QR beside this address.
            receiveQR.setImageDrawable(null)
        }
        qrCacheDir().listFiles()?.forEach { file ->
            if (file.name != "offer-$renderedGeneration.png") file.delete()
        }
    }

    /** The toast for a tap while no verified address can be copied. */
    private fun nonActionableToast(): String = when (val note = paintedState?.note) {
        is ReceiveNote.Waiting ->
            if (note.paymentChecking) RECEIVE_PAYMENT_CHECKING else RECEIVE_CHECKING
        ReceiveNote.Unavailable -> RECEIVE_UNAVAILABLE
        else -> RECEIVE_CHECKING
    }

    private fun applyNote(note: ReceiveNote) {
        when (note) {
            ReceiveNote.None -> {
                cancelNoteReveal()
                receiveFreshnessNote.visibility = View.GONE
            }
            ReceiveNote.Unavailable -> {
                cancelNoteReveal()
                receiveFreshnessNote.text = RECEIVE_UNAVAILABLE
                receiveFreshnessNote.visibility = View.VISIBLE
            }
            is ReceiveNote.Waiting -> {
                val text = if (note.paymentChecking) {
                    RECEIVE_PAYMENT_CHECKING
                } else {
                    freshnessNoteText(
                        requireContext(),
                        FreshnessNote(note.state, collection.collectionLabel, note.lastGoodSync),
                    )
                }
                if (receiveFreshnessNote.visibility == View.VISIBLE) {
                    receiveFreshnessNote.text = text
                    return
                }
                pendingNoteText = text
                if (!noteRevealPosted) {
                    noteRevealPosted = true
                    receiveFreshnessNote.postDelayed(noteReveal, RECEIVE_NOTE_GRACE_MS)
                }
            }
        }
    }

    private fun cancelNoteReveal() {
        if (::receiveFreshnessNote.isInitialized) {
            receiveFreshnessNote.removeCallbacks(noteReveal)
        }
        noteRevealPosted = false
        pendingNoteText = null
    }

    /**
     * A receive address clip marked sensitive on Android 13 and later,
     * so the clipboard preview does not show it. Older releases have no
     * such flag.
     */
    private fun sensitiveReceiveClip(label: String, text: String): ClipData {
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        return clip
    }

    private fun copyDisplayedAddress(): Boolean {
        val current = displayedOffer ?: return false
        val offer = receiveOfferForAction(current.display, current.display.generation)
            ?: return false
        val clipboard = context?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager?
        clipboard?.setPrimaryClip(sensitiveReceiveClip("Address", offer.address))
        Toast.makeText(context, getString(R.string.copied_to_clipboard), Toast.LENGTH_SHORT).show()
        return true
    }

    private fun share() {
        val current = displayedOffer ?: return
        val generation = current.generation
        (activity as AppCompatActivity).confirm(
            positiveText = "Share as QR code",
            negativeText = "Copy Address to clipboard",
            label = "Share options",
            onConfirm = {
                if (displayedOffer?.generation != generation) {
                    Toast.makeText(context, RECEIVE_CHECKING, Toast.LENGTH_SHORT).show()
                } else if (it) {
                    shareQR(generation)
                } else {
                    copyDisplayedAddress()
                }
            },
        )
    }

    private fun shareQR(generation: Int) {
        val current = displayedOffer?.takeIf { it.generation == generation } ?: return
        val file = File(qrCacheDir(), "offer-$generation.png")
        val bitmap = current.bitmap ?: return
        try {
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 0, it) }
            val clipboard = requireContext().getSystemService(
                Context.CLIPBOARD_SERVICE,
            ) as ClipboardManager
            clipboard.setPrimaryClip(
                sensitiveReceiveClip("Receive address", current.display.offer.address),
            )
            val uri = if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(
                    requireContext(),
                    requireContext().packageName + ".provider",
                    file,
                )
            } else {
                Uri.fromFile(file)
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newUri(requireContext().contentResolver, "Receive QR", uri)
            }
            startActivity(Intent.createChooser(
                intent,
                requireContext().getText(R.string.send_payment_code),
            ))
        } catch (e: Exception) {
            Timber.w("Receive QR share failed: %s", e.javaClass.simpleName)
            Toast.makeText(requireContext(), RECEIVE_UNAVAILABLE, Toast.LENGTH_SHORT).show()
        }
    }

    private fun qrCacheDir(): File = File(
        requireContext().cacheDir,
        "receive-offers",
    ).apply { mkdirs() }

    private fun populateSpinner() {
        val adapter = ArrayAdapter.createFromResource(
            requireContext(),
            R.array.address_types,
            android.R.layout.simple_spinner_item,
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        addressTypesSpinner.adapter = adapter
    }

    private fun receiveUri(address: String): String {
        return try {
            val amount = NumberFormat.getInstance(Locale.US).parse(
                btcEditText.text.toString().trim(),
            )
            val satoshis = (amount.toDouble() * 1e8).toLong()
            if (satoshis == 0L) return address
            if (!FormatsUtil.isValidBech32(address)) {
                BitcoinURI.convertToBitcoinURI(
                    Address.fromBase58(SentinelState.getNetworkParam(), address),
                    Coin.valueOf(satoshis),
                    null,
                    null,
                )
            } else {
                val format = DecimalFormat("#")
                format.minimumIntegerDigits = 1
                format.maximumFractionDigits = 8
                "bitcoin:$address?amount=${format.format(amount)}"
            }
        } catch (e: NumberFormatException) {
            address
        } catch (e: ParseException) {
            address
        }
    }

    private fun generateQR() {
        // The amount changed: redraw the QR of the address on screen,
        // verified or not, without changing which address is shown.
        paintedAddress?.let { paintAddress(it) }
        displayedOffer?.let { current ->
            displayedOffer = current.copy(bitmap = paintedBitmap)
        }
    }

    private fun generateQRCode(uri: String, imgWidth: Int): Bitmap? {
        val encoder = QRCodeEncoder(
            uri,
            null,
            Contents.Type.TEXT,
            BarcodeFormat.QR_CODE.toString(),
            imgWidth,
        )
        return try {
            encoder.encodeAsBitmap()
        } catch (e: WriterException) {
            Timber.e("receive-qr %s", e.javaClass.simpleName)
            null
        }
    }

    fun getPath(): String {
        val pub = selectedPub() ?: return ""
        if (pub.type == AddressTypes.ADDRESS) return pub.pubKey
        return requireNotNull(receivePathFor(pub, SentinelState.isTestNet())) {
            "#647: standalone-address pub reached the shared path renderer"
        }
    }

    fun getAddress(): String = displayedOffer?.display?.offer?.address.orEmpty()

    private fun setUpToolBar() {
        // #879: only the page on screen owns the support action bar.
        // ViewPager2 keeps the other pages started, and a collection
        // update can re-run this while Receive is off screen. Claiming
        // the action bar then would put this toolbar's menu out of step
        // with the tab on screen. onResume claims it when Receive shows.
        if (isResumed) {
            (activity as SentinelActivity).setSupportActionBar(toolbar)
            (activity as SentinelActivity).supportActionBar?.setDisplayHomeAsUpEnabled(true)
        }
        (activity as SentinelActivity).window.statusBarColor =
            ContextCompat.getColor(requireContext(), R.color.mpm_black)
        (activity as SentinelActivity).window.navigationBarColor =
            ContextCompat.getColor(requireContext(), R.color.grey_homeActivity)
        toolbar.title = collection.collectionLabel
        toolbar.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.mpm_black))
    }

    fun setCollection(collection: PubKeyCollection) {
        val previousPub = selectedPubKey
        this.collection = collection
        if (view != null) {
            // #730: the ViewModel store exists only once this
            // fragment is attached; checkIntent hands the collection
            // over during onCreate, before that, so the touch waits.
            receiveViewModel.setCollection(collection)
            selectedPubKey = previousPub
            setUpSpinner()
            setUpToolBar()
            requestSelectedOffer()
        }
    }

    private fun isPubAllowedToReceive(pubkey: PubKeyModel): Boolean {
        if (pubIsCrossNetwork(pubkey, SentinelState.isTestNet())) return false
        return if (pubkey.type != AddressTypes.ADDRESS) {
            val xpub = XPUB(pubkey.pubKey)
            xpub.decode()
            val account = xpub.child + HARDENED
            account != POSTMIX_ACC && account != PREMIX_ACC &&
                account != BADBANK_ACC && account != SWAPS_REFUND &&
                account != SWAPS_ASB
        } else {
            true
        }
    }

    private fun setUpSpinner() {
        val pubs = collection.pubs.filter { isPubAllowedToReceive(it) }
        pubsShownInDropdown = pubs
        if (pubs.isEmpty()) {
            selectedPubKey = null
            showCrossNetworkNotice()
            return
        }
        val selected = pubs.firstOrNull { it.pubKey == selectedPubKey } ?: pubs.first()
        selectedPubKey = selected.pubKey
        pubKeyIndex = pubs.indexOf(selected)
        val adapter = ArrayAdapter(
            requireContext(),
            R.layout.dropdown_menu_popup_item,
            pubs.map { it.label },
        )
        pubKeyDropDown.inputType = InputType.TYPE_NULL
        pubKeyDropDown.setAdapter(adapter)
        pubKeyDropDown.threshold = 50
        pubKeyDropDown.setText(selected.label, false)
        pubKeyDropDown.onItemClickListener = AdapterView.OnItemClickListener {
            _, _, index, _ ->
            pubKeyIndex = index
            selectPub(pubs[index])
        }
    }

    private fun showCrossNetworkNotice() {
        if (crossNetworkEmptySaid || !collection.pubs.any {
            pubIsCrossNetwork(it, SentinelState.isTestNet())
        }) return
        crossNetworkEmptySaid = true
        Toast.makeText(
            requireContext(),
            getString(
                if (SentinelState.isTestNet()) {
                    R.string.send_destination_cross_network_testnet
                } else {
                    R.string.send_destination_cross_network_mainnet
                },
            ),
            Toast.LENGTH_LONG,
        ).show()
    }

    private val BTCWatcher: TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence, i: Int, i1: Int, i2: Int) = Unit
        override fun onTextChanged(s: CharSequence, i: Int, i1: Int, i2: Int) = Unit
        override fun afterTextChanged(editable: Editable) {
            var text = editable
            satEditText.removeTextChangedListener(satWatcher)
            btcEditText.removeTextChangedListener(this)
            try {
                if (text.toString().isEmpty()) {
                    satEditText.setText("0")
                    btcEditText.setText("")
                    satEditText.setSelection(satEditText.text.length)
                    satEditText.addTextChangedListener(satWatcher)
                    btcEditText.addTextChangedListener(this)
                    return
                }
                var btc = text.toString().toDouble()
                if (btc > 21000000.0) {
                    btcEditText.setText("0.00")
                    btcEditText.setSelection(btcEditText.text.length)
                    satEditText.setText("0")
                    satEditText.setSelection(satEditText.text.length)
                    Toast.makeText(context, R.string.invalid_amount, Toast.LENGTH_SHORT).show()
                } else {
                    val format = DecimalFormat.getInstance(Locale.US) as DecimalFormat
                    val symbols = format.decimalFormatSymbols
                    val separator = Character.toString(symbols.decimalSeparator)
                    val maxLength = 8
                    val btcFormat = NumberFormat.getInstance(Locale.US)
                    btcFormat.maximumFractionDigits = maxLength + 1
                    try {
                        val parsed = NumberFormat.getInstance(Locale.US).parse(text.toString()).toDouble()
                        val formatted = btcFormat.format(parsed)
                        if (formatted.indexOf(separator) != -1) {
                            var decimal = formatted.substring(formatted.indexOf(separator))
                            if (decimal.isNotEmpty()) {
                                decimal = decimal.substring(1)
                                if (decimal.length > maxLength) {
                                    btcEditText.setText(formatted.substring(0, formatted.length - 1))
                                    btcEditText.setSelection(btcEditText.text.length)
                                    text = btcEditText.editableText
                                    btc = btcEditText.text.toString().toDouble()
                                }
                            }
                        }
                    } catch (e: NumberFormatException) {
                    } catch (e: ParseException) {
                    }
                    satEditText.setText(formattedSatValue(btc * 100000000))
                }
            } catch (e: NumberFormatException) {
                Timber.e("receive-amount %s", e.javaClass.simpleName)
            }
            satEditText.addTextChangedListener(satWatcher)
            btcEditText.addTextChangedListener(this)
            generateQR()
        }
    }

    private val satWatcher: TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence, i: Int, i1: Int, i2: Int) = Unit
        override fun onTextChanged(s: CharSequence, i: Int, i1: Int, i2: Int) = Unit
        override fun afterTextChanged(editable: Editable) {
            satEditText.removeTextChangedListener(this)
            btcEditText.removeTextChangedListener(BTCWatcher)
            try {
                if (editable.toString().isEmpty()) {
                    btcEditText.setText("0.00")
                    satEditText.setText("")
                    satEditText.addTextChangedListener(this)
                    btcEditText.addTextChangedListener(BTCWatcher)
                    return
                }
                val sats = editable.toString().replace(" ", "").toDouble()
                val btc = sats / 1e8
                val formatted = formattedSatValue(sats)
                satEditText.setText(formatted)
                satEditText.setSelection(formatted.length)
                btcEditText.setText(String.format(Locale.ENGLISH, "%.8f", btc))
                if (btc > 21000000.0) {
                    btcEditText.setText("0.00")
                    btcEditText.setSelection(btcEditText.text.length)
                    satEditText.setText("0")
                    satEditText.setSelection(satEditText.text.length)
                    Toast.makeText(context, R.string.invalid_amount, Toast.LENGTH_SHORT).show()
                }
            } catch (e: NumberFormatException) {
                Timber.e("receive-amount %s", e.javaClass.simpleName)
            }
            satEditText.addTextChangedListener(this)
            btcEditText.addTextChangedListener(BTCWatcher)
            generateQR()
        }
    }

    private fun formattedSatValue(number: Any): String {
        val format = NumberFormat.getNumberInstance(Locale.US) as DecimalFormat
        format.applyPattern("#,###")
        return format.format(number).replace(",", " ")
    }

    /**
     * #741: the request fields ask [StreetModeDisplay] on every resume,
     * including after recreation. Street Mode leaves the typed amount
     * in place. It is the control being checked, not a wallet balance.
     */
    private fun applyStreetModeToRequestAmounts() {
        if (!::btcEditText.isInitialized || !::satEditText.isInitialized) return
        val street = prefsUtil.streetMode == true
        val btc = StreetModeDisplay.receiveRequestText(btcEditText.text?.toString().orEmpty(), street)
        val sat = StreetModeDisplay.receiveRequestText(satEditText.text?.toString().orEmpty(), street)
        if (btc == btcEditText.text?.toString() && sat == satEditText.text?.toString()) return
        btcEditText.removeTextChangedListener(BTCWatcher)
        satEditText.removeTextChangedListener(satWatcher)
        btcEditText.setText(btc)
        satEditText.setText(sat)
        btcEditText.addTextChangedListener(BTCWatcher)
        satEditText.addTextChangedListener(satWatcher)
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        menu.clear()
        inflater.inflate(R.menu.collection_detail_receive_menu, menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        menu.findItem(R.id.collection_details_share_qr)?.isEnabled =
            displayedOffer != null
        super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.collection_details_share_qr) {
            displayedOffer?.let { share() }
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    fun setDropDownPub(index: Int) {
        if (!isAdded || view == null) {
            pendingDropDownIndex = index
            return
        }
        val requested = collection.pubs.getOrNull(index.coerceAtLeast(1) - 1) ?: return
        val pubs = collection.pubs.filter { isPubAllowedToReceive(it) }
        val selected = pubs.firstOrNull { it.pubKey == requested.pubKey } ?: return
        pubsShownInDropdown = pubs
        pubKeyIndex = pubs.indexOf(selected)
        selectPub(selected)
    }
}
